package com.stayora.reserve.booking;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class BookingRecovery {
    private final BookingStore store;
    private final BookingService bookings;

    public BookingRecovery(BookingStore store, BookingService bookings) {
        this.store = store;
        this.bookings = bookings;
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    public void settleExpiredRequests() {
        for (Long requestId : store.expiredRequests()) {
            store.abortExpired(requestId);
        }
        for (BookingState state : store.pendingReleases()) {
            bookings.releaseFailedAttempt(state);
        }
    }
}
