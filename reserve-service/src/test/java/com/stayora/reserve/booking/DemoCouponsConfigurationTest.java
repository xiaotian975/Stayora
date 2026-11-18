package com.stayora.reserve.booking;

import org.junit.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.MessagingConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Collections;

import static org.junit.Assert.assertEquals;

public class DemoCouponsConfigurationTest {
    @Test
    public void demoProfileRegistersConfigurationAndSeedRunner() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setAllowBeanDefinitionOverriding(false);
            context.getEnvironment().setActiveProfiles("test", "demo");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("coupon-test",
                    Collections.singletonMap("STAYORA_MQ_ENABLED", "false")));
            context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate() {
                @Override
                public void afterPropertiesSet() {
                    // The context test registers the runner without executing database work.
                }
            });
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.registerBean(TransactionTemplate.class,
                    () -> new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource())));
            context.register(BookingStore.class, RoomGate.class, DemoCoupons.class, MessagingConfiguration.class);
            context.refresh();
            assertEquals(1, context.getBeansOfType(ApplicationRunner.class).size());
        }
    }
}
