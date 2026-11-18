package com.stayora.common.messaging;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BoundedWorkerTest {
    @Test
    public void countsRejectedWorkAndCompletesQueuedWorkAfterRecovery() throws InterruptedException {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        try (BoundedWorker worker = new BoundedWorker("test", metrics)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch queuedCompleted = new CountDownLatch(1);
            worker.submit(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                worker.submit(queuedCompleted::countDown);
                worker.submit(queuedCompleted::countDown);
                assertEquals(1.0, metrics.get("stayora.worker.queued").gauge().value(), 0.0);
                assertEquals(1.0, metrics.get("stayora.worker.rejected").counter().count(), 0.0);
                assertEquals(1L, queuedCompleted.getCount());
            } finally {
                release.countDown();
            }
            assertTrue(queuedCompleted.await(2, TimeUnit.SECONDS));
        } finally {
            metrics.close();
        }
    }
}
