package com.nobodiiiii.nexus.zone;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleConsumer;
import java.util.function.LongSupplier;

/** A wake posted before or during a GLFW wait terminates the current frame deadline. */
public final class ZoneRenderPacer {
    private final AtomicLong wakeSeq = new AtomicLong();
    private final LongSupplier clock;
    private final Runnable post;
    private long lastFrame, acknowledged;
    private boolean stopped;

    public ZoneRenderPacer(LongSupplier clock, Runnable post) {
        this.clock = clock;
        this.post = post;
    }

    public synchronized void wake() {
        if (stopped) return;
        wakeSeq.incrementAndGet();
        post.run();
    }

    /** Wait for an in-flight post and prevent further posts before the window system is closed. */
    public synchronized void stop() { stopped = true; }

    public void waitFrame(int fps, DoubleConsumer waitEvents) {
        long started = clock.getAsLong();
        long deadline = lastFrame + 1_000_000_000L / Math.max(1, fps);
        long seq = acknowledged;
        long remaining = deadline - started;
        while (wakeSeq.get() == seq && remaining > 0) {
            waitEvents.accept(remaining / 1_000_000_000.0);
            remaining = deadline - clock.getAsLong();
        }
        acknowledged = wakeSeq.get();
        lastFrame = clock.getAsLong();
    }
}
