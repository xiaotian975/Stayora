package com.stayora.reserve.booking;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.Test;
import static org.junit.Assert.*;

public class StayProductsTest {
    private BookingInput overnight() {
        BookingInput input = new BookingInput(); input.hotelId=1; input.roomTypeId=101;
        input.checkInDate="2026-12-05"; input.checkOutDate="2026-12-06"; return input;
    }
    private BookingInput hourly() {
        BookingInput input=overnight(); input.bookingType="HOURLY"; input.checkOutDate="2026-12-05";
        input.startTime="10:30"; input.hours=3; return input;
    }
    private void invalid(BookingInput input) {
        try { input.validate("request"); fail("Must reject invalid selection"); }
        catch (BookingFailure expected) { assertEquals(400,expected.status); }
    }
    @Test public void hourlyUsesExactLocalIntervalAndRate() {
        BookingInput input=hourly(); input.validate("request");
        assertEquals(Instant.parse("2026-12-05T02:30:00Z").toEpochMilli(),input.startMs());
        assertEquals(Instant.parse("2026-12-05T05:30:00Z").toEpochMilli(),input.endMs());
        assertEquals(29700,input.price(39900,9900,45900,2));
    }
    @Test public void packageUsesConfiguredPriceForEachNight() {
        BookingInput input=overnight(); input.bookingType="PACKAGE"; input.checkOutDate="2026-12-08";
        input.validate("request"); assertEquals(137700,input.price(39900,9900,45900,2));
    }
    @Test public void guestsAndProductsParticipateInIdempotency() {
        BookingInput standard=overnight(); standard.validate("request");
        BookingInput explicit=overnight(); explicit.bookingType="OVERNIGHT"; explicit.adults=2; explicit.validate("request");
        assertEquals(standard.digest(),explicit.digest());
        explicit.adults=1; explicit.children=1; explicit.validate("request"); assertNotEquals(standard.digest(),explicit.digest());
        explicit.bookingType="PACKAGE"; explicit.validate("request"); assertNotEquals(standard.digest(),explicit.digest());
        BookingInput hour=hourly(); hour.validate("request"); String first=hour.digest();
        hour.hours=4; hour.validate("request"); assertNotEquals(first,hour.digest());
    }
    @Test public void rejectsMissingAdultsAndExcessiveGuestCount() {
        BookingInput input=overnight(); input.adults=0; invalid(input);
        input.adults=6; input.children=1; invalid(input);
        input.adults=1; input.children=-1; invalid(input);
    }
    @Test public void capacityIncludesChildren() {
        BookingInput input=overnight(); input.children=1; input.validate("request");
        try { input.price(39900,9900,45900,2); fail(); }
        catch (IllegalArgumentException expected) { assertEquals("GUEST_CAPACITY_EXCEEDED",expected.getMessage()); }
        assertEquals(39900,input.price(39900,9900,45900,4));
    }
    @Test public void rejectsUnsupportedProductAndDisabledRate() {
        BookingInput input=overnight(); input.bookingType="MISSING"; invalid(input);
        input=hourly(); input.validate("request");
        try { input.price(39900,0,45900,2); fail(); }
        catch (IllegalArgumentException expected) { assertEquals("PRODUCT_UNAVAILABLE",expected.getMessage()); }
    }
    @Test public void rejectsHourlyOutsideOperatingWindowOrCrossingMidnight() {
        BookingInput input=hourly(); input.startTime="07:30"; invalid(input);
        input.startTime="22:00"; invalid(input);
        input.startTime="10:10"; invalid(input);
        input.startTime="10:00"; input.hours=9; invalid(input);
        input.hours=3; input.checkOutDate="2026-12-06"; invalid(input);
    }
    @Test public void rejectsNightlyTimeFieldsAndInvalidDates() {
        BookingInput input=overnight(); input.hours=3; invalid(input);
        input.hours=0; input.checkOutDate="2026-12-20"; invalid(input);
        input.checkOutDate="2026-12-05"; invalid(input);
        input.checkInDate="2026-02-30"; invalid(input);
    }
    @Test public void enforcesAdvanceBookingBoundaryAndHorizon() {
        BookingInput input=hourly(); input.validate("request");
        assertTrue(input.validAt(Clock.fixed(Instant.ofEpochMilli(input.startMs()-1800000),ZoneOffset.UTC)));
        assertFalse(input.validAt(Clock.fixed(Instant.ofEpochMilli(input.startMs()-1799999),ZoneOffset.UTC)));
        assertFalse(input.validAt(Clock.fixed(Instant.parse("2026-08-01T00:00:00Z"),ZoneOffset.UTC)));
    }
}
