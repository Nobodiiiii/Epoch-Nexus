package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;

/**
 * Bracket the native actor stage, including immediate and instanced draws that never
 * ask the game's dispatcher for a vertex buffer. Keep both depths in window space
 * so the opaque pass can reject later writes without any linearization tolerance.
 */
final class ZoneActorDepth implements AutoCloseable {
    record Range(int before, int after) {}

    private final ZoneNativeTarget terrain = new ZoneNativeTarget(true);
    private final ZoneNativeTarget actors = new ZoneNativeTarget(true);
    private CameraFramePacket camera;
    private Area area;
    private int target;
    private boolean complete;

    void begin(int fbo, CameraFramePacket view, Area crop) {
        reset();
        terrain.snapshot(fbo, view.width, view.height, crop, false);
        camera = view;
        area = crop;
        target = fbo;
    }

    void end(int fbo, CameraFramePacket view) {
        if (camera == null || view != camera || fbo != target || complete) {
            reset();
            return;
        }
        actors.snapshot(fbo, view.width, view.height, area, false);
        complete = true;
    }

    Range range(int fbo, CameraFramePacket view, Area crop) {
        return complete && camera == view && fbo == target && area.equals(crop)
            ? new Range(terrain.depth(), actors.depth()) : null;
    }

    void reset() {
        camera = null;
        area = null;
        complete = false;
    }

    @Override public void close() {
        reset();
        terrain.close();
        actors.close();
    }
}
