package com.stayora.reserve.booking;

/** Probe fixture only: observes whether advice runs before/after a real method body. */
public class BookingHold {
    public static volatile int writes;
    public String execute(String operation, String script, State state, String namespace) { writes++; return "HELD"; }
    public void invalidateLocal(String scope) { writes++; }
    public static final class State { public final String requestId; public State(String id) { requestId = id; } }
}
