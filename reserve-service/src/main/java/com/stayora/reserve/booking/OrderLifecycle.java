package com.stayora.reserve.booking;

import com.stayora.common.payment.PaymentContract.Capture;
import com.stayora.common.payment.PaymentContract.Order;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Service
public class OrderLifecycle {
    private final JdbcTemplate jdbc;
    private final BookingStore bookings;

    public OrderLifecycle(JdbcTemplate jdbc, BookingStore bookings) {
        this.jdbc = jdbc;
        this.bookings = bookings;
    }

    public Order snapshot(String number) {
        List<Order> rows = jdbc.query("SELECT order_no,user_id,payable_amount_minor,currency,expires_ms,status FROM orders WHERE order_no=?",
                (row, index) -> {
                    Order order = new Order();
                    order.orderNo = row.getString("order_no");
                    order.userId = row.getLong("user_id");
                    order.amountMinor = row.getLong("payable_amount_minor");
                    order.currency = row.getString("currency");
                    order.expiresMs = row.getLong("expires_ms");
                    order.status = row.getString("status");
                    return order;
                }, number);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
        }
        return rows.get(0);
    }

    @Transactional
    public String capture(Capture notice) {
        if (notice == null || !notice.valid() || !"CAPTURED".equals(notice.outcome)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_CAPTURE");
        }
        OrderRow order = lock(notice.orderNo);
        if (order.amountMinor != notice.amountMinor || !order.currency.equals(notice.currency)) {
            throw conflict("CAPTURE_SNAPSHOT_MISMATCH");
        }
        List<String> prior = jdbc.queryForList(
                "SELECT disposition FROM order_capture_receipt WHERE order_id=? AND trade_no=?",
                String.class, order.id, notice.tradeNo);
        if (!prior.isEmpty()) {
            return prior.get(0);
        }

        long now = bookings.now();
        boolean eligible = "PENDING_PAYMENT".equals(order.status) && now < order.expiresMs;
        String disposition = eligible ? "ACCEPTED" : "REFUND";
        jdbc.update("INSERT INTO order_capture_receipt(trade_no,order_id,disposition) VALUES(?,?,?)",
                notice.tradeNo, order.id, disposition);
        if (eligible) {
            redeemCoupon(order);
            jdbc.update("UPDATE orders SET status='PAID',payment_status='CAPTURED',paid_trade_no=? WHERE id=?",
                    notice.tradeNo, order.id);
        } else {
            if ("PENDING_PAYMENT".equals(order.status)) {
                terminate(order, "CLOSED_TIMEOUT", now);
            }
            enqueueRefund(order, notice.tradeNo);
        }
        return disposition;
    }

    @Transactional
    public BookingStore.OrderView cancel(String number, long userId) {
        OrderRow order = lock(number);
        if (order.userId != userId) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
        }
        if ("CANCELLED".equals(order.status) || "CLOSED_TIMEOUT".equals(order.status)) {
            return bookings.order(userId, number);
        }
        long now = bookings.now();
        if ("PENDING_PAYMENT".equals(order.status)) {
            terminate(order, now >= order.expiresMs ? "CLOSED_TIMEOUT" : "CANCELLED", now);
        } else if ("PAID".equals(order.status) && now < order.checkInMs) {
            terminate(order, "CANCELLED", now);
            enqueueRefund(order, order.paidTrade);
        } else {
            throw conflict("ORDER_NOT_CANCELLABLE");
        }
        return bookings.order(userId, number);
    }

    @Transactional
    public BookingStore.OrderView timeout(String number) {
        OrderRow order = lock(number);
        if ("PENDING_PAYMENT".equals(order.status)) {
            long now = bookings.now();
            if (now < order.expiresMs) {
                throw conflict("PAYMENT_WINDOW_OPEN");
            }
            terminate(order, "CLOSED_TIMEOUT", now);
        }
        return bookings.order(order.userId, number);
    }

    @Transactional
    public BookingStore.OrderView complete(String number) {
        OrderRow order = lock(number);
        if (!"COMPLETED".equals(order.status)) {
            if (!"PAID".equals(order.status) || bookings.now() < order.checkOutMs
                    || order.paidTrade == null) {
                throw conflict("ORDER_NOT_READY_FOR_CHECKOUT");
            }
            releaseOccupancy(order);
            jdbc.update("UPDATE orders SET status='COMPLETED',settlement_status='PENDING' WHERE id=?", order.id);
            event(order, "SETTLE", order.orderNo, order.paidTrade);
        }
        return bookings.order(order.userId, number);
    }

    private void terminate(OrderRow order, String status, long now) {
        releaseOccupancy(order);
        if (order.couponId != null) {
            String currentCouponState = "PAID".equals(order.status) ? "REDEEMED" : "LOCKED";
            jdbc.update("UPDATE user_coupon SET status=IF(expires_ms>?,'AVAILABLE','EXPIRED'),locked_order_no=NULL "
                            + "WHERE id=? AND locked_order_no=? AND status=?",
                    now, order.couponId, order.orderNo, currentCouponState);
        }
        jdbc.update("UPDATE orders SET status=? WHERE id=?", status, order.id);
        event(order, "CLOSE_PAYMENT", order.orderNo, null);
    }

    private void releaseOccupancy(OrderRow order) {
        jdbc.queryForObject("SELECT room_id FROM room_guard WHERE room_id=? FOR UPDATE", Long.class, order.roomId);
        jdbc.update("UPDATE room_occupancy SET active=FALSE WHERE order_id=? AND active=TRUE", order.id);
        event(order, "RELEASE_ROOM", order.orderNo, null);
    }

    private void redeemCoupon(OrderRow order) {
        if (order.couponId != null && jdbc.update("UPDATE user_coupon SET status='REDEEMED' "
                + "WHERE id=? AND locked_order_no=? AND status='LOCKED'", order.couponId, order.orderNo) != 1) {
            throw conflict("COUPON_LOCK_MISMATCH");
        }
    }

    private void enqueueRefund(OrderRow order, String trade) {
        event(order, "REFUND", trade, trade);
        jdbc.update("UPDATE orders SET refund_status='PENDING' WHERE id=?", order.id);
    }

    private void event(OrderRow order, String type, String key, String trade) {
        jdbc.update("INSERT INTO order_effect(order_id,event_key,effect_type,trade_no) VALUES(?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE event_key=event_key",
                order.id, type + ":" + key, type, trade);
    }

    private OrderRow lock(String number) {
        List<OrderRow> rows = jdbc.query("SELECT * FROM orders WHERE order_no=? FOR UPDATE", (row, index) ->
                new OrderRow(row.getLong("id"), row.getLong("user_id"), row.getLong("room_id"),
                        row.getObject("coupon_id", Long.class), row.getLong("payable_amount_minor"),
                        row.getString("currency"), row.getString("status"), row.getLong("expires_ms"),
                        row.getLong("checkin_ms"), row.getLong("checkout_ms"), row.getString("paid_trade_no"),
                        row.getString("order_no")), number);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
        }
        return rows.get(0);
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private static final class OrderRow {
        final long id;
        final long userId;
        final long roomId;
        final Long couponId;
        final long amountMinor;
        final String currency;
        final String status;
        final long expiresMs;
        final long checkInMs;
        final long checkOutMs;
        final String paidTrade;
        final String orderNo;

        OrderRow(long id, long userId, long roomId, Long couponId, long amountMinor, String currency,
                 String status, long expiresMs, long checkInMs, long checkOutMs, String paidTrade, String orderNo) {
            this.id = id;
            this.userId = userId;
            this.roomId = roomId;
            this.couponId = couponId;
            this.amountMinor = amountMinor;
            this.currency = currency;
            this.status = status;
            this.expiresMs = expiresMs;
            this.checkInMs = checkInMs;
            this.checkOutMs = checkOutMs;
            this.paidTrade = paidTrade;
            this.orderNo = orderNo;
        }
    }
}
