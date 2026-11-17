package com.stayora.reserve.booking;

final class BookingFailure extends RuntimeException {
    final int status;
    final String code;

    BookingFailure(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }
}
