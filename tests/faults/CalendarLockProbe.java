package com.stayora.hotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import com.stayora.common.messaging.Outbox;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** A small real-InnoDB regression, using the packaged production consumer and migration. */
public final class CalendarLockProbe {
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    private final CalendarEvents calendar;
    private final Outbox outbox;
    private final Method consumeBatch;

    private CalendarLockProbe() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://mysql:3306/hotel_db?sslMode=DISABLED&allowPublicKeyRetrieval=true"
                + "&connectionTimeZone=UTC&socketTimeout=12000&connectTimeout=5000");
        config.setUsername("hotel_db");
        config.setPassword(Objects.requireNonNull(System.getenv("STAYORA_DB_PASSWORD"), "Database password"));
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(5000);
        config.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=8");
        pool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(pool);
        try (Connection connection = pool.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/migration/V3__calendar_events.sql"));
        }
        for (long type = 101; type <= 104; type++) {
            jdbc.update("INSERT INTO calendar_revision(hotel_id,room_type_id,revision) VALUES(1,?,0)", type);
        }
        calendar = new CalendarEvents(jdbc, json, new HotelCache(json, new SimpleMeterRegistry(), false, "unused", 0));
        // These are package-private production entry points; do not add a public test API.
        Constructor<Outbox> constructor = Outbox.class.getDeclaredConstructor(JdbcTemplate.class,
                TransactionTemplate.class, ObjectMapper.class, boolean.class);
        constructor.setAccessible(true);
        outbox = constructor.newInstance(jdbc, new TransactionTemplate(new DataSourceTransactionManager(pool)), json, true);
        consumeBatch = Outbox.class.getDeclaredMethod("consumeBatch", List.class, EventHandler.class);
        consumeBatch.setAccessible(true);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--check-classpath".equals(args[0])) {
            ObjectMapper json = new ObjectMapper();
            CalendarEvents calendar = new CalendarEvents(new JdbcTemplate(), json,
                    new HotelCache(json, new SimpleMeterRegistry(), false, "unused", 0));
            require(calendar.batchOrder() != null, "Packaged calendar ordering is current");
            Outbox.class.getDeclaredMethod("consumeBatch", List.class, EventHandler.class);
            System.out.println("PASS packaged calendar consumer, common dependency and external probe load together");
            return;
        }
        int rounds = args.length == 0 ? 100 : Integer.parseInt(args[0]);
        require(rounds >= 1 && rounds <= 500, "Round limit");
        CalendarLockProbe probe = new CalendarLockProbe();
        try { probe.run(rounds); }
        finally { probe.workers.shutdownNow(); probe.pool.close(); }
    }

    private void run(int rounds) throws Exception {
        List<EventEnvelope> left = Arrays.asList(event(101), event(102));
        List<EventEnvelope> right = Arrays.asList(event(102), event(101));
        CyclicBarrier firstLocks = new CyclicBarrier(2);
        EventHandler legacy = new EventHandler() {
            private final ThreadLocal<Integer> handled = ThreadLocal.withInitial(() -> 0);
            public String group() { return calendar.group(); }
            public String tags() { return calendar.tags(); }
            public void handle(EventEnvelope event) {
                calendar.handle(event);
                int count = handled.get() + 1; handled.set(count);
                if (count == 1) { await(firstLocks); }
            }
        };
        List<Throwable> outcomes = concurrently(left, right, legacy);
        int deadlocks = 0;
        for (Throwable failure : outcomes) {
            if (failure != null) {
                require(isCalendarDeadlock(failure), "Expected a calendar_revision SQL deadlock; received " + failure);
                deadlocks++;
            }
        }
        require(deadlocks == 1, "Opposite row locks must produce exactly one deadlock victim");
        counts(2);
        System.out.println("PASS legacy opposite lock order reproduced one real MySQL deadlock; failed batch fully rolled back");

        consume(left, calendar); consume(right, calendar);
        counts(4);
        consume(left, calendar); consume(right, calendar);
        counts(4);
        System.out.println("PASS ordered retry recovered the failed batch; replay did not repeat any revision increment");

        for (int round = 0; round < rounds; round++) {
            List<EventEnvelope> a = new ArrayList<>(); List<EventEnvelope> b = new ArrayList<>();
            for (int i = 0; i < 8; i++) { a.add(event(101 + i % 4)); b.add(event(101 + i % 4)); }
            Collections.reverse(b);
            List<EventEnvelope> originalA = new ArrayList<>(a), originalB = new ArrayList<>(b);
            for (Throwable failure : concurrently(a, b, calendar)) {
                if (failure != null) { throw new IllegalStateException("Ordered batch failed at round " + round, failure); }
            }
            require(a.equals(originalA) && b.equals(originalB), "Transport input order must remain unchanged");
            if (round % 10 == 0) { consume(a, calendar); consume(b, calendar); }
        }
        long expected = 4L + 16L * rounds;
        counts(expected);
        for (long type = 101; type <= 104; type++) {
            long actual = jdbc.queryForObject("SELECT revision FROM calendar_revision WHERE hotel_id=1 AND room_type_id=?", Long.class, type);
            require(actual == 4L * rounds + (type <= 102 ? 2 : 0), "Exact revision count for type " + type);
        }
        require(jdbc.queryForObject("SELECT COUNT(*) FROM event_consume_failure", Long.class) == 0, "No failed receipts");
        System.out.println("PASS " + rounds + " concurrent ordered batch pairs; all receipts and revision increments match exactly");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("passed", true); report.put("scope", "calendar lock regression, not P01 performance acceptance");
        report.put("legacyDeadlocks", deadlocks); report.put("orderedFailures", 0);
        report.put("rounds", rounds); report.put("uniqueEvents", expected);
        report.put("receipts", expected); report.put("revisionTotal", expected);
        report.put("rollbackVerified", true); report.put("replayVerified", true);
        report.put("mysqlVersion", jdbc.queryForObject("SELECT VERSION()", String.class));
        report.put("isolation", jdbc.queryForObject("SELECT @@transaction_isolation", String.class));
        System.out.println("RESULT " + json.writeValueAsString(report));
    }

    private List<Throwable> concurrently(List<EventEnvelope> a, List<EventEnvelope> b, EventHandler handler) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Future<Throwable>> tasks = new ArrayList<>();
        for (List<EventEnvelope> batch : Arrays.asList(a, b)) {
            tasks.add(workers.submit(() -> {
                try { await(start); consume(batch, handler); return null; }
                catch (Throwable failure) { return failure; }
            }));
        }
        List<Throwable> results = new ArrayList<>();
        for (Future<Throwable> task : tasks) { results.add(task.get(20, TimeUnit.SECONDS)); }
        return results;
    }

    private void consume(List<EventEnvelope> events, EventHandler handler) throws Exception {
        try { consumeBatch.invoke(outbox, events, handler); }
        catch (InvocationTargetException wrapped) {
            Throwable failure = wrapped.getCause();
            if (failure instanceof Exception) { throw (Exception) failure; }
            throw new IllegalStateException(failure);
        }
    }

    private void counts(long expected) {
        require(jdbc.queryForObject("SELECT COUNT(*) FROM event_consumption", Long.class) == expected, "Receipt count " + expected);
        require(jdbc.queryForObject("SELECT SUM(revision) FROM calendar_revision", Long.class) == expected, "Revision sum " + expected);
    }

    private EventEnvelope event(long type) throws Exception {
        EventEnvelope event = new EventEnvelope(); event.eventId = UUID.randomUUID().toString();
        event.type = "ROOM_OCCUPANCY_CHANGED"; event.aggregateId = event.eventId;
        event.schemaVersion = 1; event.traceId = event.eventId;
        Map<String, Object> body = new LinkedHashMap<>(); body.put("hotelId", 1); body.put("roomTypeId", type); body.put("orderNo", event.aggregateId);
        event.payload = json.writeValueAsString(body); return event;
    }

    private static boolean isCalendarDeadlock(Throwable failure) {
        boolean sql = false, calendar = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains("calendar_revision")) { calendar = true; }
            if (cause instanceof SQLException && ((SQLException) cause).getErrorCode() == 1213) { sql = true; }
        }
        return sql && calendar;
    }

    private static void await(CyclicBarrier barrier) {
        try { barrier.await(10, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
        catch (BrokenBarrierException | TimeoutException failure) { throw new IllegalStateException(failure); }
    }
    private static void require(boolean pass, String message) { if (!pass) { throw new IllegalStateException(message); } }
}
