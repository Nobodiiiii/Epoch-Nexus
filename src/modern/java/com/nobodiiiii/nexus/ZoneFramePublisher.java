package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

final class ZoneFramePublisher {
    private Stamp submitted;

    boolean publish(Stamp stamp, Area area, ZoneOpaquePass scene, ZoneTranslucentPass transparency, int fragments) {
        // Native visibility skips cold sections individually. A missing section
        // does not invalidate the other draws or the sample's camera.
        var encoding = fragments != 0 ? ColorSpace.LINEAR_FRAGMENTS :
            transparency.ownedEncoding() ? ColorSpace.LINEAR_OWNED_DEPTH : ColorSpace.LINEAR;
        if (submitted(stamp) || !ZoneFramePresenter.submitScene(stamp, area, encoding, scene,
            scene.colorFramebuffer(), scene.depthFramebuffer(), transparency.framebuffer(0), transparency.framebuffer(1), fragments))
            return false;
        submitted = stamp;
        return true;
    }

    boolean submitted(Stamp stamp) { return stamp.equals(submitted); }
}
