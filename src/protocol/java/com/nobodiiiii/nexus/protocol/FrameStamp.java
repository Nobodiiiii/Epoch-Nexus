package com.nobodiiiii.nexus.protocol;

/** Identifies a camera sample in one authority and resource generation. */
public final class FrameStamp {
    public final long cameraSampleId, resourceEpoch, playerEpoch, borderRevision;

    public FrameStamp(long cameraSampleId, long resourceEpoch, long playerEpoch, long borderRevision) {
        requireValid(cameraSampleId, resourceEpoch, playerEpoch, borderRevision);
        this.cameraSampleId = cameraSampleId;
        this.resourceEpoch = resourceEpoch;
        this.playerEpoch = playerEpoch;
        this.borderRevision = borderRevision;
    }

    public static void requireValid(long cameraSampleId, long resourceEpoch, long playerEpoch, long borderRevision) {
        if (cameraSampleId < 1 || resourceEpoch < 0 || playerEpoch < 1 || borderRevision < 0)
            throw new IllegalArgumentException("Invalid frame stamp");
    }

    public boolean sameGeneration(FrameStamp other) {
        return resourceEpoch == other.resourceEpoch && playerEpoch == other.playerEpoch
            && borderRevision == other.borderRevision;
    }
}
