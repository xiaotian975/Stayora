package com.stayora.marketing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import org.springframework.stereotype.Component;

@Component
class DrawOrderEvents implements EventHandler {
    private final DrawService draws;
    private final ObjectMapper json;

    DrawOrderEvents(DrawService draws, ObjectMapper json) {
        this.draws = draws;
        this.json = json;
    }

    @Override public String group() { return "stayora-marketing-draw-orders"; }

    @Override public String tags() { return "ORDER_CREATED || ORDER_PAID || ORDER_CANCELLED || ORDER_CLOSED || ORDER_COMPLETED"; }

    @Override public boolean hasBusinessResult(EventEnvelope event) {
        try {JsonNode body=json.readTree(event.payload);return draws.projectionAtLeast(event.aggregateId,body.path("userId").asLong(),body.path("orderVersion").asLong());}
        catch(JsonProcessingException invalid){throw new IllegalArgumentException("Invalid order probe",invalid);}
    }

    @Override
    public void handle(EventEnvelope event) {
        final String status;
        switch (event.type) {
            case "ORDER_CREATED":
                status = "PENDING_PAYMENT";
                break;
            case "ORDER_PAID":
                status = "PAID";
                break;
            case "ORDER_CANCELLED":
            case "ORDER_CLOSED":
                status = "CANCELLED";
                break;
            case "ORDER_COMPLETED":
                status = "COMPLETED";
                break;
            default:
                throw new IllegalArgumentException("Unexpected draw order event: " + event.type);
        }
        try {
            JsonNode payload = json.readTree(event.payload);
            long userId = payload.path("userId").asLong();
            long orderVersion = payload.path("orderVersion").asLong();
            if (!event.aggregateId.equals(payload.path("orderNo").asText()) || userId <= 0 || orderVersion <= 0) {
                throw new IllegalArgumentException("Invalid draw order event");
            }
            draws.applyOrderEvent(event.aggregateId, userId, orderVersion, status);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid draw order event payload", failure);
        }
    }
}
