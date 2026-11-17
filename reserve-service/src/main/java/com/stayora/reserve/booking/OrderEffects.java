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

import java.time.Duration;
import java.util.List;

@Service
public class OrderEffects {
    private final JdbcTemplate jdbc;
    private final BookingHold holds;
    private final RestTemplate pay;
    private final PaymentPeer peer;
    private final TransactionTemplate tx;

    public OrderEffects(JdbcTemplate jdbc, BookingHold holds, RestTemplateBuilder builder, TransactionTemplate tx,
                        @Value("${STAYORA_PAY_URL:http://127.0.0.1:18184}") String url,
                        @Value("${STAYORA_PAYMENT_SECRET:}") String key) {
        this.jdbc = jdbc;
        this.holds = holds;
        this.pay = builder.rootUri(url).setConnectTimeout(Duration.ofSeconds(2))
                .setReadTimeout(Duration.ofSeconds(5)).build();
        this.peer = new PaymentPeer(key);
        this.tx = tx;
    }

    public void deliver(String orderNo) {
        List<Effect> pending = jdbc.query("SELECT e.id,e.order_id,e.effect_type,e.trade_no,o.booking_request_id "
                        + "FROM order_effect e JOIN orders o ON o.id=e.order_id "
                        + "WHERE o.order_no=? AND e.done=FALSE ORDER BY e.id",
                (row, i) -> new Effect(row.getLong("id"), row.getLong("order_id"), row.getString("effect_type"),
                        row.getString("trade_no"), row.getLong("booking_request_id")), orderNo);
        for (Effect effect : pending) {
            execute(orderNo, effect);
            tx.executeWithoutResult(status -> acknowledge(effect));
        }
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
        jdbc.queryForObject("SELECT id FROM orders WHERE id=? FOR UPDATE", Long.class, effect.orderId);
        jdbc.update("UPDATE order_effect SET done=TRUE WHERE id=?", effect.id);
        if ("REFUND".equals(effect.type)) {
            jdbc.update("UPDATE orders SET refund_status=IF(EXISTS(SELECT 1 FROM order_effect "
                    + "WHERE order_id=? AND effect_type='REFUND' AND done=FALSE),'PENDING','REFUNDED') WHERE id=?",
                    effect.orderId, effect.orderId);
        } else if ("SETTLE".equals(effect.type)) {
            jdbc.update("UPDATE orders SET settlement_status='SETTLED' WHERE id=?", effect.orderId);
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

        Effect(long id, long orderId, String type, String trade, long bookingRequestId) {
            this.id = id;
            this.orderId = orderId;
            this.type = type;
            this.trade = trade;
            this.bookingRequestId = bookingRequestId;
        }
    }
}
