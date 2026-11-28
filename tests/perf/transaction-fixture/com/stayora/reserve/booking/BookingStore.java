package com.stayora.reserve.booking;

import org.springframework.transaction.annotation.Transactional;

/** Naming fixture only: real transaction advice is exercised without changing the application. */
public class BookingStore {
    @Transactional public void prepare(long id, String unused, String alsoUnused) {
        if (id == -2) { throw new IllegalArgumentException("fixture-body-failure"); }
    }
}
