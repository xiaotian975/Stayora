package com.stayora.common.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

public final class Outbox {
    private static final int MAX_ATTEMPTS = 12;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final boolean enabled;

    Outbox(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json, boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.enabled = enabled;
    }

    public String append(String type, String aggregate, Object payload, int delayLevel) {
        if (!enabled) {
            return null;
        }
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox insert must share the business transaction");
        }
        String id = UUID.randomUUID().toString();
        String traceId = MDC.get("requestId");
        long now = now();
        jdbc.update("INSERT INTO outbox_event(event_id,event_type,aggregate_id,schema_version,payload,trace_id,"
                        + "created_ms,next_retry_ms,delay_level) VALUES(?,?,?,1,?,?,?,?,?)",
                id, type, aggregate, encode(payload), traceId == null ? id : traceId, now, now, delayLevel);
        return id;
    }

    List<Lease> claim() {
        return tx.execute(status -> {
            long now = now();
            List<Lease> rows = jdbc.query("SELECT * FROM outbox_event WHERE status IN ('PENDING','SENDING') "
                            + "AND next_retry_ms<=? AND (lease_until_ms IS NULL OR lease_until_ms<=?) "
                            + "ORDER BY next_retry_ms,event_id LIMIT 8 FOR UPDATE SKIP LOCKED", (row, index) -> {
                EventEnvelope event = new EventEnvelope();
                event.eventId = row.getString("event_id");
                event.type = row.getString("event_type");
                event.aggregateId = row.getString("aggregate_id");
                event.schemaVersion = row.getInt("schema_version");
                event.payload = row.getString("payload");
                event.traceId = row.getString("trace_id");
                event.createdMs = row.getLong("created_ms");
                return new Lease(event, row.getInt("delay_level"), row.getInt("attempt_count") + 1);
            }, now, now);
            for (Lease lease : rows) {
                jdbc.update("UPDATE outbox_event SET status='SENDING',lease_token=?,lease_until_ms=?,attempt_count=? WHERE event_id=?",
                        lease.token, now + 30000, lease.attempt, lease.event.eventId);
            }
            return rows;
        });
    }

    void sent(Lease lease) {
        jdbc.update("UPDATE outbox_event SET status='SENT',next_retry_ms=?,lease_token=NULL,lease_until_ms=NULL,last_error=NULL "
                + "WHERE event_id=? AND status='SENDING' AND lease_token=?", now(), lease.event.eventId, lease.token);
    }

    boolean retry(Lease lease, Exception failure) {
        boolean exhausted = lease.attempt >= MAX_ATTEMPTS;
        int updated = jdbc.update("UPDATE outbox_event SET status=?,next_retry_ms=?,lease_token=NULL,lease_until_ms=NULL,last_error=? "
                        + "WHERE event_id=? AND status='SENDING' AND lease_token=?",
                exhausted ? "FAILED" : "PENDING", now() + Math.min(60000, 500L << Math.min(lease.attempt, 7)),
                message(failure), lease.event.eventId, lease.token);
        return exhausted && updated == 1;
    }

    public void consume(EventEnvelope event, EventHandler handler) {
        tx.executeWithoutResult(status -> {
            String token = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO event_consumption(consumer_name,event_id,claim_token,aggregate_id,consumed_ms) "
                            + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE event_id=event_id",
                    handler.group(), event.eventId, token, event.aggregateId, now());
            String owner = jdbc.queryForObject("SELECT claim_token FROM event_consumption WHERE consumer_name=? AND event_id=?",
                    String.class, handler.group(), event.eventId);
            if (token.equals(owner)) {
                handler.handle(event);
                jdbc.update("DELETE FROM event_consume_failure WHERE consumer_name=? AND event_id=?",
                        handler.group(), event.eventId);
            }
        });
    }

    void recordConsumerFailure(String group, EventEnvelope event, Exception failure) {
        jdbc.update("INSERT INTO event_consume_failure(consumer_name,event_id,aggregate_id,last_error,updated_ms) "
                        + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE last_error=VALUES(last_error),updated_ms=VALUES(updated_ms)",
                group, event.eventId, event.aggregateId, message(failure), now());
    }

    public List<java.util.Map<String, Object>> history(String aggregate) {
        return jdbc.queryForList("SELECT event_id,event_type,status,attempt_count,last_error,created_ms FROM outbox_event "
                + "WHERE aggregate_id=? ORDER BY created_ms,event_id LIMIT 100", aggregate);
    }

    public boolean replay(String eventId) {
        return jdbc.update("UPDATE outbox_event SET status='PENDING',next_retry_ms=?,attempt_count=0,"
                        + "lease_token=NULL,lease_until_ms=NULL WHERE event_id=? AND status IN ('SENT','FAILED')",
                now(), eventId) == 1;
    }

    public boolean replayUnconfirmed(String eventId) {
        long now = now();
        return jdbc.update("UPDATE outbox_event SET status='PENDING',next_retry_ms=?,attempt_count=0 "
                        + "WHERE event_id=? AND status='SENT' AND next_retry_ms<=?",
                now, eventId, now - 30000) == 1;
    }

    public List<java.util.Map<String, Object>> failures(String aggregate) {
        return jdbc.queryForList("SELECT consumer_name,event_id,updated_ms,last_error FROM event_consume_failure "
                + "WHERE aggregate_id=? ORDER BY updated_ms,event_id LIMIT 100", aggregate);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("Could not serialize outbox payload", failure);
        }
    }

    private long now() {
        return jdbc.queryForObject("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)", Long.class);
    }

    private static String message(Exception failure) {
        String value = failure.toString();
        return value.substring(0, Math.min(480, value.length()));
    }

    static final class Lease {
        final String token = UUID.randomUUID().toString();
        final EventEnvelope event;
        final int delayLevel;
        final int attempt;

        Lease(EventEnvelope event, int delayLevel, int attempt) {
            this.event = event;
            this.delayLevel = delayLevel;
            this.attempt = attempt;
        }
    }
}
