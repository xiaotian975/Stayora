package com.stayora.hotel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.server.ResponseStatusException;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.exceptions.JedisException;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
class HotelCache {
    private static final Logger LOG = LoggerFactory.getLogger(HotelCache.class);
    private static final String CHANNEL = "stayora:hotel:invalidation";
    private static final long L1_MS = 5000;
    private static final long MAX_AGE_MS = 120000;
    private final Cache<String, Entry> local = Caffeine.newBuilder().maximumSize(4096)
            .expireAfterWrite(L1_MS, TimeUnit.MILLISECONDS).build();
    private final Cache<String, ObjectNode> lastGood = Caffeine.newBuilder().maximumSize(4096)
            .expireAfterWrite(MAX_AGE_MS, TimeUnit.MILLISECONDS).build();
    private final ReentrantLock[] flights = new ReentrantLock[64];
    private final SourceBulkhead sourceLimit = new SourceBulkhead(8, 16, 250);
    private final Object localChanges = new Object();
    private final Cache<String, Long> scopeVersions = Caffeine.newBuilder().maximumSize(10000).build();
    private long revisionSequence;
    private final ObjectMapper json;
    private final JedisPool pool;
    private final String host;
    private final int port;
    private final String script;
    private final boolean enabled;
    private final Counter l1;
    private final Counter l2;
    private final Counter source;
    private final Counter empty;
    private final Counter stale;
    private final Counter sourceRejected;
    private final Counter unavailable;
    private volatile Jedis subscriber;
    private Thread listener;

    HotelCache(ObjectMapper json, MeterRegistry metrics,
               @Value("${STAYORA_HOTEL_CACHE_ENABLED:false}") boolean enabled,
               @Value("${STAYORA_REDIS_CACHE_HOST:127.0.0.1}") String host,
               @Value("${STAYORA_REDIS_CACHE_PORT:16380}") int port) throws IOException {
        this.json = json;
        this.enabled = enabled;
        this.host = host;
        this.port = port;
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(24);
        config.setMaxWaitMillis(150);
        this.pool = enabled ? new JedisPool(config, host, port, 250) : null;
        for (int i = 0; i < flights.length; i++) {
            flights[i] = new ReentrantLock();
        }
        try (InputStream resource = new ClassPathResource("redis/hotel-cache.lua").getInputStream()) {
            script = StreamUtils.copyToString(resource, UTF_8);
        }
        l1 = counter(metrics, "l1");
        l2 = counter(metrics, "l2");
        source = counter(metrics, "source");
        empty = counter(metrics, "empty");
        stale = counter(metrics, "stale");
        sourceRejected = metrics.counter("stayora.hotel.cache.source.rejected");
        unavailable = metrics.counter("stayora.hotel.cache.snapshot.unavailable");
    }

