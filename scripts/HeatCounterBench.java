import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

public final class HeatCounterBench {
    private static final int THREADS = 20;
    private static final int INCREMENTS = 5000;

    public static void main(String[] args) throws InterruptedException {
        for (int round = 0; round < 8; round++) {
            AtomicInteger atomic = new AtomicInteger();
            LongAdder adder = new LongAdder();
            long atomicNanos;
            long adderNanos;
            if (round % 2 == 0) {
                atomicNanos = measure(atomic::incrementAndGet, atomic::get);
                adderNanos = measure(adder::increment, adder::sum);
            } else {
                adderNanos = measure(adder::increment, adder::sum);
                atomicNanos = measure(atomic::incrementAndGet, atomic::get);
            }
            if (round >= 3) {
                System.out.printf("%d threads x %d operations: AtomicInteger %.3f ms, LongAdder %.3f ms%n",
                        THREADS, INCREMENTS, atomicNanos / 1000000.0, adderNanos / 1000000.0);
            }
        }
    }

    private static long measure(Runnable increment, LongSupplier sum) throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(THREADS);
        for (int i = 0; i < THREADS; i++) {
            new Thread(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int j = 0; j < INCREMENTS; j++) {
                        increment.run();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        ready.await();
        long began = System.nanoTime();
        start.countDown();
        done.await();
        long elapsed = System.nanoTime() - began;
        if (sum.getAsLong() != (long) THREADS * INCREMENTS) {
            throw new AssertionError("Invalid final counter");
        }
        return elapsed;
    }
}
