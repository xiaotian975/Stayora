package com.stayora.reserve.booking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
class RoomReconciler {
    private static final Logger LOG = LoggerFactory.getLogger(RoomReconciler.class);
    private static final String NOW = "UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BookingHold holds;
    private final RoomGate gate;
    private final OrderLocation locations;

    RoomReconciler(JdbcTemplate jdbc, TransactionTemplate tx, BookingHold holds, RoomGate gate, OrderLocation locations) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.holds = holds;
        this.gate = gate;
        this.locations = locations;
    }

    int run(String batch) {
        List<Long> due = jdbc.queryForList("SELECT id FROM room_occupancy WHERE order_id IS NOT NULL "
                        + "AND end_ms>" + NOW + " AND reconcile_after_ms<=" + NOW
                        + " ORDER BY reconcile_after_ms,id LIMIT 100", Long.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int checked = 0;
        for (Long id : due) {
            if (System.nanoTime() >= deadline) {
                break;
            }
            try {
                tx.executeWithoutResult(status -> reconcile(id, batch));
            } catch (RuntimeException failure) {
                LOG.warn("Room reconcile deferred occupancyId={} batchId={}", id, batch, failure);
                result(id, batch, "RETRY", true);
            }
            checked++;
        }
        return checked;
    }

    private void reconcile(long id, String batch) {
        String namespace = gate.lockRunningNamespace();
        if (namespace == null) {
            return;
        }
        Long orderId = jdbc.queryForObject("SELECT order_id FROM room_occupancy WHERE id=?", Long.class, id);
        String table = locations.lockId(orderId);
        Map<String, Object> order = jdbc.queryForMap(
                "SELECT room_id,booking_request_id FROM " + table + " WHERE id=? FOR UPDATE", orderId);
        jdbc.queryForObject("SELECT room_id FROM room_guard WHERE room_id=? FOR UPDATE",
                Long.class, order.get("room_id"));
        Map<String, Object> occupancy = jdbc.queryForMap(
                "SELECT active,attempt_token FROM room_occupancy WHERE id=? FOR UPDATE", id);
        BookingState state = jdbc.queryForObject("SELECT * FROM booking_request WHERE id=?",
                (row, i) -> new BookingState(row), order.get("booking_request_id"));
        if (state == null || state.attemptToken == null || !state.attemptToken.equals(occupancy.get("attempt_token"))) {
            result(id, batch, "TOKEN_MISMATCH", true);
            return;
        }
        boolean active = Boolean.TRUE.equals(occupancy.get("active"))
                || (occupancy.get("active") instanceof Number && ((Number) occupancy.get("active")).intValue() != 0);
        String outcome = active ? holds.rebuild(state, namespace, false) : holds.release(state) ? "RELEASED" : "RETRY";
        boolean failed = !"RESTORED".equals(outcome) && !"UNCHANGED".equals(outcome) && !"RELEASED".equals(outcome);
        result(id, batch, outcome, failed);
    }

    private void result(long id, String batch, String outcome, boolean failed) {
        jdbc.update("UPDATE room_occupancy SET reconcile_after_ms=" + NOW + "+? WHERE id=?",
                failed ? 15000 : 30000, id);
        jdbc.update("INSERT INTO room_reconcile_result(occupancy_id,batch_id,result,checked_ms,failures) VALUES(?,?,?," + NOW + ",?) "
                        + "ON DUPLICATE KEY UPDATE batch_id=VALUES(batch_id),result=VALUES(result),checked_ms=VALUES(checked_ms),"
                        + "failures=IF(VALUES(failures)=0,0,failures+1)",
                id, batch, outcome, failed ? 1 : 0);
        if (failed && jdbc.queryForObject("SELECT failures FROM room_reconcile_result WHERE occupancy_id=?", Integer.class, id) == 8) {
            LOG.error("Room reconcile repeatedly failed occupancyId={} batchId={} result={}", id, batch, outcome);
        }
    }
}
