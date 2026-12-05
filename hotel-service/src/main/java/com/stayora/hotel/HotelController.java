package com.stayora.hotel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stayora.common.catalog.Availability;
import com.stayora.common.traffic.TrafficControl;
import com.stayora.common.catalog.StayDates;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class HotelController {
    private final HotelCatalog catalog;
    private final HotelSearch search;
    private final HotelCache cache;
    private final HotelHeat heat;
    private final ObjectMapper json;
    private final RestTemplate reserve;
    private final CatalogPeer catalogPeer;
    private final TrafficControl traffic;
    private final Environment environment;
    private final Clock clock = Clock.systemUTC();

    public HotelController(HotelCatalog catalog, HotelSearch search, HotelCache cache, HotelHeat heat,
                           ObjectMapper json, CatalogPeer catalogPeer, Environment environment, TrafficControl traffic) {
        this.catalog = catalog;
        this.search = search;
        this.cache = cache;
        this.heat = heat;
        this.json = json;
        this.environment = environment;
        this.catalogPeer = catalogPeer;
        this.traffic = traffic;
        this.reserve = catalogPeer.writes();
    }

    @GetMapping("/hotels/search")
    public List<Map<String, Object>> hotels(@RequestParam(required = false) Double lat,
                                             @RequestParam(required = false) Double lon,
                                             @RequestParam(required = false) Double radiusKm,
                                             @RequestParam(required = false) String q,
                                             @RequestParam(required = false) String tag) {
        if (lat == null && lon == null && radiusKm == null && q == null && tag == null) {
            return catalog.hotels();
        }
        return search.nearby(lat, lon, radiusKm, q, tag);
    }

    @PostMapping("/operator/hotels/search/rebuild")
    public Map<String, Long> rebuildSearch() {
        return java.util.Collections.singletonMap("indexed", search.rebuild());
    }

    @GetMapping("/hotels/{id}")
    public ObjectNode detail(@PathVariable long id) {
        ObjectNode result = cache.get("h" + id, "detail", () -> catalog.detail(id));
        if (result == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Hotel not found");
        }
        return result;
    }

    @GetMapping("/hotels/{id}/room-types")
    public List<Map<String, Object>> roomTypes(@PathVariable long id) {
        return catalog.roomTypes(id);
    }

    @GetMapping("/room-types/{id}/calendar")
    public Availability calendar(@PathVariable long id,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                                 @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        LocalDate start = startDate == null ? LocalDate.now(clock.withZone(StayDates.ZONE)) : startDate;
        LocalDate end = endDate == null ? start.plusDays(14) : endDate;
        Availability result = traffic.request(TrafficControl.CALENDAR, Long.toString(id), () -> availability(id, start, end, false));
        heat.record(id);
        return result;
    }

    @PostMapping("/room-types/{id}/quote")
    public Object quote(@PathVariable long id, @RequestBody com.stayora.common.catalog.StayPlan plan) {
        try { plan.validatePlan(); if(!plan.validAt(clock)) throw new IllegalArgumentException("Invalid dates"); }
        catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage()); }
        if (!catalog.visibleType(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room type not found");
        String key="quote/"+json.valueToTree(plan).toString();
        Object result=traffic.request(TrafficControl.CALENDAR, Long.toString(id),
                () -> cache.get("t"+id,key,() -> traffic.dependency("catalog.read",() -> catalogPeer.quote(id,plan))));
        heat.record(id); return result;
    }

    @GetMapping("/room-types/{id}/availability")
    public Availability stay(@PathVariable long id,
                             @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate checkInDate,
                             @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate checkOutDate) {
        return traffic.request(TrafficControl.CALENDAR, Long.toString(id), () -> availability(id, checkInDate, checkOutDate, true));
    }

    public Availability availability(long id, LocalDate from, LocalDate to, boolean stay) {
        if (!StayDates.validRange(from, to, stay, clock)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid date range");
        }
        if (id <= 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room type not found");
        }
        ObjectNode result = cache.get("t" + id, from + "/" + to + "/" + stay,
                () -> readAvailability(id, from, to, stay));
        if (result == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Room type not found");
        }
        return json.convertValue(result, Availability.class);
    }

    private Availability readAvailability(long id, LocalDate from, LocalDate to, boolean stay) {
        if (!catalog.visibleType(id)) {
            return null;
        }
        return traffic.dependency("catalog.read", () -> catalogPeer.availability(id, from, to, stay));
    }

    @PutMapping("/operator/hotels/{id}")
    public ResponseEntity<Map<String, Object>> hotel(@PathVariable long id, @RequestBody HotelCatalog.HotelInfo info) {
        return sync(catalog.saveHotel(id, info));
    }

    @PutMapping("/operator/hotels/{hotelId}/room-types/{id}")
    public ResponseEntity<Map<String, Object>> type(@PathVariable long hotelId, @PathVariable long id,
                                                    @RequestBody HotelCatalog.TypeInfo info) {
        return sync(catalog.saveRoomType(hotelId, id, info));
    }

    @PutMapping("/operator/hotels/{hotelId}/room-types/{typeId}/rooms/{id}")
    public ResponseEntity<Map<String, Object>> room(@PathVariable long hotelId, @PathVariable long typeId,
                                                    @PathVariable long id, @RequestBody HotelCatalog.RoomInfo info) {
        return sync(catalog.saveRoom(hotelId, typeId, id, info));
    }

    @PostMapping("/operator/catalog/sync")
    public ResponseEntity<Map<String, Object>> syncAll() {
        return sync(catalog.typeIds());
    }

    @PostMapping("/operator/catalog/demo-occupancy")
    public ResponseEntity<Void> demoOccupancy(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate baseDate,
            @RequestParam(defaultValue = "42") long seed) {
        if (!environment.acceptsProfiles(Profiles.of("demo"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            reserve.postForLocation("/internal/catalog/demo-occupancy?baseDate={baseDate}&seed={seed}",
                    null, baseDate, seed);
            return ResponseEntity.noContent().build();
        } catch (RestClientException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Demo occupancy seed failed", failure);
        }
    }

    private ResponseEntity<Map<String, Object>> sync(List<Long> typeIds) {
        List<Long> pending = new ArrayList<>();
        for (Long id : typeIds) {
            try {
                reserve.exchange("/internal/catalog/room-types/{id}", HttpMethod.PUT,
                        new HttpEntity<>(catalog.snapshot(id)), Void.class, id);
            } catch (RestClientException failure) {
                pending.add(id);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", pending.isEmpty() ? "APPLIED" : "PROCESSING");
        result.put("pendingRoomTypeIds", pending);
        return ResponseEntity.status(pending.isEmpty() ? HttpStatus.OK : HttpStatus.ACCEPTED).body(result);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CONFLICT)
    public void conflictingCatalogChange() {
    }
}
