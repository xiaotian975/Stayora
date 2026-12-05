package com.stayora.reserve.booking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import com.stayora.common.messaging.RocketEvents;
import com.stayora.common.payment.PaymentContract.Capture;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ReserveEventHandlers {
    @Bean
    EventHandler captureEvents(OrderLifecycle orders, ObjectMapper json) {
        return new EventHandler() {
            @Override public String group() { return "stayora-reserve-capture"; }
            @Override public String tags() { return "PAYMENT_CAPTURED"; }
            @Override public boolean hasBusinessResult(EventEnvelope event) {
                try {return orders.captureRecorded(json.readValue(event.payload,Capture.class).tradeNo);}
                catch(JsonProcessingException invalid){throw new IllegalArgumentException("Invalid capture probe",invalid);}
            }
            @Override public void handle(EventEnvelope event) {
                try {
                    Capture capture = json.readValue(event.payload, Capture.class);
                    if (!event.aggregateId.equals(capture.orderNo)) {
                        throw new IllegalArgumentException("Capture aggregate mismatch");
                    }
                    orders.capture(capture);
                } catch (JsonProcessingException failure) {
                    throw new IllegalArgumentException("Invalid capture payload", failure);
                }
            }
        };
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "STAYORA_DELAY_CONSUMER_ENABLED", matchIfMissing = true, havingValue = "true")
    EventHandler closeEvents(OrderLifecycle orders) {
        return new EventHandler() {
            @Override public String group() { return "stayora-reserve-close"; }
            @Override public String tags() { return "ORDER_CLOSE_DUE"; }
            @Override public String topic() { return RocketEvents.CLOSE_TOPIC; }
            @Override public void handle(EventEnvelope event) { orders.closeIfDue(event.aggregateId); }
            @Override public boolean hasBusinessResult(EventEnvelope event) {return orders.closeResultExists(event.aggregateId);}
        };
    }
}
