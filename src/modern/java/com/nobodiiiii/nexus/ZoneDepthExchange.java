package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Image;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

/** Sends the current native depth to the peer's matching transparency pass. */
final class ZoneDepthExchange implements AutoCloseable {
    private Stamp submitted;
    private Image borrowed;

    int exchange(Stamp stamp, Area area, int framebuffer, boolean active) {
        if (active) {
            if (!stamp.equals(submitted) && ZoneFramePresenter.submit(Lane.DEPTH, stamp, area, ColorSpace.UNSPECIFIED, framebuffer))
                submitted = stamp;
            return 0;
        }
        var bridge = ZoneFramePresenter.transport();
        if (bridge == null) return 0;
        borrowed = bridge.acquire(Lane.DEPTH, stamp, area);
        return borrowed == null ? 0 : borrowed.texture(0);
    }

    @Override public void close() {
        if (borrowed != null) { borrowed.close(); borrowed = null; }
    }
}
