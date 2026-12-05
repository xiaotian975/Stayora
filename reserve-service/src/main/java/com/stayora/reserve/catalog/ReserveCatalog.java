package com.stayora.reserve.catalog;

import com.stayora.common.catalog.Availability;
import com.stayora.common.catalog.CatalogSnapshot;
import com.stayora.common.catalog.StayDates;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ReserveCatalog {
    private final JdbcTemplate jdbc;

    public ReserveCatalog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void apply(CatalogSnapshot catalog) {
        validate(catalog);
        jdbc.update("INSERT INTO room_type_directory(id,hotel_id,catalog_version,price_minor,enabled) "
                + "VALUES(?,?,0,?,?) ON DUPLICATE KEY UPDATE id=id",
                catalog.id, catalog.hotelId, catalog.priceMinor, catalog.enabled);
        Map<String, Object> existingType = jdbc.queryForMap(
                "SELECT hotel_id,catalog_version FROM room_type_directory WHERE id=? FOR UPDATE", catalog.id);
        if (((Number) existingType.get("hotel_id")).longValue() != catalog.hotelId) {
            throw conflict();
        }
        if (((Number) existingType.get("catalog_version")).longValue() >= catalog.version) {
            return;
        }

        List<Long> existingRooms = jdbc.queryForList(
                "SELECT id FROM room_directory WHERE room_type_id=? ORDER BY id", Long.class, catalog.id);
        for (Long roomId : existingRooms) {
            jdbc.queryForObject("SELECT room_id FROM room_guard WHERE room_id=? FOR UPDATE", Long.class, roomId);
        }
        Set<Long> remaining = new HashSet<>(existingRooms);
        try {
            for (CatalogSnapshot.Room room : catalog.rooms) {
                if (remaining.remove(room.id)) {
                    jdbc.update("UPDATE room_directory SET room_number=?,enabled=? WHERE id=?",
                            room.number, room.enabled, room.id);
                } else {
                    jdbc.update("INSERT INTO room_directory(id,hotel_id,room_type_id,room_number,enabled) VALUES(?,?,?,?,?)",
                            room.id, catalog.hotelId, catalog.id, room.number, room.enabled);
                    jdbc.update("INSERT INTO room_guard(room_id) VALUES(?)", room.id);
                }
            }
            for (Long omittedRoom : remaining) {
                jdbc.update("UPDATE room_directory SET enabled=FALSE WHERE id=?", omittedRoom);
            }
            jdbc.update("UPDATE room_type_directory SET catalog_version=?,price_minor=?,enabled=? WHERE id=?",
                    catalog.version, catalog.priceMinor, catalog.enabled, catalog.id);
            jdbc.update("UPDATE room_type_directory SET max_guests=?,hourly_price_minor=?,package_price_minor=?,"
                            + "package_name=?,package_description=? WHERE id=?",
                    catalog.maxGuests, catalog.hourlyPriceMinor, catalog.packagePriceMinor,
                    catalog.packageName, catalog.packageDescription, catalog.id);
        } catch (DataIntegrityViolationException ex) {
            throw conflict();
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Availability calendar(long typeId, LocalDate start, LocalDate end, boolean stay, Clock clock) {
        if (!StayDates.validRange(start, end, stay, clock)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid date range");
        }
        List<Long> prices = jdbc.queryForList(
                "SELECT price_minor FROM room_type_directory WHERE id=? AND enabled=TRUE", Long.class, typeId);
        if (prices.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        Map<Long, List<Interval>> rooms = new LinkedHashMap<>();
        jdbc.query("SELECT r.id, o.start_ms, o.end_ms FROM room_directory r "
                        + "LEFT JOIN room_occupancy o ON o.room_id=r.id AND o.active=TRUE AND o.start_ms<? AND o.end_ms>? "
                        + "WHERE r.room_type_id=? AND r.enabled=TRUE",
                row -> {
                    List<Interval> occupied = rooms.computeIfAbsent(row.getLong("id"), id -> new ArrayList<>());
                    long occupiedStart = row.getLong("start_ms");
                    if (!row.wasNull()) {
                        occupied.add(new Interval(occupiedStart, row.getLong("end_ms")));
                    }
                }, StayDates.checkOut(end).toEpochMilli(), StayDates.checkIn(start).toEpochMilli(), typeId);

        Instant asOf = clock.instant();
        Availability result = new Availability();
        result.roomTypeId = typeId;
        result.priceMinor = prices.get(0);
        result.asOf = asOf.toString();
        if (stay) {
            result.availableCount = available(rooms, start, end, asOf);
        } else {
            for (LocalDate day = start; day.isBefore(end); day = day.plusDays(1)) {
                result.days.add(new Availability.Day(day.toString(), available(rooms, day, day.plusDays(1), asOf),
                        result.priceMinor));
            }
        }
        return result;
    }

    private static int available(Map<Long, List<Interval>> rooms, LocalDate start, LocalDate end, Instant asOf) {
        Instant checkIn = StayDates.checkIn(start);
        if (checkIn.isBefore(asOf.plusSeconds(1800))) {
            return 0;
        }
        long startMs = checkIn.toEpochMilli();
        long endMs = StayDates.checkOut(end).toEpochMilli();
        return (int) rooms.values().stream().filter(intervals -> intervals.stream()
                .noneMatch(interval -> interval.start < endMs && startMs < interval.end)).count();
    }

    private static void validate(CatalogSnapshot catalog) {
        if (catalog.id < 1 || catalog.hotelId < 1 || catalog.version < 1 || catalog.priceMinor < 1
                || catalog.rooms == null || catalog.maxGuests < 1 || catalog.maxGuests > 6
                || catalog.hourlyPriceMinor < 0 || catalog.packagePriceMinor < 0
                || catalog.packageName == null || catalog.packageName.length() > 100
                || catalog.packageDescription == null || catalog.packageDescription.length() > 500
                || (catalog.packagePriceMinor > 0 && catalog.packageName.trim().isEmpty())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid catalog snapshot");
        }
        Set<Long> ids = new HashSet<>();
        Set<String> numbers = new HashSet<>();
        for (CatalogSnapshot.Room room : catalog.rooms) {
            if (room == null || room.id < 1 || !ids.add(room.id) || room.number == null
                    || !room.number.matches("[A-Za-z0-9-]{1,32}") || !numbers.add(room.number)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid room in catalog snapshot");
            }
        }
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Catalog identifiers conflict with existing rooms");
    }

    private static final class Interval {
        final long start;
        final long end;

        Interval(long start, long end) {
            this.start = start;
            this.end = end;
        }
    }
}
