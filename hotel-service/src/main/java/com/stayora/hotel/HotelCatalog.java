package com.stayora.hotel;

import com.stayora.common.catalog.CatalogSnapshot;
import com.stayora.common.messaging.Outbox;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class HotelCatalog {
    private final JdbcTemplate jdbc;

    private final Outbox outbox;

    public HotelCatalog(JdbcTemplate jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    public List<Map<String, Object>> hotels() {
        return jdbc.queryForList("SELECT id,name,latitude,longitude,tags FROM hotel WHERE enabled=TRUE ORDER BY id");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> detail(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id,name,latitude,longitude,tags FROM hotel WHERE id=? AND enabled=TRUE", id);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("roomTypes", roomTypes(id));
        return result;
    }

    public List<Map<String, Object>> roomTypes(long hotelId) {
        return jdbc.queryForList("SELECT t.id,t.name,t.price_minor AS priceMinor,t.max_guests AS maxGuests,"
                + "t.hourly_price_minor AS hourlyPriceMinor,t.package_price_minor AS packagePriceMinor,"
                + "t.package_name AS packageName,t.package_description AS packageDescription FROM room_type t "
                + "JOIN hotel h ON h.id=t.hotel_id WHERE t.hotel_id=? AND t.enabled=TRUE AND h.enabled=TRUE ORDER BY t.id",
                hotelId);
    }

    public List<Long> typeIds() {
        return jdbc.queryForList("SELECT id FROM room_type ORDER BY id", Long.class);
    }

    public boolean visibleType(long typeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM room_type t JOIN hotel h ON h.id=t.hotel_id "
                        + "WHERE t.id=? AND t.enabled=TRUE AND h.enabled=TRUE)", Boolean.class, typeId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogSnapshot snapshot(long typeId) {
        List<CatalogSnapshot> entries = jdbc.query(
                "SELECT t.*,(t.enabled AND h.enabled) AS eligible "
                        + "FROM room_type t JOIN hotel h ON h.id=t.hotel_id WHERE t.id=?",
                (row, number) -> {
                    CatalogSnapshot result = new CatalogSnapshot();
                    result.id = row.getLong("id");
                    result.hotelId = row.getLong("hotel_id");
                    result.version = row.getLong("catalog_version");
                    result.priceMinor = row.getLong("price_minor");
                    result.maxGuests = row.getInt("max_guests");
                    result.hourlyPriceMinor = row.getLong("hourly_price_minor");
                    result.packagePriceMinor = row.getLong("package_price_minor");
                    result.packageName = row.getString("package_name");
                    result.packageDescription = row.getString("package_description");
                    result.enabled = row.getBoolean("eligible");
                    return result;
                }, typeId);
        if (entries.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room type not found");
        }
        CatalogSnapshot result = entries.get(0);
        result.rooms = jdbc.query("SELECT id,room_number,enabled FROM room WHERE room_type_id=? ORDER BY id",
                (row, number) -> {
                    CatalogSnapshot.Room room = new CatalogSnapshot.Room();
                    room.id = row.getLong("id");
                    room.number = row.getString("room_number");
                    room.enabled = row.getBoolean("enabled");
                    return room;
                }, typeId);
        return result;
    }

    @Transactional
    public List<Long> saveHotel(long id, HotelInfo info) {
        if (id < 1 || !validText(info.name, 120) || info.tags == null || info.tags.length() > 255
                || !coordinate(info.latitude, 90) || !coordinate(info.longitude, 180) || info.enabled == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid hotel");
        }
        jdbc.update("INSERT INTO hotel(id,name,latitude,longitude,tags,enabled) VALUES(?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE name=VALUES(name),latitude=VALUES(latitude),"
                        + "longitude=VALUES(longitude),tags=VALUES(tags),enabled=VALUES(enabled),search_version=search_version+1",
                id, info.name.trim(), info.latitude, info.longitude, info.tags, info.enabled);
        jdbc.update("UPDATE room_type SET catalog_version=catalog_version+1 WHERE hotel_id=?", id);
        List<Long> types = jdbc.queryForList("SELECT id FROM room_type WHERE hotel_id=? ORDER BY id", Long.class, id);
        publishCatalogChange("HOTEL_SEARCH_CHANGED", id, types);
        return types;
    }

    @Transactional
    public List<Long> saveRoomType(long hotelId, long id, TypeInfo info) {
        if (hotelId < 1 || id < 1 || !validText(info.name, 100) || info.priceMinor < 1 || info.enabled == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid room type");
        }
        if ((info.maxGuests != null && (info.maxGuests < 1 || info.maxGuests > 6))
                || (info.hourlyPriceMinor != null && info.hourlyPriceMinor < 0)
                || (info.packagePriceMinor != null && info.packagePriceMinor < 0)
                || (info.packageName != null && info.packageName.length() > 100)
                || (info.packageDescription != null && info.packageDescription.length() > 500)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid stay product");
        }
        lockHotel(hotelId);
        List<Long> existing = jdbc.queryForList("SELECT hotel_id FROM room_type WHERE id=? FOR UPDATE", Long.class, id);
        if (!existing.isEmpty() && existing.get(0) != hotelId) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room type belongs to another hotel");
        }
        if (existing.isEmpty()) {
            jdbc.update("INSERT INTO room_type(id,hotel_id,name,price_minor,enabled) VALUES(?,?,?,?,?)",
                    id, hotelId, info.name.trim(), info.priceMinor, info.enabled);
        } else {
            jdbc.update("UPDATE room_type SET name=?,price_minor=?,enabled=?,catalog_version=catalog_version+1 WHERE id=?",
                    info.name.trim(), info.priceMinor, info.enabled, id);
        }
        jdbc.update("UPDATE room_type SET max_guests=COALESCE(?,max_guests),hourly_price_minor=COALESCE(?,hourly_price_minor),"
                        + "package_price_minor=COALESCE(?,package_price_minor),package_name=COALESCE(?,package_name),"
                        + "package_description=COALESCE(?,package_description) WHERE id=?",
                info.maxGuests, info.hourlyPriceMinor, info.packagePriceMinor, info.packageName, info.packageDescription, id);
        Map<String, Object> saved = jdbc.queryForMap("SELECT package_price_minor,package_name FROM room_type WHERE id=?", id);
        if (((Number) saved.get("package_price_minor")).longValue() > 0 && saved.get("package_name").toString().trim().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Package name required");
        }
        List<Long> types = Collections.singletonList(id);
        publishCatalogChange("HOTEL_CATALOG_CHANGED", hotelId, types);
        return types;
    }

    @Transactional
    public List<Long> saveRoom(long hotelId, long typeId, long id, RoomInfo info) {
        if (hotelId < 1 || typeId < 1 || id < 1 || info.number == null
                || !info.number.matches("[A-Za-z0-9-]{1,32}") || info.enabled == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid room");
        }
        lockHotel(hotelId);
        List<Long> owners = jdbc.queryForList("SELECT hotel_id FROM room_type WHERE id=? FOR UPDATE", Long.class, typeId);
        if (owners.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room type not found");
        }
        if (owners.get(0) != hotelId) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room type belongs to another hotel");
        }
        List<Long> types = jdbc.queryForList("SELECT room_type_id FROM room WHERE id=? FOR UPDATE", Long.class, id);
        if (!types.isEmpty() && types.get(0) != typeId) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room belongs to another room type");
        }
        if (types.isEmpty()) {
            jdbc.update("INSERT INTO room(id,hotel_id,room_type_id,room_number,enabled) VALUES(?,?,?,?,?)",
                    id, hotelId, typeId, info.number, info.enabled);
        } else {
            jdbc.update("UPDATE room SET room_number=?,enabled=? WHERE id=?", info.number, info.enabled, id);
        }
        jdbc.update("UPDATE room_type SET catalog_version=catalog_version+1 WHERE id=?", typeId);
        List<Long> affectedTypes = Collections.singletonList(typeId);
        publishCatalogChange("HOTEL_CATALOG_CHANGED", hotelId, affectedTypes);
        return affectedTypes;
    }

    private void publishCatalogChange(String eventType, long hotelId, List<Long> typeIds) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("hotelId", hotelId);
        payload.put("roomTypeIds", typeIds);
        outbox.append(eventType, Long.toString(hotelId), payload, 0);
    }

    private void lockHotel(long id) {
        if (jdbc.queryForList("SELECT id FROM hotel WHERE id=? FOR UPDATE", Long.class, id).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Hotel not found");
        }
    }

    private static boolean validText(String value, int length) {
        return value != null && !value.trim().isEmpty() && value.length() <= length;
    }

    private static boolean coordinate(BigDecimal value, long limit) {
        return value != null && value.scale() <= 6 && value.abs().compareTo(BigDecimal.valueOf(limit)) <= 0;
    }

    public static final class HotelInfo {
        public String name;
        public BigDecimal latitude;
        public BigDecimal longitude;
        public String tags;
        public Boolean enabled;
    }

    public static final class TypeInfo {
        public String name;
        public long priceMinor;
        public Boolean enabled;
        public Integer maxGuests;
        public Long hourlyPriceMinor;
        public Long packagePriceMinor;
        public String packageName;
        public String packageDescription;
    }

    public static final class RoomInfo {
        public String number;
        public Boolean enabled;
    }
}
