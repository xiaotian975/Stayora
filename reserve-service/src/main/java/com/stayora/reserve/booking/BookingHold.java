package com.stayora.reserve.booking;

import com.stayora.common.catalog.StayDates;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StreamUtils;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.exceptions.JedisException;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
public class BookingHold {
    private static final Logger LOG = LoggerFactory.getLogger(BookingHold.class);
    private final String host;
    private final int port;
    private final String holdScript;
    private final String releaseScript;
    private final RoomGate gate;
    private final TransactionTemplate tx;

    public BookingHold(RoomGate gate, TransactionTemplate tx,
                       @Value("${STAYORA_REDIS_STATE_HOST:127.0.0.1}") String host,
                       @Value("${STAYORA_REDIS_BOOKING_PORT:16379}") int port) throws IOException {
        this.gate = gate;
        this.tx = tx;
        this.host = host;
        this.port = port;
        this.holdScript = load("redis/hold.lua");
        this.releaseScript = load("redis/release.lua");
    }

    String hold(BookingState state) {
        return tx.execute(status -> {
            String namespace = gate.lockRunningNamespace();
            if (!state.attemptNamespace.equals(namespace)) {
                throw new BookingFailure(503, "ROOM_MAINTENANCE");
            }
            return execute("hold", holdScript, state, namespace);
        });
    }

    String rebuild(BookingState state, String namespace, boolean verify) {
        return execute(verify ? "verify" : "repair", holdScript, state, namespace);
    }

    boolean release(BookingState state) {
        if (state.attemptToken == null) {
            return true;
        }
        try {
            return Boolean.TRUE.equals(tx.execute(status -> {
                String namespace = gate.lockRunningNamespace();
                return namespace != null && "RELEASED".equals(execute("release", releaseScript, state, namespace));
            }));
        } catch (JedisException failure) {
            LOG.warn("Booking hold release pending requestRow={}", state.id, failure);
            return false;
        }
    }

    private String execute(String operation, String script, BookingState state, String namespace) {
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        String scope = namespace.isEmpty() ? "booking:" : "booking:" + namespace + ":";
        String prefix = scope + "{" + state.hotelId + ":" + state.typeId + "}:room:" + state.roomId + ":";
        keys.add(prefix + "attempt:" + state.attemptToken);
        args.add(state.attemptToken);
        args.add(Long.toString(state.attemptDeadline));
        appendSlices(prefix, state.startMs, state.endMs, keys, args);
        if ("repair".equals(operation)) {
            args.add("REPAIR");
        } else if ("verify".equals(operation)) {
            args.add("VERIFY");
        }

        long started = System.nanoTime();
        try (Jedis redis = new Jedis(host, port, 1500)) {
            return (String) redis.eval(script, keys, args);
        } finally {
            LOG.debug("Booking Redis operation={} slices={} elapsedMs={}", operation, keys.size() - 1,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    static void appendSlices(String prefix, long start, long end, List<String> keys, List<String> args) {
        if (start >= end) {
            throw new IllegalArgumentException("Invalid booking interval");
        }
        long cursor = start;
        while (cursor < end) {
            LocalDate day = Instant.ofEpochMilli(cursor).atZone(StayDates.ZONE).toLocalDate();
            long nextMidnight = day.plusDays(1).atStartOfDay(StayDates.ZONE).toInstant().toEpochMilli();
            long sliceEnd = Math.min(nextMidnight, end);
            keys.add(prefix + day.format(DateTimeFormatter.BASIC_ISO_DATE));
            args.add(Long.toString(cursor));
            args.add(Long.toString(sliceEnd));
            cursor = sliceEnd;
        }
    }

    private static String load(String path) throws IOException {
        try (InputStream input = new ClassPathResource(path).getInputStream()) {
            return StreamUtils.copyToString(input, UTF_8);
        }
    }
}
