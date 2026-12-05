package com.stayora.pay;

import com.stayora.common.payment.PaymentContract.Capture;
import com.stayora.common.payment.PaymentContract.Order;
import com.stayora.common.messaging.Outbox;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

@Repository
public class PaymentStore {
    private final JdbcTemplate jdbc;
    private final Outbox outbox;

    public PaymentStore(JdbcTemplate jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Transactional
    public PaymentView create(Order order) {
        if ("PENDING_PAYMENT".equals(order.status) && order.expiresMs > now()) {
            jdbc.update("INSERT INTO payment_order(order_no,payment_no,user_id,amount_minor,currency,expires_ms,status) "
                            + "VALUES(?,?,?,?,?,?,'OPEN') ON DUPLICATE KEY UPDATE order_no=order_no",
                    order.orderNo, id(), order.userId, order.amountMinor, order.currency, order.expiresMs);
        }
        PaymentView payment = lock(order.orderNo);
        if (payment == null || payment.paymentNo == null) {
            throw conflict("ORDER_NOT_PAYABLE");
        }
        if (payment.userId != order.userId || payment.amountMinor != order.amountMinor
                || !payment.currency.equals(order.currency)) {
            throw conflict("PAYMENT_SNAPSHOT_MISMATCH");
        }
        return payment;
    }

    @Transactional
    public void close(String orderNo) {
        jdbc.update("INSERT INTO payment_order(order_no,status) VALUES(?,'CLOSED') "
                + "ON DUPLICATE KEY UPDATE status='CLOSED'", orderNo);
    }

    @Transactional
    public Capture charge(String orderNo, boolean extra) {
        PaymentView payment = requirePayment(orderNo);
        Capture previous = first(jdbc.query("SELECT * FROM provider_charge WHERE normal_payment_no=?",
                PaymentStore::capture, payment.paymentNo));
        if (!extra && previous != null) {
            return previous;
        }
        long now = now();
        if (extra ? previous == null : (!"OPEN".equals(payment.status) || now >= payment.expiresMs)) {
            throw conflict("PAYMENT_NOT_CHARGEABLE");
        }
        String trade = id();
        jdbc.update("INSERT INTO provider_charge(trade_no,normal_payment_no,order_no,amount_minor,currency,captured_ms) "
                + "VALUES(?,?,?,?,?,?)", trade, extra ? null : payment.paymentNo, orderNo, payment.amountMinor,
                payment.currency, now);
        return providerTrade(trade);
    }

    public Capture providerTrade(String tradeNo) {
        Capture capture = first(jdbc.query("SELECT * FROM provider_charge WHERE trade_no=?", PaymentStore::capture, tradeNo));
        if (capture == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "TRADE_NOT_FOUND");
        }
        return capture;
    }

    @Transactional
    public void record(Capture notice) {
        PaymentView payment = requirePayment(notice.orderNo);
        if (payment.amountMinor != notice.amountMinor || !payment.currency.equals(notice.currency)) {
            throw conflict("PAYMENT_SNAPSHOT_MISMATCH");
        }
        if ("FAILED".equals(notice.outcome)) {
            return;
        }
        Capture actual = providerTrade(notice.tradeNo);
        if (!actual.signedText().equals(notice.signedText())) {
            throw conflict("PROVIDER_TRADE_MISMATCH");
        }
        ensureCaptureEvent(notice);
        jdbc.update("UPDATE payment_order SET status='CAPTURED' WHERE order_no=? AND status='OPEN'", notice.orderNo);
    }

    private void ensureCaptureEvent(Capture notice) {
        if (!exists("SELECT COUNT(*) FROM payment_capture WHERE trade_no=?", notice.tradeNo)) {
            jdbc.update("INSERT INTO payment_capture(trade_no,order_no,recorded_ms) VALUES(?,?,?)",
                    notice.tradeNo, notice.orderNo, now());
        }
        String published = jdbc.queryForObject("SELECT outbox_event_id FROM payment_capture WHERE trade_no=?",
                String.class, notice.tradeNo);
        if (published == null) {
            String eventId = outbox.append("PAYMENT_CAPTURED", notice.orderNo, notice, 0);
            if (eventId != null) {
                jdbc.update("UPDATE payment_capture SET outbox_event_id=? WHERE trade_no=?", eventId, notice.tradeNo);
            }
        }
    }

    @Transactional
    public String refund(String orderNo, String trade) {
        requirePayment(orderNo);
        Capture capture = requireCapture(orderNo, trade);
        if (exists("SELECT COUNT(*) FROM payment_settlement WHERE trade_no=?", trade)) {
            throw conflict("CAPTURE_ALREADY_SETTLED");
        }
        boolean first = !exists("SELECT COUNT(*) FROM payment_refund WHERE trade_no=?", trade);
        jdbc.update("INSERT INTO payment_refund(refund_no,trade_no,amount_minor,currency,refunded_ms) VALUES(?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE trade_no=trade_no", id(), trade, capture.amountMinor, capture.currency, now());
        if (first) {
            outbox.append("REFUND_SUCCEEDED", orderNo, capture, 0);
        }
        return jdbc.queryForObject("SELECT refund_no FROM payment_refund WHERE trade_no=?", String.class, trade);
    }

