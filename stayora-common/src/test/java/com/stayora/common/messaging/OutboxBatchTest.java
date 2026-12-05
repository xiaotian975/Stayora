package com.stayora.common.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class OutboxBatchTest {
    @Test
    public void appendsEventsAndTheirResultContractsInTheCallingTransaction() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        boolean active = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        String trace = org.slf4j.MDC.get("requestId");
        try {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
            org.slf4j.MDC.put("requestId", "batch-trace");
            java.util.List<String> ids = outbox.appendBatch(Arrays.asList(
                    new Outbox.NewEvent("ORDER_CREATED", "order", Collections.singletonMap("orderNo", "order"), 0),
                    new Outbox.NewEvent("ORDER_CLOSE_DUE", "order", Collections.singletonMap("orderNo", "order"), 16),
                    new Outbox.NewEvent("ROOM_OCCUPANCY_CHANGED", "order", Collections.singletonMap("orderNo", "order"), 0)));
            assertEquals(3, new java.util.HashSet<>(ids).size());
            assertEquals(1, jdbc.clockReads);
            assertEquals(2, jdbc.updates);
            assertEquals(12,jdbc.resultArguments.length);
            assertEquals(ids.get(0),jdbc.resultArguments[0]);
            assertEquals("stayora-marketing-draw-orders",jdbc.resultArguments[1]);
            assertEquals(31000L,jdbc.resultArguments[3]);
            assertEquals(1831000L,jdbc.resultArguments[7]);
            assertEquals(24, jdbc.lastArguments.length);
            assertEquals(0, transactions.begun);
            assertEquals(0, transactions.committed);
            assertEquals(3, jdbc.lastSql.split("\\(\\?,\\?,\\?,1,\\?,\\?,\\?,\\?,\\?\\)", -1).length - 1);
            String[] types = {"ORDER_CREATED", "ORDER_CLOSE_DUE", "ROOM_OCCUPANCY_CHANGED"};
            for (int index = 0; index < 3; index++) {
                assertEquals(Arrays.asList(ids.get(index), types[index], "order", "{\"orderNo\":\"order\"}", "batch-trace", 1000L, 1000L, index == 1 ? 16 : 0),
                        Arrays.asList(Arrays.copyOfRange(jdbc.lastArguments, index * 8, index * 8 + 8)));
            }
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(active);
            if (trace == null) { org.slf4j.MDC.remove("requestId"); } else { org.slf4j.MDC.put("requestId", trace); }
        }
    }

    @Test
    public void appendStillRequiresTheBusinessTransactionAndDisabledOrEmptyBatchesDoNoIo() {
        RecordingJdbc jdbc = new RecordingJdbc();
        TransactionTemplate tx = new TransactionTemplate(new TrackingTransactions());
        Outbox enabled = new Outbox(jdbc, tx, new ObjectMapper(), true);
        Outbox disabled = new Outbox(jdbc, tx, new ObjectMapper(), false);
        try { enabled.append("ORDER_CREATED", "order", Collections.emptyMap(), 0); fail("Missing transaction accepted"); }
        catch (IllegalStateException expected) { assertEquals("Outbox insert must share the business transaction", expected.getMessage()); }
        assertEquals(Collections.emptyList(), enabled.appendBatch(Collections.emptyList()));
        org.junit.Assert.assertNull(disabled.append("ORDER_CREATED", "order", Collections.emptyMap(), 0));
        assertEquals(0, jdbc.clockReads);
        assertEquals(0, jdbc.updates);
    }

    @Test
    public void batchInsertFailurePropagatesWithoutStartingOrCommittingAnotherTransaction() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc(); jdbc.failOn = 1;
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        boolean active = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        try {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
            try { outbox.appendBatch(Arrays.asList(new Outbox.NewEvent("A", "order", "a", 0), new Outbox.NewEvent("B", "order", "b", 0))); fail("Failed insert reported success"); }
            catch (DataAccessResourceFailureException expected) { assertEquals(1, jdbc.updates); }
            assertEquals(0, transactions.begun);
            assertEquals(0, transactions.committed);
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(active); }
    }

    @Test
    public void serializationFailureDoesNotInsertAnyBatchRows() {
        RecordingJdbc jdbc = new RecordingJdbc();
        ObjectMapper json = new ObjectMapper() {
            @Override public String writeValueAsString(Object value) throws com.fasterxml.jackson.core.JsonProcessingException {
                if ("bad".equals(value)) { throw new com.fasterxml.jackson.core.JsonProcessingException("Injected bad payload") { }; }
                return super.writeValueAsString(value);
            }
        };
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(new TrackingTransactions()), json, true);
        boolean active = org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive();
        try {
            org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
            try { outbox.appendBatch(Arrays.asList(new Outbox.NewEvent("A", "order", "ok", 0), new Outbox.NewEvent("B", "order", "bad", 0))); fail("Bad payload reported success"); }
            catch (IllegalArgumentException expected) { assertEquals(0, jdbc.updates); assertEquals(0, jdbc.clockReads); }
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(active); }
    }

    @Test
    public void commitsConfirmedMessagesInOneTransaction() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        Outbox.Lease first = lease("first");
        Outbox.Lease second = lease("second");
        outbox.sentBatch(Arrays.asList(first, second));
        assertEquals(1, jdbc.updates);
        assertEquals(Arrays.asList(1000L, "first", first.token, "second", second.token),
                Arrays.asList(jdbc.lastArguments));
        org.junit.Assert.assertTrue(jdbc.lastSql.contains("status='SENDING' AND ((event_id=? AND lease_token=?) OR (event_id=? AND lease_token=?))"));
        assertEquals(1, transactions.begun);
        assertEquals(1, transactions.committed);
        assertEquals(0, transactions.rolledBack);
    }

    @Test
    public void acknowledgementFailureRollsBackBatchAndPropagates() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.failOn = 1;
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        try {
            outbox.sentBatch(Arrays.asList(lease("first"), lease("second")));
            fail("An unacknowledged batch must not report success");
        } catch (DataAccessResourceFailureException expected) {
            assertEquals(1, transactions.begun);
            assertEquals(0, transactions.committed);
            assertEquals(1, transactions.rolledBack);
        }
    }

    @Test
    public void emptyBatchDoesNotAcquireConnection() {
        TrackingTransactions transactions = new TrackingTransactions();
        Outbox outbox = new Outbox(new RecordingJdbc(), new TransactionTemplate(transactions), new ObjectMapper(), true);
        outbox.sentBatch(Collections.emptyList());
        assertEquals(0, transactions.begun);
    }

    @Test
    public void claimUsesItsOwnReadCommittedTransactionAndChecksExpiredLeasesFirst() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        TransactionTemplate businessTx = new TransactionTemplate(transactions);
        Outbox outbox = new Outbox(jdbc, businessTx, new ObjectMapper(), true);
        assertEquals(0, outbox.claim().size());
        assertEquals(Arrays.asList("SENDING", "PENDING"), jdbc.queriedStates);
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, transactions.lastIsolation);
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW, transactions.lastPropagation);
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT, businessTx.getIsolationLevel());
        assertEquals(1, transactions.committed);
    }

    @Test
    public void failedLeaseSelectionRollsBackTheClaimTransaction() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.failSelection = true;
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        try {
            outbox.claim();
            fail("A failed claim must not report success");
        } catch (DataAccessResourceFailureException expected) {
            assertEquals(0, transactions.committed);
            assertEquals(1, transactions.rolledBack);
        }
    }

    @Test
    public void claimsMultipleRowsWithDistinctTokensAndOneLeaseUpdate() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        Outbox.Lease first = lease("first");
        Outbox.Lease second = lease("second");
        jdbc.pending = Arrays.asList(first, second);
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        assertEquals(2, outbox.claim().size());
        assertEquals(1, jdbc.updates);
        assertEquals(Arrays.asList("first", first.token, "second", second.token, 31000L, "first", "second"),
                Arrays.asList(jdbc.lastArguments));
        org.junit.Assert.assertTrue(jdbc.lastSql.contains("attempt_count=attempt_count+1"));
        assertEquals(1, transactions.committed);
    }

    private static Outbox.Lease lease(String id) {
        EventEnvelope event = new EventEnvelope();
        event.eventId = id;
        return new Outbox.Lease(event, 0, 1);
    }

    @Test
    public void confirmsPreviousBatchAndLeasesNextBatchWithOneCommit() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.pending = Collections.singletonList(lease("next"));
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        assertEquals(1, outbox.claimAfterAcknowledging(Collections.singletonList(lease("delivered"))).size());
        assertEquals(2, jdbc.updates);
        assertEquals(1, transactions.begun);
        assertEquals(1, transactions.committed);
        assertEquals(0, transactions.rolledBack);
    }

    @Test
    public void nextLeaseSelectionFailureAlsoRollsBackPreviousConfirmation() {
        TrackingTransactions transactions = new TrackingTransactions();
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.failSelection = true;
        Outbox outbox = new Outbox(jdbc, new TransactionTemplate(transactions), new ObjectMapper(), true);
        try {
            outbox.claimAfterAcknowledging(Collections.singletonList(lease("delivered")));
            fail("Failed next-lease selection must roll back the combined transaction");
        } catch (DataAccessResourceFailureException expected) {
            assertEquals(1, jdbc.updates);
            assertEquals(0, transactions.committed);
            assertEquals(1, transactions.rolledBack);
        }
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        int updates;
        int clockReads;
        int failOn;
        boolean failSelection;
        String lastSql;
        Object[] lastArguments;
        Object[] resultArguments;
        java.util.List<Outbox.Lease> pending = Collections.emptyList();
        final java.util.List<String> queriedStates = new java.util.ArrayList<>();

        @Override
        @SuppressWarnings("unchecked")
        public <T> java.util.List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            if (failSelection) {
                throw new DataAccessResourceFailureException("Injected lease query failure");
            }
            queriedStates.add((String) args[0]);
            return "PENDING".equals(args[0]) ? (java.util.List<T>) pending : Collections.emptyList();
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType) {
            clockReads++;
            return requiredType.cast(1000L);
        }

        @Override
        public int update(String sql, Object... args) {
            if(sql.startsWith("INSERT INTO event_result_check")) resultArguments=args;
            else {lastSql = sql;lastArguments = args;}
            if (++updates == failOn) {
                throw new DataAccessResourceFailureException("Injected acknowledgement failure");
            }
            return 1;
        }
    }

    private static final class TrackingTransactions implements PlatformTransactionManager {
        int begun;
        int committed;
        int rolledBack;
        int lastIsolation;
        int lastPropagation;

        public TransactionStatus getTransaction(TransactionDefinition definition) {
            begun++;
            lastIsolation = definition.getIsolationLevel();
            lastPropagation = definition.getPropagationBehavior();
            return new SimpleTransactionStatus();
        }

        public void commit(TransactionStatus status) { committed++; }
        public void rollback(TransactionStatus status) { rolledBack++; }
    }
}
