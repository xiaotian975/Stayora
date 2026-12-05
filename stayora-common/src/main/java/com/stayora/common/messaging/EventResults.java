package com.stayora.common.messaging;

import java.util.*;

/** Stable consumer contracts shared by producers and receipt probes. */
public final class EventResults {
    private EventResults() { }
    public static final class Target {
        public final String service, group;
        Target(String service,String group) { this.service=service;this.group=group; }
    }
    public static List<Target> targets(String type) {
        List<Target> result=new ArrayList<>();
        if(Arrays.asList("ORDER_CREATED","ORDER_PAID","ORDER_CANCELLED","ORDER_CLOSED","ORDER_COMPLETED").contains(type))
            result.add(new Target("marketing","stayora-marketing-draw-orders"));
        if(Arrays.asList("ORDER_CANCELLED","ORDER_CLOSED","ORDER_COMPLETED","REFUND_REQUESTED").contains(type))
            result.add(new Target("pay","stayora-payment-orders"));
        if("PAYMENT_CAPTURED".equals(type)) result.add(new Target("reserve","stayora-reserve-capture"));
        if("ORDER_CLOSE_DUE".equals(type)) result.add(new Target("reserve","stayora-reserve-close"));
        if("COUPON_GRANT_REQUESTED".equals(type)) result.add(new Target("reserve","stayora-reserve-coupon-grant"));
        if("COUPON_ISSUED".equals(type)) result.add(new Target("marketing","stayora-marketing-coupon-receipt"));
        if(Arrays.asList("ROOM_OCCUPANCY_CHANGED","ROOM_RELEASED","HOTEL_SEARCH_CHANGED","HOTEL_CATALOG_CHANGED").contains(type))
            result.add(new Target("hotel","stayora-hotel-calendar"));
        if("HOTEL_SEARCH_CHANGED".equals(type)) result.add(new Target("hotel","stayora-hotel-search"));
        return result;
    }
    public static long due(long created,int delayLevel) {
        long[] seconds={0,1,5,10,30,60,120,180,240,300,360,420,480,540,600,1200,1800,3600,7200};
        if(delayLevel<0||delayLevel>=seconds.length) throw new IllegalArgumentException("Unsupported delay level");
        return created+seconds[delayLevel]*1000+30000;
    }
    public static final class Probe {
        public String consumer;
        public EventEnvelope event;
        public Probe() { }
        Probe(String consumer,EventEnvelope event){this.consumer=consumer;this.event=event;}
    }
}
