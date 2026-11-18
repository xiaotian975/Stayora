package com.stayora.hotel;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Component
class HotelHeat {
    private final Cache<Long, LongAdder> calendarHits = Caffeine.newBuilder().maximumSize(10000).build();

    void record(long roomTypeId) {
        calendarHits.get(roomTypeId, key -> new LongAdder()).increment();
    }

    long count(long roomTypeId) {
        LongAdder hits = calendarHits.getIfPresent(roomTypeId);
        return hits == null ? 0 : hits.sum();
    }
}

@RestController
class HotelReadMetrics {
    private final HotelHeat heat;
    private final MeterRegistry metrics;

    HotelReadMetrics(HotelHeat heat, MeterRegistry metrics) {
        this.heat = heat;
        this.metrics = metrics;
    }

    @GetMapping("/operator/hotels/cache/metrics")
    public Map<String, Double> cacheMetrics() {
        Map<String, Double> results = new TreeMap<>();
        metrics.find("stayora.hotel.cache.requests").counters().forEach(counter ->
                results.put(counter.getId().getTag("path"), counter.count()));
        return results;
    }

    @GetMapping("/operator/room-types/{id}/heat")
    public Map<String, Long> calendarHits(@org.springframework.web.bind.annotation.PathVariable long id) {
        return java.util.Collections.singletonMap("calendarHits", heat.count(id));
    }
}
