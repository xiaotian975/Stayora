package com.stayora.common.messaging;

public final class EventEnvelope {
    public String eventId;
    public String type;
    public String aggregateId;
    public int schemaVersion;
    public String payload;
    public String traceId;
    public long createdMs;
}
