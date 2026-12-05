package com.stayora.reserve.booking;

import java.util.List;
import java.util.Collections;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@Service
class OrderArchive {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrderLocation locations;
    private final boolean enabled;

    OrderArchive(JdbcTemplate jdbc, TransactionTemplate tx, OrderLocation locations,
                 @Value("${STAYORA_ARCHIVE_ENABLED:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.locations = locations;
        this.enabled = enabled;
    }

    int run() {
        if (!enabled) {
            return 0;
        }
        long cutoff = jdbc.queryForObject(
                "SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)-7776000000", Long.class);
        long deadline = System.nanoTime() + 2000000000L;
        int total = 0;
        for (int page = 0; page < 100 && System.nanoTime() < deadline; page++) {
            int count = batch(cutoff);
            total += count;
            if (count == 0) break;
        }
        return total;
    }

    private int batch(long cutoff) {
        return tx.execute(status -> {
            List<Long> candidates = jdbc.queryForList("SELECT o.id FROM orders o WHERE o.status IN "
                            + "('CANCELLED','CLOSED_TIMEOUT','COMPLETED') AND o.terminal_ms>0 AND o.terminal_ms<? "
                            + "AND o.checkout_ms<? AND o.refund_status IN ('NONE','REFUNDED') "
                            + "AND o.settlement_status IN ('NONE','SETTLED') "
                            + "AND (o.status<>'COMPLETED' OR o.settlement_status='SETTLED') "
                            + "AND NOT EXISTS(SELECT 1 FROM room_occupancy r WHERE r.order_id=o.id AND r.active=TRUE) "
                            + "AND NOT EXISTS(SELECT 1 FROM order_effect e WHERE e.order_id=o.id AND e.done=FALSE) "
                            + "AND NOT EXISTS(SELECT 1 FROM booking_request b WHERE b.id=o.booking_request_id AND b.release_pending=TRUE) "
                            + "AND NOT EXISTS(SELECT 1 FROM outbox_event e WHERE e.aggregate_id=o.order_no AND e.status<>'SENT') "
                            + "ORDER BY o.id LIMIT 50",
                    Long.class, cutoff, cutoff);
            int archived = 0;
            for (Long id : candidates) {
                if (!"orders".equals(locations.lockId(id))) {
                    continue;
                }
                jdbc.queryForObject("SELECT id FROM orders WHERE id=? FOR UPDATE", Long.class, id);
                int copied = jdbc.update("INSERT INTO orders_history SELECT o.* FROM orders o "
                        + "WHERE o.id=? AND o.status IN ('CANCELLED','CLOSED_TIMEOUT','COMPLETED') "
                        + "AND o.terminal_ms>0 AND o.terminal_ms<? AND o.checkout_ms<? "
                        + "AND o.refund_status IN ('NONE','REFUNDED') "
                        + "AND o.settlement_status IN ('NONE','SETTLED') "
                        + "AND (o.status<>'COMPLETED' OR o.settlement_status='SETTLED') "
                        + "AND NOT EXISTS(SELECT 1 FROM room_occupancy r WHERE r.order_id=o.id AND r.active=TRUE) "
                        + "AND NOT EXISTS(SELECT 1 FROM order_effect e WHERE e.order_id=o.id AND e.done=FALSE) "
                        + "AND NOT EXISTS(SELECT 1 FROM booking_request b WHERE b.id=o.booking_request_id AND b.release_pending=TRUE) "
                        + "AND NOT EXISTS(SELECT 1 FROM outbox_event e WHERE e.aggregate_id=o.order_no AND e.status<>'SENT')",
                        id, cutoff, cutoff);
                if (copied == 0) {
                    continue;
                }
                if (jdbc.update("DELETE FROM orders WHERE id=? AND EXISTS "
                        + "(SELECT 1 FROM orders_history h WHERE h.id=orders.id AND h.order_no=orders.order_no)", id) != 1) {
                    throw new IllegalStateException("Archive copy verification failed");
                }
                jdbc.update("UPDATE order_identity SET archived=TRUE WHERE id=?", id);
                archived++;
            }
            return archived;
        });
    }
}

@RestController
class OrderArchiveController {
    private final OrderArchive archive;

    OrderArchiveController(OrderArchive archive) {
        this.archive = archive;
    }

    @PostMapping("/operator/orders/archive")
    public Map<String, Integer> archive() {
        return Collections.singletonMap("archived", archive.run());
    }
}
