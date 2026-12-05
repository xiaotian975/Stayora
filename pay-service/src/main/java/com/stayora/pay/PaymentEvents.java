package com.stayora.pay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import org.springframework.stereotype.Component;

@Component
class PaymentEvents implements EventHandler {
    private final PaymentStore payments;
    private final ObjectMapper json;

    PaymentEvents(PaymentStore payments, ObjectMapper json) {
        this.payments = payments;
        this.json = json;
    }

    @Override public String group() { return "stayora-payment-orders"; }

    @Override public String tags() { return "ORDER_CANCELLED || ORDER_CLOSED || ORDER_COMPLETED || REFUND_REQUESTED"; }

    @Override public boolean hasBusinessResult(EventEnvelope event) {
        return payments.eventResult(event.type,event.aggregateId,
                ("ORDER_CANCELLED".equals(event.type)||"ORDER_CLOSED".equals(event.type))?null:trade(event));
    }

    @Override
    public void handle(EventEnvelope event) {
        switch (event.type) {
            case "ORDER_CANCELLED":
            case "ORDER_CLOSED":
                payments.close(event.aggregateId);
                return;
            case "ORDER_COMPLETED":
                payments.settle(event.aggregateId, trade(event));
                return;
            case "REFUND_REQUESTED":
                payments.refund(event.aggregateId, trade(event));
                return;
            default:
                throw new IllegalArgumentException("Unsupported payment event: " + event.type);
        }
    }

    private String trade(EventEnvelope event) {
        try {
            JsonNode payload = json.readTree(event.payload);
            if (!event.aggregateId.equals(payload.path("orderNo").asText()) || !payload.path("tradeNo").isTextual()) {
                throw new IllegalArgumentException("Invalid payment instruction");
            }
            return payload.path("tradeNo").asText();
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid payment instruction", failure);
        }
    }
}
