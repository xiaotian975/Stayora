package com.stayora.common.messaging;

public final class OrderEvent {
    public final String orderNo;
    public final long userId;
    public final long orderVersion;
    public final long hotelId;
    public final long roomTypeId;
    public final long startMs;
    public final long endMs;
    public final String tradeNo;

    public OrderEvent(String orderNo, long userId, long orderVersion, long hotelId, long roomTypeId,
                      long startMs, long endMs, String tradeNo) {
        this.orderNo = orderNo;
        this.userId = userId;
        this.orderVersion = orderVersion;
        this.hotelId = hotelId;
        this.roomTypeId = roomTypeId;
        this.startMs = startMs;
        this.endMs = endMs;
        this.tradeNo = tradeNo;
    }
}
