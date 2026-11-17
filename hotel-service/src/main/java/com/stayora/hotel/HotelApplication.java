package com.stayora.hotel;

import com.stayora.common.messaging.MessagingConfiguration;
import com.stayora.common.security.StayoraSecurity;
import com.stayora.common.web.RequestIdFilter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@Import({RequestIdFilter.class, StayoraSecurity.class, MessagingConfiguration.class})
public class HotelApplication {
    public static void main(String[] args) {
        SpringApplication.run(HotelApplication.class, args);
    }
}
