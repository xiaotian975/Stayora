package com.stayora.reserve.booking;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import redis.clients.jedis.exceptions.JedisException;

@Service
public class BookingService {
    private static final Logger LOG = LoggerFactory.getLogger(BookingService.class);
    private final BookingStore store;
    private final BookingHold holds;
    private final BookingPlacement placement;
    @Value("${STAYORA_BOOKING_TIMINGS_ENABLED:false}")
    private boolean timingsEnabled;

    public BookingService(BookingStore store, BookingHold holds, BookingPlacement placement) {
        this.store = store;
        this.holds = holds;
        this.placement = placement;
    }

    Result submit(long userId, String requestId, BookingInput input) {
        BookingTiming timing = timingsEnabled ? new BookingTiming() : null;
        try { return submit(userId, requestId, input, timing); }
        finally { if (timing != null) { timing.log(requestId); } }
    }

    private Result submit(long userId, String requestId, BookingInput input, BookingTiming timing) {
        input.validate(requestId);
        String owner = UUID.randomUUID().toString();
        BookingState state;
        BookingStore.Prepared prepared;
        try (BookingTiming.Part part = timing == null ? null : timing.part(0)) {
            prepared = store.prepare(userId, requestId, owner, input);
            state = prepared.state;
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("Booking preparation database unavailable", failure);
            return readUncertain(userId, requestId, input, false);
        }
        if (!state.digest.equals(input.digest())) {
            throw new BookingFailure(409, "IDEMPOTENCY_KEY_REUSED");
        }
        if (!owner.equals(state.ownerToken) || !state.processing()) {
            return resolve(state, false);
        }

        try {
            if (prepared.uncertain) {
                return readUncertain(userId, requestId, input, true);
            }
            boolean first = true;
            for (long room : prepared.rooms) {
                BookingState attempt = first ? state : store.beginAttempt(state, room);
                first = false;
                if (attempt == null) {
                    return readUncertain(userId, requestId, input, true);
                }
                state = attempt;
                if (timing != null) { timing.attempts++; }
                BookingPlacement.Outcome outcome;
                try (BookingTiming.Part part = timing == null ? null : timing.part(1)) {
                    outcome = placeWithDeadlockRetry(state, input);
                }
                String held = outcome.held;
                if ("EXPIRED".equals(held)) {
                    throw new BookingFailure(409, "ATTEMPT_EXPIRED");
                }
                if ("HELD".equals(held)) {
                    if (outcome.placed) {
                        return resolve(store.find(userId, requestId), true);
                    }
                    if (!holds.release(state)) {
                        return readUncertain(userId, requestId, input, true);
                    }
                } else if (!"CONFLICT".equals(held)) {
                    LOG.error("Unexpected Redis hold response requestRow={} response={}", state.id, held);
                    return readUncertain(userId, requestId, input, true);
                }
                BookingState cleared = store.clearAttempt(state);
                if (cleared == null) {
                    return readUncertain(userId, requestId, input, true);
                }
                state = cleared;
            }
            throw new BookingFailure(409, "NO_AVAILABILITY");
        } catch (BookingFailure failure) {
            try {
                return resolve(store.fail(state, failure), false);
            } catch (DataAccessException | TransactionException unknown) {
                LOG.warn("Could not record known booking failure requestRow={}", state.id, unknown);
                return readUncertain(userId, requestId, input, true);
            }
        } catch (DataAccessException | TransactionException | JedisException unknown) {
            LOG.warn("Booking outcome requires lookup requestRow={}", state.id, unknown);
            return readUncertain(userId, requestId, input, true);
        }
    }

    private static final class BookingTiming {
        private final long started = System.nanoTime();
        private final long[] nanos = new long[2];
        private int attempts;

        Part part(int stage) { return new Part(stage); }

