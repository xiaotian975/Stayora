package com.stayora.hotel;

import com.stayora.common.messaging.EventEnvelope;
import com.stayora.common.messaging.EventHandler;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "STAYORA_ES_SEARCH_ENABLED", havingValue = "true")
class HotelSearchEvents implements EventHandler {
    private final HotelSearch search;

    HotelSearchEvents(HotelSearch search) {
        this.search = search;
    }

    @Override public String group() { return "stayora-hotel-search"; }
    @Override public String tags() { return "HOTEL_SEARCH_CHANGED"; }

    @Override
    public void handle(EventEnvelope event) {
        search.indexHotel(Long.parseLong(event.aggregateId));
    }
}
