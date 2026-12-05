package com.stayora.reserve.catalog;

import com.stayora.common.catalog.StayPlan;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class StayQuotes {
    private final JdbcTemplate jdbc;
    public StayQuotes(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, Object> quote(long typeId, StayPlan plan) {
        try {
            plan.validatePlan();
            if (!plan.validAt(Clock.systemUTC())) throw new IllegalArgumentException("INVALID_STAY_DATES");
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM room_type_directory WHERE id=? AND enabled=TRUE", typeId);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ROOM_TYPE_NOT_FOUND");
        Map<String, Object> product = rows.get(0);
        long total;
        try {
            total = plan.price(((Number) product.get("price_minor")).longValue(),
                    ((Number) product.get("hourly_price_minor")).longValue(),
                    ((Number) product.get("package_price_minor")).longValue(), ((Number) product.get("max_guests")).intValue());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, invalid.getMessage());
        }
        Integer available = jdbc.queryForObject("SELECT COUNT(*) FROM room_directory r WHERE r.room_type_id=? AND r.enabled=TRUE "
                        + "AND NOT EXISTS(SELECT 1 FROM room_occupancy o WHERE o.room_id=r.id AND o.active=TRUE AND o.start_ms<? AND o.end_ms>?)",
                Integer.class, typeId, plan.endMs(), plan.startMs());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("roomTypeId", typeId); result.put("bookingType", plan.bookingType);
        result.put("adults", plan.adults); result.put("children", plan.children);
        result.put("maxGuests", product.get("max_guests")); result.put("availableCount", available);
        result.put("units", plan.units()); result.put("unit", "HOURLY".equals(plan.bookingType) ? "HOUR" : "NIGHT");
        result.put("priceMinor", total / plan.units()); result.put("totalMinor", total); result.put("currency", "CNY");
        result.put("startsAt", Instant.ofEpochMilli(plan.startMs()).atZone(com.stayora.common.catalog.StayDates.ZONE).toOffsetDateTime().toString());
        result.put("endsAt", Instant.ofEpochMilli(plan.endMs()).atZone(com.stayora.common.catalog.StayDates.ZONE).toOffsetDateTime().toString());
        result.put("packageName", "PACKAGE".equals(plan.bookingType) ? product.get("package_name") : "");
        result.put("packageDescription", "PACKAGE".equals(plan.bookingType) ? product.get("package_description") : "");
        result.put("asOf", Instant.now().toString());
        return result;
    }
}