        void log(String key) {
            long total = System.nanoTime() - started;
            if (total < TimeUnit.MILLISECONDS.toNanos(150)) { return; }
            LOG.info("booking_timing key={} elapsedMs={} prepareMs={} holdAndPlaceMs={} otherMs={} attempts={} timingVersion=2",
                    key, TimeUnit.NANOSECONDS.toMillis(total), TimeUnit.NANOSECONDS.toMillis(nanos[0]),
                    TimeUnit.NANOSECONDS.toMillis(nanos[1]),
                    TimeUnit.NANOSECONDS.toMillis(Math.max(0, total - nanos[0] - nanos[1])), attempts);
        }

        // The measured call encloses the transaction proxy/TransactionTemplate, including commit and connection acquisition.
        final class Part implements AutoCloseable {
            private final int stage;
            private final long begin = System.nanoTime();
            Part(int stage) { this.stage = stage; }
            @Override public void close() { nanos[stage] += System.nanoTime() - begin; }
        }
    }

    Result lookup(long userId, String key) {
        BookingState state = store.find(userId, key);
        if (state == null) {
            throw new BookingFailure(404, "REQUEST_NOT_FOUND");
        }
        return resolve(state, false);
    }

    BookingStore.OrderView order(long userId, String number) {
        BookingStore.OrderView order = store.order(userId, number);
        if (order == null) {
            throw new BookingFailure(404, "ORDER_NOT_FOUND");
        }
        return order;
    }

    private BookingPlacement.Outcome placeWithDeadlockRetry(BookingState state, BookingInput input) {
        try {
            return placement.place(state, input);
        } catch (DeadlockLoserDataAccessException deadlock) {
            LOG.info("Retrying rolled-back booking transaction requestRow={}", state.id);
            // The placement proxy has rolled back before retry. Redis recognizes the same
            // durable attempt token; a replay cannot create an additional occupancy.
            return placement.place(state, input);
        }
    }

    private Result readUncertain(long userId, String key, BookingInput input, boolean registered) {
        try {
            BookingState current = store.find(userId, key);
            if (current != null) {
                if (!current.digest.equals(input.digest())) {
                    throw new BookingFailure(409, "IDEMPOTENCY_KEY_REUSED");
                }
                return resolve(current, false);
            }
        } catch (DataAccessException | TransactionException unavailable) {
            LOG.warn("Could not read booking outcome", unavailable);
        }
        if (!registered) {
            throw new BookingFailure(503, "DEPENDENCY_UNAVAILABLE");
        }
        return Result.processing();
    }

    private Result resolve(BookingState state, boolean created) {
        if (state.processing()) {
            long now = store.now();
            if (now >= state.processingDeadline || (state.attemptToken != null && now >= state.attemptDeadline)) {
                state = store.abortExpired(state.id);
            }
        }
        if (state.processing()) {
            return Result.processing();
        }
        if (state.succeeded()) {
            BookingStore.OrderView order = store.order(state.userId, state.orderNo);
            if (order == null) {
                throw new BookingFailure(503, "DEPENDENCY_UNAVAILABLE");
            }
            return new Result(created ? 201 : 200, "SUCCEEDED", null, order);
        }
        releaseFailedAttempt(state);
        return new Result(state.resultStatus, state.status, state.failureCode, null);
    }

    void releaseFailedAttempt(BookingState state) {
        if (state.releasePending && holds.release(state)) {
            try {
                store.confirmRelease(state);
            } catch (DataAccessException failure) {
                LOG.warn("Booking release acknowledgement pending requestRow={}", state.id, failure);
            }
        }
    }

    static final class Result {
        final int httpStatus;
        final String status;
        final String failureCode;
        final BookingStore.OrderView order;

        Result(int httpStatus, String status, String failureCode, BookingStore.OrderView order) {
            this.httpStatus = httpStatus;
            this.status = status;
            this.failureCode = failureCode;
            this.order = order;
        }

        static Result processing() {
            return new Result(202, "PROCESSING", null, null);
        }
    }
}
