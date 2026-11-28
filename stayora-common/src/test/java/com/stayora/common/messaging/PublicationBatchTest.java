package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageBatch;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.Assert.*;

public class PublicationBatchTest {
    @Test
    public void groupsOrdinaryEventsAcrossDelayedLeasesWithoutBatchingCloseMessages() throws Exception {
        try (Fixture f = new Fixture()) {
            Outbox.Lease a = lease("a", "ORDER_CREATED", 0, "{}"), b = lease("b", "ROOM_OCCUPANCY_CHANGED", 0, "{}");
            Outbox.Lease c = lease("c", "ORDER_CREATED", 0, "{}");
            Outbox.Lease closeA = lease("close-a", "ORDER_CLOSE_DUE", 16, "{}"), closeB = lease("close-b", "ORDER_CLOSE_DUE", 16, "{}");
            RocketEvents.Publication result = f.events.publish(Arrays.asList(a, closeA, b, closeB, c));
            assertFalse(result.failed);
            assertEquals(5, result.delivered.size());
            assertEquals(2, f.producer.singles.size());
            for (Message message : f.producer.singles) {
                assertEquals(RocketEvents.CLOSE_TOPIC, message.getTopic());
                assertEquals(16, message.getDelayTimeLevel());
            }
            assertEquals(1, f.producer.batches.size());
            List<Message> batch = f.producer.batches.get(0);
            assertEquals(Arrays.asList("a", "b", "c"), keys(batch));
            // Use the real RocketMQ 4.9.4 batch codec, not a hand-written serialization fixture.
            List<Message> decoded = MessageDecoder.decodeMessages(ByteBuffer.wrap(MessageBatch.generateFromList(batch).encode()));
            assertEquals(keys(batch), keys(decoded));
            for (int index = 0; index < decoded.size(); index++) {
                Message message = decoded.get(index);
                EventEnvelope envelope = f.json.readValue(message.getBody(), EventEnvelope.class);
                assertEquals(envelope.eventId, message.getKeys());
                assertEquals(envelope.type, message.getTags());
                assertEquals(0, message.getDelayTimeLevel());
            }
            assertEquals(3, f.metrics.counter("stayora.outbox.publish.requests").count(), 0);
            assertEquals(5, f.metrics.counter("stayora.outbox.published.messages").count(), 0);
            assertTrue(f.jdbc.retries.isEmpty());
        }
    }

    @Test
    public void requiresSendOkForEveryLeaseInAnUnconfirmedBatch() throws Exception {
        try (Fixture f = new Fixture()) {
            f.producer.batchStatus = SendStatus.FLUSH_DISK_TIMEOUT;
            Outbox.Lease a = lease("a", "ORDER_CREATED", 0, "{}"), b = lease("b", "ORDER_PAID", 0, "{}");
            RocketEvents.Publication result = f.events.publish(Arrays.asList(a, b));
            assertTrue(result.failed);
            assertTrue(result.delivered.isEmpty());
            assertEquals(Arrays.asList("a", "b"), f.jdbc.retries);
            assertEquals(Arrays.asList(a.token, b.token), f.jdbc.tokens);
            assertEquals(0, f.metrics.counter("stayora.outbox.published.messages").count(), 0);
        }
    }

    @Test
    public void delayedFailureKeepsOrdinaryAcknowledgementsAndRetriesOnlyFailedLease() throws Exception {
        try (Fixture f = new Fixture()) {
            f.producer.closeStatus = SendStatus.SLAVE_NOT_AVAILABLE;
            Outbox.Lease a = lease("a", "ORDER_CREATED", 0, "{}"), b = lease("b", "ROOM_OCCUPANCY_CHANGED", 0, "{}");
            RocketEvents.Publication result = f.events.publish(Arrays.asList(a, lease("close", "ORDER_CLOSE_DUE", 16, "{}"), b));
            assertTrue(result.failed);
            assertEquals(Arrays.asList(a, b), result.delivered);
            assertEquals(Collections.singletonList("close"), f.jdbc.retries);
            assertEquals(2, f.metrics.counter("stayora.outbox.published.messages").count(), 0);
        }
    }

    @Test
    public void splitsEncodedPayloadBudgetWhilePreservingOrdinaryOrder() throws Exception {
        try (Fixture f = new Fixture()) {
            String payload = repeat(220 * 1024);
            RocketEvents.Publication result = f.events.publish(Arrays.asList(
                    lease("a", "ORDER_CREATED", 0, payload), lease("b", "ORDER_PAID", 0, payload), lease("c", "ORDER_CLOSED", 0, payload)));
            assertFalse(result.failed);
            assertEquals(3, result.delivered.size());
            assertEquals(1, f.producer.batches.size());
            assertEquals(Arrays.asList("a", "b"), keys(f.producer.batches.get(0)));
            assertTrue(MessageBatch.generateFromList(f.producer.batches.get(0)).encode().length < 512 * 1024);
            assertEquals(Collections.singletonList("c"), keys(f.producer.singles));
        }
    }

