package com.stayora.reserve.booking;

import com.stayora.common.catalog.StayDates;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

public final class BookingInput extends com.stayora.common.catalog.StayPlan {
    public long hotelId;
    public long roomTypeId;
    public String couponCode;

    void validate(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}") || hotelId < 1 || roomTypeId < 1
                || (couponCode != null && !couponCode.matches("[A-Za-z0-9._-]{1,64}"))) {
            throw new BookingFailure(400, "INVALID_ARGUMENT");
        }
        try {
            validatePlan();
        } catch (IllegalArgumentException failure) {
            throw new BookingFailure(400, "INVALID_ARGUMENT");
        }
    }

    long nights() {
        return ChronoUnit.DAYS.between(startDate, endDate);
    }

    String digest() {
        String canonical = hotelId + "\n" + roomTypeId + "\n" + startDate + "\n" + endDate + "\n"
                + (couponCode == null ? "" : couponCode);
        // Retain the digest of legacy requests with the default overnight selection.
        if (!"OVERNIGHT".equals(bookingType) || adults != 2 || children != 0) {
            canonical += "\n" + bookingType + "\n" + adults + "\n" + children;
            if ("HOURLY".equals(bookingType)) canonical += "\n" + startTime + "\n" + hours;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            char[] hex = "0123456789abcdef".toCharArray();
            StringBuilder result = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                result.append(hex[(value & 0xff) >>> 4]).append(hex[value & 0x0f]);
            }
            return result.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
