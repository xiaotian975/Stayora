package com.stayora.reserve.booking;

import org.junit.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.Assert.assertEquals;

public class DemoCouponsConfigurationTest {
    @Test
    public void demoProfileRegistersConfigurationAndSeedRunner() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setAllowBeanDefinitionOverriding(false);
            context.getEnvironment().setActiveProfiles("test", "demo");
            context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate() {
                @Override
                public void afterPropertiesSet() {
                    // The context test registers the runner without executing database work.
                }
            });
            context.register(BookingStore.class, DemoCoupons.class);
            context.refresh();
            assertEquals(1, context.getBeansOfType(ApplicationRunner.class).size());
        }
    }
}
