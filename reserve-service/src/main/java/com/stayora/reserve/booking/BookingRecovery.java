package com.stayora.reserve.booking;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class BookingRecovery {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BookingRecovery.class);
    private final BookingStore store;
    private final BookingService bookings;

    public BookingRecovery(BookingStore store, BookingService bookings) {
        this.store = store;
        this.bookings = bookings;
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public void settleExpiredRequests() {
        long cutoff = store.now();
        final long[] requestCursor = {0}, releaseCursor = {0};
        com.stayora.common.BatchDrain.run(1500, () -> store.expiredRequests(cutoff, requestCursor[0]), requestId -> {
            requestCursor[0] = requestId;
            try { store.abortExpired(requestId); }
            catch (RuntimeException failure) { LOG.warn("Request recovery deferred requestId={}", requestId, failure); }
        });
        com.stayora.common.BatchDrain.run(1500, () -> store.pendingReleases(releaseCursor[0]), state -> {
            releaseCursor[0] = state.id;
            try { bookings.releaseFailedAttempt(state); }
            catch (RuntimeException failure) { LOG.warn("Release recovery deferred requestId={}", state.id, failure); }
        });
    }
}
