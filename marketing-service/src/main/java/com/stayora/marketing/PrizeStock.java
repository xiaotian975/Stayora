package com.stayora.marketing;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import redis.clients.jedis.Jedis;

import static java.nio.charset.StandardCharsets.UTF_8;

@Component
class PrizeStock {
    private final String host;
    private final int port;
    private final String script;
    private final com.stayora.common.traffic.TrafficControl traffic;

    PrizeStock(@Value("${STAYORA_REDIS_STATE_HOST:127.0.0.1}") String host,
               @Value("${STAYORA_REDIS_BOOKING_PORT:16379}") int port, com.stayora.common.traffic.TrafficControl traffic) throws IOException {
        this.host = host;
        this.port = port;
        this.traffic=traffic;
        try (InputStream resource = new ClassPathResource("redis/prize-stock.lua").getInputStream()) {
            this.script = StreamUtils.copyToString(resource, UTF_8);
        }
    }

    long apply(long activity, long version, int quantity, String token) {
        return traffic.dependency("marketing.inventory",()->{
            try (Jedis redis = new Jedis(host, port, 1000)) {
                return (Long) redis.eval(script, Collections.singletonList("marketing:prize:" + activity),
                        Arrays.asList(Long.toString(version), Integer.toString(quantity), token));
            } catch(redis.clients.jedis.exceptions.JedisException unavailable) {
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"PRIZE_INVENTORY_UNAVAILABLE",unavailable);
            }
        });
    }
}
