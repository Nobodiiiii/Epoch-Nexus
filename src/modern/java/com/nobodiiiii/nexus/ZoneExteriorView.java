package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;

/** Extra coverage for the main world's image while the foreground box has no exterior mirror. */
final class ZoneExteriorView {
    private static final long LOOK_AHEAD = 40_000_000L, HOLD = 64_000_000L;
    private CameraFramePacket previous;
    private long sampledAt, enlargedAt;
    private float left, right, bottom, top;

    static boolean insideBox(CameraFramePacket view) {
        var p = view.position;
        return view.zoneBounds.isBlockBox() && view.zoneBounds.contains(p.x, p.y, p.z);
    }

    void reset() {
        previous = null;
        left = right = bottom = top = 0;
    }

    CameraFramePacket supply(CameraFramePacket view, long now) {
        if (view.transform == null || !insideBox(view)) {
            reset();
            return view;
        }
        var last = previous;
        long dt = now - sampledAt;
        previous = view;
        sampledAt = now;
        if (last == null || dt <= 0 || dt > ZoneCameraMath.HYBRID_PAIR_AGE) {
            left = right = bottom = top = 0;
            return view;
        }

        // Project the new corners into the last *native* frustum. This also handles yaw wrap,
        // pitch, roll and asymmetric projections without moving the eye or predicting player input.
        float l = 0, r = 0, b = 0, t = 0;
        if (!view.transform.sameProjection(last.transform)) {
            var m = last.rayProjection();
            double lead = Math.min(5, Math.max(1, (double) LOOK_AHEAD / dt));
            for (int i = 0; i < 4; i++) {
                var d = view.ray((i & 1) * view.width, (i >> 1) * view.height);
                double z = m[2] * d.x + m[5] * d.y + m[8] * d.z;
                if (z <= 0) continue;
                double u = (m[0] * d.x + m[3] * d.y + m[6] * d.z) / z;
                double v = (m[1] * d.x + m[4] * d.y + m[7] * d.z) / z;
                l = Math.max(l, margin(-u * lead));
                r = Math.max(r, margin((u - 1) * lead));
                b = Math.max(b, margin(-v * lead));
                t = Math.max(t, margin((v - 1) * lead));
            }
        }
        // Short hysteresis avoids changing the sampling grid between mouse events.
        if (now - enlargedAt >= HOLD || l > left || r > right || b > bottom || t > top
                || l == left && r == right && b == bottom && t == top) {
            left = l;
            right = r;
            bottom = b;
            top = t;
            enlargedAt = now;
        }
        if (left + right + bottom + top == 0) return view;
        var projection = view.transform.projection();
        for (int i = 0; i < 16; i += 4) {
            float w = projection[i + 3];
            projection[i] = (projection[i] + (left - right) * w) / (1 + left + right);
            projection[i + 1] = (projection[i + 1] + (bottom - top) * w) / (1 + bottom + top);
        }
        var transform = new ZoneViewTransform(projection, view.transform.view(), view.transform.normal());
        return new CameraFramePacket(view.cameraSampleId, view.position, view.yaw, view.pitch, view.roll,
            view.fov, view.nearPlane, view.farPlane, view.width, view.height, view.partialTick,
            view.activeOwnerEpoch, view.resourceEpoch, view.borderRev, view.zoneBounds, transform);
    }

    private static float margin(double fraction) {
        if (fraction < .001) return 0;
        return fraction <= .0625 ? .0625f : fraction <= .125 ? .125f : fraction <= .25 ? .25f : .5f;
    }
}
