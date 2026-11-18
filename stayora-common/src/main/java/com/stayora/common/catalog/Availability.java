package com.stayora.common.catalog;

import java.util.ArrayList;
import java.util.List;

public final class Availability {
    public long roomTypeId;
    public String asOf;
    public boolean stale;
    public long priceMinor;
    public String currency = "CNY";
    public List<Day> days = new ArrayList<>();
    public Integer availableCount;

    public static final class Day {
        public String date;
        public int availableCount;
        public long priceMinor;

        public Day() {
        }

        public Day(String date, int availableCount, long priceMinor) {
            this.date = date;
            this.availableCount = availableCount;
            this.priceMinor = priceMinor;
        }
    }
}
