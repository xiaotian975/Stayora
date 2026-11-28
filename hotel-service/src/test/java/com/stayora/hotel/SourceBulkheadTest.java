package com.stayora.hotel;

import java.util.concurrent.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class SourceBulkheadTest {
    @Test
    public void waiterUsesReleasedCapacityWithoutIncreasingConcurrency() throws Exception {
        SourceBulkhead gate = new SourceBulkhead(1, 1, 1000);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        gate.acquire();
        try {
            Future<Boolean> waiting = executor.submit(() -> {
                gate.acquire();
                try { return true; } finally { gate.release(); }
            });
            awaitQueued(gate);
            assertFalse(waiting.isDone());
            gate.release();
            assertTrue(waiting.get(2, TimeUnit.SECONDS));
            assertEquals(0, gate.queued());
        } finally { executor.shutdownNow(); }
    }

    @Test
    public void waitingQueueIsBoundedAndTimeoutDoesNotLeakCapacity() throws Exception {
        SourceBulkhead gate = new SourceBulkhead(1, 1, 500);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        gate.acquire();
        try {
            Future<?> waiting = executor.submit(() -> { gate.acquire(); return null; });
            awaitQueued(gate);
            try { gate.acquire(); fail("Full waiting queue must reject"); }
            catch (RejectedExecutionException full) { assertEquals("source_queue_full", full.getMessage()); }
            try { waiting.get(2, TimeUnit.SECONDS); fail("Occupied source must time out"); }
            catch (ExecutionException failed) {
                assertTrue(failed.getCause() instanceof RejectedExecutionException);
                assertEquals("source_queue_timeout", failed.getCause().getMessage());
            }
            assertEquals(0, gate.queued());
            gate.release();
            gate.acquire();
            gate.release();
        } finally { executor.shutdownNow(); }
    }

    @Test
    public void interruptedWaiterReleasesItsQueueSlot() throws Exception {
        SourceBulkhead gate = new SourceBulkhead(1, 1, 1000);
        gate.acquire();
        CountDownLatch interrupted = new CountDownLatch(1);
        Thread waiter = new Thread(() -> {
            try { gate.acquire(); }
            catch (InterruptedException expected) { interrupted.countDown(); }
        });
        try {
            waiter.start();
            awaitQueued(gate);
            waiter.interrupt();
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            assertEquals(0, gate.queued());
            gate.release();
            gate.acquire();
            gate.release();
        } finally { waiter.interrupt(); waiter.join(2000); }
    }

    private void awaitQueued(SourceBulkhead gate) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (gate.queued() == 0 && System.nanoTime() < deadline) { Thread.sleep(1); }
        assertEquals(1, gate.queued());
    }
}
