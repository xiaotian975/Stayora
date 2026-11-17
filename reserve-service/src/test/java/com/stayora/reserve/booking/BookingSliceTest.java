package com.stayora.reserve.booking;

import com.stayora.common.catalog.StayDates;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import static org.junit.Assert.assertEquals;

@RunWith(Parameterized.class)
public class BookingSliceTest {
    @Parameterized.Parameters(name = "{0} to {1}")
    public static Collection<Object[]> intervals() {
        return Arrays.asList(new Object[][] {
                {"2026-11-17T14:00", "2026-11-17T15:00", Arrays.asList("20261117")},
                {"2026-11-17T14:00", "2026-11-18T00:00", Arrays.asList("20261117")},
                {"2026-11-17T23:59:59.999", "2026-11-18T00:00:00.001", Arrays.asList("20261117", "20261118")},
                {"2026-11-30T14:00", "2026-12-01T12:00", Arrays.asList("20261130", "20261201")},
                {"2026-12-31T14:00", "2027-01-02T12:00", Arrays.asList("20261231", "20270101", "20270102")}
        });
    }

    private final long start;
    private final long end;
    private final List<String> dates;

    public BookingSliceTest(String start, String end, List<String> dates) {
        this.start = LocalDateTime.parse(start).atZone(StayDates.ZONE).toInstant().toEpochMilli();
        this.end = LocalDateTime.parse(end).atZone(StayDates.ZONE).toInstant().toEpochMilli();
        this.dates = dates;
    }

    @Test
    public void splitsAtMidnightWithoutDroppingOrDuplicatingMilliseconds() {
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        BookingHold.appendSlices("", start, end, keys, args);
        assertEquals(dates, keys);
        assertEquals(dates.size() * 2, args.size());
        assertEquals(Long.toString(start), args.get(0));
        assertEquals(Long.toString(end), args.get(args.size() - 1));
        for (int index = 1; index < args.size() - 1; index += 2) {
            assertEquals(args.get(index), args.get(index + 1));
        }
    }
}
