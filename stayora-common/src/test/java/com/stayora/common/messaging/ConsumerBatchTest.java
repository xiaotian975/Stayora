package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.Test;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

import static org.junit.Assert.*;

public class ConsumerBatchTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    public void defaultHandlerKeepsDeliveryOrder() {
        Fixture fixture = new Fixture();
        EventHandler handler = fixture.handler();
        assertNull(handler.batchOrder());
        fixture.outbox().consumeBatch(Arrays.asList(event("z"), event("a"), event("m")), handler);
        assertEquals(Arrays.asList("z", "a", "m"), fixture.effects);
    }

    @Test
    public void optionalOrderChangesOnlyTransactionalProcessingAndKeepsInputAndIdempotency() {
        Fixture fixture = new Fixture();
        List<EventEnvelope> events = Arrays.asList(event("z"), event("a"), event("m"));
        EventHandler handler = ordered(fixture.handler());
        fixture.outbox().consumeBatch(events, handler);
        assertEquals(Arrays.asList("a", "m", "z"), fixture.effects);
        assertEquals("z", events.get(0).eventId);
        assertEquals(1, fixture.commits);
        fixture.outbox().consumeBatch(events, handler);
        assertEquals(Arrays.asList("a", "m", "z"), fixture.effects);
    }

    @Test
    public void sortedPoisonBatchStillAcknowledgesTheOriginalSuccessfulPrefix() throws Exception {
        Fixture fixture = new Fixture();
        fixture.poison = "a-bad";
        RocketEvents rocket = new RocketEvents(fixture.outbox(), json, Collections.emptyList(), "unused", "test", new SimpleMeterRegistry());
        try {
            List<MessageExt> messages = Arrays.asList(message("z-good"), message("a-bad"), message("m-good"));
            ConsumeConcurrentlyContext context = context();
            rocket.consumeMessages(messages, context, ordered(fixture.handler()));
            assertEquals(0, context.getAckIndex());
            assertEquals(Arrays.asList("z-good", "m-good"), fixture.effects);
            assertEquals(2, fixture.rollbacks);
            assertEquals("z-good", messages.get(0).getKeys());
        } finally { rocket.shutdown(); }
    }

    private EventHandler ordered(EventHandler delegate) {
        return new EventHandler() {
            public String group() { return delegate.group(); }
            public String tags() { return delegate.tags(); }
            public Comparator<EventEnvelope> batchOrder() { return Comparator.comparing(event -> event.eventId); }
            public void handle(EventEnvelope event) { delegate.handle(event); }
        };
    }

    @Test
    public void commitsEightEventsOnceAndSkipsDuplicatesWithTheirOwnTrace() {
        Fixture fixture = new Fixture();
        Outbox outbox = fixture.outbox();
        List<EventEnvelope> events = new ArrayList<>();
        for (int i = 0; i < 8; i++) { events.add(event("event-" + i)); }
        MDC.put("requestId", "caller");
        try {
            outbox.consumeBatch(events, fixture.handler());
            assertEquals(1, fixture.commits);
            assertEquals(8, fixture.effects.size());
            outbox.consumeBatch(events, fixture.handler());
            assertEquals(8, fixture.effects.size());
            assertEquals("caller", MDC.get("requestId"));
        } finally { MDC.remove("requestId"); }
    }

    @Test
    public void rollbackDiscardsInboxAndBusinessEffectsAndRestoresTrace() {
        Fixture fixture = new Fixture();
        fixture.poison = "bad";
        MDC.put("requestId", "caller");
        try {
            fixture.outbox().consumeBatch(Arrays.asList(event("first"), event("bad")), fixture.handler());
            fail("A failing handler must roll back the whole batch");
        } catch (IllegalStateException expected) {
            assertEquals(0, fixture.commits);
            assertEquals(1, fixture.rollbacks);
            assertTrue(fixture.effects.isEmpty());
            assertTrue(fixture.inbox.isEmpty());
            assertEquals("caller", MDC.get("requestId"));
        } finally { MDC.remove("requestId"); }
    }

    @Test
    public void poisonFallbackCommitsHealthyNeighboursAndOnlyAcknowledgesSuccessfulPrefix() throws Exception {
        Fixture fixture = new Fixture();
        fixture.poison = "bad";
        RocketEvents rocket = new RocketEvents(fixture.outbox(), json, Collections.emptyList(), "unused", "test", new SimpleMeterRegistry());
        try {
            List<MessageExt> messages = Arrays.asList(message("first"), message("bad"), message("last"));
            ConsumeConcurrentlyContext context = context();
            assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS, rocket.consumeMessages(messages, context, fixture.handler()));
            assertEquals(0, context.getAckIndex());
            assertEquals(Arrays.asList("first", "last"), fixture.effects);
            assertEquals(2, fixture.rollbacks); // Batch rollback, then the isolated poison message.
            fixture.poison = null;
            context = context();
            rocket.consumeMessages(messages.subList(1, 3), context, fixture.handler());
            assertEquals(1, context.getAckIndex());
            assertEquals(Arrays.asList("first", "last", "bad"), fixture.effects);
            assertEquals(3, fixture.inbox.size());
        } finally { rocket.shutdown(); }
    }

    @Test
    public void mismatchedEnvelopeCannotAcknowledgeOrHandleTheInvalidMessage() throws Exception {
        Fixture fixture = new Fixture();
        RocketEvents rocket = new RocketEvents(fixture.outbox(), json, Collections.emptyList(), "unused", "test", new SimpleMeterRegistry());
        try {
            MessageExt invalid = message("bad");
            invalid.setKeys("different");
            ConsumeConcurrentlyContext context = context();
            rocket.consumeMessages(Arrays.asList(invalid, message("good")), context, fixture.handler());
            assertEquals(-1, context.getAckIndex());
            assertEquals(Collections.singletonList("good"), fixture.effects);
        } finally { rocket.shutdown(); }
    }

    private ConsumeConcurrentlyContext context() { return new ConsumeConcurrentlyContext(new MessageQueue("topic", "broker", 0)); }

    @Test public void repairsMissingBusinessProjectionWithoutDeletingTheInboxAndDoesNotDuplicateIt() {
        Fixture fixture=new Fixture();Outbox outbox=fixture.outbox();EventEnvelope event=event("repair");
        EventHandler repairable=new EventHandler(){
            public String group(){return "test";}public String tags(){return "TEST";}
            public boolean hasBusinessResult(EventEnvelope value){return fixture.effects.contains(value.eventId);}
            public void handle(EventEnvelope value){fixture.effects.add(value.eventId);}
        };
        outbox.consume(event,repairable);String original=fixture.inbox.get("repair");fixture.effects.clear();
        outbox.consume(event,repairable);outbox.consume(event,repairable);
        assertEquals(Collections.singletonList("repair"),fixture.effects);assertEquals(original,fixture.inbox.get("repair"));
    }
    private EventEnvelope event(String id) {
        EventEnvelope event = new EventEnvelope();
        event.schemaVersion = 1;
        event.eventId = id;
        event.aggregateId = id;
        event.type = "TEST";
        event.traceId = "trace-" + id;
        return event;
    }
    private MessageExt message(String id) throws Exception {
        MessageExt message = new MessageExt();
        message.setKeys(id);
        message.setTags("TEST");
        message.setBody(json.writeValueAsBytes(event(id)));
        return message;
    }

    private class Fixture implements PlatformTransactionManager {
        Map<String, String> inbox = new HashMap<>();
        List<String> effects = new ArrayList<>();
        Map<String, String> oldInbox;
        List<String> oldEffects;
        int commits;
        int rollbacks;
        String poison;
        Outbox outbox() { return new Outbox(new Database(), new TransactionTemplate(this), json, true); }
        EventHandler handler() {
            return new EventHandler() {
                public String group() { return "test"; }
                public String tags() { return "TEST"; }
                public void handle(EventEnvelope event) {
                    assertEquals(event.traceId, MDC.get("requestId"));
                    if (event.eventId.equals(poison)) { throw new IllegalStateException("poison"); }
                    effects.add(event.eventId);
                }
            };
        }
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            oldInbox = new HashMap<>(inbox);
            oldEffects = new ArrayList<>(effects);
            return new SimpleTransactionStatus();
        }
        public void commit(TransactionStatus status) { commits++; }
        public void rollback(TransactionStatus status) { inbox = oldInbox; effects = oldEffects; rollbacks++; }
        private class Database extends JdbcTemplate {
            @Override public int update(String sql, Object... args) {
                if (sql.startsWith("INSERT INTO event_consumption")) { inbox.putIfAbsent((String) args[1], (String) args[2]); }
                return 1;
            }
            @Override public <T> T queryForObject(String sql, Class<T> type) { return type.cast(1000L); }
            @Override public <T> T queryForObject(String sql, Class<T> type, Object... args) { return type.cast(inbox.get(args[1])); }
        }
    }
}
