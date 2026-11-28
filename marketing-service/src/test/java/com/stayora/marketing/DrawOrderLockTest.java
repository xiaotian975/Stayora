package com.stayora.marketing;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.junit.Assert.*;

public class DrawOrderLockTest {
    @Test
    public void creationAndPaymentProjectOrdersWithoutSerializingOnPrizeInventory() {
        for (String status : Arrays.asList("PENDING_PAYMENT", "PAID")) {
            RecordingJdbc jdbc = new RecordingJdbc();
            service(jdbc).applyOrderEvent("order", 7, 1, status);
            assertEquals("order", jdbc.locks.get(0));
            assertEquals(1, jdbc.locks.size());
            assertEquals(1, jdbc.projectedVersion);
            assertEquals(status, jdbc.projectedStatus);
            assertEquals(0, jdbc.stockWrites);
        }
    }

    @Test
    public void cancellationKeepsInventoryBeforeOrderLockAndReturnsPendingPrizeOnce() {
        RecordingJdbc jdbc = new RecordingJdbc();
        service(jdbc).applyOrderEvent("order", 7, 2, "CANCELLED");
        assertEquals(Arrays.asList("inventory", "order"), jdbc.locks);
        assertEquals(1, jdbc.stockWrites);
        assertEquals(1, jdbc.returnedLedger);
    }

    @Test
    public void lateCreationCannotReopenTerminalOrder() {
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.currentVersion = 2;
        jdbc.currentStatus = "CANCELLED";
        service(jdbc).applyOrderEvent("order", 7, 1, "PENDING_PAYMENT");
        assertEquals(0, jdbc.projectedVersion);
        assertEquals(0, jdbc.stockWrites);
    }

    private DrawService service(RecordingJdbc jdbc) {
        return new DrawService(jdbc, null, null, 25, "42", true);
    }

    private static class RecordingJdbc extends JdbcTemplate {
        final List<String> locks = new ArrayList<>();
        long currentVersion;
        String currentStatus = "PENDING_PAYMENT";
        long projectedVersion;
        String projectedStatus;
        int stockWrites;
        int returnedLedger;

        private <T> T map(RowMapper<T> mapper) {
            ResultSet row = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, arguments) -> {
                        if (method.getName().equals("getLong")) { return ((Integer) arguments[0]) == 1 ? 7L : currentVersion; }
                        if (method.getName().equals("getString")) { return currentStatus; }
                        if (method.getName().equals("getInt")) { return 10; }
                        throw new UnsupportedOperationException(method.getName());
                    });
            try { return mapper.mapRow(row, 0); } catch (java.sql.SQLException failure) { throw new RuntimeException(failure); }
        }

        @Override public <T> T queryForObject(String sql, RowMapper<T> mapper, Object... args) {
            locks.add("inventory");
            return map(mapper);
        }

        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            locks.add("order");
            return Collections.singletonList(map(mapper));
        }

        @Override public int update(String sql, Object... args) {
            if (sql.startsWith("UPDATE draw_order SET")) {
                projectedVersion = ((Number) args[0]).longValue();
                projectedStatus = (String) args[1];
            }
            if (sql.startsWith("UPDATE draw_activity SET")) { stockWrites++; }
            if (sql.startsWith("INSERT INTO prize_ledger")) {
                assertEquals("RETURNED", args[2]);
                assertEquals(1, args[3]);
                returnedLedger++;
            }
            return 1;
        }
    }
}
