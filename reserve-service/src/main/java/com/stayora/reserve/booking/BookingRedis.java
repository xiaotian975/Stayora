package com.stayora.reserve.booking;

import io.micrometer.core.instrument.MeterRegistry;
import javax.annotation.PreDestroy;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

/** Dedicated, bounded transport for booking Lua operations, including reconciliation. */
@Component
public final class BookingRedis implements AutoCloseable {
    private final JedisPool pool;
    private final String host;
    private final int port;

    public BookingRedis(@Value("${STAYORA_REDIS_STATE_HOST:127.0.0.1}") String host,
                        @Value("${STAYORA_REDIS_BOOKING_PORT:16379}") int port,
                        @Value("${STAYORA_BOOKING_REDIS_MAX_TOTAL:32}") int maxTotal,
                        @Value("${STAYORA_BOOKING_REDIS_WAIT_MS:250}") long waitMillis,
                        @Value("${STAYORA_BOOKING_REDIS_POOL_ENABLED:true}") boolean enabled,
                        MeterRegistry metrics) {
        if (maxTotal < 1 || maxTotal > 128 || waitMillis < 1 || waitMillis > 1500) {
            throw new IllegalArgumentException("Invalid booking Redis pool capacity or wait budget");
        }
        GenericObjectPoolConfig<Jedis> config = new GenericObjectPoolConfig<>();
        config.setMaxTotal(maxTotal);
        config.setMaxIdle(maxTotal);
        config.setMinIdle(0);
        config.setBlockWhenExhausted(true);
        config.setMaxWaitMillis(waitMillis);
        // No extra PING round trip on every booking. A failed command marks the connection
        // broken; Jedis.close() then evicts it rather than returning it for another request.
        config.setTestOnBorrow(false);
        config.setJmxEnabled(false);
        this.host = host;
        this.port = port;
        pool = enabled ? new JedisPool(config, host, port, 1500) : null;
        metrics.gauge("stayora.booking.redis.pool.enabled", this, value -> value.pool == null ? 0 : 1);
        metrics.gauge("stayora.booking.redis.connections.active", this, value -> value.pool == null ? 0 : value.pool.getNumActive());
        metrics.gauge("stayora.booking.redis.connections.idle", this, value -> value.pool == null ? 0 : value.pool.getNumIdle());
        metrics.gauge("stayora.booking.redis.connections.waiting", this, value -> value.pool == null ? 0 : value.pool.getNumWaiters());
    }

    // The disabled mode retains the old transport for a controlled performance comparison.
    Jedis borrow() { return pool == null ? new Jedis(host, port, 1500) : pool.getResource(); }

    @Override @PreDestroy
    public void close() { if (pool != null) { pool.close(); } }
}
