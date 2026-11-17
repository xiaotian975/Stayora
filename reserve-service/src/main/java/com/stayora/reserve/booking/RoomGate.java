package com.stayora.reserve.booking;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class RoomGate {
    private final JdbcTemplate jdbc;

    RoomGate(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    String lockRunningNamespace() {
        return jdbc.queryForObject("SELECT state,active_namespace FROM room_maintenance WHERE id=1 FOR SHARE",
                (row, index) -> "RUNNING".equals(row.getString("state")) ? row.getString("active_namespace") : null);
    }
}
