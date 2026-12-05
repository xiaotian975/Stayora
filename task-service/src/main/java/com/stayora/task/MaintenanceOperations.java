package com.stayora.task;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
public class MaintenanceOperations {
    private final JdbcTemplate jdbc;
    public MaintenanceOperations(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @GetMapping("/operator/maintenance/runs")
    public Object runs(@RequestParam(defaultValue="9223372036854775807") long beforeId,@RequestParam(defaultValue="50") int limit) {
        if(beforeId<1||limit<1||limit>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return jdbc.queryForList("SELECT * FROM maintenance_run WHERE id<? ORDER BY id DESC LIMIT ?",beforeId,limit);
    }
}
