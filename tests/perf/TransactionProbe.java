package com.stayora.perf;

import static net.bytebuddy.matcher.ElementMatchers.*;
import java.io.*;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.utility.JavaModule;

/** Diagnostic-only aggregate timings. Never reads SQL, arguments, request IDs or environment. */
public final class TransactionProbe {
    public static final double[] BOUNDS_MS = {.5, 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000};
    private static final ConcurrentMap<String, Stats> METRICS = new ConcurrentHashMap<>();
    private static final ConcurrentMap<Object, Lease> LEASES = new ConcurrentHashMap<>();
    private static final Set<String> TRANSFORMED = new ConcurrentSkipListSet<>();
    private static final ThreadLocal<String> STAGE = new ThreadLocal<>();
    private static final AtomicInteger ERRORS = new AtomicInteger();
    private static final List<String> ERROR_TYPES = new CopyOnWriteArrayList<>();
    private static PrintWriter output;
    private static ScheduledExecutorService sampler;

    public static void premain(String destination, Instrumentation instrumentation) throws Exception {
        output = new PrintWriter(Files.newBufferedWriter(Paths.get(destination), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
        AgentBuilder builder = new AgentBuilder.Default().disableClassFormatChanges()
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override public void onTransformation(TypeDescription type, ClassLoader loader,
                            JavaModule module, boolean loaded, DynamicType dynamicType) {
                        TRANSFORMED.add(type.getName());
                    }
                    @Override public void onError(String type, ClassLoader loader, JavaModule module,
                            boolean loaded, Throwable failure) {
                        ERRORS.incrementAndGet();
                        if (ERROR_TYPES.size() < 16) { ERROR_TYPES.add(type + ":" + failure.getClass().getName()); }
                    }
                });
        builder = builder.type(named("org.springframework.transaction.interceptor.TransactionInterceptor"))
                .transform((b, t, l, m) -> b.visit(Advice.to(TransactionAdvice.class).on(named("invoke"))));
        builder = builder.type(named("com.stayora.reserve.booking.BookingService"))
                .transform((b, t, l, m) -> b.visit(Advice.to(BookingAdvice.class).on(named("submit").and(takesArguments(3)))));
        builder = builder.type(named("com.stayora.common.messaging.Outbox"))
                .transform((b, t, l, m) -> b.visit(Advice.to(OutboxAdvice.class).on(
                        named("claimAfterAcknowledging").or(named("sentBatch")).or(named("consumeBatch")))));
        builder = builder.type(named("com.zaxxer.hikari.HikariDataSource"))
                .transform((b, t, l, m) -> b.visit(Advice.to(BorrowAdvice.class).on(named("getConnection").and(takesArguments(0)))));
        builder = builder.type(named("com.zaxxer.hikari.pool.ProxyConnection"))
                .transform((b, t, l, m) -> b
                        .visit(Advice.to(CommitAdvice.class).on(named("commit").and(takesArguments(0))))
                        .visit(Advice.to(RollbackAdvice.class).on(named("rollback").and(takesArguments(0))))
                        .visit(Advice.to(CloseAdvice.class).on(named("close").and(takesArguments(0)))));
        builder.installOn(instrumentation);
        sampler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "stayora-transaction-probe"); thread.setDaemon(true); return thread;
        });
        sampler.scheduleAtFixedRate(() -> snapshot(false), 0, 2, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            sampler.shutdownNow(); snapshot(true); synchronized (TransactionProbe.class) { output.close(); }
        }, "stayora-transaction-probe-stop"));
    }

    public static String stage() { String stage = STAGE.get(); return stage == null ? "other" : stage; }

    public static Frame enter(String stage) {
        Frame frame = new Frame(STAGE.get(), stage, System.nanoTime()); STAGE.set(stage); return frame;
    }

    public static Frame enterTransaction(Object invocation) {
        try {
            Method accessor = invocation.getClass().getMethod("getMethod");
            accessor.setAccessible(true);
            Method method = (Method) accessor.invoke(invocation);
            String owner = method.getDeclaringClass().getName();
            if (owner.equals("com.stayora.reserve.booking.BookingStore") && method.getName().equals("prepare")) {
                return enter("booking.prepare");
            }
            if (owner.equals("com.stayora.reserve.booking.BookingPlacement") && method.getName().equals("place")) {
                return enter("booking.holdAndPlace");
            }
        } catch (Exception failure) { ERRORS.incrementAndGet(); }
        return null; // Preserve the outer classification across REQUIRED/nested interceptors.
    }

    public static void exit(Frame frame, Throwable failure) {
        if (frame == null) { return; }
        record("scope", frame.stage, System.nanoTime() - frame.started, failure);
        if (frame.previous == null) { STAGE.remove(); } else { STAGE.set(frame.previous); }
    }

    public static void borrowed(Object connection, long started, Throwable failure) {
        long now = System.nanoTime();
        record("acquire", stage(), now - started, failure);
        if (connection != null && failure == null) {
            if (LEASES.size() < 1024) { LEASES.put(connection, new Lease(stage(), now)); }
            else { ERRORS.incrementAndGet(); }
        }
    }

    public static void closed(Object connection, Throwable failure) {
        Lease lease = LEASES.remove(connection);
        if (lease != null) { record("usage", lease.stage, System.nanoTime() - lease.started, failure); }
    }

    public static void record(String operation, String stage, long nanos, Throwable failure) {
        METRICS.computeIfAbsent(operation + ":" + stage, key -> new Stats()).add(nanos, failure != null);
    }

    private static synchronized void snapshot(boolean last) {
        try {
            StringBuilder line = new StringBuilder("{\"timestampMs\":").append(System.currentTimeMillis())
                    .append(",\"final\":").append(last).append(",\"errors\":").append(ERRORS.get())
                    .append(",\"openLeases\":").append(LEASES.size()).append(",\"transformed\":[");
            boolean comma = false;
            for (String type : TRANSFORMED) { if (comma) { line.append(','); } line.append('"').append(type).append('"'); comma = true; }
            line.append("],\"errorTypes\":["); comma = false;
            for (String type : ERROR_TYPES) { if (comma) { line.append(','); } line.append('"').append(type).append('"'); comma = true; }
            line.append("],\"metrics\":{"); comma = false;
            for (String key : new TreeSet<>(METRICS.keySet())) {
                if (comma) { line.append(','); } comma = true;
                Stats stats = METRICS.get(key);
                line.append('"').append(key).append("\":{\"count\":").append(stats.count.sum())
                        .append(",\"totalNanos\":").append(stats.nanos.sum()).append(",\"maxNanos\":").append(stats.max.get())
                        .append(",\"failed\":").append(stats.failed.sum()).append(",\"histogram\":[");
                for (int index = 0; index <= BOUNDS_MS.length; index++) {
                    if (index != 0) { line.append(','); } line.append(stats.histogram.get(index));
                }
                line.append("]}");
            }
            output.println(line.append("}}")); output.flush();
            if (output.checkError()) { ERRORS.incrementAndGet(); }
        } catch (RuntimeException failure) { ERRORS.incrementAndGet(); }
    }

    public static final class Frame {
        public final String previous, stage;
        public final long started;
        Frame(String previous, String stage, long started) { this.previous=previous; this.stage=stage; this.started=started; }
    }
    private static final class Lease {
        final String stage; final long started;
        Lease(String stage, long started) { this.stage=stage; this.started=started; }
    }
    private static final class Stats {
        final LongAdder count=new LongAdder(), nanos=new LongAdder(), failed=new LongAdder();
        final AtomicLong max=new AtomicLong();
        final AtomicLongArray histogram=new AtomicLongArray(BOUNDS_MS.length+1);
        void add(long elapsed, boolean failure) {
            count.increment(); nanos.add(elapsed); if (failure) { failed.increment(); }
            max.accumulateAndGet(elapsed, Math::max);
            int index=0; while (index<BOUNDS_MS.length && elapsed>BOUNDS_MS[index]*1000000) { index++; }
            histogram.incrementAndGet(index);
        }
    }
    public static class TransactionAdvice {
        @Advice.OnMethodEnter(suppress=Throwable.class) public static Frame enter(@Advice.Argument(0) Object invocation) { return enterTransaction(invocation); }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.Enter Frame frame, @Advice.Thrown Throwable failure) { TransactionProbe.exit(frame, failure); }
    }
    public static class BookingAdvice {
        @Advice.OnMethodEnter(suppress=Throwable.class) public static Frame enter() { return TransactionProbe.enter("booking.other"); }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.Enter Frame frame, @Advice.Thrown Throwable failure) { TransactionProbe.exit(frame, failure); }
    }
    public static class OutboxAdvice {
        @Advice.OnMethodEnter(suppress=Throwable.class) public static Frame enter(@Advice.Origin("#m") String method) {
            return TransactionProbe.enter(method.equals("consumeBatch") ? "outbox.consume" : method.equals("sentBatch") ? "outbox.ack" : "outbox.claim");
        }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.Enter Frame frame, @Advice.Thrown Throwable failure) { TransactionProbe.exit(frame, failure); }
    }
    public static class BorrowAdvice {
        @Advice.OnMethodEnter public static long enter() { return System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(
                @Advice.Enter long start, @Advice.Return Object connection, @Advice.Thrown Throwable failure) { borrowed(connection, start, failure); }
    }
    public static class CommitAdvice {
        @Advice.OnMethodEnter public static long enter() { return System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.Enter long start, @Advice.Thrown Throwable failure) { record("commit", stage(), System.nanoTime()-start, failure); }
    }
    public static class RollbackAdvice {
        @Advice.OnMethodEnter public static long enter() { return System.nanoTime(); }
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.Enter long start, @Advice.Thrown Throwable failure) { record("rollback", stage(), System.nanoTime()-start, failure); }
    }
    public static class CloseAdvice {
        @Advice.OnMethodExit(onThrowable=Throwable.class, suppress=Throwable.class) public static void exit(@Advice.This Object connection, @Advice.Thrown Throwable failure) { closed(connection, failure); }
    }
}
