package com.stayora.common.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.Collections;

public final class Outbox {
    private static final int MAX_ATTEMPTS = 12;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate claimTx;
    private final ObjectMapper json;
    private final boolean enabled;

    Outbox(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json, boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.claimTx = new TransactionTemplate(tx.getTransactionManager(), tx);
        this.claimTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.claimTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
        this.enabled = enabled;
    }

    public String append(String type, String aggregate, Object payload, int delayLevel) {
        List<String> ids = appendBatch(java.util.Collections.singletonList(new NewEvent(type, aggregate, payload, delayLevel)));
        return ids.isEmpty() ? null : ids.get(0);
    }

    public List<String> appendBatch(List<NewEvent> events) {
        if (!enabled || events.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox insert must share the business transaction");
        }
        List<String> payloads = new ArrayList<>();
        for (NewEvent event : events) { payloads.add(encode(event.payload)); }
        String traceId = MDC.get("requestId");
        long now = now();
        List<String> ids = new ArrayList<>();
        List<Object> arguments = new ArrayList<>();
        for (int index = 0; index < events.size(); index++) {
            NewEvent event = events.get(index);
            String id = UUID.randomUUID().toString();
            ids.add(id);
            java.util.Collections.addAll(arguments, id, event.type, event.aggregate, payloads.get(index),
                    traceId == null ? id : traceId, now, now, event.delayLevel);
        }
        // No transaction is opened here: every row still commits with the caller's business data.
        jdbc.update("INSERT INTO outbox_event(event_id,event_type,aggregate_id,schema_version,payload,trace_id,"
                        + "created_ms,next_retry_ms,delay_level) VALUES"
                        + String.join(",", java.util.Collections.nCopies(events.size(), "(?,?,?,1,?,?,?,?,?)")), arguments.toArray());
        List<Object> checks=new ArrayList<>();int targets=0;
        for(int i=0;i<events.size();i++) for(EventResults.Target target:EventResults.targets(events.get(i).type)) {
            Collections.addAll(checks,ids.get(i),target.group,target.service,EventResults.due(now,events.get(i).delayLevel));targets++;
        }
        if(targets>0) jdbc.update("INSERT INTO event_result_check(event_id,consumer_name,target_service,next_check_ms) VALUES"
                +String.join(",",java.util.Collections.nCopies(targets,"(?,?,?,?)")),checks.toArray());
        return ids;
    }

    void registerResults(String id,String type,long created,int delay) {
        for(EventResults.Target target:EventResults.targets(type)) jdbc.update("INSERT IGNORE INTO event_result_check(event_id,consumer_name,target_service,next_check_ms) VALUES(?,?,?,?)",
                id,target.group,target.service,EventResults.due(created,delay));
    }

    public static final class NewEvent {
        private final String type;
        private final String aggregate;
        private final Object payload;
        private final int delayLevel;

        public NewEvent(String type, String aggregate, Object payload, int delayLevel) {
            this.type = type;
            this.aggregate = aggregate;
            this.payload = payload;
            this.delayLevel = delayLevel;
        }
    }

    List<Lease> claim() {
        return claimAfterAcknowledging(java.util.Collections.emptyList());
    }

    List<Lease> claimAfterAcknowledging(List<Lease> delivered) {
        return claimTx.execute(status -> {
            long now = now();
            acknowledge(delivered, now);
            // An exact status prefix preserves ix_outbox_due ordering without sorting a whole backlog.
            // Recover expired leases first so a continuous stream of new events cannot starve them.
            List<Lease> rows = new ArrayList<>(claimable("SENDING", 8, now));
            if (rows.size() < 8) {
                rows.addAll(claimable("PENDING", 8 - rows.size(), now));
            }
            if (!rows.isEmpty()) {
                StringBuilder tokens = new StringBuilder("CASE event_id");
                List<Object> arguments = new ArrayList<>();
                for (Lease lease : rows) {
                    tokens.append(" WHEN ? THEN ?");
                    arguments.add(lease.event.eventId);
                    arguments.add(lease.token);
                }
                tokens.append(" END");
                arguments.add(now + 30000);
                rows.forEach(lease -> arguments.add(lease.event.eventId));
                // Selection holds these rows until commit; one update avoids eight database round trips.
                jdbc.update("UPDATE outbox_event SET status='SENDING',lease_token=" + tokens
                                + ",lease_until_ms=?,attempt_count=attempt_count+1 WHERE event_id IN ("
                                + String.join(",", java.util.Collections.nCopies(rows.size(), "?")) + ")",
                        arguments.toArray());
            }
            return rows;
        });
    }

