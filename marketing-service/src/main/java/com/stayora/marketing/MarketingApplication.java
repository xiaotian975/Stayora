package com.stayora.marketing;

import com.stayora.common.web.RequestIdFilter;
import com.stayora.common.messaging.MessagingConfiguration;
import com.stayora.common.security.StayoraSecurity;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({RequestIdFilter.class, StayoraSecurity.class, MessagingConfiguration.class, com.stayora.common.traffic.TrafficControl.class})
public class MarketingApplication {
    public static void main(String[] args) {
        SpringApplication.run(MarketingApplication.class, args);
    }
}
