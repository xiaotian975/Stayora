package com.stayora.hotel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class HotelSearch {
    private static final String INDEX = "/stayora-hotels-v1";
    private static final String ALIAS = "/stayora-hotels";
    private static final String SOURCE = "SELECT id,name,latitude,longitude,tags,enabled,search_version FROM hotel";
    private static final RowMapper<Document> DOCUMENT = (row, index) -> new Document(
            row.getLong("id"), row.getString("name"), row.getDouble("latitude"), row.getDouble("longitude"),
            row.getString("tags"), row.getBoolean("enabled"), row.getLong("search_version"));
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final RestTemplate elastic;
    private final ObjectMapper json;
    private final boolean enabled;

    HotelSearch(JdbcTemplate jdbc, RestTemplateBuilder builder, ObjectMapper json,
                @Value("${STAYORA_ES_URL:http://127.0.0.1:19200}") String url,
                @Value("${STAYORA_ES_SEARCH_ENABLED:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.elastic = builder.rootUri(url).setConnectTimeout(Duration.ofSeconds(1))
                .setReadTimeout(Duration.ofSeconds(3)).build();
        this.json = json;
        this.enabled = enabled;
    }

    List<Map<String, Object>> nearby(Double lat, Double lon, Double radiusKm, String query, String tag) {
        if (!coordinate(lat, 90) || !coordinate(lon, 180) ||
                (radiusKm != null && (!Double.isFinite(radiusKm) || radiusKm <= 0 || radiusKm > 500)) ||
                (query != null && (query.trim().isEmpty() || query.length() > 120)) ||
                (tag != null && (tag.trim().isEmpty() || tag.length() > 255))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid hotel search parameters");
        }
        requireEnabled();
        ObjectNode body = json.createObjectNode().put("size", 50);
        ObjectNode bool = body.putObject("query").putObject("bool");
        ArrayNode filters = bool.putArray("filter");
        filters.addObject().putObject("term").put("enabled", true);
        ObjectNode geo = filters.addObject().putObject("geo_distance");
        geo.put("distance", (radiusKm == null ? 10.0 : radiusKm) + "km");
        point(geo.putObject("location"), lat, lon);
        if (tag != null) {
            filters.addObject().putObject("term").put("tags", normalizeTag(tag));
        }
        if (query != null) {
            bool.putArray("must").addObject().putObject("match").putObject("name")
                    .put("query", query.trim()).put("operator", "and");
        }
        ArrayNode sort = body.putArray("sort");
        ObjectNode distance = sort.addObject().putObject("_geo_distance");
        point(distance.putObject("location"), lat, lon);
        distance.put("order", "asc").put("unit", "km").put("distance_type", "arc");
        sort.addObject().put("id", "asc");
        try {
            JsonNode response = elastic.postForObject(ALIAS + "/_search", body, JsonNode.class);
            if (response == null) {
                throw new RestClientException("Missing search response");
            }
            return enrich(response.path("hits").path("hits"));
        } catch (RestClientException failure) {
            throw unavailable(failure);
        }
    }

    long rebuild() {
        requireEnabled();
        try {
            createIndex();
            long lastId = 0;
            long count = 0;
            while (true) {
                List<Document> page = jdbc.query(SOURCE + " WHERE id>? ORDER BY id LIMIT 100", DOCUMENT, lastId);
                if (page.isEmpty()) {
                    break;
                }
                for (Document document : page) {
                    write(document);
                    lastId = document.id;
                    count++;
                }
            }
            elastic.postForLocation(INDEX + "/_refresh", null);
            return count;
        } catch (RestClientException failure) {
            throw unavailable(failure);
        }
    }

    void indexHotel(long id) {
        Document document = jdbc.queryForObject(SOURCE + " WHERE id=?", DOCUMENT, id);
        try {
            write(document);
        } catch (HttpClientErrorException.NotFound missingIndex) {
            createIndex();
            write(document);
        }
    }

    private void createIndex() {
        ObjectNode body = json.createObjectNode();
        body.putObject("settings").put("number_of_shards", 1).put("number_of_replicas", 0);
        body.putObject("aliases").putObject("stayora-hotels");
        ObjectNode fields = body.putObject("mappings").put("dynamic", "strict").putObject("properties");
        fields.putObject("id").put("type", "long");
        fields.putObject("name").put("type", "text").putObject("fields").putObject("raw").put("type", "keyword");
        fields.putObject("tags").put("type", "keyword");
        fields.putObject("location").put("type", "geo_point");
        fields.putObject("enabled").put("type", "boolean");
        try {
            elastic.put(INDEX, body);
        } catch (HttpClientErrorException.BadRequest failure) {
            if (!failure.getResponseBodyAsString().contains("resource_already_exists_exception")) {
                throw failure;
            }
        }
    }

    private void write(Document hotel) {
        ObjectNode body = json.createObjectNode().put("id", hotel.id).put("name", hotel.name)
                .put("enabled", hotel.enabled);
        point(body.putObject("location"), hotel.lat, hotel.lon);
        ArrayNode tags = body.putArray("tags");
        Arrays.stream(hotel.tags.split(",")).map(HotelSearch::normalizeTag)
                .filter(tag -> !tag.isEmpty()).distinct().forEach(tags::add);
        try {
            elastic.put(ALIAS + "/_doc/{id}?version={version}&version_type=external_gte&require_alias=true",
                    body, hotel.id, hotel.version);
        } catch (HttpClientErrorException.Conflict obsolete) {
            if (!obsolete.getResponseBodyAsString().contains("version_conflict_engine_exception")) {
                throw obsolete;
            }
        }
    }

    private List<Map<String, Object>> enrich(JsonNode hits) {
        List<Long> ids = new ArrayList<>();
        hits.forEach(hit -> ids.add(hit.path("_source").path("id").asLong()));
        if (ids.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, List<Map<String, Object>>> available = new LinkedHashMap<>();
        named.query("SELECT h.id AS hotel_id,t.id,t.name,t.price_minor FROM hotel h "
                        + "LEFT JOIN room_type t ON t.hotel_id=h.id AND t.enabled=TRUE "
                        + "WHERE h.enabled=TRUE AND h.id IN (:ids) ORDER BY h.id,t.id",
                Collections.singletonMap("ids", ids), row -> {
                    long hotelId = row.getLong("hotel_id");
                    List<Map<String, Object>> types = available.computeIfAbsent(hotelId, ignored -> new ArrayList<>());
                    long typeId = row.getLong("id");
                    if (!row.wasNull()) {
                        Map<String, Object> type = new LinkedHashMap<>();
                        type.put("id", typeId);
                        type.put("name", row.getString("name"));
                        type.put("priceMinor", row.getLong("price_minor"));
                        types.add(type);
                    }
                });
        List<Map<String, Object>> results = new ArrayList<>();
        hits.forEach(hit -> {
            JsonNode source = hit.path("_source");
            long id = source.path("id").asLong();
            List<Map<String, Object>> types = available.get(id);
            if (types != null) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("id", id);
                result.put("name", source.path("name").asText());
                result.put("latitude", source.path("location").path("lat").asDouble());
                result.put("longitude", source.path("location").path("lon").asDouble());
                List<String> tags = new ArrayList<>();
                source.path("tags").forEach(tag -> tags.add(tag.asText()));
                result.put("tags", tags.stream().collect(Collectors.joining(",")));
                result.put("distanceKm", hit.path("sort").path(0).asDouble());
                result.put("roomTypes", types);
                results.add(result);
            }
        });
        return results;
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Hotel search disabled");
        }
    }

    private static ResponseStatusException unavailable(RestClientException failure) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Hotel search unavailable", failure);
    }

    private static String normalizeTag(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean coordinate(Double value, int max) {
        return value != null && Double.isFinite(value) && Math.abs(value) <= max;
    }

    private static void point(ObjectNode location, double lat, double lon) {
        location.put("lat", lat).put("lon", lon);
    }

    private static final class Document {
        final long id;
        final String name;
        final double lat;
        final double lon;
        final String tags;
        final boolean enabled;
        final long version;

        Document(long id, String name, double lat, double lon, String tags, boolean enabled, long version) {
            this.id = id;
            this.name = name;
            this.lat = lat;
            this.lon = lon;
            this.tags = tags;
            this.enabled = enabled;
            this.version = version;
        }
    }
}
