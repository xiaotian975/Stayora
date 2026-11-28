package com.stayora.reserve.booking;
public class BookingService {
    private final BookingStore store;
    private final BookingPlacement placement;
    public BookingService(BookingStore store, BookingPlacement placement) { this.store=store; this.placement=placement; }
    public void submit(long id, String key, String unused) { store.prepare(id,key,unused); placement.place(); }
}