    @Transactional
    public String settle(String orderNo, String trade) {
        PaymentView payment = requirePayment(orderNo);
        Capture capture = requireCapture(orderNo, trade);
        if (capture.amountMinor != payment.amountMinor || !capture.currency.equals(payment.currency)
                || exists("SELECT COUNT(*) FROM payment_refund WHERE trade_no=?", trade)) {
            throw conflict("CAPTURE_NOT_SETTLEABLE");
        }
        List<String> prior = jdbc.queryForList("SELECT trade_no FROM payment_settlement WHERE order_no=?", String.class, orderNo);
        if (!prior.isEmpty() && !trade.equals(prior.get(0))) {
            throw conflict("ORDER_ALREADY_SETTLED");
        }
        jdbc.update("INSERT INTO payment_settlement(order_no,settlement_no,trade_no,amount_minor,currency,settled_ms) "
                + "VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE order_no=order_no",
                orderNo, id(), trade, capture.amountMinor, capture.currency, now());
        return jdbc.queryForObject("SELECT settlement_no FROM payment_settlement WHERE order_no=?", String.class, orderNo);
    }

    public PaymentView view(String orderNo, long userId) {
        PaymentView payment = first(jdbc.query("SELECT * FROM payment_order WHERE order_no=? AND user_id=?",
                (row, index) -> new PaymentView(row), orderNo, userId));
        if (payment == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return payment;
    }

    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public boolean eventResult(String type,String order,String trade) {
        if("ORDER_CLOSED".equals(type)||"ORDER_CANCELLED".equals(type))
            return exists("SELECT COUNT(*) FROM payment_order WHERE order_no=? AND status='CLOSED'",order);
        if("ORDER_COMPLETED".equals(type))
            return jdbc.queryForObject("SELECT COUNT(*) FROM payment_settlement WHERE order_no=? AND trade_no=?",Long.class,order,trade)>0;
        return jdbc.queryForObject("SELECT COUNT(*) FROM payment_refund WHERE trade_no=?",Long.class,trade)>0;
    }

    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public java.util.Map<String,Object> verifyFunds(String number,String trade,long amount,String currency) {
        Long count=jdbc.queryForObject("SELECT COUNT(*) FROM payment_order p JOIN provider_charge c ON c.order_no=p.order_no "
                        + "JOIN payment_capture r ON r.trade_no=c.trade_no AND r.order_no=p.order_no "
                        + "WHERE p.order_no=? AND c.trade_no=? AND p.amount_minor=? AND c.amount_minor=? "
                        + "AND p.currency=? AND c.currency=? AND p.status='CAPTURED'",Long.class,number,trade,amount,amount,currency,currency);
        java.util.Map<String,Object> result=new java.util.LinkedHashMap<>();
        result.put("verified",count!=null&&count==1);
        result.put("reason",count!=null&&count==1?"MATCHED":"MISSING_OR_MISMATCHED_PAYMENT_EVIDENCE");
        return result;
    }

    private Capture requireCapture(String orderNo, String trade) {
        List<Capture> rows = jdbc.query("SELECT p.* FROM payment_capture c JOIN provider_charge p ON p.trade_no=c.trade_no "
                        + "WHERE c.order_no=? AND c.trade_no=?", PaymentStore::capture, orderNo, trade);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "CAPTURE_NOT_FOUND");
        }
        return rows.get(0);
    }

    private PaymentView requirePayment(String orderNo) {
        PaymentView payment = lock(orderNo);
        if (payment == null || payment.paymentNo == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND");
        }
        return payment;
    }

    private PaymentView lock(String orderNo) {
        return first(jdbc.query("SELECT * FROM payment_order WHERE order_no=? FOR UPDATE",
                (row, index) -> new PaymentView(row), orderNo));
    }

    private long now() {
        return jdbc.queryForObject("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)", Long.class);
    }

    private boolean exists(String sql, String value) {
        return jdbc.queryForObject(sql, Long.class, value) > 0;
    }

    private static Capture capture(ResultSet row, int index) throws SQLException {
        Capture result = new Capture();
        result.orderNo = row.getString("order_no");
        result.tradeNo = row.getString("trade_no");
        result.amountMinor = row.getLong("amount_minor");
        result.currency = row.getString("currency");
        result.capturedMs = row.getLong("captured_ms");
        result.outcome = "CAPTURED";
        return result;
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }

    public static final class PaymentView {
        public final String orderNo;
        public final String paymentNo;
        public final long userId;
        public final long amountMinor;
        public final String currency;
        public final long expiresMs;
        public final String status;

        PaymentView(ResultSet row) throws SQLException {
            orderNo = row.getString("order_no");
            paymentNo = row.getString("payment_no");
            userId = row.getLong("user_id");
            amountMinor = row.getLong("amount_minor");
            currency = row.getString("currency");
            expiresMs = row.getLong("expires_ms");
            status = row.getString("status");
        }
    }
}
