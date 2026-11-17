package com.stayora.common.catalog;

import java.util.ArrayList;
import java.util.List;

public final class CatalogSnapshot {
    public long id;
    public long hotelId;
    public long version;
    public long priceMinor;
    public boolean enabled;
    public List<Room> rooms = new ArrayList<>();

    public static final class Room {
        public long id;
        public String number;
        public boolean enabled;
    }
}
