package com.stayora.reserve.booking;

import com.stayora.common.payment.PaymentPeer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class OrderEffects {
    private static final Logger LOG = LoggerFactory.getLogger(OrderEffects.class);
    private final JdbcTemplate jdbc;
    private final BookingHold holds;
    private final RestTemplate pay;
    private final PaymentPeer peer;
    private final TransactionTemplate tx;
    private final OrderLifecycle lifecycle;
    private final OrderLocation locations;

    public OrderEffects(JdbcTemplate jdbc, BookingHold holds, RestTemplateBuilder builder, TransactionTemplate tx,
                        OrderLifecycle lifecycle, OrderLocation locations,
                        @Value("${STAYORA_PAY_URL:http://127.0.0.1:18184}") String url,
                        @Value("${STAYORA_PAYMENT_SECRET:}") String key) {
        this.jdbc = jdbc;
        this.holds = holds;
        this.pay = builder.rootUri(url).setConnectTimeout(Duration.ofSeconds(2))
                .setReadTimeout(Duration.ofSeconds(5)).build();
        this.peer = new PaymentPeer(key);
        this.tx = tx;
        this.lifecycle = lifecycle;
        this.locations = locations;
    }

    public void deliver(String orderNo) {
        List<Effect> pending = jdbc.query("SELECT e.id,e.order_id,e.effect_type,e.trade_no,o.booking_request_id "
                        + "FROM order_effect e JOIN order_record o ON o.id=e.order_id "
                        + "WHERE o.order_no=? AND e.done=FALSE ORDER BY e.id LIMIT 100",
                (row, i) -> new Effect(row.getLong("id"), row.getLong("order_id"), row.getString("effect_type"),
                        row.getString("trade_no"), row.getLong("booking_request_id")), orderNo);
        for (Effect effect : pending) {
            execute(orderNo, effect);
            tx.executeWithoutResult(status -> acknowledge(effect));
        }
    }

    int deliverReady() {
        long cutoff=jdbc.queryForObject("SELECT UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000",Long.class);
        final int[] completed={0};
        com.stayora.common.BatchDrain.run(12000, () -> jdbc.query("SELECT e.id,e.order_id,e.effect_type,e.trade_no,e.attempts,o.booking_request_id,o.order_no "
                        + "FROM order_effect e JOIN order_record o ON o.id=e.order_id WHERE e.done=FALSE "
                        + "AND e.next_attempt_ms<=? "
                        + "ORDER BY e.next_attempt_ms,e.id LIMIT 30",
                (row, i) -> new Effect(row.getLong("id"), row.getLong("order_id"), row.getString("effect_type"),
                        row.getString("trade_no"), row.getLong("booking_request_id"),
                        row.getString("order_no"), row.getInt("attempts")),cutoff), effect -> {
            // Lease each command before external I/O, so concurrent owners work on different commands.
            if(jdbc.update("UPDATE order_effect SET next_attempt_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+30000,"
                    +"attempts=attempts+1 WHERE id=? AND done=FALSE AND attempts=? AND next_attempt_ms<=?",
                    effect.id,effect.attempts,cutoff)!=1)return;
            try {
                execute(effect.orderNo, effect);
                tx.executeWithoutResult(status -> acknowledge(effect));
                completed[0]++;
            } catch (RuntimeException failure) {
                String reason = failure.toString();
                jdbc.update("UPDATE order_effect SET next_attempt_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000+?,"
                                + "last_error=? WHERE done=FALSE AND id=? AND attempts=?",
                        Math.min(60000, 1000L << Math.min(effect.attempts, 6)),
                        reason.substring(0, Math.min(480, reason.length())), effect.id, effect.attempts+1);
                if (effect.attempts == 7) {
                    LOG.error("Order effect repeatedly failed orderNo={} effectId={}", effect.orderNo, effect.id, failure);
                }
            }
        });
        return completed[0];
    }

    private void execute(String orderNo, Effect effect) {
        try {
            String route = "/internal/payments/orders/{no}";
            switch (effect.type) {
                case "RELEASE_ROOM":
                    BookingState request = jdbc.queryForObject("SELECT * FROM booking_request WHERE id=?",
                            (row, i) -> new BookingState(row), effect.bookingRequestId);
                    if (!holds.release(request)) {
                        throw unavailable(null);
                    }
                    break;
                case "CLOSE_PAYMENT":
                    pay.postForLocation(route + "/close", new HttpEntity<>(peer.headers()), orderNo);
                    break;
                case "REFUND":
                    pay.postForLocation(route + "/refund/{trade}", new HttpEntity<>(peer.headers()), orderNo, effect.trade);
                    break;
                case "SETTLE":
                    if(jdbc.queryForObject("SELECT COUNT(*) FROM order_funds_audit WHERE order_id=? AND status='REVIEW_REQUIRED'",Long.class,effect.orderId)>0)
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"FUNDS_REVIEW_REQUIRED");
                    pay.postForLocation(route + "/settle/{trade}", new HttpEntity<>(peer.headers()), orderNo, effect.trade);
                    break;
                default:
                    throw new IllegalStateException("Unknown order effect " + effect.type);
            }
        } catch (RestClientException failure) {
            throw unavailable(failure);
        }
    }

    private void acknowledge(Effect effect) {
        String table = locations.lockId(effect.orderId);
        jdbc.queryForObject("SELECT id FROM " + table + " WHERE id=? FOR UPDATE", Long.class, effect.orderId);
        if (jdbc.update("UPDATE order_effect SET done=TRUE,last_error=NULL WHERE id=? AND done=FALSE", effect.id) == 0) {
            return;
        }
        if ("REFUND".equals(effect.type)) {
            jdbc.update("UPDATE " + table + " SET refund_status=IF(EXISTS(SELECT 1 FROM order_effect "
                    + "WHERE order_id=? AND effect_type='REFUND' AND done=FALSE),'PENDING','REFUNDED') WHERE id=?",
                    effect.orderId, effect.orderId);
        } else if ("SETTLE".equals(effect.type)) {
            jdbc.update("UPDATE " + table + " SET settlement_status='SETTLED' WHERE id=?", effect.orderId);
        } else if ("RELEASE_ROOM".equals(effect.type)) {
            lifecycle.publishRoomReleased(effect.orderId);
        }
    }

    private static ResponseStatusException unavailable(Throwable cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "EFFECT_PENDING_RETRY", cause);
    }

    private static final class Effect {
        final long id;
        final long orderId;
        final String type;
        final String trade;
        final long bookingRequestId;
        final String orderNo;
        final int attempts;

        Effect(long id, long orderId, String type, String trade, long bookingRequestId) {
            this(id, orderId, type, trade, bookingRequestId, null, 0);
        }

        Effect(long id, long orderId, String type, String trade, long bookingRequestId, String orderNo, int attempts) {
            this.id = id;
            this.orderId = orderId;
            this.type = type;
            this.trade = trade;
            this.bookingRequestId = bookingRequestId;
            this.orderNo = orderNo;
            this.attempts = attempts;
        }
    }
}
