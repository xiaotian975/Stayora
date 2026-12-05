package com.stayora.common.messaging;

public interface EventHandler {
    String group();
    String tags();
    default String topic() {
        return RocketEvents.TOPIC;
    }
    /** Opt in only for commutative effects; null preserves delivery order. Transport ack order is unchanged. */
    default java.util.Comparator<EventEnvelope> batchOrder() {
        return null;
    }
    void handle(EventEnvelope event);
    /** Verify a durable business projection in addition to its inbox receipt. */
    default boolean hasBusinessResult(EventEnvelope event) { return true; }
}
