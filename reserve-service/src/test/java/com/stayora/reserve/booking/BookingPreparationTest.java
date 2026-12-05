package com.stayora.reserve.booking;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.Assert.*;

public class BookingPreparationTest {
    private static final long NOW = Instant.parse("2026-11-18T08:00:00Z").toEpochMilli();

    @Test
    public void registrationCommitsBeforeRedisAndHoldAndOrderShareOnePhysicalTransaction() throws Exception {
        Fixture f = new Fixture();
        BookingService.Result result = f.service.submit(1, "request", input());
        assertEquals(201, result.httpStatus);
        assertEquals(Collections.singletonList(1011L), f.holds.heldRooms);
        assertEquals(2, f.tx.commits);
        assertEquals(0, f.tx.rollbacks);
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, (int) f.tx.isolations.get(0));
        assertEquals(Arrays.asList(TransactionDefinition.ISOLATION_READ_COMMITTED, TransactionDefinition.ISOLATION_READ_COMMITTED), f.tx.isolations);
        assertEquals(1, f.holds.commitsAtHold.get(0).intValue());
        assertEquals(1, f.store.placementOpenTransactions);
        assertEquals(0, f.tx.open);
        assertTrue(f.store.steps.indexOf("gate") < f.store.steps.indexOf("register"));
    }

    @Test
    public void combinedPlacementRemovesTheSeparateHoldTransactionCommit() throws Exception {
        Fixture legacy = new Fixture();
        BookingInput request = input(); request.validate("request");
        BookingStore.Prepared prepared = legacy.proxy.prepare(1, "request", "owner", request);
        assertEquals("HELD", legacy.holds.hold(prepared.state));
        assertTrue(legacy.proxy.place(prepared.state, request));
        assertEquals(3, legacy.tx.commits);

        Fixture combined = new Fixture();
        assertEquals(201, combined.service.submit(1, "request", input()).httpStatus);
        assertEquals(2, combined.tx.commits);
        assertEquals("SUCCEEDED", combined.store.current().status);
    }

    @Test
    public void existingSuccessfulRequestReplaysWithoutTouchingMaintenanceOrRedis() throws Exception {
        Fixture f = new Fixture();
        f.store.seed(input(), "previous-owner", "SUCCEEDED");
        f.store.forbidGate = true;
        assertEquals(200, f.service.submit(1, "request", input()).httpStatus);
        assertTrue(f.holds.heldRooms.isEmpty());
        assertEquals(Collections.singletonList("find"), f.store.steps);
    }

    @Test
    public void reusedKeyWithDifferentPayloadStillConflictsWithoutClaimingARoom() throws Exception {
        Fixture f = new Fixture();
        f.store.seed(input(), "previous-owner", "SUCCEEDED");
        BookingInput changed = input();
        changed.roomTypeId = 102;
        try { f.service.submit(1, "request", changed); fail("Different payload must conflict"); }
        catch (BookingFailure expected) { assertEquals(409, expected.status); assertEquals("IDEMPOTENCY_KEY_REUSED", expected.code); }
        assertTrue(f.holds.heldRooms.isEmpty());
    }

    @Test
    public void concurrentRegistrationWinnerIsReturnedWithoutReplacingItsAttempt() throws Exception {
        Fixture f = new Fixture();
        f.store.registrationWinner = "other-owner";
        assertEquals(202, f.service.submit(1, "request", input()).httpStatus);
        assertFalse(f.store.steps.contains("begin"));
        assertTrue(f.holds.heldRooms.isEmpty());
    }

    @Test
    public void noAvailabilityIsPersistedAsAnIdempotentFailureWithoutRedis() throws Exception {
        Fixture f = new Fixture();
        f.store.rooms = Collections.emptyList();
        BookingService.Result result = f.service.submit(1, "request", input());
        assertEquals(409, result.httpStatus);
        assertEquals("NO_AVAILABILITY", result.failureCode);
        assertEquals("FAILED", f.store.current().status);
        assertFalse(f.store.current().releasePending);
        assertTrue(f.holds.heldRooms.isEmpty());
        assertEquals(1, f.tx.commits);
    }

    @Test
    public void invalidDateIsPersistedWithoutStartingAnAttempt() throws Exception {
        Fixture f = new Fixture();
        BookingInput expired = input();
        expired.checkInDate = "2026-11-15";
        expired.checkOutDate = "2026-11-16";
        BookingService.Result result = f.service.submit(1, "request", expired);
        assertEquals(400, result.httpStatus);
        assertEquals("INVALID_ARGUMENT", result.failureCode);
        assertFalse(f.store.steps.contains("begin"));
        assertTrue(f.holds.heldRooms.isEmpty());
    }

    @Test
    public void maintenanceRejectsNewAttemptsButKeepsTheRegisteredOutcome() throws Exception {
        Fixture f = new Fixture();
        f.store.maintenance = true;
        BookingService.Result result = f.service.submit(1, "request", input());
        assertEquals(503, result.httpStatus);
        assertEquals("ROOM_MAINTENANCE", result.failureCode);
        assertEquals("FAILED", f.store.current().status);
        assertTrue(f.holds.heldRooms.isEmpty());
    }

    @Test
    public void uncertainFirstAttemptUsesLookupAndNeverCallsRedisWithMissingAttempt() throws Exception {
        Fixture f = new Fixture();
        f.store.uncertain = true;
        assertEquals(202, f.service.submit(1, "request", input()).httpStatus);
        assertTrue(f.holds.heldRooms.isEmpty());
        assertNull(f.store.current().attemptToken);
    }

    @Test
    public void databaseFailureDuringPreparationRollsBackTheCombinedTransaction() throws Exception {
        Fixture f = new Fixture();
        f.store.failCandidates = true;
        BookingInput input = input(); input.validate("request");
        try { f.proxy.prepare(1, "request", "owner", input); fail("Database failure must propagate"); }
        catch (DataAccessResourceFailureException expected) { assertEquals(1, f.tx.rollbacks); }
        assertEquals(0, f.tx.commits);
        assertTrue(f.holds.heldRooms.isEmpty());
    }

    @Test
    public void roomConflictReleasesFirstAttemptAndPersistsTheNextAttemptNormally() throws Exception {
        Fixture f = new Fixture();
        f.store.firstRoomConflicts = true;
        assertEquals(201, f.service.submit(1, "request", input()).httpStatus);
        assertEquals(Arrays.asList(1011L, 1012L), f.holds.heldRooms);
        assertEquals(1, f.holds.releases);
        assertEquals(1012L, f.store.current().roomId);
    }

    @Test
    public void redisConflictDoesNotExecuteOrderWritesAndTriesTheNextPersistedAttempt() throws Exception {
        Fixture f = new Fixture();
        f.holds.firstRoomConflicts = true;
        assertEquals(201, f.service.submit(1, "request", input()).httpStatus);
        assertEquals(Arrays.asList(1011L, 1012L), f.holds.heldRooms);
        assertEquals(1, f.store.placementCalls);
        assertEquals(0, f.holds.releases);
    }

    @Test
    public void expiredRedisAttemptNeverCreatesAnOrder() throws Exception {
        Fixture f = new Fixture();
        f.holds.reply = "EXPIRED";
        BookingService.Result result = f.service.submit(1, "request", input());
        assertEquals(409, result.httpStatus);
        assertEquals("ATTEMPT_EXPIRED", result.failureCode);
        assertEquals(0, f.store.placementCalls);
    }

    @Test
    public void placementFailureRollsBackOrderButKeepsDurableRegistrationForRecovery() throws Exception {
        Fixture f = new Fixture();
        f.store.failPlacement = true;
        assertEquals(202, f.service.submit(1, "request", input()).httpStatus);
        assertEquals("PROCESSING", f.store.current().status);
        assertEquals(1, f.tx.commits);
        assertEquals(1, f.tx.rollbacks);
        assertEquals(0, f.tx.open);
        assertEquals(Collections.singletonList(1011L), f.holds.heldRooms);
        assertEquals(0, f.holds.releases);
    }

    @Test
    public void deadlockRollsBackBeforeRetryAndReusesTheSameRedisAttemptToken() throws Exception {
        Fixture f = new Fixture();
        f.store.deadlockOnce = true;
        assertEquals(201, f.service.submit(1, "request", input()).httpStatus);
        assertEquals(2, f.tx.commits);
        assertEquals(1, f.tx.rollbacks);
        assertEquals(Arrays.asList(1011L, 1011L), f.holds.heldRooms);
        assertEquals(f.holds.heldTokens.get(0), f.holds.heldTokens.get(1));
        assertEquals(2, f.store.placementCalls);
        assertEquals(0, f.holds.releases);
    }

    @Test
    public void redisFailureRollsBackPlacementWithoutPublishingASuccessOrStartingOrderWrites() throws Exception {
        Fixture f = new Fixture();
        f.holds.failHold = true;
        assertEquals(202, f.service.submit(1, "request", input()).httpStatus);
        assertEquals("PROCESSING", f.store.current().status);
        assertEquals(0, f.store.placementCalls);
        assertEquals(1, f.tx.commits);
        assertEquals(1, f.tx.rollbacks);
    }

    private static BookingInput input() {
        BookingInput value = new BookingInput();
        value.hotelId = 1; value.roomTypeId = 101;
        value.checkInDate = "2026-11-20"; value.checkOutDate = "2026-11-21";
        return value;
    }

    private static final class Fixture {
        final Transactions tx = new Transactions();
        final FakeStore store = new FakeStore();
        final BookingStore proxy;
        final FakeHolds holds;
        final BookingService service;

        Fixture() throws IOException {
            store.gate.owner = store;
            tx.store = store;
            store.transactions = tx;
            ProxyFactory factory = new ProxyFactory(store);
            factory.setProxyTargetClass(true);
            factory.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
            proxy = (BookingStore) factory.getProxy();
            holds = new FakeHolds(tx);
            ProxyFactory placementFactory = new ProxyFactory(new BookingPlacement(proxy, holds));
            placementFactory.setProxyTargetClass(true);
            placementFactory.addAdvice(new TransactionInterceptor(tx, new AnnotationTransactionAttributeSource()));
            service = new BookingService(proxy, holds, (BookingPlacement) placementFactory.getProxy());
            try {
                java.lang.reflect.Field flag = BookingService.class.getDeclaredField("timingsEnabled");
                flag.setAccessible(true);
                flag.setBoolean(service, true);
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
    }

    public static class FakeStore extends BookingStore {
        final FakeGate gate;
        final List<String> steps = new ArrayList<>();
        final Map<String, Object> row = new HashMap<>();
        List<Long> rooms = Arrays.asList(1011L, 1012L);
        boolean forbidGate, maintenance, uncertain, failCandidates, firstRoomConflicts;
        boolean failPlacement, deadlockOnce;
        int placementCalls, placementOpenTransactions;
        Transactions transactions;
        String registrationWinner;

        FakeStore() { this(new FakeGate()); }
        private FakeStore(FakeGate gate) { super(null, null, gate, 1800000, 16); this.gate = gate; }

        void seed(BookingInput input, String owner, String status) {
            input.validate("request");
            row.put("id", 1L); row.put("user_id", 1L); row.put("request_id", "request");
            row.put("request_digest", input.digest()); row.put("owner_token", owner); row.put("status", status);
            row.put("hotel_id", 1L); row.put("room_type_id", input.roomTypeId);
            row.put("start_ms", input.startMs()); row.put("end_ms", input.endMs());
            row.put("processing_deadline_ms", NOW + 30000); row.put("order_no", "order");
        }

        BookingState current() { try { return new BookingState(resultSet(row)); } catch (SQLException impossible) { throw new AssertionError(impossible); } }
        @Override public BookingState find(long user, String key) { steps.add("find"); return row.isEmpty() ? null : current(); }
        @Override public BookingState register(long user, String key, String owner, BookingInput input) {
            steps.add("register"); seed(input, registrationWinner == null ? owner : registrationWinner, "PROCESSING"); return current();
        }
        @Override long now() { return NOW; }
        @Override long productPrice(BookingInput input) { return input.price(39900,9900,45900,4); }
        @Override public List<Long> candidates(BookingState state) {
            steps.add("candidates");
            if (failCandidates) { throw new DataAccessResourceFailureException("Injected preparation failure"); }
            return rooms;
        }
        @Override @Transactional public BookingState beginAttempt(BookingState state, long room) {
            steps.add("begin");
            if (maintenance) { throw new BookingFailure(503, "ROOM_MAINTENANCE"); }
            if (uncertain) { return null; }
            row.put("room_id", room); row.put("attempt_token", "attempt-" + room);
            row.put("attempt_deadline_ms", NOW + 5000); row.put("attempt_namespace", "namespace"); return current();
        }
        @Override public BookingState fail(BookingState state, BookingFailure failure) {
            row.put("status", "FAILED"); row.put("failure_code", failure.code); row.put("result_status", failure.status); return current();
        }
        @Override @Transactional public boolean place(BookingState state, BookingInput input) {
            placementCalls++;
            placementOpenTransactions = transactions.open;
            if (firstRoomConflicts && state.roomId == 1011) { return false; }
            row.put("status", "SUCCEEDED");
            if (failPlacement) { throw new DataAccessResourceFailureException("Injected placement write failure"); }
            if (deadlockOnce && placementCalls == 1) { throw new DeadlockLoserDataAccessException("Injected placement deadlock", new SQLException("deadlock", "40001", 1213)); }
            return true;
        }
        @Override @Transactional public BookingState clearAttempt(BookingState state) {
            row.remove("attempt_token"); row.remove("room_id"); return current();
        }
        @Override public OrderView order(long user, String number) {
            Map<String, Object> order = new HashMap<>(row);
            order.put("checkin_ms", row.get("start_ms")); order.put("checkout_ms", row.get("end_ms"));
            order.put("expires_ms", NOW + 1800000); order.put("status", "PENDING_PAYMENT");
            try { return new OrderView(resultSet(order)); } catch (SQLException impossible) { throw new AssertionError(impossible); }
        }
    }

    private static final class FakeGate extends RoomGate {
        FakeStore owner;
        FakeGate() { super(null); }
        @Override String lockRunningNamespace() {
            if (owner.forbidGate) { throw new AssertionError("Replay must not lock the maintenance gate"); }
            owner.steps.add("gate"); return owner.maintenance ? null : "namespace";
        }
    }

    private static final class FakeHolds extends BookingHold {
        final Transactions tx;
        final TransactionTemplate holdTx;
        final List<Long> heldRooms = new ArrayList<>();
        final List<String> heldTokens = new ArrayList<>();
        final List<Integer> commitsAtHold = new ArrayList<>();
        boolean firstRoomConflicts, failHold;
        String reply = "HELD";
        int releases;
        FakeHolds(Transactions tx) throws IOException {
            super(null, null, null); this.tx = tx; this.holdTx = new TransactionTemplate(tx);
        }
        @Override String hold(BookingState state) {
            // Use the same REQUIRED TransactionTemplate propagation as the real Redis hold.
            return holdTx.execute(status -> {
                assertEquals("Hold must use one physical transaction", 1, tx.open);
                assertTrue(tx.commits >= 1); assertNotNull(state.attemptToken);
                heldRooms.add(state.roomId); heldTokens.add(state.attemptToken); commitsAtHold.add(tx.commits);
                if (failHold) { throw new redis.clients.jedis.exceptions.JedisConnectionException("Injected Redis failure"); }
                return firstRoomConflicts && state.roomId == 1011 ? "CONFLICT" : reply;
            });
        }
        @Override boolean release(BookingState state) { releases++; return true; }
    }

    private static final class Transactions extends AbstractPlatformTransactionManager {
        int commits, rollbacks, open;
        FakeStore store;
        final ThreadLocal<State> current = new ThreadLocal<>();
        final List<Integer> isolations = new ArrayList<>();
        @Override protected Object doGetTransaction() {
            return current.get() == null ? new State() : current.get();
        }
        @Override protected boolean isExistingTransaction(Object transaction) { return ((State) transaction).active; }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
            State state = (State) transaction;
            state.active = true; state.snapshot = new HashMap<>(store.row); current.set(state);
            open++; isolations.add(definition.getIsolationLevel());
        }
        @Override protected void doCommit(DefaultTransactionStatus status) { commits++; }
        @Override protected void doRollback(DefaultTransactionStatus status) {
            rollbacks++;
            store.row.clear(); store.row.putAll(((State) status.getTransaction()).snapshot);
        }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((State) status.getTransaction()).rollbackOnly = true; }
        @Override protected void doCleanupAfterCompletion(Object transaction) { open--; current.remove(); }
        static final class State implements SmartTransactionObject {
            boolean active, rollbackOnly;
            Map<String, Object> snapshot;
            @Override public boolean isRollbackOnly() { return rollbackOnly; }
            @Override public void flush() { }
        }
    }

    private static ResultSet resultSet(Map<String, Object> values) {
        return (ResultSet) Proxy.newProxyInstance(BookingPreparationTest.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    Object value = args == null ? null : values.get(args[0]);
                    switch (method.getName()) {
                        case "getString": return value == null ? null : value.toString();
                        case "getLong": return value == null ? 0L : ((Number) value).longValue();
                        case "getInt": return value == null ? 0 : ((Number) value).intValue();
                        case "getBoolean": return Boolean.TRUE.equals(value);
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
