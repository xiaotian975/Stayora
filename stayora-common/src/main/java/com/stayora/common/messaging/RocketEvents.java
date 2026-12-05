package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;

import javax.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.nio.charset.StandardCharsets;

public class RocketEvents {
    public static final String TOPIC = "StayoraEvents";
    public static final String CLOSE_TOPIC = "StayoraCloseDue";
    private static final Logger LOG = LoggerFactory.getLogger(RocketEvents.class);
    private static final int MAX_CONSUMER_RETRIES = 5;
    private static final int MAX_PUBLICATION_BYTES = 512 * 1024;

    private final Outbox outbox;
    private final ObjectMapper json;
    private final List<EventHandler> handlers;
    private final String nameserver;
    private final String application;
    private final BoundedWorker worker;
    private final Counter publishRequests;
    private final Counter publishedMessages;
    private final java.util.concurrent.atomic.AtomicLong idleUntilNanos = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    private volatile boolean closing;
    private DefaultMQProducer producer;
    private final Map<String, DefaultMQPushConsumer> consumers = new LinkedHashMap<>();

    RocketEvents(Outbox outbox, ObjectMapper json, List<EventHandler> handlers, String nameserver, String application, MeterRegistry metrics) {
        this.outbox = outbox;
        this.json = json;
        this.handlers = handlers;
        this.nameserver = nameserver;
        this.application = application;
        this.worker = new BoundedWorker("outbox", metrics, 4);
        this.publishRequests = metrics.counter("stayora.outbox.publish.requests");
        this.publishedMessages = metrics.counter("stayora.outbox.published.messages");
    }

    @Scheduled(initialDelay = 500, fixedDelay = 50)
    public void enqueuePoll() {
        if (!closing && System.nanoTime() >= idleUntilNanos.get()) {
            worker.submit(this::poll);
        }
    }

    private void poll() {
        startClients();
        if (closing || producer == null) {
            return;
        }
        // Keep leases small (8 * 2s send timeout fits the existing 30s lease),
        // but drain multiple batches instead of limiting the whole service to 8 events/second.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250);
        List<Outbox.Lease> leases = outbox.claim();
        for (int batch = 0; batch < 64; batch++) {
            if (leases.isEmpty()) {
                idleUntilNanos.accumulateAndGet(System.nanoTime()
                        + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(500), Math::max);
                return;
            }
            Publication publication = publish(leases);
            List<Outbox.Lease> delivered = publication.delivered;
            try {
                if (publication.failed || Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline || batch == 63) {
                    outbox.sentBatch(delivered);
                    return;
                }
                // Broker I/O remains outside the transaction. Commit confirmations and the
                // next lease together, reducing steady-state relay commits from two to one.
                leases = outbox.claimAfterAcknowledging(delivered);
            } catch (RuntimeException acknowledgementFailure) {
                LOG.warn("Outbox batch acknowledgement pending; leases will expire", acknowledgementFailure);
                return;
            }
        }
    }

    Publication publish(List<Outbox.Lease> leases) {
        if (leases.size() > 8) { throw new IllegalArgumentException("Publication exceeds the lease batch"); }
        Publication result = new Publication();
        List<Outbox.Lease> ordinary = new ArrayList<>();
        List<Message> messages = new ArrayList<>();
        long bytes = 0;
        for (Outbox.Lease lease : leases) {
            if (Thread.currentThread().isInterrupted()) { break; }
            Message message;
            try {
                String topic = "ORDER_CLOSE_DUE".equals(lease.event.type) ? CLOSE_TOPIC : TOPIC;
                message = new Message(topic, lease.event.type, lease.event.eventId, json.writeValueAsBytes(lease.event));
                if (lease.delayLevel > 0) { message.setDelayTimeLevel(lease.delayLevel); }
            } catch (Exception failure) {
                publicationFailed(java.util.Collections.singletonList(lease), failure, result);
                continue;
            }
            if (lease.delayLevel != 0 || !TOPIC.equals(message.getTopic())) {
                // RocketMQ 4.x batches do not support delayed messages. Their topic is separate.
                sendPublication(java.util.Collections.singletonList(lease), java.util.Collections.singletonList(message), result);
                continue;
            }
            long size = message.getBody().length + message.getTopic().getBytes(StandardCharsets.UTF_8).length
                    + MessageDecoder.messageProperties2String(message.getProperties()).getBytes(StandardCharsets.UTF_8).length + 128L;
            if (!messages.isEmpty() && bytes + size > MAX_PUBLICATION_BYTES) {
                sendPublication(ordinary, messages, result);
                ordinary.clear(); messages.clear(); bytes = 0;
                if (Thread.currentThread().isInterrupted()) { break; }
            }
            if (size > MAX_PUBLICATION_BYTES) {
                // Retain the existing single-message limit for large individual payloads.
                sendPublication(java.util.Collections.singletonList(lease), java.util.Collections.singletonList(message), result);
            } else {
                ordinary.add(lease); messages.add(message); bytes += size;
            }
        }
        if (!messages.isEmpty() && !Thread.currentThread().isInterrupted()) { sendPublication(ordinary, messages, result); }
        return result;
    }

