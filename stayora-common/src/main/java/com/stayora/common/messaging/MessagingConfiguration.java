package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import({EventOperations.class, EventReceiptConfiguration.class})
public class MessagingConfiguration {
    @Bean
    Outbox outbox(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json,
                  @Value("${STAYORA_MQ_ENABLED:false}") boolean enabled) {
        return new Outbox(jdbc, tx, json, enabled);
    }

    @Bean
    @ConditionalOnProperty(name = "STAYORA_MQ_ENABLED", havingValue = "true")
    RocketEvents rocketEvents(Outbox outbox, ObjectMapper json, ObjectProvider<EventHandler> handlers, MeterRegistry metrics,
                              @Value("${STAYORA_MQ_NAMESRV:127.0.0.1:9876}") String nameserver,
                              @Value("${spring.application.name}") String application) {
        return new RocketEvents(outbox, json, handlers.orderedStream().collect(java.util.stream.Collectors.toList()),
                nameserver, application, metrics);
    }
}
