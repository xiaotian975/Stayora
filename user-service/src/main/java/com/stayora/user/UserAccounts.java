package com.stayora.user;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class UserAccounts {
    @Bean
    BCryptPasswordEncoder bcrypt() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @Profile("demo")
    ApplicationRunner demoAccounts(JdbcTemplate jdbc, TransactionTemplate tx, BCryptPasswordEncoder bcrypt,
                                   @Value("${STAYORA_DEMO_PASSWORD:}") String password) {
        if (password.length() < 12 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("STAYORA_DEMO_PASSWORD must contain at least 12 characters and at most 72 bytes");
        }
        return args -> tx.executeWithoutResult(status -> {
            String hash = bcrypt.encode(password);
            insert(jdbc, 1, "demo-user-a", hash, "USER");
            insert(jdbc, 2, "demo-user-b", hash, "USER");
            insert(jdbc, 3, "demo-operator", hash, "OPERATOR");
        });
    }

    private static void insert(JdbcTemplate jdbc, long id, String username, String hash, String role) {
        jdbc.update("INSERT INTO app_user(id, username, password_hash, role) VALUES (?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE password_hash=VALUES(password_hash)", id, username, hash, role);
    }
}
