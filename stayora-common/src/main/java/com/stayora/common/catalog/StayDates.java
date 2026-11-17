package com.stayora.common.catalog;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

public final class StayDates {
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private StayDates() {
    }

    public static Instant checkIn(LocalDate date) {
        return date.atTime(LocalTime.of(14, 0)).atZone(ZONE).toInstant();
    }

    public static Instant checkOut(LocalDate date) {
        return date.atTime(LocalTime.NOON).atZone(ZONE).toInstant();
    }

    public static boolean validRange(LocalDate start, LocalDate end, boolean stay, Clock clock) {
        LocalDate today = LocalDate.now(clock.withZone(ZONE));
        if (start.isBefore(today) || start.isAfter(today.plusDays(90)) || !start.isBefore(end)) {
            return false;
        }
        return stay ? ChronoUnit.DAYS.between(start, end) <= 14 : !end.isAfter(today.plusDays(91));
    }
}