    @Test
    public void keepsLargeIndividualMessageOnTheSingleMessagePath() throws Exception {
        try (Fixture f = new Fixture()) {
            RocketEvents.Publication result = f.events.publish(Arrays.asList(
                    lease("a", "ORDER_CREATED", 0, "{}"), lease("large", "ORDER_PAID", 0, repeat(600 * 1024)), lease("b", "ORDER_CLOSED", 0, "{}")));
            assertFalse(result.failed);
            assertEquals(Arrays.asList("a", "large", "b"), keys(f.producer.singles));
            assertTrue(f.producer.batches.isEmpty());
            assertEquals(3, result.delivered.size());
        }
    }

    @Test
    public void interruptionLeavesUnsentLeasesUnacknowledgedAndPreservesInterruptFlag() throws Exception {
        try (Fixture f = new Fixture()) {
            f.producer.interruptClose = true;
            RocketEvents.Publication result = f.events.publish(Arrays.asList(
                    lease("buffered", "ORDER_CREATED", 0, "{}"), lease("close", "ORDER_CLOSE_DUE", 16, "{}"), lease("unvisited", "ORDER_CREATED", 0, "{}")));
            assertTrue(Thread.currentThread().isInterrupted());
            Thread.interrupted();
            assertTrue(result.failed);
            assertTrue(result.delivered.isEmpty());
            assertEquals(Collections.singletonList("close"), f.jdbc.retries);
            assertTrue(f.producer.batches.isEmpty());
        } finally { Thread.interrupted(); }
    }

    private static String repeat(int length) { char[] chars = new char[length]; Arrays.fill(chars, 'x'); return new String(chars); }

    private static Outbox.Lease lease(String id, String type, int delay, String payload) {
        EventEnvelope event = new EventEnvelope();
        event.eventId = id; event.type = type; event.payload = payload; event.schemaVersion = 1; event.aggregateId = id;
        return new Outbox.Lease(event, delay, 1);
    }

    private static List<String> keys(Collection<Message> messages) {
        List<String> result = new ArrayList<>();
        for (Message message : messages) { result.add(message.getKeys()); }
        return result;
    }

    private static final class Fixture implements AutoCloseable {
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        final RecordingJdbc jdbc = new RecordingJdbc();
        final RecordingProducer producer = new RecordingProducer();
        final RocketEvents events;

        Fixture() throws Exception {
            PlatformTransactionManager transactions = new PlatformTransactionManager() {
                public TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
                public void commit(TransactionStatus status) { }
                public void rollback(TransactionStatus status) { }
            };
            Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), json, true);
            events = new RocketEvents(outbox, json, Collections.emptyList(), "unused", "publication-test", metrics);
            Field field = RocketEvents.class.getDeclaredField("producer");
            field.setAccessible(true); field.set(events, producer);
        }
        public void close() { events.shutdown(); metrics.close(); }
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        final List<String> retries = new ArrayList<>();
        final List<String> tokens = new ArrayList<>();
        @Override public <T> T queryForObject(String sql, Class<T> type) { return type.cast(1000L); }
        @Override public int update(String sql, Object... args) {
            assertTrue(sql.contains("status='SENDING' AND lease_token=?"));
            retries.add((String) args[3]); tokens.add((String) args[4]); return 1;
        }
    }

    private static final class RecordingProducer extends DefaultMQProducer {
        final List<Message> singles = new ArrayList<>();
        final List<List<Message>> batches = new ArrayList<>();
        SendStatus batchStatus = SendStatus.SEND_OK, closeStatus = SendStatus.SEND_OK;
        boolean interruptClose;
        @Override public SendResult send(Message message, long timeout) throws InterruptedException {
            assertEquals(2000, timeout);
            singles.add(message);
            if (RocketEvents.CLOSE_TOPIC.equals(message.getTopic()) && interruptClose) { throw new InterruptedException("Injected send interruption"); }
            return result(RocketEvents.CLOSE_TOPIC.equals(message.getTopic()) ? closeStatus : SendStatus.SEND_OK);
        }
        @Override public SendResult send(Collection<Message> messages, long timeout) {
            assertEquals(2000, timeout);
            batches.add(new ArrayList<>(messages));
            for (Message message : messages) { assertEquals(RocketEvents.TOPIC, message.getTopic()); assertEquals(0, message.getDelayTimeLevel()); }
            return result(batchStatus);
        }
        @Override public void shutdown() { }
        private SendResult result(SendStatus status) { SendResult result = new SendResult(); result.setSendStatus(status); return result; }
    }
}
