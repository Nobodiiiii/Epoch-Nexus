package com.nobodiiiii.nexus;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

/** Injected onto ThreadedLevelLightEngine so foreign optical updates run atomically on the light worker. */
public interface OpticalLightBridge {
    void nexus$queueOptics(int cx, int cz, Runnable pre, Runnable post);
    void nexus$rawSectionStatus(SectionPos pos, boolean empty);
    void nexus$rawCheckBlock(BlockPos pos);

    /** Injected onto BlockLightEngine to enqueue foreign light emitters without reflection. */
    interface EmitterSink {
        void nexus$emit(long packedPos, long queueEntry);
    }
}
