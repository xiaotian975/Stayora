package com.stayora.hotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stayora.common.messaging.EventEnvelope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.Assert.*;

public class CalendarBatchOrderTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    public void oppositeDeliveryOrdersUseTheSameCompositeKeyAndEventOrder() throws Exception {
        CalendarEvents handler = handler(new ArrayList<>());
        List<EventEnvelope> first = new ArrayList<>(Arrays.asList(event("a", 2, 101), event("z", 1, 201), event("c", 1, 101), event("b", 1, 101)));
        List<EventEnvelope> second = new ArrayList<>(first); Collections.reverse(second);
        first.sort(handler.batchOrder()); second.sort(handler.batchOrder());
        assertEquals(Arrays.asList("b", "c", "z", "a"), ids(first));
        assertEquals(ids(first), ids(second));
    }

    @Test
    public void orderedHandlingKeepsEveryRevisionIncrement() throws Exception {
        List<String> updates = new ArrayList<>();
        CalendarEvents handler = handler(updates);
        List<EventEnvelope> batch = new ArrayList<>(Arrays.asList(event("one", 1, 201), event("two", 1, 101), event("three", 1, 201)));
        batch.sort(handler.batchOrder());
        batch.forEach(handler::handle);
        assertEquals(Arrays.asList("1:101", "1:201", "1:201"), updates);
    }

    @Test
    public void invalidPayloadCannotCausePartialDatabaseWorkDuringSorting() throws Exception {
        List<String> updates = new ArrayList<>(); CalendarEvents handler = handler(updates);
        EventEnvelope invalid = event("bad", 1, 101); invalid.payload = "{";
        try { Arrays.asList(event("good", 1, 201), invalid).sort(handler.batchOrder()); fail("Invalid payload must fail"); }
        catch (IllegalArgumentException expected) { assertTrue(updates.isEmpty()); }
    }

    private CalendarEvents handler(List<String> updates) throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate() {
            @Override public int update(String sql, Object... args) { updates.add(args[0] + ":" + args[1]); return 1; }
        };
        return new CalendarEvents(jdbc, json, new HotelCache(json, new SimpleMeterRegistry(), false, "unused", 0));
    }

    private EventEnvelope event(String id, long hotel, long type) throws Exception {
        EventEnvelope event = new EventEnvelope(); event.eventId = id; event.type = "ROOM_OCCUPANCY_CHANGED"; event.aggregateId = id;
        Map<String, Object> body = new LinkedHashMap<>(); body.put("hotelId", hotel); body.put("roomTypeId", type); body.put("orderNo", id);
        event.payload = json.writeValueAsString(body); return event;
    }
    private List<String> ids(List<EventEnvelope> events) { List<String> ids = new ArrayList<>(); events.forEach(event -> ids.add(event.eventId)); return ids; }
}
