package com.stayora.common.messaging;

public interface EventHandler {
    String group();
    String tags();
    default String topic() {
        return RocketEvents.TOPIC;
    }
    void handle(EventEnvelope event);
}
