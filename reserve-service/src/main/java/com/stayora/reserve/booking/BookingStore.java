package com.stayora.reserve.booking;

import com.stayora.common.catalog.StayDates;
import com.stayora.common.messaging.OrderEvent;
import com.stayora.common.messaging.Outbox;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class BookingStore {
    private static final long PROCESSING_MS = 30000;
    private static final long ATTEMPT_MS = 5000;
    private final JdbcTemplate jdbc;
    private final Outbox outbox;
    private final RoomGate gate;
    private final long paymentWindowMs;
    private final int closeDelayLevel;

    public BookingStore(JdbcTemplate jdbc, Outbox outbox, RoomGate gate,
                        @Value("${STAYORA_PAYMENT_WINDOW_MS:1800000}") long paymentWindowMs,
                        @Value("${STAYORA_CLOSE_DELAY_LEVEL:16}") int closeDelayLevel) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.gate = gate;
        this.paymentWindowMs = paymentWindowMs;
        this.closeDelayLevel = closeDelayLevel;
    }

    @Transactional
    public BookingState register(long userId, String key, String owner, BookingInput input) {
        jdbc.update("INSERT INTO booking_request(user_id,request_id,request_digest,owner_token,status,hotel_id,"
                        + "room_type_id,start_ms,end_ms,processing_deadline_ms) VALUES(?,?,?,?,'PROCESSING',?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE id=id",
                userId, key, input.digest(), owner, input.hotelId, input.roomTypeId, input.startMs(), input.endMs(),
                now() + PROCESSING_MS);
        return find(userId, key);
    }

    public BookingState find(long userId, String key) {
        List<BookingState> states = jdbc.query("SELECT * FROM booking_request WHERE user_id=? AND request_id=?",
                (row, number) -> new BookingState(row), userId, key);
        return states.isEmpty() ? null : states.get(0);
    }

    public List<Long> candidates(BookingState state) {
        if (jdbc.queryForList("SELECT id FROM room_type_directory WHERE id=? AND hotel_id=? AND enabled=TRUE",
                Long.class, state.typeId, state.hotelId).isEmpty()) {
            throw new BookingFailure(404, "ROOM_TYPE_NOT_FOUND");
        }
        List<Long> rooms = jdbc.queryForList(
                "SELECT id FROM room_directory WHERE room_type_id=? AND hotel_id=? AND enabled=TRUE ORDER BY id LIMIT 101",
                Long.class, state.typeId, state.hotelId);
        if (rooms.size() > 100) {
            throw new BookingFailure(503, "DEPENDENCY_UNAVAILABLE");
        }
        return rooms;
    }

    @Transactional
    public BookingState beginAttempt(BookingState expected, long roomId) {
        String namespace = gate.lockRunningNamespace();
        if (namespace == null) {
            throw new BookingFailure(503, "ROOM_MAINTENANCE");
        }
        BookingState current = locked(expected.id);
        long timestamp = now();
        if (!sameActiveAttempt(expected, current) || timestamp >= current.processingDeadline
                || (current.attemptToken != null && timestamp >= current.attemptDeadline)) {
            return null;
        }
        jdbc.update("UPDATE booking_request SET room_id=?,attempt_token=?,attempt_deadline_ms=?,attempt_namespace=? WHERE id=?",
                roomId, UUID.randomUUID().toString(), Math.min(timestamp + ATTEMPT_MS, current.processingDeadline),
                namespace, current.id);
        return locked(current.id);
    }

    @Transactional
    public BookingState clearAttempt(BookingState expected) {
        BookingState current = locked(expected.id);
        if (!sameActiveAttempt(expected, current) || now() >= current.attemptDeadline) {
            return null;
        }
        jdbc.update("UPDATE booking_request SET room_id=NULL,attempt_token=NULL,attempt_deadline_ms=NULL WHERE id=?", current.id);
        return locked(current.id);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public boolean place(BookingState expected, BookingInput input) {
        if (!expected.attemptNamespace.equals(gate.lockRunningNamespace())) {
            throw new BookingFailure(503, "ROOM_MAINTENANCE");
        }
        BookingState current = locked(expected.id);
        if (!sameActiveAttempt(expected, current) || now() >= current.attemptDeadline) {
            throw new BookingFailure(409, "ATTEMPT_EXPIRED");
        }

        jdbc.queryForObject("SELECT room_id FROM room_guard WHERE room_id=? FOR UPDATE", Long.class, current.roomId);
        long timestamp = now();
        if (timestamp >= current.attemptDeadline) {
            throw new BookingFailure(409, "ATTEMPT_EXPIRED");
        }
        if (current.startMs - timestamp < 1800000) {
            throw new BookingFailure(400, "CHECK_IN_TOO_SOON");
        }

        List<Long> prices = jdbc.queryForList("SELECT t.price_minor FROM room_directory r "
                        + "JOIN room_type_directory t ON t.id=r.room_type_id "
                        + "WHERE r.id=? AND r.hotel_id=? AND r.room_type_id=? AND r.enabled=TRUE AND t.enabled=TRUE",
                Long.class, current.roomId, current.hotelId, current.typeId);
        if (prices.isEmpty()) {
            return false;
        }
        if (!jdbc.queryForList("SELECT id FROM room_occupancy WHERE room_id=? AND active=TRUE "
                        + "AND start_ms<? AND end_ms>? LIMIT 1 FOR UPDATE", Long.class,
                current.roomId, current.endMs, current.startMs).isEmpty()) {
            return false;
        }

        Coupon coupon = validCoupon(current, input.couponCode, timestamp);
        long original;
        try {
            original = Math.multiplyExact(prices.get(0), input.nights());
        } catch (ArithmeticException overflow) {
            throw new BookingFailure(409, "INVALID_ROOM_PRICE");
        }
        long discount = coupon == null ? 0 : Math.min(original - 1, coupon.discount);
        String orderNo = UUID.randomUUID().toString();
        // Recheck after waiting for the coupon lock.
        timestamp = now();
        if (timestamp >= current.attemptDeadline) {
            throw new BookingFailure(409, "ATTEMPT_EXPIRED");
        }
        if (current.startMs - timestamp < 1800000) {
            throw new BookingFailure(400, "CHECK_IN_TOO_SOON");
        }
        if (coupon != null && coupon.expires <= timestamp) {
            throw new BookingFailure(409, "COUPON_UNAVAILABLE");
        }

        jdbc.update("INSERT INTO orders(order_no,booking_request_id,user_id,hotel_id,room_type_id,room_id,"
                        + "checkin_ms,checkout_ms,created_ms,expires_ms,original_amount_minor,discount_minor,"
                        + "payable_amount_minor,currency,status,coupon_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'CNY','PENDING_PAYMENT',?)",
                orderNo, current.id, current.userId, current.hotelId, current.typeId, current.roomId,
                current.startMs, current.endMs, timestamp, timestamp + paymentWindowMs, original, discount,
                original - discount, coupon == null ? null : coupon.id);

        Long orderId = jdbc.queryForObject("SELECT id FROM orders WHERE order_no=?", Long.class, orderNo);
        jdbc.update("INSERT INTO order_identity(id,order_no) VALUES(?,?)", orderId, orderNo);
        jdbc.update("INSERT INTO room_occupancy(room_id,start_ms,end_ms,order_id,attempt_token) VALUES(?,?,?,?,?)",
                current.roomId, current.startMs, current.endMs, orderId, current.attemptToken);
        if (coupon != null && jdbc.update("UPDATE user_coupon SET status='LOCKED',locked_order_no=? "
                + "WHERE id=? AND status='AVAILABLE'", orderNo, coupon.id) != 1) {
            throw new BookingFailure(409, "COUPON_UNAVAILABLE");
        }
        jdbc.update("UPDATE booking_request SET status='SUCCEEDED',order_no=? WHERE id=?", orderNo, current.id);
        OrderEvent event = new OrderEvent(orderNo, current.userId, 1, current.hotelId, current.typeId,
                current.startMs, current.endMs, null);
        outbox.append("ORDER_CREATED", orderNo, event, 0);
        outbox.append("ORDER_CLOSE_DUE", orderNo, event, closeDelayLevel);
        outbox.append("ROOM_OCCUPANCY_CHANGED", orderNo, event, 0);
        return true;
    }

    @Transactional
    public BookingState fail(BookingState expected, BookingFailure reason) {
        BookingState current = locked(expected.id);
        if (sameActiveAttempt(expected, current)) {
            jdbc.update("UPDATE booking_request SET status='FAILED',failure_code=?,result_status=?,release_pending=? WHERE id=?",
                    reason.code, reason.status, current.attemptToken != null, current.id);
        }
        return locked(current.id);
    }

    @Transactional
    public BookingState abortExpired(long id) {
        BookingState current = locked(id);
        long timestamp = now();
        if (current.processing() && (timestamp >= current.processingDeadline
                || (current.attemptToken != null && timestamp >= current.attemptDeadline))) {
            jdbc.update("UPDATE booking_request SET status='ABORTED',failure_code='ATTEMPT_EXPIRED',"
                            + "result_status=409,release_pending=? WHERE id=?",
                    current.attemptToken != null, current.id);
            return locked(id);
        }
        return current;
    }

    public OrderView order(long userId, String orderNo) {
        List<OrderView> rows = jdbc.query("SELECT * FROM order_record WHERE user_id=? AND order_no=?",
                (row, number) -> new OrderView(row), userId, orderNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Long> expiredRequests() {
        long timestamp = now();
        return jdbc.queryForList("SELECT id FROM booking_request WHERE status='PROCESSING' "
                        + "AND (processing_deadline_ms<=? OR attempt_deadline_ms<=?) ORDER BY id LIMIT 50",
                Long.class, timestamp, timestamp);
    }

    List<BookingState> pendingReleases() {
        return jdbc.query("SELECT * FROM booking_request WHERE release_pending=TRUE ORDER BY id LIMIT 50",
                (row, number) -> new BookingState(row));
    }

    void confirmRelease(BookingState state) {
        jdbc.update("UPDATE booking_request SET release_pending=FALSE WHERE id=? AND release_pending=TRUE AND attempt_token=?",
                state.id, state.attemptToken);
    }

    long now() {
        return jdbc.queryForObject("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)", Long.class);
    }

    private BookingState locked(long id) {
        return jdbc.queryForObject("SELECT * FROM booking_request WHERE id=? FOR UPDATE",
                (row, number) -> new BookingState(row), id);
    }

    private static boolean sameActiveAttempt(BookingState expected, BookingState current) {
        return current.processing() && current.ownerToken.equals(expected.ownerToken)
                && java.util.Objects.equals(current.attemptToken, expected.attemptToken);
    }

    private Coupon validCoupon(BookingState state, String code, long timestamp) {
        if (code == null) {
            return null;
        }
        List<Coupon> coupons = jdbc.query("SELECT id,discount_minor,expires_ms FROM user_coupon "
                        + "WHERE coupon_code=? AND user_id=? AND status='AVAILABLE' "
                        + "AND (room_type_id IS NULL OR room_type_id=?) AND expires_ms>? FOR UPDATE",
                (row, number) -> new Coupon(row.getLong(1), row.getLong(2), row.getLong(3)),
                code, state.userId, state.typeId, timestamp);
        if (coupons.isEmpty()) {
            throw new BookingFailure(409, "COUPON_UNAVAILABLE");
        }
        return coupons.get(0);
    }

    private static final class Coupon {
        final long id;
        final long discount;
        final long expires;

        Coupon(long id, long discount, long expires) {
            this.id = id;
            this.discount = discount;
            this.expires = expires;
        }
    }

    public static final class OrderView {
        public final String paymentStatus;
        public final String refundStatus;
        public final String settlementStatus;
        public final String orderNo;
        public final String status;
        public final long hotelId;
        public final long roomTypeId;
        public final long roomId;
        public final String checkInDate;
        public final String checkOutDate;
        public final long originalAmountMinor;
        public final long discountMinor;
        public final long amountMinor;
        public final String currency;
        public final String expiresAt;

        OrderView(ResultSet row) throws SQLException {
            paymentStatus = row.getString("payment_status");
            refundStatus = row.getString("refund_status");
            settlementStatus = row.getString("settlement_status");
            orderNo = row.getString("order_no");
            status = row.getString("status");
            hotelId = row.getLong("hotel_id");
            roomTypeId = row.getLong("room_type_id");
            roomId = row.getLong("room_id");
            checkInDate = Instant.ofEpochMilli(row.getLong("checkin_ms")).atZone(StayDates.ZONE).toLocalDate().toString();
            checkOutDate = Instant.ofEpochMilli(row.getLong("checkout_ms")).atZone(StayDates.ZONE).toLocalDate().toString();
            originalAmountMinor = row.getLong("original_amount_minor");
            discountMinor = row.getLong("discount_minor");
            amountMinor = row.getLong("payable_amount_minor");
            currency = row.getString("currency");
            expiresAt = Instant.ofEpochMilli(row.getLong("expires_ms")).toString();
        }
    }
}
