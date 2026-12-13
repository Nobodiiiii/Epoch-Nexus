package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

/** Render-thread only. Rotate the capture targets themselves, without a copy or a GPU wait. */
final class ZoneOpaqueHistory implements AutoCloseable {
    private static final long EXTRA_BYTES = 224L << 20;
    private static final int MAX_SLOTS = 7;

    record Entry(CameraFramePacket camera, Area area, int color, int depth) {}

    private final ZoneOpaquePass[] targets = new ZoneOpaquePass[MAX_SLOTS];
    private final Entry[] entries = new Entry[MAX_SLOTS];
    private Stamp generation;
    private int cursor, limit;

    static int capacity(int width, int height) {
        return Math.min(MAX_SLOTS, 1 + (int) (EXTRA_BYTES / (8L * width * height)));
    }

    ZoneOpaquePass next(Stamp stamp) {
        if (generation == null || !generation.sameGeneration(stamp)) {
            close();
            generation = stamp;
            limit = capacity(stamp.width(), stamp.height());
        }
        entries[cursor] = null;
        if (targets[cursor] == null)
            targets[cursor] = cursor == 0 ? new ZoneOpaquePass() : new ZoneOpaquePass(targets[0]);
        return targets[cursor];
    }

    void captured(CameraFramePacket camera, Area area) {
        var target = targets[cursor];
        entries[cursor] = new Entry(camera, area, target.colorTexture(), target.depthTexture());
        cursor = (cursor + 1) % limit;
    }

    Entry find(long sample) {
        for (var entry : entries)
            if (entry != null && entry.camera.cameraSampleId == sample) return entry;
        return null;
    }

    @Override public void close() {
        for (int i = 0; i < targets.length; i++) {
            if (targets[i] != null) targets[i].close();
            targets[i] = null;
            entries[i] = null;
        }
        generation = null;
        cursor = limit = 0;
    }
}
