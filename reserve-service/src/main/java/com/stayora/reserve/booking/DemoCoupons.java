package com.stayora.reserve.booking;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
@Profile("demo")
public class DemoCoupons {
    @Bean
    ApplicationRunner seedDemoCoupons(JdbcTemplate jdbc, BookingStore store) {
        return args -> {
            long now = store.now();
            insert(jdbc, "DEMO-AVAILABLE", 1L, 101L, now + 31536000000L);
            insert(jdbc, "DEMO-EXPIRED", 1L, 101L, now - 86400000L);
        };
    }

    private static void insert(JdbcTemplate jdbc, String code, long userId, long roomTypeId, long expiry) {
        jdbc.update("INSERT INTO user_coupon(coupon_code,user_id,room_type_id,discount_minor,expires_ms,status) "
                + "VALUES(?,?,?,5000,?,'AVAILABLE') ON DUPLICATE KEY UPDATE id=id", code, userId, roomTypeId, expiry);
    }
}
