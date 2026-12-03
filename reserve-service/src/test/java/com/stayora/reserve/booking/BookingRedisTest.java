package com.stayora.reserve.booking;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.exceptions.JedisException;

import static org.junit.Assert.*;

/** Real Jedis/commons-pool over TCP; the RESP fixture is not a Redis Lua/DB correctness test. */
public class BookingRedisTest {
    @Test(timeout = 10000)
    public void repeatedBookingLuaCallsReuseOneSocketAndReturnTheirLease() throws Exception {
        try (WireRedis wire = new WireRedis(); CloseableRegistry metrics = new CloseableRegistry();
             BookingRedis redis = pool(wire, metrics, 2, 250)) {
            BookingHold holds = new BookingHold(null, null, redis);
            for (int i = 0; i < 40; i++) {
                assertEquals("HELD", holds.rebuild(state(), "namespace", false));
            }
            assertEquals(1, wire.connections.get());
            assertEquals(40, wire.commands.get());
            assertEquals("EVAL", wire.lastCommand.get(0));
            assertTrue(wire.lastCommand.contains("fixture-token"));
            assertEquals(0, metrics.get("stayora.booking.redis.connections.active").gauge().value(), 0);
            assertEquals(1, metrics.get("stayora.booking.redis.connections.idle").gauge().value(), 0);
            // Same command and TCP peer, with only pooling disabled: reproduce the old churn.
            try (CloseableRegistry controlMetrics = new CloseableRegistry();
                 BookingRedis fresh = new BookingRedis("127.0.0.1", wire.server.getLocalPort(), 2, 250, false, controlMetrics)) {
                BookingHold control = new BookingHold(null, null, fresh);
                for (int i = 0; i < 40; i++) { assertEquals("HELD", control.rebuild(state(), "namespace", false)); }
                assertEquals(41, wire.connections.get());
                assertEquals(80, wire.commands.get());
                assertEquals(0, controlMetrics.get("stayora.booking.redis.pool.enabled").gauge().value(), 0);
            }
        }
    }

    @Test(timeout = 10000)
    public void brokenSocketIsEvictedAndNoWriteIsAutomaticallyReplayed() throws Exception {
        try (WireRedis wire = new WireRedis(); CloseableRegistry metrics = new CloseableRegistry();
             BookingRedis redis = pool(wire, metrics, 1, 250)) {
            BookingHold holds = new BookingHold(null, null, redis);
            wire.next.set("DISCONNECT");
            try { holds.rebuild(state(), "namespace", false); fail("Expected transport failure"); }
            catch (JedisConnectionException expected) { /* outcome remains unknown to the caller */ }
            assertEquals(1, wire.commands.get());
            assertEquals(0, metrics.get("stayora.booking.redis.connections.active").gauge().value(), 0);
            assertEquals(0, metrics.get("stayora.booking.redis.connections.idle").gauge().value(), 0);
            assertEquals("HELD", holds.rebuild(state(), "namespace", false));
            assertEquals(2, wire.connections.get());
            assertEquals(2, wire.commands.get());
            assertTrue(wire.lastCommand.contains("fixture-token"));
        }
    }

    @Test(timeout = 10000)
    public void redisErrorReturnsTheHealthySocketWithoutRetryingTheCommand() throws Exception {
        try (WireRedis wire = new WireRedis(); CloseableRegistry metrics = new CloseableRegistry();
             BookingRedis redis = pool(wire, metrics, 1, 250)) {
            BookingHold holds = new BookingHold(null, null, redis);
            wire.next.set("ERROR");
            try { holds.rebuild(state(), "namespace", false); fail("Expected command failure"); }
            catch (JedisDataException expected) { }
            assertEquals(1, wire.commands.get());
            assertEquals("HELD", holds.rebuild(state(), "namespace", false));
            assertEquals(1, wire.connections.get());
            assertEquals(2, wire.commands.get());
        }
    }

    @Test(timeout = 10000)
    public void exhaustedPoolHasABoundedWaitAndRecoversAfterReturn() throws Exception {
        try (WireRedis wire = new WireRedis(); CloseableRegistry metrics = new CloseableRegistry();
             BookingRedis redis = pool(wire, metrics, 1, 100)) {
            try (Jedis held = redis.borrow()) {
                assertEquals("PONG", held.ping());
                long start = System.nanoTime();
                try (Jedis unexpected = redis.borrow()) { fail("Capacity must remain one"); }
                catch (JedisException expected) { }
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue("Pool wait must be bounded", elapsed < 3000);
                assertEquals(1, wire.connections.get());
            }
            try (Jedis returned = redis.borrow()) { assertEquals("PONG", returned.ping()); }
            assertEquals(1, wire.connections.get());
            assertEquals(0, metrics.get("stayora.booking.redis.connections.active").gauge().value(), 0);
        }
    }

