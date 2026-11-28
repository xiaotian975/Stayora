package com.stayora.hotel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class CalendarEvents implements EventHandler {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HotelCache cache;

    CalendarEvents(JdbcTemplate jdbc, ObjectMapper json, HotelCache cache) {
        this.jdbc = jdbc;
        this.json = json;
        this.cache = cache;
    }

    @Override public String group() { return "stayora-hotel-calendar"; }

    @Override
    public String tags() {
        return "ROOM_OCCUPANCY_CHANGED || ROOM_RELEASED || HOTEL_SEARCH_CHANGED || HOTEL_CATALOG_CHANGED";
    }

    @Override
    public Comparator<EventEnvelope> batchOrder() {
        // Revision increments and invalidations commute. Match the composite primary-key order
        // across consumer transactions, without changing ordering for payment/order handlers.
        Map<EventEnvelope, JsonNode> bodies = new IdentityHashMap<>();
        java.util.function.Function<EventEnvelope, JsonNode> body = event -> bodies.computeIfAbsent(event, value -> {
            try { return json.readTree(value.payload); }
            catch (JsonProcessingException invalid) { throw new IllegalArgumentException("Invalid calendar event", invalid); }
        });
        return Comparator.comparingLong((EventEnvelope event) -> body.apply(event).path("hotelId").asLong())
                .thenComparingLong(event -> event.type.startsWith("HOTEL_") ? 0 : body.apply(event).path("roomTypeId").asLong())
                .thenComparing(event -> event.eventId);
    }

    @Override
    public void handle(EventEnvelope event) {
        try {
            JsonNode body = json.readTree(event.payload);
            long hotel = body.path("hotelId").asLong();
            if (hotel <= 0) {
                throw new IllegalArgumentException("Invalid calendar hotel");
            }
            if (event.type.startsWith("HOTEL_")) {
                if (!Long.toString(hotel).equals(event.aggregateId)) {
                    throw new IllegalArgumentException("Invalid hotel change event");
                }
                List<String> scopes = new ArrayList<>();
                scopes.add("h" + hotel);
                body.path("roomTypeIds").forEach(type -> {
                    if (type.asLong() > 0) {
                        scopes.add("t" + type.asLong());
                    }
                });
                cache.invalidate(event.eventId, scopes);
                return;
            }

            long type = body.path("roomTypeId").asLong();
            if (type <= 0 || !event.aggregateId.equals(body.path("orderNo").asText())) {
                throw new IllegalArgumentException("Invalid room availability event");
            }
            cache.invalidate(event.eventId, Collections.singletonList("t" + type));
            jdbc.update("INSERT INTO calendar_revision(hotel_id,room_type_id,revision) VALUES(?,?,1) "
                            + "ON DUPLICATE KEY UPDATE revision=revision+1", hotel, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid calendar event", failure);
        }
    }
}
