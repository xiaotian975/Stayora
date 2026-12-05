package com.stayora.reserve.booking;

import com.stayora.common.payment.PaymentContract.Capture;
import com.stayora.common.payment.PaymentContract.Order;
import com.stayora.common.messaging.OrderEvent;
import com.stayora.common.messaging.Outbox;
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
    private final Outbox outbox;
    private final RoomGate gate;
    private final OrderLocation locations;

    public OrderLifecycle(JdbcTemplate jdbc, BookingStore bookings, Outbox outbox, RoomGate gate, OrderLocation locations) {
        this.jdbc = jdbc;
        this.bookings = bookings;
        this.outbox = outbox;
        this.gate = gate;
        this.locations = locations;
    }

    public boolean captureRecorded(String trade) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM order_capture_receipt WHERE trade_no=?",Long.class,trade)>0;
    }
    public boolean closeResultExists(String number) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM order_record WHERE order_no=? AND (status<>'PENDING_PAYMENT' OR expires_ms>UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)",Long.class,number)>0;
    }

    public Order snapshot(String number) {
        List<Order> rows = jdbc.query("SELECT order_no,user_id,payable_amount_minor,currency,expires_ms,status FROM order_record WHERE order_no=?",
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
        String namespace = gate.lockRunningNamespace();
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
            jdbc.update("UPDATE " + order.table + " SET status='PAID',payment_status='CAPTURED',paid_trade_no=?,"
                            + "order_version=order_version+1 WHERE id=?",
                    notice.tradeNo, order.id);
            publish(order, "ORDER_PAID", notice.tradeNo);
        } else {
            if ("PENDING_PAYMENT".equals(order.status)) {
                if (namespace == null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_MAINTENANCE");
                }
                terminate(order, "CLOSED_TIMEOUT", now);
            }
            enqueueRefund(order, notice.tradeNo);
        }
        return disposition;
    }

    @Transactional
    public BookingStore.OrderView cancel(String number, long userId) {
        requireRoomWrites();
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
        requireRoomWrites();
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
    public boolean closeIfDue(String number) {
        requireRoomWrites();
        OrderRow order = lock(number);
        long now = bookings.now();
        if (!"PENDING_PAYMENT".equals(order.status) || now < order.expiresMs) {
            return false;
        }
        terminate(order, "CLOSED_TIMEOUT", now);
        return true;
    }

    @Transactional
    public BookingStore.OrderView complete(String number) {
        requireRoomWrites();
        OrderRow order = lock(number);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM order_funds_audit WHERE order_id=? AND status='REVIEW_REQUIRED'",Long.class,order.id)>0) {
            throw conflict("FUNDS_REVIEW_REQUIRED");
        }
        if (!"COMPLETED".equals(order.status)) {
            if (!"PAID".equals(order.status) || bookings.now() < order.checkOutMs
                    || order.paidTrade == null) {
                throw conflict("ORDER_NOT_READY_FOR_CHECKOUT");
            }
            releaseOccupancy(order);
            jdbc.update("UPDATE " + order.table + " SET status='COMPLETED',settlement_status='PENDING',terminal_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000,order_version=order_version+1 WHERE id=?",
                    order.id);
            publish(order, "ROOM_OCCUPANCY_CHANGED", null);
            publish(order, "ORDER_COMPLETED", order.paidTrade);
            event(order, "SETTLE", order.orderNo, order.paidTrade);
        }
        return bookings.order(order.userId, number);
    }

    private void requireRoomWrites() {
        if (gate.lockRunningNamespace() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_MAINTENANCE");
        }
    }

    private void terminate(OrderRow order, String status, long now) {
        releaseOccupancy(order);
        if (order.couponId != null) {
            String currentCouponState = "PAID".equals(order.status) ? "REDEEMED" : "LOCKED";
            jdbc.update("UPDATE user_coupon SET status=IF(expires_ms>?,'AVAILABLE','EXPIRED'),locked_order_no=NULL "
                            + "WHERE id=? AND locked_order_no=? AND status=?",
                    now, order.couponId, order.orderNo, currentCouponState);
        }
        jdbc.update("UPDATE " + order.table + " SET status=?,terminal_ms=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000,order_version=order_version+1 WHERE id=?", status, order.id);
        publish(order, "ROOM_OCCUPANCY_CHANGED", null);
        publish(order, "CANCELLED".equals(status) ? "ORDER_CANCELLED" : "ORDER_CLOSED", null);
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
        jdbc.update("UPDATE " + order.table + " SET refund_status='PENDING' WHERE id=?", order.id);
        publish(order, "REFUND_REQUESTED", trade);
    }

    void publishRoomReleased(long orderId) {
        outbox.append("ROOM_RELEASED", jdbc.queryForObject("SELECT order_no FROM order_record WHERE id=?", String.class, orderId),
                eventPayload(orderId, null), 0);
    }

    private void publish(OrderRow order, String type, String trade) {
        outbox.append(type, order.orderNo, eventPayload(order.id, trade), 0);
    }

    private OrderEvent eventPayload(long id, String trade) {
        return jdbc.queryForObject("SELECT order_no,user_id,order_version,hotel_id,room_type_id,checkin_ms,checkout_ms "
                        + "FROM order_record WHERE id=?", (row, index) -> new OrderEvent(row.getString(1),
                row.getLong(2), row.getLong(3), row.getLong(4), row.getLong(5), row.getLong(6), row.getLong(7), trade), id);
    }

    private void event(OrderRow order, String type, String key, String trade) {
        jdbc.update("INSERT INTO order_effect(order_id,event_key,effect_type,trade_no) VALUES(?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE event_key=event_key",
                order.id, type + ":" + key, type, trade);
    }

    private OrderRow lock(String number) {
        String table = locations.lockNumber(number);
        List<OrderRow> rows = jdbc.query("SELECT * FROM " + table + " WHERE order_no=? FOR UPDATE", (row, index) ->
                new OrderRow(table, row.getLong("id"), row.getLong("user_id"), row.getLong("room_id"),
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
        final String table;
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

        OrderRow(String table, long id, long userId, long roomId, Long couponId, long amountMinor, String currency,
                 String status, long expiresMs, long checkInMs, long checkOutMs, String paidTrade, String orderNo) {
            this.table = table;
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
