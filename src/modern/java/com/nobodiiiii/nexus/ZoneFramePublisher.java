package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

final class ZoneFramePublisher {
    private Stamp submitted;

    boolean publish(Stamp stamp, Area area, int color, int depth, int transparency) {
        if (submitted(stamp) || !ZoneFramePresenter.submit(Lane.SCENE, stamp, area, ColorSpace.LINEAR, color, depth, transparency))
            return false;
        submitted = stamp;
        return true;
    }

    boolean submitted(Stamp stamp) { return stamp.equals(submitted); }
}
