package com.stayora.hotel;

import com.stayora.common.catalog.CatalogSnapshot;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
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

    public HotelCatalog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> hotels() {
        return jdbc.queryForList("SELECT id,name,latitude,longitude,tags FROM hotel WHERE enabled=TRUE ORDER BY id");
    }

    public List<Map<String, Object>> roomTypes(long hotelId) {
        return jdbc.queryForList("SELECT t.id,t.name,t.price_minor AS priceMinor FROM room_type t "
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
                "SELECT t.id,t.hotel_id,t.catalog_version,t.price_minor,(t.enabled AND h.enabled) AS eligible "
                        + "FROM room_type t JOIN hotel h ON h.id=t.hotel_id WHERE t.id=?",
                (row, number) -> {
                    CatalogSnapshot result = new CatalogSnapshot();
                    result.id = row.getLong("id");
                    result.hotelId = row.getLong("hotel_id");
                    result.version = row.getLong("catalog_version");
                    result.priceMinor = row.getLong("price_minor");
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
                        + "longitude=VALUES(longitude),tags=VALUES(tags),enabled=VALUES(enabled)",
                id, info.name.trim(), info.latitude, info.longitude, info.tags, info.enabled);
        jdbc.update("UPDATE room_type SET catalog_version=catalog_version+1 WHERE hotel_id=?", id);
        return jdbc.queryForList("SELECT id FROM room_type WHERE hotel_id=? ORDER BY id", Long.class, id);
    }

    @Transactional
    public List<Long> saveRoomType(long hotelId, long id, TypeInfo info) {
        if (hotelId < 1 || id < 1 || !validText(info.name, 100) || info.priceMinor < 1 || info.enabled == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid room type");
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
        return Collections.singletonList(id);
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
        return Collections.singletonList(typeId);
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
    }

    public static final class RoomInfo {
        public String number;
        public Boolean enabled;
    }
}
