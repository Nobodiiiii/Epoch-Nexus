package com.nobodiiiii.nexus.protocol;

import java.util.Objects;

/** Metadata for one frame on a stream. Pixel data travels outside the notice. */
public final class FrameNotice {
    public static final int INLINE = -1;
    public static final int MAX_SLOTS = 4;

    public final FrameStamp stamp;
    public final FrameLayout layout;
    public final long frameSeq, cycle;
    public final int slot;

    public FrameNotice(FrameStamp stamp, FrameLayout layout, long frameSeq, int slot, long cycle) {
        if (frameSeq < 1 || slot < INLINE || slot >= MAX_SLOTS || (slot == INLINE ? cycle != 0 : cycle < 1))
            throw new IllegalArgumentException("Invalid frame sequence or slot lease");
        this.stamp = Objects.requireNonNull(stamp);
        this.layout = Objects.requireNonNull(layout);
        this.frameSeq = frameSeq;
        this.slot = slot;
        this.cycle = cycle;
    }

    /** The caller supplies the sequence watermark for this stream and the current generation. */
    public boolean isCurrent(FrameStamp generation, long lastFrameSeq) {
        return frameSeq > lastFrameSeq && stamp.sameGeneration(generation);
    }
}
