package com.nobodiiiii.nexus.zone;

import java.util.Objects;
import java.util.function.LongSupplier;

/** When the peer cannot contribute visible pixels, keep only the preparation near the boundary. */
public final class ZoneRenderSchedule {
    public static final long PREDICTION = 200_000_000L;
    public static final long INITIAL_WARMUP = 250_000_000L;
    private static final long QUIET = 500_000_000L;

    public enum Mode { IDLE_FAR, PREWARM_NEAR, ACTIVE_HYBRID }

    public record Decision(Mode mode, long sequence) {
        public boolean hybrid() { return mode == Mode.ACTIVE_HYBRID; }
        public boolean prepares() { return mode != Mode.IDLE_FAR; }
    }

    private final LongSupplier clock;
    private Decision decision = new Decision(Mode.PREWARM_NEAR, 0);
    private long quietSince;
    private boolean quiet;

    public ZoneRenderSchedule(LongSupplier clock) { this.clock = Objects.requireNonNull(clock); }

    public Decision reset() {
        quiet = false;
        return set(Mode.PREWARM_NEAR);
    }

    public Decision update(double distance, double speed, long warmupP99, boolean visible,
                           boolean predictedVisible, boolean handoff) {
        if (visible) {
            quiet = false;
            return set(Mode.ACTIVE_HYBRID);
        }
        long now = clock.getAsLong();
        double enter = enterDistance(speed, warmupP99);
        if (predictedVisible || handoff || distance <= enter || decision.mode != Mode.IDLE_FAR && distance <= enter + 4) {
            quiet = false;
            return set(Mode.PREWARM_NEAR);
        }
        if (decision.mode == Mode.IDLE_FAR) return decision;
        if (!quiet) quietSince = now;
        quiet = true;
        return set(now - quietSince >= QUIET ? Mode.IDLE_FAR : Mode.PREWARM_NEAR);
    }

    private Decision set(Mode mode) {
        if (decision.mode != mode) decision = new Decision(mode, Math.addExact(decision.sequence, 1));
        return decision;
    }

    public static double enterDistance(double blocksPerSecond, long warmupNanos) {
        return Math.max(8, Math.max(0, blocksPerSecond) * ((Math.max(0, warmupNanos) + PREDICTION) / 1_000_000_000.0));
    }

    /** A distant box can still be in view. Keep its GPU supply independent of window visibility. */
    public static final class WindowParking {
        private long farSince;
        private boolean far;
        private volatile boolean parked;

        public boolean parked() { return parked; }

        public void reset() {
            far = false;
            parked = false;
        }

        public void update(double distance, double speed, long warmup, boolean crossing, long now) {
            double enter = enterDistance(speed, warmup);
            if (crossing || !Double.isFinite(distance) || distance <= enter) {
                reset();
            } else if (!parked) {
                if (distance <= enter + 4) far = false;
                else if (!far) {
                    far = true;
                    farSince = now;
                } else if (now - farSince >= QUIET) parked = true;
            }
        }
    }
}
