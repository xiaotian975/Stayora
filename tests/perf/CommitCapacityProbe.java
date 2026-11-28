package com.stayora.perf;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Small durable-commit diagnostic; deliberately does not report P01 acceptance. */
public final class CommitCapacityProbe {
    private static final int SAMPLE_LIMIT = 65536;
    private static String password;
    private static final AtomicLong written = new AtomicLong();

    public static void main(String[] args) throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");
        if (args.length == 1 && "--check-classpath".equals(args[0])) {
            selfTest();
            System.out.println("PASS Java 8 probe, packaged JDBC driver, percentile fixtures and durability guards");
            return;
        }
        int seconds = args.length == 0 ? 10 : Integer.parseInt(args[0]);
        if (seconds < 3 || seconds > 30) { throw new IllegalArgumentException("Phase duration must be 3..30 seconds"); }
        password = System.getenv("STAYORA_DB_PASSWORD");
        if (password == null || password.isEmpty()) { throw new IllegalStateException("Missing probe database password"); }
        try (Connection connection = connect(); Statement sql = connection.createStatement()) {
            checkPolicy(connection);
            sql.executeUpdate("CREATE TABLE commit_capacity_probe(worker INT PRIMARY KEY,revision BIGINT NOT NULL) ENGINE=InnoDB");
            for (int worker = 1; worker <= 16; worker++) {
                sql.executeUpdate("INSERT INTO commit_capacity_probe VALUES(" + worker + ",0)");
            }
        }
        String serial = phase(1, seconds);
        String parallel = phase(16, seconds);
        long actual;
        try (Connection connection = connect(); Statement sql = connection.createStatement()) {
            checkPolicy(connection);
            try (ResultSet rows = sql.executeQuery("SELECT SUM(revision) FROM commit_capacity_probe")) { rows.next(); actual = rows.getLong(1); }
        }
        if (actual != written.get()) { throw new IllegalStateException("Committed row count does not match the probe ledger"); }
        System.out.println("RESULT {\"diagnosticOnly\":true,\"formalPerformanceAccepted\":false,\"rowIntegrityVerified\":true,"
                + "\"innodbFlushLogAtTrxCommit\":1,\"syncBinlog\":1,\"binaryLogEnabled\":true,\"groupCommitDelayMicros\":0,"
                + "\"mysqlBufferPoolMiB\":256,\"committedUpdatesIncludingWarmup\":" + actual + ",\"phases\":[" + serial + "," + parallel + "]}");
    }

    private static Connection connect() throws Exception {
        return DriverManager.getConnection("jdbc:mysql://mysql:3306/hotel_db?useSSL=false&allowPublicKeyRetrieval=true"
                + "&connectTimeout=5000&socketTimeout=10000&serverTimezone=UTC", "hotel_db", password);
    }

    private static void checkPolicy(Connection connection) throws Exception {
        try (Statement sql = connection.createStatement(); ResultSet rows = sql.executeQuery("SELECT @@GLOBAL.innodb_flush_log_at_trx_commit,"
                + "@@GLOBAL.sync_binlog,@@GLOBAL.log_bin,@@GLOBAL.binlog_group_commit_sync_delay,"
                + "@@GLOBAL.binlog_group_commit_sync_no_delay_count,@@GLOBAL.innodb_buffer_pool_size")) {
            rows.next();
            requirePolicy(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4), rows.getLong(5), rows.getLong(6));
        }
    }

    private static void requirePolicy(long innodb, long binlog, long enabled, long delay, long early, long buffer) {
        if (innodb != 1 || binlog != 1 || enabled != 1 || delay != 0 || early != 0 || buffer != 256L * 1024 * 1024) {
            throw new IllegalStateException("Commit diagnostic must preserve durable 1/1 commits, binlog, zero delay and 256 MiB Buffer Pool");
        }
    }

    private static String phase(int threads, int seconds) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads), start = new CountDownLatch(1);
        AtomicLong deadline = new AtomicLong();
        List<Future<Samples>> futures = new ArrayList<>();
        try {
            for (int index = 1; index <= threads; index++) {
                final int worker = index;
                futures.add(pool.submit(() -> {
                    Samples sample = new Samples();
                    try (Connection connection = connect(); PreparedStatement update = connection.prepareStatement(
                            "UPDATE commit_capacity_probe SET revision=revision+1 WHERE worker=?")) {
                        connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                        connection.setAutoCommit(false);
                        update.setInt(1, worker);
                        for (int warm = 0; warm < 20; warm++) { update(update); connection.commit(); written.incrementAndGet(); }
                        ready.countDown();
                        if (!start.await(35, TimeUnit.SECONDS)) { throw new IllegalStateException("Probe start barrier timed out"); }
                        while (System.nanoTime() < deadline.get() && !Thread.currentThread().isInterrupted() && sample.count < SAMPLE_LIMIT) {
                            long transactionStart = System.nanoTime();
                            update(update);
                            long commitStart = System.nanoTime();
                            connection.commit();
                            long end = System.nanoTime();
                            written.incrementAndGet();
                            sample.commit[sample.count] = end - commitStart;
                            sample.transaction[sample.count++] = end - transactionStart;
                        }
                        return sample;
                    }
                }));
            }
            if (!ready.await(30, TimeUnit.SECONDS)) { throw new IllegalStateException("Probe connections did not become ready"); }
            long began = System.nanoTime();
            deadline.set(began + TimeUnit.SECONDS.toNanos(seconds));
            start.countDown();
            List<Samples> samples = new ArrayList<>();
            for (Future<Samples> future : futures) { samples.add(future.get(seconds + 15L, TimeUnit.SECONDS)); }
            double elapsed = (System.nanoTime() - began) / 1e9;
            int count = samples.stream().mapToInt(value -> value.count).sum();
            if (count == 0) { throw new IllegalStateException("No transactions measured"); }
            long[] commits = new long[count], transactions = new long[count];
            int offset = 0; boolean capped = false;
            for (Samples sample : samples) {
                System.arraycopy(sample.commit, 0, commits, offset, sample.count);
                System.arraycopy(sample.transaction, 0, transactions, offset, sample.count);
                offset += sample.count; capped |= sample.count == SAMPLE_LIMIT;
            }
            Arrays.sort(commits); Arrays.sort(transactions);
            return String.format(Locale.ROOT, "{\"connections\":%d,\"requestedSeconds\":%d,\"elapsedSeconds\":%.6f,\"transactions\":%d,"
                    + "\"transactionsPerSecond\":%.3f,\"sampleLimitReached\":%s,\"commitP50Ms\":%.6f,\"commitP95Ms\":%.6f,"
                    + "\"commitP99Ms\":%.6f,\"commitMaxMs\":%.6f,\"transactionP99Ms\":%.6f}", threads, seconds, elapsed, count,
                    count / elapsed, capped, percentile(commits, .50) / 1e6, percentile(commits, .95) / 1e6,
                    percentile(commits, .99) / 1e6, commits[count - 1] / 1e6, percentile(transactions, .99) / 1e6);
        } finally {
            start.countDown();
            for (Future<Samples> future : futures) { future.cancel(true); }
            pool.shutdownNow();
        }
    }

    private static void update(PreparedStatement statement) throws Exception {
        if (statement.executeUpdate() != 1) { throw new IllegalStateException("Probe worker row missing"); }
    }

    private static long percentile(long[] sorted, double fraction) { return sorted[Math.max(0, (int) Math.ceil(sorted.length * fraction) - 1)]; }

    private static void selfTest() {
        if (percentile(new long[]{1, 2, 3, 4}, .50) != 2 || percentile(new long[]{1, 2, 3, 4}, .99) != 4) {
            throw new AssertionError("Percentile boundary fixture failed");
        }
        long[] valid = {1, 1, 1, 0, 0, 256L * 1024 * 1024};
        requirePolicy(valid[0], valid[1], valid[2], valid[3], valid[4], valid[5]);
        for (int index = 0; index < valid.length; index++) {
            long[] bad = valid.clone(); bad[index] = index < 3 || index == 5 ? 0 : 1;
            boolean rejected = false;
            try { requirePolicy(bad[0], bad[1], bad[2], bad[3], bad[4], bad[5]); } catch (IllegalStateException expected) { rejected = true; }
            if (!rejected) { throw new AssertionError("Invalid durability/budget setting accepted"); }
        }
    }

    private static final class Samples {
        final long[] commit = new long[SAMPLE_LIMIT], transaction = new long[SAMPLE_LIMIT];
        int count;
    }
}
