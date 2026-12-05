package com.stayora.task;

import com.stayora.common.messaging.BoundedWorker;
import com.stayora.common.payment.PaymentPeer;
import io.micrometer.core.instrument.MeterRegistry;
import javax.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "STAYORA_MQ_ENABLED", havingValue = "true")
class MaintenanceScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(MaintenanceScheduler.class);
    private final JdbcTemplate jdbc;
    private final RestTemplate http;
    private final PaymentPeer peer;
    private final String reserve;
    private final String pay;
    private final BoundedWorker worker;

    MaintenanceScheduler(JdbcTemplate jdbc, RestTemplateBuilder builder, MeterRegistry metrics,
                         @Value("${STAYORA_PAYMENT_SECRET:}") String secret,
                         @Value("${STAYORA_RESERVE_URL:http://127.0.0.1:18183}") String reserve,
                         @Value("${STAYORA_PAY_URL:http://127.0.0.1:18184}") String pay) {
        this.jdbc = jdbc;
        this.http = builder.setConnectTimeout(Duration.ofSeconds(2)).setReadTimeout(Duration.ofSeconds(45)).build();
        this.peer = new PaymentPeer(secret);
        this.reserve = reserve;
        this.pay = pay;
        this.worker = new BoundedWorker("maintenance", metrics);
    }

    @Scheduled(initialDelay = 4000, fixedDelayString = "${STAYORA_MAINTENANCE_MS:30000}")
    void enqueue() {
        worker.submit(this::tick);
    }

    @PreDestroy
    void close() {
        worker.close();
    }

    private void tick() {
        String batch = UUID.randomUUID().toString();
        check(batch, "reserve", reserve);
        check(batch, "pay", pay);
    }

    private void check(String batch, String target, String url) {
        String status = "SUCCESS";
        String detail;
        try {
            detail = http.postForObject(url + "/internal/payments/maintenance/{batch}", new HttpEntity<>(peer.headers()),
                    String.class, batch);
        } catch (RuntimeException failure) {
            status = "FAILED";
            detail = failure.toString();
            LOG.warn("Maintenance failed batchId={} target={}", batch, target, failure);
        }
        if (detail == null) {
            detail = "";
        }
        jdbc.update("INSERT INTO maintenance_run(batch_id,target,state,detail,created_ms) VALUES(?,?,?,?,?)",
                batch, target, status, detail.substring(0, Math.min(480, detail.length())), System.currentTimeMillis());
    }
}
