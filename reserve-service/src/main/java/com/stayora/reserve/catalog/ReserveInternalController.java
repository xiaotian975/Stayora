package com.stayora.reserve.catalog;

import com.stayora.common.catalog.Availability;
import com.stayora.common.catalog.CatalogSnapshot;
import com.stayora.common.catalog.StayDates;
import com.stayora.common.security.SharedSecrets;
import java.time.Clock;
import java.time.LocalDate;
import javax.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/internal/catalog")
public class ReserveInternalController {
    private final ReserveCatalog catalog;
    private final StayQuotes quotes;
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final byte[] internalKey;
    private final int internalPort;
    private final HttpServletRequest request;
    private final Clock clock = Clock.systemUTC();

    public ReserveInternalController(ReserveCatalog catalog, StayQuotes quotes, JdbcTemplate jdbc, Environment environment,
                                     HttpServletRequest request, @Value("${STAYORA_CATALOG_PORT:18183}") int internalPort,
                                     @Value("${STAYORA_CATALOG_SECRET:}") String secret) {
        this.catalog = catalog;
        this.quotes = quotes;
        this.jdbc = jdbc;
        this.environment = environment;
        this.request = request;
        this.internalPort = internalPort;
        this.internalKey = secret.isEmpty() ? null : SharedSecrets.requireKey(secret, "STAYORA_CATALOG_SECRET");
    }

    @PutMapping("/room-types/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void sync(@RequestHeader(value = "X-Stayora-Catalog-Key", required = false) String key,
                     @PathVariable long id, @RequestBody CatalogSnapshot snapshot) {
        authorize(key);
        if (id != snapshot.id) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Room type ID does not match path");
        }
        catalog.apply(snapshot);
    }

    @GetMapping("/room-types/{id}/availability")
    public Availability availability(@RequestHeader(value = "X-Stayora-Catalog-Key", required = false) String key,
                                     @PathVariable long id,
                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
                                     @RequestParam(defaultValue = "false") boolean stay) {
        authorize(key);
        return catalog.calendar(id, startDate, endDate, stay, clock);
    }

    @PostMapping("/demo-occupancy")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void demoOccupancy(@RequestHeader(value = "X-Stayora-Catalog-Key", required = false) String key,
                              @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate baseDate,
                              @RequestParam(defaultValue = "42") long seed) {
        authorize(key);
        if (!environment.acceptsProfiles(Profiles.of("demo"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        for (long roomId : new long[] {1011, 1012, 1021}) {
            if (jdbc.queryForList("SELECT room_id FROM room_guard WHERE room_id=? FOR UPDATE",
                    Long.class, roomId).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Synchronize the demo catalog first");
            }
        }
        jdbc.update("DELETE FROM room_occupancy WHERE seed_key LIKE 'phase1-demo:%'");
        long firstRoom = new java.util.Random(seed).nextBoolean() ? 1011L : 1012L;
        long secondRoom = firstRoom == 1011L ? 1012L : 1011L;
        insertProbe("first", firstRoom, baseDate.plusDays(1));
        insertProbe("second", secondRoom, baseDate.plusDays(2));
        insertProbe("single", 1021L, baseDate.plusDays(3));
    }

    @PostMapping("/room-types/{id}/quote")
    public java.util.Map<String, Object> quote(@RequestHeader(value = "X-Stayora-Catalog-Key", required = false) String key,
                                              @PathVariable long id, @RequestBody com.stayora.common.catalog.StayPlan plan) {
        authorize(key);
        return quotes.quote(id, plan);
    }

    @org.springframework.web.bind.annotation.InitBinder
    void directFields(org.springframework.web.bind.WebDataBinder binder) {binder.initDirectFieldAccess();}

    @GetMapping("/room-types/{id}/quote")
    public java.util.Map<String,Object> readQuote(@RequestHeader(value="X-Stayora-Catalog-Key",required=false) String key,
            @PathVariable long id, @org.springframework.web.bind.annotation.ModelAttribute com.stayora.common.catalog.StayPlan plan) {
        authorize(key); return quotes.quote(id,plan);
    }

    private void insertProbe(String slot, long room, LocalDate date) {
        jdbc.update("INSERT INTO room_occupancy(room_id,start_ms,end_ms,seed_key) VALUES(?,?,?,?)",
                room, StayDates.checkIn(date).toEpochMilli(), StayDates.checkOut(date.plusDays(1)).toEpochMilli(),
                "phase1-demo:" + slot);
    }

    private void authorize(String key) {
        if (request.getLocalPort() != internalPort) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (internalKey == null || !SharedSecrets.matches(internalKey, key)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
