package com.stayora.reserve.booking;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class OrderLocation {
    private final JdbcTemplate jdbc;

    OrderLocation(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    String lockNumber(String number) {
        return table(jdbc.queryForList("SELECT archived FROM order_identity WHERE order_no=? FOR UPDATE",
                Boolean.class, number));
    }

    String lockId(long id) {
        return table(jdbc.queryForList("SELECT archived FROM order_identity WHERE id=? FOR UPDATE",
                Boolean.class, id));
    }

    private String table(List<Boolean> locations) {
        if (locations.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND");
        }
        return locations.get(0) ? "orders_history" : "orders";
    }
}
