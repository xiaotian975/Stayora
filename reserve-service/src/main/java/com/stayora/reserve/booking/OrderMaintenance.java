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
    private final OrderFundsAudit funds;

    OrderMaintenance(JdbcTemplate jdbc, OrderLifecycle orders, OrderEffects effects, RoomReconciler rooms, OrderArchive archive, OrderFundsAudit funds) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.effects = effects;
        this.rooms = rooms;
        this.archive = archive;
        this.funds = funds;
    }

    Map<String, Integer> run(String batchId) {
        long cutoff=jdbc.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000",Long.class);
        final int[] closed={0};
        com.stayora.common.BatchDrain.run(5000, () -> jdbc.queryForList("SELECT order_no FROM orders WHERE status='PENDING_PAYMENT' "
                        + "AND expires_ms<=? AND close_check_after_ms<=? ORDER BY close_check_after_ms,expires_ms,id LIMIT 100",String.class,cutoff,cutoff), number -> {
            try {
                if (orders.closeIfDue(number)) {
                    closed[0]++;
                }
            } catch (RuntimeException failure) {
                LOG.warn("Auto-close deferred orderNo={}", number, failure);
                jdbc.update("UPDATE orders SET close_check_after_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+30000 "
                        + "WHERE order_no=? AND status='PENDING_PAYMENT'", number);
            }
        });
        int coupons=0;
        long deadline=System.nanoTime()+1000000000L;
        for(int page=0;page<100 && System.nanoTime()<deadline;page++) {
            int count=jdbc.update("UPDATE user_coupon SET status='EXPIRED' WHERE status='AVAILABLE' AND expires_ms<=? ORDER BY expires_ms,id LIMIT 100",cutoff);
            coupons+=count; if(count<100) break;
        }
        Map<String, Integer> results = new LinkedHashMap<>();
        results.put("closed", closed[0]);
        results.put("expiredCoupons", coupons);
        results.put("fundsChecks", funds.run(batchId));
        results.put("effects", effects.deliverReady());
        results.put("roomChecks", rooms.run(batchId));
        results.put("archived", archive.run());
        return results;
    }

    boolean received(String trade) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM order_capture_receipt WHERE trade_no=?", Long.class, trade) > 0;
    }
}
