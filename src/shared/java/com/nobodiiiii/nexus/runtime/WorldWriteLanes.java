package com.nobodiiiii.nexus.runtime;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** 按事务授予写槽。同优先级按到达顺序，控制队列先于下一批后台写入。 */
final class WorldWriteLanes {
    static final long BULK_TARGET_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    static final int MAX_BULK_COLUMNS = 4;

    record Metrics(int controlDepth, int bulkDepth, int peakControlDepth, int peakBulkDepth,
                   long maxControlWaitNanos, long maxControlSlotNanos, long maxBulkSlotNanos, long slowBulkSlots) {}

    private final Deque<Object> control = new ArrayDeque<>(), bulk = new ArrayDeque<>();
    private boolean occupied;
    private int peakControl, peakBulk;
    private long maxControlWait, maxControlSlot, maxBulkSlot, slowBulkSlots;

    <T> T write(boolean background, Supplier<T> action) {
        Object ticket = new Object();
        long queuedAt = System.nanoTime();
        Deque<Object> lane = background ? bulk : control;
        synchronized (this) {
            lane.addLast(ticket);
            peakControl = Math.max(peakControl, control.size());
            peakBulk = Math.max(peakBulk, bulk.size());
            try {
                while (occupied || lane.peekFirst() != ticket || background && !control.isEmpty()) wait();
            } catch (InterruptedException stopped) {
                lane.remove(ticket);
                notifyAll();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for world write slot", stopped);
            }
            lane.removeFirst();
            occupied = true;
            if (!background) maxControlWait = Math.max(maxControlWait, System.nanoTime() - queuedAt);
        }
        long acquiredAt = System.nanoTime();
        try { return action.get(); }
        finally {
            synchronized (this) {
                long held = System.nanoTime() - acquiredAt;
                if (background) {
                    maxBulkSlot = Math.max(maxBulkSlot, held);
                    if (held >= BULK_TARGET_NANOS) slowBulkSlots++;
                } else maxControlSlot = Math.max(maxControlSlot, held);
                occupied = false;
                notifyAll();
            }
        }
    }

    synchronized Metrics metrics() {
        return new Metrics(control.size(), bulk.size(), peakControl, peakBulk, maxControlWait, maxControlSlot, maxBulkSlot, slowBulkSlots);
    }
}
