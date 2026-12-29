package com.nobodiiiii.nexus.zone;

import java.util.UUID;

/** Client-thread state for one physical press. A continuation can only start a
 * new block pick, never an entity attack or a repeat of the previous callback. */
public final class ZoneDigInput {
    public enum Step { LOCAL, HOLD, RELEASE, DELAY, REPICK }
    public enum Result { END, REMOVED, RETARGET }

    public record Aim(UUID id, float yaw, float pitch) {}
    private final java.util.concurrent.atomic.AtomicReference<Aim> pending = new java.util.concurrent.atomic.AtomicReference<>();
    private UUID action;
    private int slot;
    private long epoch;
    private int delay;

    public void start(UUID id, long epoch, int slot) {
        pending.set(null);
        this.action = id;
        this.epoch = epoch;
        this.slot = slot;
        delay = -1;
    }

    public UUID action() { return action; }
    public boolean active() { return action != null; }

    // The input thread can advance several times while the native server is
    // occupied. Keep only the latest aim and queue at most one task per dig.
    public boolean offer(float yaw, float pitch) {
        if (action == null || delay >= 0) return false;
        return pending.getAndSet(new Aim(action,yaw,pitch)) == null;
    }

    public Aim take(UUID id) {
        for (;;) {
            Aim value = pending.get();
            if (value == null || !value.id().equals(id)) return null;
            if (pending.compareAndSet(value,null)) return value;
        }
    }

    public void finished(UUID id, Result result) {
        if (!id.equals(action) || delay >= 0) return;
        pending.set(null);
        if (result == Result.END) action = null;
        // Match the vanilla post-break delay. Changing aim before completion
        // cancels the old cursor and permits a new pick on the next input tick.
        else delay = result == Result.REMOVED ? 5 : 0;
    }

    public Step tick(boolean held, long currentEpoch, int currentSlot) {
        if (action == null) return Step.LOCAL;
        if (!held || currentEpoch != epoch || slot != currentSlot) {
            pending.set(null);
            action = null;
            return delay < 0 ? Step.RELEASE : Step.LOCAL;
        }
        if (delay < 0) return Step.HOLD;
        if (delay-- > 0) return Step.DELAY;
        action = null;
        return Step.REPICK;
    }
}
