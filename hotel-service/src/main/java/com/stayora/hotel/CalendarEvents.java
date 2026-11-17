package com.stayora.hotel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class CalendarEvents implements EventHandler {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    CalendarEvents(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override public String group() { return "stayora-hotel-calendar"; }
    @Override public String tags() { return "ROOM_OCCUPANCY_CHANGED || ROOM_RELEASED"; }

    @Override
    public void handle(EventEnvelope event) {
        try {
            JsonNode body = json.readTree(event.payload);
            long hotel = body.path("hotelId").asLong();
            long type = body.path("roomTypeId").asLong();
            if (hotel <= 0 || type <= 0 || !event.aggregateId.equals(body.path("orderNo").asText())) {
                throw new IllegalArgumentException("Invalid room availability event");
            }
            jdbc.update("INSERT INTO calendar_revision(hotel_id,room_type_id,revision) VALUES(?,?,1) "
                            + "ON DUPLICATE KEY UPDATE revision=revision+1", hotel, type);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Invalid room availability event", failure);
        }
    }
}
