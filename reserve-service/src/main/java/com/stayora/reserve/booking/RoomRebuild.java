package com.stayora.reserve.booking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
class RoomRebuild {
    private static final Logger LOG = LoggerFactory.getLogger(RoomRebuild.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BookingHold holds;

    RoomRebuild(JdbcTemplate jdbc, TransactionTemplate tx, BookingHold holds) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.holds = holds;
    }

    Map<String, Object> rebuild() {
        String batch = UUID.randomUUID().toString();
        jdbc.update("UPDATE room_maintenance SET state='REBUILDING',rebuild_batch=? WHERE id=1", batch);
        long cutoff = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000", Long.class);
        try {
            int written = restore(batch, cutoff, false);
            int verified = restore(batch, cutoff, true);
            if (written != verified || jdbc.update("UPDATE room_maintenance SET state='RUNNING',"
                    + "active_namespace=?,rebuild_batch=NULL WHERE id=1 AND state='REBUILDING' AND rebuild_batch=?",
                    batch, batch) != 1) {
                throw new IllegalStateException("Room rebuild fence or count changed");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("batchId", batch);
            result.put("occupancies", verified);
            return result;
        } catch (RuntimeException failure) {
            LOG.error("Room namespace rebuild interrupted batchId={}", batch, failure);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_REBUILD_INTERRUPTED", failure);
        }
    }

    private int restore(String batch, long cutoff, boolean verify) {
        long cursor = 0;
        int checked = 0;
        while (true) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM room_occupancy WHERE id>? AND active=TRUE "
                    + "AND order_id IS NOT NULL AND end_ms>? ORDER BY id LIMIT 100", Long.class, cursor, cutoff);
            if (ids.isEmpty()) {
                return checked;
            }
            for (long id : ids) {
                tx.executeWithoutResult(status -> check(id, batch, verify));
                checked++;
                cursor = id;
            }
        }
    }

    private void check(long id, String batch, boolean verify) {
        String current = jdbc.queryForObject(
                "SELECT rebuild_batch FROM room_maintenance WHERE id=1 AND state='REBUILDING' FOR SHARE", String.class);
        if (!batch.equals(current)) {
            throw new IllegalStateException("Room rebuild superseded");
        }
        BookingState state = jdbc.queryForObject("SELECT b.* FROM room_occupancy r "
                        + "JOIN orders o ON o.id=r.order_id JOIN booking_request b ON b.id=o.booking_request_id "
                        + "WHERE r.id=? AND r.attempt_token=b.attempt_token", (row, index) -> new BookingState(row), id);
        String outcome = holds.rebuild(state, batch, verify);
        if (verify ? !"VERIFIED".equals(outcome) : !"RESTORED".equals(outcome) && !"UNCHANGED".equals(outcome)) {
            throw new IllegalStateException("Room rebuild occupancy=" + id + " result=" + outcome);
        }
    }
}