    @Test(timeout = 10000)
    public void shutdownClosesIdleSocketsAndRejectsFurtherBorrowing() throws Exception {
        try (WireRedis wire = new WireRedis(); CloseableRegistry metrics = new CloseableRegistry()) {
            BookingRedis redis = pool(wire, metrics, 1, 250);
            try (Jedis connection = redis.borrow()) { assertEquals("PONG", connection.ping()); }
            redis.close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (wire.open.get() != 0 && System.nanoTime() < deadline) { Thread.sleep(10); }
            assertEquals(0, wire.open.get());
            try (Jedis unexpected = redis.borrow()) { fail("Closed pool must reject borrowing"); }
            catch (RuntimeException expected) { }
        }
    }

    @Test
    public void invalidCapacityAndWaitBudgetsFailAtConfigurationTime() {
        try (CloseableRegistry metrics = new CloseableRegistry()) {
            for (long[] values : new long[][]{{0,250},{129,250},{1,0},{1,1501}}) {
                try (BookingRedis ignored = new BookingRedis("127.0.0.1", 1, (int)values[0], values[1], true, metrics)) {
                    fail("Invalid budget accepted");
                } catch (IllegalArgumentException expected) { }
            }
        }
    }

    private static BookingRedis pool(WireRedis wire, CloseableRegistry metrics, int max, long wait) {
        return new BookingRedis("127.0.0.1", wire.server.getLocalPort(), max, wait, true, metrics);
    }

    private static BookingState state() throws Exception {
        ResultSet row = (ResultSet) Proxy.newProxyInstance(BookingRedisTest.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, (proxy, method, args) -> {
                    String key = (String)args[0];
                    switch (method.getName()) {
                        case "getString": return key.equals("attempt_token") ? "fixture-token" : "namespace";
                        case "getBoolean": return false;
                        case "getInt": return 0;
                        case "getLong":
                            if (key.equals("start_ms")) { return 1795154400000L; }
                            if (key.equals("end_ms")) { return 1795233600000L; }
                            if (key.equals("attempt_deadline_ms")) { return Long.MAX_VALUE; }
                            return 1L;
                        default: throw new UnsupportedOperationException(method.getName());
                    }
                });
        return new BookingState(row);
    }

    private static final class CloseableRegistry extends SimpleMeterRegistry implements AutoCloseable { }

    private static final class WireRedis implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
        final ExecutorService workers = Executors.newCachedThreadPool();
        final ConcurrentLinkedQueue<Socket> sockets = new ConcurrentLinkedQueue<>();
        final AtomicInteger connections = new AtomicInteger(), commands = new AtomicInteger(), open = new AtomicInteger();
        final AtomicReference<String> next = new AtomicReference<>("");
        volatile List<String> lastCommand;
        volatile boolean closing;

        WireRedis() throws IOException {
            workers.submit(() -> {
                try {
                    while (!closing) {
                        Socket socket = server.accept();
                        sockets.add(socket); connections.incrementAndGet(); open.incrementAndGet();
                        workers.submit(() -> serve(socket));
                    }
                } catch (IOException stopped) { if (!closing) { throw new AssertionError(stopped); } }
            });
        }

        private void serve(Socket socket) {
            try (Socket owned = socket) {
                InputStream in = owned.getInputStream();
                while (!closing) {
                    String header = line(in);
                    if (header == null) { return; }
                    int count = Integer.parseInt(header.substring(1));
                    List<String> request = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        int bytes = Integer.parseInt(line(in).substring(1));
                        byte[] data = new byte[bytes]; int offset = 0;
                        while (offset < bytes) {
                            int read = in.read(data, offset, bytes-offset);
                            if (read < 0) { throw new EOFException(); }
                            offset += read;
                        }
                        if (in.read() != '\r' || in.read() != '\n') { throw new IOException("Invalid RESP delimiter"); }
                        request.add(new String(data, StandardCharsets.UTF_8));
                    }
                    lastCommand = request; commands.incrementAndGet();
                    String action = next.getAndSet("");
                    if (action.equals("DISCONNECT")) { return; }
                    String reply = action.equals("ERROR") ? "-ERR injected\r\n" :
                            request.get(0).equals("PING") ? "+PONG\r\n" : "+HELD\r\n";
                    owned.getOutputStream().write(reply.getBytes(StandardCharsets.UTF_8));
                    owned.getOutputStream().flush();
                }
            } catch (IOException stopped) { if (!closing) { throw new AssertionError(stopped); } }
            finally { open.decrementAndGet(); }
        }

        private static String line(InputStream input) throws IOException {
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            int value;
            while ((value = input.read()) != -1) {
                if (value == '\r') {
                    if (input.read() != '\n') { throw new IOException("Invalid RESP line"); }
                    return new String(result.toByteArray(), StandardCharsets.UTF_8);
                }
                result.write(value);
            }
            return null;
        }

        @Override public void close() throws Exception {
            closing = true; server.close();
            for (Socket socket : sockets) { socket.close(); }
            workers.shutdownNow();
            assertTrue("RESP fixture threads must finish", workers.awaitTermination(3, TimeUnit.SECONDS));
        }
    }
}
