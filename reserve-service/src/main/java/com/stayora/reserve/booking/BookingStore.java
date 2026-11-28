package com.stayora.reserve.booking;

import com.stayora.common.catalog.StayDates;
import com.stayora.common.messaging.OrderEvent;
import com.stayora.common.messaging.Outbox;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class BookingStore {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BookingStore.class);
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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Prepared prepare(long userId, String key, String owner, BookingInput input) {
        // Existing requests remain queryable during maintenance, without taking its gate lock.
        BookingState existing = find(userId, key);
        if (existing != null) {
            return new Prepared(existing, java.util.Collections.emptyList(), false);
        }
        // Keep the same gate-before-request lock order as beginAttempt/place and maintenance.
        // READ_COMMITTED also lets a concurrent insert winner be seen after the unique-key wait.
        gate.lockRunningNamespace();
        BookingState state = register(userId, key, owner, input);
        if (!owner.equals(state.ownerToken) || !state.digest.equals(input.digest()) || !state.processing()) {
            return new Prepared(state, java.util.Collections.emptyList(), false);
        }
        try {
            long timestamp = now();
            if (!StayDates.validRange(input.startDate, input.endDate, true,
                    Clock.fixed(Instant.ofEpochMilli(timestamp), ZoneOffset.UTC))) {
                throw new BookingFailure(400, "INVALID_ARGUMENT");
            }
            if (state.startMs - timestamp < 1800000) {
                throw new BookingFailure(400, "CHECK_IN_TOO_SOON");
            }
            List<Long> rooms = candidates(state);
            if (rooms.isEmpty()) {
                throw new BookingFailure(409, "NO_AVAILABILITY");
            }
            BookingState attempt = beginAttempt(state, rooms.get(0));
            // Persist registration and the first attempt with one commit, before any Redis I/O.
            return new Prepared(attempt == null ? state : attempt, rooms, attempt == null);
        } catch (BookingFailure knownFailure) {
            return new Prepared(fail(state, knownFailure), java.util.Collections.emptyList(), false);
        }
    }

    static final class Prepared {
        final BookingState state;
        final List<Long> rooms;
        final boolean uncertain;

        Prepared(BookingState state, List<Long> rooms, boolean uncertain) {
            this.state = state;
            this.rooms = rooms;
            this.uncertain = uncertain;
        }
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
        // Snapshot filtering avoids registering Redis attempts for rooms already occupied in MySQL.
        // A concurrent booking can still win after this read; place() retains the guard lock and current read.
        List<long[]> rows = jdbc.query("SELECT r.id,EXISTS(SELECT 1 FROM room_occupancy o "
                        + "WHERE o.room_id=r.id AND o.active=TRUE AND o.start_ms<? AND o.end_ms>?) "
                        + "FROM room_directory r WHERE r.room_type_id=? AND r.hotel_id=? AND r.enabled=TRUE "
                        + "ORDER BY r.id LIMIT 101",
                (row, index) -> new long[]{row.getLong(1), row.getBoolean(2) ? 1 : 0},
                state.endMs, state.startMs, state.typeId, state.hotelId);
        if (rows.size() > 100) {
            throw new BookingFailure(503, "DEPENDENCY_UNAVAILABLE");
        }
        List<Long> rooms = new ArrayList<>();
        for (long[] row : rows) {
            if (row[1] == 0) {
                rooms.add(row[0]);
            }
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
            LOG.warn("Booking attempt not started requestRow={} status={} ownerMatches={} attemptMatches={} processingRemainingMs={} attemptRemainingMs={}",
                    current.id, current.status, current.ownerToken.equals(expected.ownerToken),
                    java.util.Objects.equals(current.attemptToken, expected.attemptToken),
                    current.processingDeadline - timestamp, current.attemptToken == null ? null : current.attemptDeadline - timestamp);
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
            LOG.warn("Booking attempt not cleared requestRow={} status={} ownerMatches={} attemptMatches={}",
                    current.id, current.status, current.ownerToken.equals(expected.ownerToken),
                    java.util.Objects.equals(current.attemptToken, expected.attemptToken));
            return null;
        }
        jdbc.update("UPDATE booking_request SET room_id=NULL,attempt_token=NULL,attempt_deadline_ms=NULL WHERE id=?", current.id);
        return locked(current.id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean place(BookingState expected, BookingInput input) {
        if (!expected.attemptNamespace.equals(gate.lockRunningNamespace())) {
            throw new BookingFailure(503, "ROOM_MAINTENANCE");
        }
        BookingState current = locked(expected.id);
        if (!sameActiveAttempt(expected, current) || now() >= current.attemptDeadline) {
            throw new BookingFailure(409, "ATTEMPT_EXPIRED");
        }

        // All occupancy writers lock this primary-key guard first. It serializes checks/inserts
        // for one physical room; RC avoids RR next-key locks spilling into an adjacent room.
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
                // Avoid Connector/J's exception-based parameter metadata fallback for a null coupon.
                original - discount, new SqlParameterValue(Types.BIGINT, coupon == null ? null : coupon.id));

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
        outbox.appendBatch(java.util.Arrays.asList(
                new Outbox.NewEvent("ORDER_CREATED", orderNo, event, 0),
                new Outbox.NewEvent("ORDER_CLOSE_DUE", orderNo, event, closeDelayLevel),
                new Outbox.NewEvent("ROOM_OCCUPANCY_CHANGED", orderNo, event, 0)));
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
