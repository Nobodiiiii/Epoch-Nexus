package com.nobodiiiii.nexus.bridge;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Controls playback independently of the per-profile volume settings. */
public final class ClientAudioGate {
    private enum State { LIVE, PAUSED, INACTIVE }

    private final BooleanSupplier ownsAudio;
    private final Consumer<Float> setMasterGain;
    private final Runnable stopAll;
    private volatile State state = State.LIVE;
    private volatile boolean spatialOnly;

    public ClientAudioGate(BooleanSupplier ownsAudio, Consumer<Float> setMasterGain, Runnable stopAll) {
        this.ownsAudio = ownsAudio;
        this.setMasterGain = setMasterGain;
        this.stopAll = stopAll;
    }

    public boolean blocksNewSounds(boolean paused) {
        return paused || state != State.LIVE || spatialOnly || !ownsAudio.getAsBoolean();
    }

    public boolean allowsSpatial(boolean paused) {
        return !paused && state == State.LIVE && spatialOnly;
    }

    /** Apply on the client thread, before the sound engine advances its queues. */
    public void update(boolean paused, float masterVolume) {
        update(paused, masterVolume, false);
    }

    /** A connected box observer may play only sources admitted by the spatial filter. */
    public void update(boolean paused, float masterVolume, boolean spatial) {
        State previous = state;
        State next = !spatial && !ownsAudio.getAsBoolean() ? State.INACTIVE : paused ? State.PAUSED : State.LIVE;
        boolean changed = spatialOnly != spatial || (previous == State.INACTIVE) != (next == State.INACTIVE);
        if (next != State.LIVE) {
            state = next;
            // Pending buffers can start after vanilla takes its snapshot of playing channels.
            // Settings changes and device reloads can also reset listener gain.
            setMasterGain.accept(0f);
        }
        if (changed) {
            // Delayed and tickable sounds can be queued without a Forge play event.
            stopAll.run();
        }
        if (next == State.LIVE && (previous != State.LIVE || changed || spatial)) {
            setMasterGain.accept(masterVolume);
        }
        spatialOnly = spatial;
        state = next;
    }
}