    private void sendPublication(List<Outbox.Lease> leases, List<Message> messages, Publication result) {
        try {
            SendStatus status = messages.size() == 1 ? producer.send(messages.get(0), 2000).getSendStatus()
                    : producer.send(messages, 2000).getSendStatus();
            if (status != SendStatus.SEND_OK) { throw new IllegalStateException("Broker did not confirm SEND_OK"); }
            result.delivered.addAll(leases);
            publishRequests.increment();
            publishedMessages.increment(leases.size());
        } catch (Exception failure) {
            publicationFailed(leases, failure, result);
        }
    }

    private void publicationFailed(List<Outbox.Lease> leases, Exception failure, Publication result) {
        result.failed = true;
        for (Outbox.Lease lease : leases) {
            if (outbox.retry(lease, failure)) {
                LOG.error("Outbox exhausted eventId={} aggregate={}", lease.event.eventId, lease.event.aggregateId, failure);
            } else {
                LOG.warn("Outbox send pending eventId={}: {}", lease.event.eventId, failure.toString());
            }
        }
        if (failure instanceof InterruptedException) { Thread.currentThread().interrupt(); }
    }

    static final class Publication {
        final List<Outbox.Lease> delivered = new ArrayList<>();
        boolean failed;
    }

    private synchronized void startClients() {
        if (closing) {
            return;
        }
        if (producer == null) {
            DefaultMQProducer candidate = new DefaultMQProducer("stayora-" + application + "-outbox");
            candidate.setNamesrvAddr(nameserver);
            candidate.setVipChannelEnabled(false);
            candidate.setRetryTimesWhenSendFailed(0);
            try {
                candidate.start();
                producer = candidate;
            } catch (Exception unavailable) {
                candidate.shutdown();
                LOG.warn("RocketMQ producer startup deferred: {}", unavailable.toString());
            }
        }
        for (EventHandler handler : handlers) {
            if (consumers.containsKey(handler.group())) {
                continue;
            }
            DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(handler.group());
            consumer.setNamesrvAddr(nameserver);
            consumer.setVipChannelEnabled(false);
            consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
            consumer.setConsumeThreadMin(2);
            consumer.setConsumeThreadMax(4);
            consumer.setConsumeMessageBatchMaxSize(8);
            consumer.setPullInterval(100);
            consumer.setMaxReconsumeTimes(MAX_CONSUMER_RETRIES);
            try {
                consumer.subscribe(handler.topic(), handler.tags());
                consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) ->
                        consumeMessages(messages, context, handler));
                consumer.start();
                consumers.put(handler.group(), consumer);
            } catch (Exception unavailable) {
                consumer.shutdown();
                LOG.warn("RocketMQ consumer {} startup deferred: {}", handler.group(), unavailable.toString());
            }
        }
    }

    ConsumeConcurrentlyStatus consumeMessages(List<MessageExt> messages, ConsumeConcurrentlyContext context, EventHandler handler) {
        if (messages.size() == 1) {
            return consume(messages.get(0), handler);
        }
        try {
            List<EventEnvelope> events = new ArrayList<>();
            for (MessageExt message : messages) { events.add(decode(message)); }
            outbox.consumeBatch(events, handler);
            context.setAckIndex(messages.size() - 1);
        } catch (Exception batchFailure) {
            // The transaction has rolled back. Retry individually so a poison message cannot
            // prevent healthy neighbours from committing their inbox and business effects.
            LOG.warn("Consumer batch rolled back; retrying individually group={} size={}", handler.group(), messages.size(), batchFailure);
            int firstFailure = messages.size();
            for (int index = 0; index < messages.size(); index++) {
                if (consume(messages.get(index), handler) == ConsumeConcurrentlyStatus.RECONSUME_LATER) {
                    firstFailure = Math.min(firstFailure, index);
                }
            }
            // RocketMQ acknowledges only the successful prefix; the tail may be redelivered,
            // and its already committed messages are skipped by the per-event inbox key.
            context.setAckIndex(firstFailure - 1);
        }
        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    private EventEnvelope decode(MessageExt message) throws java.io.IOException {
        EventEnvelope event = json.readValue(message.getBody(), EventEnvelope.class);
        if (event.schemaVersion != 1 || event.eventId == null || !event.eventId.equals(message.getKeys())
                || !event.type.equals(message.getTags())) {
            throw new IllegalArgumentException("Invalid event envelope");
        }
        return event;
    }

    private ConsumeConcurrentlyStatus consume(MessageExt message, EventHandler handler) {
        EventEnvelope event = null;
        String previousTrace = MDC.get("requestId");
        try {
            event = decode(message);
            MDC.put("requestId", event.traceId);
            outbox.consume(event, handler);
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        } catch (Exception failure) {
            if (event != null && event.eventId != null && message.getReconsumeTimes() >= MAX_CONSUMER_RETRIES) {
                outbox.recordConsumerFailure(handler.group(), event, failure);
            }
            LOG.warn("RocketMQ consumption failed group={} eventId={}", handler.group(), message.getKeys(), failure);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        } finally {
            if (previousTrace == null) {
                MDC.remove("requestId");
            } else {
                MDC.put("requestId", previousTrace);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        closing = true;
        worker.close();
        synchronized (this) {
            consumers.values().forEach(DefaultMQPushConsumer::shutdown);
            if (producer != null) {
                producer.shutdown();
            }
        }
    }
}
