package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.ScissorRect;

/** Both renderers retain the native pixel grid. Only the paired work rectangle changes. */
final class ZoneExteriorView {
    private ZoneExteriorView() {}
    record Coverage(ScissorRect visible, ScissorRect capture) {}

    static Coverage coverage(CameraFramePacket camera, boolean activeSpecial) {
        return coverage(camera, activeSpecial, true);
    }

    static Coverage coverage(CameraFramePacket camera, boolean activeSpecial, boolean crop) {
        var visible = ZoneCameraMath.peerArea(camera, activeSpecial);
        if (visible == null) return null;
        // Keep a stable donor grid for warp. Exterior terrain seen from inside,
        // moving spaces, roaming actors and retired-cell debris can escape a
        // static block projection between sampling and the actual native draw.
        if (!crop || activeSpecial || !camera.zoneBounds.isBlockBox() || camera.actors != null
                || camera.zoneBounds != camera.liveBounds || insideBox(camera) || moving(camera)) {
            var full = new ScissorRect(0, 0, camera.width, camera.height);
            return new Coverage(full, full);
        }
        var area = captureArea(camera, visible);
        return new Coverage(area, area);
    }

    static boolean insideBox(CameraFramePacket view) {
        var p = view.position;
        return view.zoneBounds.isBlockBox() && view.zoneBounds.contains(p.x, p.y, p.z);
    }

    private static boolean moving(CameraFramePacket camera) {
        for (var part : camera.zoneBounds.terrain().parts()) if (part.plotId() != null) return true;
        return false;
    }

    static ScissorRect captureArea(CameraFramePacket camera, ScissorRect view) {
        if (view == null) return null;
        if (view.left == 0 && view.top == 0 && view.right == camera.width && view.bottom == camera.height) return view;
        // Align outwards in GL coordinates for 16x16 masks, 4x4 lists and 2x2
        // sheets. Leave a filter footprint beyond the padded model projection.
        // At an odd viewport edge the final unmatched row/column stays native.
        int left = Math.max(0, view.left - 4) & ~15;
        int bottom = Math.max(0, camera.height - view.bottom - 4) & ~15;
        int right = Math.min(camera.width, (view.right + 4 + 15) & ~15);
        int top = Math.min(camera.height, (camera.height - view.top + 4 + 15) & ~15);
        return new ScissorRect(left, camera.height - top, right, camera.height - bottom);
    }
}
