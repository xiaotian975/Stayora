package com.stayora.hotel;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounds both active source calls and callers waiting briefly for a permit. */
final class SourceBulkhead {
    private final Semaphore active;
    private final Semaphore waiters;
    private final int waitingCapacity;
    private final long waitMillis;

    SourceBulkhead(int concurrency, int waitingCapacity, long waitMillis) {
        if (concurrency < 1 || waitingCapacity < 1 || waitMillis < 1) {
            throw new IllegalArgumentException("Invalid source admission limits");
        }
        this.active = new Semaphore(concurrency, true);
        this.waiters = new Semaphore(waitingCapacity);
        this.waitingCapacity = waitingCapacity;
        this.waitMillis = waitMillis;
    }

    void acquire() throws InterruptedException {
        if (Thread.interrupted()) { throw new InterruptedException(); }
        if (active.tryAcquire()) { return; }
        if (!waiters.tryAcquire()) { throw new RejectedExecutionException("source_queue_full"); }
        try {
            if (!active.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
                throw new RejectedExecutionException("source_queue_timeout");
            }
        } finally {
            waiters.release();
        }
    }

    void release() { active.release(); }
    int queued() { return waitingCapacity - waiters.availablePermits(); }
}
