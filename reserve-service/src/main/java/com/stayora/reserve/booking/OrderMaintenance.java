package com.stayora.reserve.booking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
class OrderMaintenance {
    private static final Logger LOG = LoggerFactory.getLogger(OrderMaintenance.class);
    private final JdbcTemplate jdbc;
    private final OrderLifecycle orders;
    private final OrderEffects effects;
    private final RoomReconciler rooms;
    private final OrderArchive archive;

    OrderMaintenance(JdbcTemplate jdbc, OrderLifecycle orders, OrderEffects effects, RoomReconciler rooms, OrderArchive archive) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.effects = effects;
        this.rooms = rooms;
        this.archive = archive;
    }

    Map<String, Integer> run(String batchId) {
        List<String> due = jdbc.queryForList("SELECT order_no FROM orders WHERE status='PENDING_PAYMENT' "
                        + "AND expires_ms<=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 "
                        + "AND close_check_after_ms<=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 "
                        + "ORDER BY close_check_after_ms,expires_ms,id LIMIT 100", String.class);
        int closed = 0;
        for (String number : due) {
            try {
                if (orders.closeIfDue(number)) {
                    closed++;
                }
            } catch (RuntimeException failure) {
                LOG.warn("Auto-close deferred orderNo={}", number, failure);
                jdbc.update("UPDATE orders SET close_check_after_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+30000 "
                        + "WHERE order_no=? AND status='PENDING_PAYMENT'", number);
            }
        }
        int coupons = jdbc.update("UPDATE user_coupon SET status='EXPIRED' WHERE status='AVAILABLE' "
                + "AND expires_ms<=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 ORDER BY expires_ms,id LIMIT 100");
        Map<String, Integer> results = new LinkedHashMap<>();
        results.put("closed", closed);
        results.put("expiredCoupons", coupons);
        results.put("effects", effects.deliverReady());
        results.put("roomChecks", rooms.run(batchId));
        results.put("archived", archive.run());
        return results;
    }

    boolean received(String trade) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM order_capture_receipt WHERE trade_no=?", Long.class, trade) > 0;
    }
}
