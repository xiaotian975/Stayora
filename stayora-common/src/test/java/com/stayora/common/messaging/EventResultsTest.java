package com.stayora.common.messaging;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;
public class EventResultsTest {
    @Test public void registersAllRequiredGroupsWithoutDuplicates() {
        Map<String,Integer> expected=new LinkedHashMap<>();
        expected.put("ORDER_CREATED",1);expected.put("ORDER_PAID",1);expected.put("ORDER_COMPLETED",2);
        expected.put("ORDER_CANCELLED",2);expected.put("ORDER_CLOSED",2);expected.put("REFUND_REQUESTED",1);
        expected.put("PAYMENT_CAPTURED",1);expected.put("ORDER_CLOSE_DUE",1);expected.put("COUPON_GRANT_REQUESTED",1);
        expected.put("COUPON_ISSUED",1);expected.put("HOTEL_SEARCH_CHANGED",2);expected.put("HOTEL_CATALOG_CHANGED",1);
        expected.put("ROOM_OCCUPANCY_CHANGED",1);expected.put("ROOM_RELEASED",1);
        expected.forEach((type,count)->{List<EventResults.Target> rows=EventResults.targets(type);assertEquals((int)count,rows.size());
            Set<String> groups=new HashSet<>();for(EventResults.Target row:rows)assertTrue(groups.add(row.group));});
        assertTrue(EventResults.targets("UNREGISTERED").isEmpty());
    }
    @Test public void neverReplaysDelayedClosureBeforeBrokerDeliveryWindow() {
        assertEquals(31000,EventResults.due(1000,0));assertEquals(1831000,EventResults.due(1000,16));
        assertEquals(41000,EventResults.due(1000,3));
    }
}
