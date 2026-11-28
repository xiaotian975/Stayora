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
        this(name, metrics, 1);
    }

    public BoundedWorker(String name, MeterRegistry metrics, int concurrency) {
        if (concurrency < 1 || concurrency > 8) {
            throw new IllegalArgumentException("Worker concurrency must be between 1 and 8");
        }
        executor = new ThreadPoolExecutor(concurrency, concurrency, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(concurrency), work -> {
            Thread thread = new Thread(work, "stayora-" + name);
            thread.setDaemon(true);
            return thread;
        });
        rejected = metrics.counter("stayora.worker.rejected", "worker", name);
        Gauge.builder("stayora.worker.queued", executor, pool -> pool.getQueue().size())
                .tag("worker", name).register(metrics);
        Gauge.builder("stayora.worker.active", executor, ThreadPoolExecutor::getActiveCount)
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
