package com.stayora.common.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class BoundedWorker implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final Counter rejected;

    public BoundedWorker(String name, MeterRegistry metrics) {
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), work -> {
            Thread thread = new Thread(work, "stayora-" + name);
            thread.setDaemon(true);
            return thread;
        });
        rejected = metrics.counter("stayora.worker.rejected", "worker", name);
        Gauge.builder("stayora.worker.queued", executor, pool -> pool.getQueue().size())
                .tag("worker", name).register(metrics);
    }

    public void submit(Runnable job) {
        try {
            executor.execute(job);
        } catch (RejectedExecutionException busy) {
            rejected.increment();
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
