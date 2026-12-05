package com.stayora.common.catalog;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;

/** The same selection is used for quotes and reservations. Prices always come from the catalog. */
public class StayPlan {
    public String bookingType = "OVERNIGHT";
    public int adults = 2;
    public int children = 0;
    public String checkInDate;
    public String checkOutDate;
    public String startTime;
    public int hours;
    @com.fasterxml.jackson.annotation.JsonIgnore public LocalDate startDate;
    @com.fasterxml.jackson.annotation.JsonIgnore public LocalDate endDate;

    public void validatePlan() {
        try {
            if (!("OVERNIGHT".equals(bookingType) || "HOURLY".equals(bookingType) || "PACKAGE".equals(bookingType))
                    || adults < 1 || adults > 6 || children < 0 || children > 5 || adults + children > 6
                    || checkInDate == null || !checkInDate.matches("\\d{4}-\\d{2}-\\d{2}")) {
                throw new IllegalArgumentException("Invalid stay selection");
            }
            startDate = LocalDate.parse(checkInDate);
            if ("HOURLY".equals(bookingType)) {
                if (startTime == null || !startTime.matches("\\d{2}:(00|30)") || hours < 1 || hours > 8) {
                    throw new IllegalArgumentException("Invalid hourly duration");
                }
                LocalTime time = LocalTime.parse(startTime);
                int endMinute = time.getHour() * 60 + time.getMinute() + hours * 60;
                if (time.isBefore(LocalTime.of(8, 0)) || endMinute > 23 * 60) {
                    throw new IllegalArgumentException("Hourly stays must fit between 08:00 and 23:00");
                }
                endDate = startDate;
                if (checkOutDate != null && !checkOutDate.equals(checkInDate)) {
                    throw new IllegalArgumentException("Hourly stays must end on the same day");
                }
            } else {
                if (checkOutDate == null || !checkOutDate.matches("\\d{4}-\\d{2}-\\d{2}")
                        || startTime != null || hours != 0) throw new IllegalArgumentException("Invalid nightly selection");
                endDate = LocalDate.parse(checkOutDate);
                if (units() < 1 || units() > 14) throw new IllegalArgumentException("Stay must be 1 to 14 nights");
            }
        } catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("Invalid stay date or time", invalid);
        }
    }

    public boolean validAt(Clock clock) {
        LocalDate today = LocalDate.now(clock.withZone(StayDates.ZONE));
        return !startDate.isBefore(today) && !startDate.isAfter(today.plusDays(90))
                && startMs() >= clock.millis() + 1800000;
    }

    public long startMs() {
        return "HOURLY".equals(bookingType)
                ? startDate.atTime(LocalTime.parse(startTime)).atZone(StayDates.ZONE).toInstant().toEpochMilli()
                : StayDates.checkIn(startDate).toEpochMilli();
    }

    public long endMs() {
        return "HOURLY".equals(bookingType) ? startMs() + hours * 3600000L : StayDates.checkOut(endDate).toEpochMilli();
    }

    public long units() {
        return "HOURLY".equals(bookingType) ? hours : ChronoUnit.DAYS.between(startDate, endDate);
    }

    public long price(long nightly, long hourly, long packagePrice, int capacity) {
        if (adults + children > capacity) throw new IllegalArgumentException("GUEST_CAPACITY_EXCEEDED");
        long rate = "HOURLY".equals(bookingType) ? hourly : "PACKAGE".equals(bookingType) ? packagePrice : nightly;
        if (rate < 1) throw new IllegalArgumentException("PRODUCT_UNAVAILABLE");
        return Math.multiplyExact(rate, units());
    }
}
