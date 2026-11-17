package com.stayora.reserve;

import com.stayora.common.messaging.MessagingConfiguration;
import com.stayora.common.security.StayoraSecurity;
import com.stayora.common.web.RequestIdFilter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Profiles;

@SpringBootApplication
@Import({RequestIdFilter.class, StayoraSecurity.class, MessagingConfiguration.class})
public class ReserveApplication {
    public static void main(String[] args) {
        ConfigurableApplicationContext context = SpringApplication.run(ReserveApplication.class, args);
        if (context.getEnvironment().acceptsProfiles(Profiles.of("smoke"))) {
            context.close();
        }
    }
}
