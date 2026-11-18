package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;

import javax.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class RocketEvents {
    public static final String TOPIC = "StayoraEvents";
    public static final String CLOSE_TOPIC = "StayoraCloseDue";
    private static final Logger LOG = LoggerFactory.getLogger(RocketEvents.class);
    private static final int MAX_CONSUMER_RETRIES = 5;

    private final Outbox outbox;
    private final ObjectMapper json;
    private final List<EventHandler> handlers;
    private final String nameserver;
    private final String application;
    private final BoundedWorker worker;
    private DefaultMQProducer producer;
    private final Map<String, DefaultMQPushConsumer> consumers = new LinkedHashMap<>();

    RocketEvents(Outbox outbox, ObjectMapper json, List<EventHandler> handlers, String nameserver, String application, MeterRegistry metrics) {
        this.outbox = outbox;
        this.json = json;
        this.handlers = handlers;
        this.nameserver = nameserver;
        this.application = application;
        this.worker = new BoundedWorker("outbox", metrics);
    }

    @Scheduled(initialDelay = 500, fixedDelay = 1000)
    public void enqueuePoll() {
        worker.submit(this::poll);
    }

    private void poll() {
        startClients();
        if (producer == null) {
            return;
        }
        for (Outbox.Lease lease : outbox.claim()) {
            try {
                String topic = "ORDER_CLOSE_DUE".equals(lease.event.type) ? CLOSE_TOPIC : TOPIC;
                Message message = new Message(topic, lease.event.type, lease.event.eventId, json.writeValueAsBytes(lease.event));
                if (lease.delayLevel > 0) {
                    message.setDelayTimeLevel(lease.delayLevel);
                }
                if (producer.send(message, 2000).getSendStatus() != SendStatus.SEND_OK) {
                    throw new IllegalStateException("Broker did not confirm SEND_OK");
                }
                outbox.sent(lease);
            } catch (Exception failure) {
                if (outbox.retry(lease, failure)) {
                    LOG.error("Outbox exhausted eventId={} aggregate={}", lease.event.eventId, lease.event.aggregateId, failure);
                } else {
                    LOG.warn("Outbox send pending eventId={}: {}", lease.event.eventId, failure.toString());
                }
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void startClients() {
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
            consumer.setConsumeMessageBatchMaxSize(1);
            consumer.setMaxReconsumeTimes(MAX_CONSUMER_RETRIES);
            try {
                consumer.subscribe(handler.topic(), handler.tags());
                consumer.registerMessageListener((MessageListenerConcurrently) (messages, context) ->
                        consume(messages.get(0), handler));
                consumer.start();
                consumers.put(handler.group(), consumer);
            } catch (Exception unavailable) {
                consumer.shutdown();
                LOG.warn("RocketMQ consumer {} startup deferred: {}", handler.group(), unavailable.toString());
            }
        }
    }

    private ConsumeConcurrentlyStatus consume(MessageExt message, EventHandler handler) {
        EventEnvelope event = null;
        String previousTrace = MDC.get("requestId");
        try {
            event = json.readValue(message.getBody(), EventEnvelope.class);
            if (event.schemaVersion != 1 || event.eventId == null || !event.eventId.equals(message.getKeys())
                    || !message.getTags().equals(event.type)) {
                throw new IllegalArgumentException("Invalid event envelope");
            }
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
        worker.close();
        consumers.values().forEach(DefaultMQPushConsumer::shutdown);
        if (producer != null) {
            producer.shutdown();
        }
    }
}
