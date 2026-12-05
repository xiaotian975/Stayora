package com.stayora.common;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Queue readers must remove or defer each visited item beyond their fixed cutoff. */
public final class BatchDrain {
    private BatchDrain() { }
    public static <T> int run(long budgetMillis, Supplier<List<T>> page, Consumer<T> visit) {
        long deadline = System.nanoTime() + budgetMillis * 1000000L;
        int count = 0;
        for (int batch = 0; batch < 100 && System.nanoTime() < deadline; batch++) {
            List<T> items = page.get();
            if (items.isEmpty()) break;
            for (T item : items) {
                if (System.nanoTime() >= deadline) return count;
                visit.accept(item);
                count++;
            }
        }
        return count;
    }
}
