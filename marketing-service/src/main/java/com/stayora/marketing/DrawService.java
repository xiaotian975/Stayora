package com.stayora.marketing;

import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import redis.clients.jedis.exceptions.JedisException;

@Service
class DrawService {
    private static final Logger LOG = LoggerFactory.getLogger(DrawService.class);
    private static final long ACTIVITY = 1L;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PrizeStock stock;
    private final Random random;
    private final int chance;
    private final boolean enabled;

    DrawService(JdbcTemplate jdbc, TransactionTemplate tx, PrizeStock stock,
                @Value("${STAYORA_DRAW_CHANCE_PERCENT:25}") int chance,
                @Value("${STAYORA_DRAW_SEED:}") String seed,
                @Value("${STAYORA_MQ_ENABLED:false}") boolean enabled) {
        if (chance < 0 || chance > 100) {
            throw new IllegalArgumentException("Invalid prize probability");
        }
        this.jdbc = jdbc;
        this.tx = tx;
        this.stock = stock;
        this.chance = chance;
        this.random = seed.isEmpty() ? new java.security.SecureRandom() : new Random(Long.parseLong(seed));
        this.enabled = enabled;
    }

    DrawView draw(String number, long user) {
        String token = tx.execute(status -> {
            // Take the activity lock first, including for the foreign key check at insert.
            activity();
            Order order = lockedOrder(number);
            requireOwner(order, user);
            if (attempt(number) != null) {
                return null;
            }
            if (!"PAID".equals(order.status)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "DRAW_NOT_ELIGIBLE");
            }
            String newToken = UUID.randomUUID().toString();
            jdbc.update("INSERT INTO draw_attempt(order_no,activity_id,token,candidate,result,next_attempt_ms) "
                            + "VALUES(?,?,?,?,'PROCESSING',UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+5000)",
                    number, ACTIVITY, newToken, random.nextInt(100) < chance);
            return newToken;
        });
        if (token != null) {
            try {
                finish(number);
            } catch (JedisException | org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException | ResponseStatusException failure) {
                if(failure instanceof ResponseStatusException && !((ResponseStatusException)failure).getStatus().is5xxServerError())throw (ResponseStatusException)failure;
                LOG.warn("Draw deferred order={} reason={}", number, failure.toString());
            }
        }
        return view(number, user);
    }

    boolean projectionAtLeast(String number,long user,long version) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM draw_order WHERE order_no=? AND user_id=? AND order_version>=?",Long.class,number,user,version)>0;
    }

    DrawView view(String number, long user) {
        List<DrawView> results = jdbc.query("SELECT o.order_no,o.user_id,o.status,a.result,p.prize_code "
                        + "FROM draw_order o LEFT JOIN draw_attempt a ON a.order_no=o.order_no AND a.activity_id=? "
                        + "LEFT JOIN draw_activity p ON p.id=a.activity_id WHERE o.order_no=? AND o.user_id=?",
                (row, i) -> {
                    String result = row.getString("result");
                    if (result == null) {
                        result = "PAID".equals(row.getString("status")) ? "ELIGIBLE" : "INELIGIBLE";
                    }
                    boolean won = "PENDING_REWARD".equals(result) || "ACTIVE".equals(result);
                    return new DrawView(row.getString("order_no"), result, won ? row.getString("prize_code") : null);
                }, ACTIVITY, number, user);
        if (results.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DRAW_ORDER_NOT_FOUND");
        }
        return results.get(0);
    }

    void applyOrderEvent(String number, long user, long version, String orderStatus) {
        // Order creation/payment only updates the per-order projection. Inventory transitions
        // retain activity-before-order locking, shared with draw(), finish() and rebuild().
        if ("CANCELLED".equals(orderStatus) || "COMPLETED".equals(orderStatus)) {
            activity();
        }
        jdbc.update("INSERT INTO draw_order(order_no,user_id,order_version,status) VALUES(?,?,0,?) "
                + "ON DUPLICATE KEY UPDATE order_no=order_no", number, user, orderStatus);
        Order current = lockedOrder(number);
        if (current.user != user) {
            throw new IllegalArgumentException("Draw order owner changed");
        }
        boolean terminal = "CANCELLED".equals(current.status) || "COMPLETED".equals(current.status);
        if (current.version >= version || (current.version > 0 && terminal)) {
            return;
        }
        jdbc.update("UPDATE draw_order SET order_version=?,status=? WHERE order_no=?", version, orderStatus, number);
        if ("COMPLETED".equals(orderStatus)) {
            setResult(number, "PENDING_REWARD", "ACTIVE");
            setResult(number, "PROCESSING", "INELIGIBLE");
        } else if ("CANCELLED".equals(orderStatus)) {
            if (setResult(number, "PENDING_REWARD", "REVOKED") == 1) {
                recordStock(number, "RETURNED", 1);
            }
            setResult(number, "PROCESSING", "INELIGIBLE");
        }
    }

    private void finish(String number) {
        tx.executeWithoutResult(status -> {
            Activity activity = activity();
            Order order = lockedOrder(number);
            Attempt attempt = attempt(number);
            if (attempt == null || !"PROCESSING".equals(attempt.result) || !"PAID".equals(order.status)) {
                return;
            }
            boolean won = attempt.candidate && stock.apply(ACTIVITY, activity.version, activity.available, attempt.token) == 1;
            if (won) {
                recordStock(number, "RESERVED", -1);
            }
            setResult(number, "PROCESSING", won ? "PENDING_REWARD" : "NOT_WON");
        });
    }

    @Scheduled(fixedDelayString = "${STAYORA_DRAW_RETRY_MS:5000}")
    void recover() {
        if (!enabled) {
            return;
        }
        long cutoff = jdbc.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000", Long.class);
        com.stayora.common.BatchDrain.run(2000, () -> jdbc.queryForList("SELECT order_no FROM draw_attempt WHERE result='PROCESSING' "
                + "AND next_attempt_ms<=? ORDER BY next_attempt_ms,order_no LIMIT 16", String.class, cutoff), number -> {
            try {
                finish(number);
                jdbc.update("UPDATE draw_attempt SET next_attempt_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+15000 "
                        + "WHERE order_no=? AND activity_id=? AND result='PROCESSING'", number, ACTIVITY);
            } catch (RuntimeException failure) {
                jdbc.update("UPDATE draw_attempt SET next_attempt_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+15000 "
                        + "WHERE order_no=? AND activity_id=? AND result='PROCESSING'", number, ACTIVITY);
                LOG.warn("Draw retry pending order={} reason={}", number, failure.toString());
            }
        });
    }

    @Scheduled(fixedDelayString = "${STAYORA_DRAW_RECONCILE_MS:30000}")
    void reconcile() {
        if (enabled) {
            try {
                rebuild();
            } catch (RuntimeException failure) {
                LOG.warn("Prize inventory reconciliation deferred: {}", failure.toString());
            }
        }
    }

    int rebuild() {
        return tx.execute(status -> {
            Activity activity = activity();
            int available = jdbc.queryForObject("SELECT a.initial_stock + COALESCE(SUM(l.delta),0) "
                            + "FROM draw_activity a LEFT JOIN prize_ledger l ON l.activity_id=a.id "
                            + "WHERE a.id=? GROUP BY a.id,a.initial_stock", Integer.class, ACTIVITY);
            if (available != activity.available) {
                throw new IllegalStateException("Prize stock does not match inventory ledger");
            }
            return (int) stock.apply(ACTIVITY, activity.version, available, "");
        });
    }

    private void recordStock(String number, String operation, int delta) {
        if (jdbc.update("UPDATE draw_activity SET available_stock=available_stock+?,stock_version=stock_version+1 "
                + "WHERE id=? AND available_stock+? BETWEEN 0 AND initial_stock", delta, ACTIVITY, delta) != 1) {
            throw new IllegalStateException("Prize inventory bounds violated");
        }
        jdbc.update("INSERT INTO prize_ledger(activity_id,order_no,operation,delta) VALUES(?,?,?,?)",
                ACTIVITY, number, operation, delta);
    }

    private int setResult(String number, String from, String to) {
        return jdbc.update("UPDATE draw_attempt SET result=? WHERE order_no=? AND activity_id=? AND result=?",
                to, number, ACTIVITY, from);
    }

    private Activity activity() {
        return jdbc.queryForObject("SELECT available_stock,stock_version FROM draw_activity WHERE id=? FOR UPDATE",
                (row, i) -> new Activity(row.getInt(1), row.getLong(2)), ACTIVITY);
    }

    private Order lockedOrder(String number) {
        List<Order> orders = jdbc.query("SELECT user_id,order_version,status FROM draw_order WHERE order_no=? FOR UPDATE",
                (row, i) -> new Order(row.getLong(1), row.getLong(2), row.getString(3)), number);
        return orders.isEmpty() ? null : orders.get(0);
    }

    private void requireOwner(Order order, long user) {
        if (order == null || order.user != user) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DRAW_ORDER_NOT_FOUND");
        }
    }

    private Attempt attempt(String number) {
        List<Attempt> rows = jdbc.query("SELECT token,candidate,result FROM draw_attempt WHERE order_no=? AND activity_id=?",
                (row, i) -> new Attempt(row.getString(1), row.getBoolean(2), row.getString(3)), number, ACTIVITY);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static final class Activity {
        final int available;
        final long version;
        Activity(int available, long version) { this.available = available; this.version = version; }
    }

    private static final class Order {
        final long user;
        final long version;
        final String status;
        Order(long user, long version, String status) { this.user = user; this.version = version; this.status = status; }
    }

    private static final class Attempt {
        final String token;
        final boolean candidate;
        final String result;
        Attempt(String token, boolean candidate, String result) {
            this.token = token;
            this.candidate = candidate;
            this.result = result;
        }
    }

    static final class DrawView {
        public final String orderNo;
        public final String result;
        public final String prizeCode;

        DrawView(String orderNo, String result, String prizeCode) {
            this.orderNo = orderNo;
            this.result = result;
            this.prizeCode = prizeCode;
        }
    }
}