    ObjectNode get(String scope, String key, Supplier<?> loader) {
        if (!enabled) {
            return load(loader);
        }
        String localKey = scope + "/" + key;
        Entry entry = hit(localKey);
        if (entry != null) {
            return entry.body;
        }
        ReentrantLock flight = flights[Math.floorMod(localKey.hashCode(), flights.length)];
        try {
            if (!flight.tryLock(4500, TimeUnit.MILLISECONDS)) {
                return degraded(localKey, new CacheBusy());
            }
            try {
                entry = hit(localKey);
                return entry == null ? shared(scope, key, localKey, loader) : entry.body;
            } finally {
                flight.unlock();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return degraded(localKey, interrupted);
        } catch (DataAccessException | CacheBusy failure) {
            return degraded(localKey, failure);
        } catch (ResponseStatusException failure) {
            if (failure.getStatus() != HttpStatus.SERVICE_UNAVAILABLE) {
                throw failure;
            }
            return degraded(localKey, failure);
        }
    }

    void invalidate(String eventId, List<String> scopes) {
        if (!enabled || scopes.isEmpty()) {
            return;
        }
        List<String> args = new ArrayList<>(Arrays.asList("invalidate", eventId, token()));
        args.addAll(scopes);
        eval(args);
        scopes.forEach(this::invalidateLocal);
    }

    private ObjectNode shared(String scope, String key, String localKey, Supplier<?> loader)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4000);
        String owner = token();
        do {
            long version = localVersion(scope);
            long started = System.nanoTime();
            List<?> state;
            try {
                state = (List<?>) eval(Arrays.asList("read", scope, key, token()));
                String value = (String) state.get(1);
                if (value != null) {
                    JsonNode decoded = json.readTree(value);
                    ObjectNode body = decoded.isNull() ? null : (ObjectNode) decoded;
                    l2.increment();
                    if (remember(scope, localKey, version, started, (Long) state.get(2), body)) {
                        return body;
                    }
                    continue;
                }
                String stamp = (String) state.get(0);
                if (applied("lock", scope, key, stamp, owner)) {
                    try {
                        return fill(scope, key, stamp, owner, localKey, version, loader);
                    } catch (VersionChanged changed) {
                        continue;
                    }
                }
            } catch (JedisException | IOException failure) {
                return uncached(scope, localKey, loader);
            }
            Thread.sleep(ThreadLocalRandom.current().nextInt(25, 61));
        } while (System.nanoTime() < deadline);
        throw new CacheBusy();
    }

    private ObjectNode fill(String scope, String key, String stamp, String owner, String localKey, long version,
                            Supplier<?> loader) {
        try {
            ObjectNode body = load(loader);
            long ttl = body == null ? L1_MS : ThreadLocalRandom.current().nextLong(30000, 60001);
            long started = System.nanoTime();
            try {
                if (applied("fill", scope, key, stamp, owner, body == null ? "null" : body.toString(),
                        Long.toString(ttl))) {
                    if (remember(scope, localKey, version, started, ttl, body)) {
                        return body;
                    }
                }
                throw new VersionChanged();
            } catch (JedisException unavailable) {
                // A valid source response can still serve this request when the cache is unavailable.
            }
            return body;
        } finally {
            try {
                applied("unlock", scope, key, stamp, owner);
            } catch (JedisException unavailable) {
                // The lease expires if the cache cannot be reached.
            }
        }
    }

    private ObjectNode uncached(String scope, String localKey, Supplier<?> loader) {
        long version = localVersion(scope);
        ObjectNode body = load(loader);
        remember(scope, localKey, version, System.nanoTime(), 0, body);
        return body;
    }

    private ObjectNode load(Supplier<?> loader) {
        if (enabled) {
            try {
                sourceLimit.acquire();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                sourceRejected.increment();
                throw new CacheBusy(interrupted);
            } catch (RejectedExecutionException busy) {
                sourceRejected.increment();
                throw new CacheBusy(busy);
            }
        }
        try {
            source.increment();
            Object value = loader.get();
            if (value == null) {
                return null;
            }
            ObjectNode snapshot = json.valueToTree(value);
            if (!snapshot.hasNonNull("asOf")) {
                snapshot.put("asOf", Instant.now().toString());
            }
            snapshot.put("stale", false);
            return snapshot;
        } finally {
            if (enabled) {
                sourceLimit.release();
            }
        }
    }

    private Entry hit(String key) {
        synchronized (localChanges) {
            Entry entry = local.getIfPresent(key);
            if (entry != null && System.nanoTime() < entry.expiresAt) {
                l1.increment();
                if (entry.body == null) {
                    empty.increment();
                }
                return entry;
            }
            return null;
        }
    }

    private boolean remember(String scope, String key, long version, long observed, long ttl, ObjectNode body) {
        synchronized (localChanges) {
            if (version != localVersion(scope)) {
                return false;
            }
            if (ttl > 0) {
                local.put(key, new Entry(body, observed + TimeUnit.MILLISECONDS.toNanos(Math.min(L1_MS, ttl))));
            }
            if (body == null) {
                lastGood.invalidate(key);
                if (ttl > 0) {
                    empty.increment();
                }
            } else {
                lastGood.put(key, body);
            }
            return true;
        }
    }

    private ObjectNode degraded(String key, Throwable failure) {
        ObjectNode body = lastGood.getIfPresent(key);
        if (body != null && Instant.parse(body.path("asOf").asText()).plusMillis(MAX_AGE_MS).isAfter(Instant.now())) {
            stale.increment();
            return body.deepCopy().put("stale", true);
        }
        unavailable.increment();
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Hotel snapshot unavailable", failure);
    }

    private long localVersion(String scope) {
        synchronized (localChanges) {
            return scopeVersions.get(scope, ignored -> ++revisionSequence);
        }
    }

    private void invalidateLocal(String scope) {
        synchronized (localChanges) {

            if (scope == null) {
                scopeVersions.invalidateAll();
                local.invalidateAll();
            } else {
                scopeVersions.invalidate(scope);
                local.asMap().keySet().removeIf(key -> key.startsWith(scope + "/"));
            }
        }
    }

    @PostConstruct
    void listen() {
        if (enabled) {
            listener = new Thread(this::subscribe, "hotel-cache-invalidation");
            listener.setDaemon(true);
            listener.start();
        }
    }

    private void subscribe() {
        while (!Thread.currentThread().isInterrupted()) {
            try (Jedis redis = new Jedis(host, port, 1000, 0)) {
                subscriber = redis;
                redis.subscribe(new JedisPubSub() {
                    @Override public void onSubscribe(String channel, int count) { invalidateLocal(null); }
                    @Override public void onMessage(String channel, String scope) { invalidateLocal(scope); }
                }, CHANNEL);
            } catch (JedisException failure) {
                LOG.debug("Cache invalidation subscription unavailable: {}", failure.toString());
            } finally {
                subscriber = null;
                invalidateLocal(null);
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @PreDestroy
    void close() {
        if (listener != null) {
            listener.interrupt();
            Jedis redis = subscriber;
            if (redis != null) {
                redis.disconnect();
            }
            pool.close();
        }
    }

    private boolean applied(String... args) {
        return Long.valueOf(1).equals(eval(Arrays.asList(args)));
    }

    private Object eval(List<String> args) {
        try (Jedis redis = pool.getResource()) {
            return redis.eval(script, Collections.emptyList(), args);
        }
    }

    private static Counter counter(MeterRegistry registry, String path) {
        return registry.counter("stayora.hotel.cache.requests", "path", path);
    }

    private static String token() {
        return UUID.randomUUID().toString();
    }

    private static final class Entry {
        final ObjectNode body;
        final long expiresAt;
        Entry(ObjectNode body, long expiresAt) {
            this.body = body;
            this.expiresAt = expiresAt;
        }
    }

    private static final class VersionChanged extends RuntimeException {
    }

    private static final class CacheBusy extends RuntimeException {
        CacheBusy() { }
        CacheBusy(Throwable cause) { super(cause); }
    }
}
