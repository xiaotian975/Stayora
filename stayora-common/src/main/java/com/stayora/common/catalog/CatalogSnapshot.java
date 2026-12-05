package com.stayora.common.catalog;

import java.util.ArrayList;
import java.util.List;

public final class CatalogSnapshot {
    public long id;
    public long hotelId;
    public long version;
    public long priceMinor;
    public int maxGuests = 2;
    public long hourlyPriceMinor;
    public long packagePriceMinor;
    public String packageName = "";
    public String packageDescription = "";
    public boolean enabled;
    public List<Room> rooms = new ArrayList<>();

    public static final class Room {
        public long id;
        public String number;
        public boolean enabled;
    }
}
