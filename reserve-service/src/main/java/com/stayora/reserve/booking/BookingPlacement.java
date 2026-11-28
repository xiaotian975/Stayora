package com.stayora.reserve.booking;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BookingPlacement {
    private final BookingStore store;
    private final BookingHold holds;

    public BookingPlacement(BookingStore store, BookingHold holds) {
        this.store = store;
        this.holds = holds;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Outcome place(BookingState state, BookingInput input) {
        // Registration and the attempt are already durable. Hold the maintenance fence
        // through Redis and final placement, using one connection and one commit.
        String held = holds.hold(state);
        return new Outcome(held, "HELD".equals(held) && store.place(state, input));
    }

    static final class Outcome {
        final String held;
        final boolean placed;

        Outcome(String held, boolean placed) {
            this.held = held;
            this.placed = placed;
        }
    }
}