    private List<Lease> claimable(String state, int limit, long now) {
        if (limit < 1 || limit > 8) {
            throw new IllegalArgumentException("Invalid outbox claim batch size");
        }
        return jdbc.query("SELECT * FROM outbox_event WHERE status=? "
                            + "AND next_retry_ms<=? AND (lease_until_ms IS NULL OR lease_until_ms<=?) "
                            + "ORDER BY next_retry_ms,event_id LIMIT " + limit + " FOR UPDATE SKIP LOCKED", (row, index) -> {
                EventEnvelope event = new EventEnvelope();
                event.eventId = row.getString("event_id");
                event.type = row.getString("event_type");
                event.aggregateId = row.getString("aggregate_id");
                event.schemaVersion = row.getInt("schema_version");
                event.payload = row.getString("payload");
                event.traceId = row.getString("trace_id");
                event.createdMs = row.getLong("created_ms");
                return new Lease(event, row.getInt("delay_level"), row.getInt("attempt_count") + 1);
            }, state, now, now);
    }

    void sent(Lease lease) {
        sent(lease, now());
    }

    private void sent(Lease lease, long timestamp) {
        jdbc.update("UPDATE outbox_event SET status='SENT',next_retry_ms=?,lease_token=NULL,lease_until_ms=NULL,last_error=NULL "
                + "WHERE event_id=? AND status='SENDING' AND lease_token=?", timestamp, lease.event.eventId, lease.token);
    }

    void sentBatch(List<Lease> leases) {
        if (!leases.isEmpty()) {
            tx.executeWithoutResult(status -> {
                long timestamp = now();
                acknowledge(leases, timestamp);
            });
        }
    }

    private void acknowledge(List<Lease> leases, long timestamp) {
        if (!leases.isEmpty()) {
            List<Object> arguments = new ArrayList<>();
            arguments.add(timestamp);
            List<String> owners = new ArrayList<>();
            for (Lease lease : leases) {
                owners.add("(event_id=? AND lease_token=?)");
                arguments.add(lease.event.eventId);
                arguments.add(lease.token);
            }
            jdbc.update("UPDATE outbox_event SET status='SENT',next_retry_ms=?,lease_token=NULL,"
                            + "lease_until_ms=NULL,last_error=NULL WHERE status='SENDING' AND ("
                            + String.join(" OR ", owners) + ")", arguments.toArray());
        }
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
        consumeBatch(java.util.Collections.singletonList(event), handler);
    }

    void consumeBatch(List<EventEnvelope> events, EventHandler handler) {
        if (events.size() > 8) {
            throw new IllegalArgumentException("Consumer batch exceeds eight messages");
        }
        if (events.isEmpty()) {
            return;
        }
        String previousTrace = MDC.get("requestId");
        try {
            List<EventEnvelope> ordered = new ArrayList<>(events);
            java.util.Comparator<EventEnvelope> order = handler.batchOrder();
            if (order != null) {
                ordered.sort(order);
            }
            tx.executeWithoutResult(status -> {
                long timestamp = now();
                for (EventEnvelope event : ordered) {
                    if (event.traceId == null) { MDC.remove("requestId"); } else { MDC.put("requestId", event.traceId); }
                    consumeOnce(event, handler, timestamp);
                }
            });
        } finally {
            if (previousTrace == null) { MDC.remove("requestId"); } else { MDC.put("requestId", previousTrace); }
        }
    }

    private void consumeOnce(EventEnvelope event, EventHandler handler, long timestamp) {
        String token = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO event_consumption(consumer_name,event_id,claim_token,aggregate_id,consumed_ms) "
                        + "VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE event_id=event_id",
                handler.group(), event.eventId, token, event.aggregateId, timestamp);
        String owner = jdbc.queryForObject("SELECT claim_token FROM event_consumption WHERE consumer_name=? AND event_id=?",
                String.class, handler.group(), event.eventId);
        if (token.equals(owner) || !handler.hasBusinessResult(event)) {
            handler.handle(event);
            jdbc.update("DELETE FROM event_consume_failure WHERE consumer_name=? AND event_id=?",
                    handler.group(), event.eventId);
        }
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
