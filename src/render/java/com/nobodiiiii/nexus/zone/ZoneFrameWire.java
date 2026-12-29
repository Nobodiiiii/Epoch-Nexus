package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.protocol.FrameLayout;
import com.nobodiiiii.nexus.protocol.FrameNotice;
import com.nobodiiiii.nexus.protocol.FrameStamp;

/** Render frame descriptors and UI viewport geometry. */
public final class ZoneFrameWire {

    /** Top-left, half-open rectangle in the shared viewport. */
    public record Area(int left, int top, int right, int bottom) {
        public Area {
            if (left < 0 || top < 0 || right <= left || bottom <= top) throw new IllegalArgumentException("Invalid frame scissor");
        }
        public Area(ZoneCameraMath.ScissorRect clip) { this(clip.left, clip.top, clip.right, clip.bottom); }
        public Area(FrameLayout layout) { this(layout.left, layout.top, layout.right, layout.bottom); }
        public int width() { return right - left; }
        public int height() { return bottom - top; }
        public int bytes(int planes) { return FrameLayout.pixelBytes(width(), height(), planes); }
        public boolean covers(Area area) {
            return left <= area.left && top <= area.top && right >= area.right && bottom >= area.bottom;
        }
    }

    public record Stamp(long cameraSampleId, long resourceEpoch, long playerEpoch, long borderRevision, int width, int height) {
        public Stamp {
            FrameStamp.requireValid(cameraSampleId, resourceEpoch, playerEpoch, borderRevision);
            FrameLayout.requireViewport(width, height);
        }
        public Stamp(ZoneCameraMath.CameraFramePacket camera) {
            this(camera.cameraSampleId, camera.resourceEpoch, camera.activeOwnerEpoch, camera.borderRev, camera.width, camera.height);
        }
        public Stamp(FrameNotice notice) {
            this(notice.stamp.cameraSampleId, notice.stamp.resourceEpoch, notice.stamp.playerEpoch, notice.stamp.borderRevision,
                notice.layout.width, notice.layout.height);
        }
        public boolean sameGeneration(Stamp other) {
            return playerEpoch == other.playerEpoch && resourceEpoch == other.resourceEpoch
                && borderRevision == other.borderRevision && width == other.width && height == other.height;
        }
        public Area viewport() { return new Area(0, 0, width, height); }
    }

    /** One render-thread snapshot of the physical target and the logical UI. */
    public record UiGeometry(int physicalWidth, int physicalHeight, int windowWidth, int windowHeight,
                             int viewWidth, int viewHeight, int textureWidth, int textureHeight,
                             int logicalWidth, int logicalHeight, float contentX, float contentY,
                             double guiScale, int guiWidth, int guiHeight) {
        public UiGeometry {
            FrameLayout.requireViewport(physicalWidth, physicalHeight);
            FrameLayout.requireViewport(windowWidth, windowHeight);
            FrameLayout.requireViewport(viewWidth, viewHeight);
            FrameLayout.requireViewport(textureWidth, textureHeight);
            FrameLayout.requireViewport(logicalWidth, logicalHeight);
            FrameLayout.requireViewport(guiWidth, guiHeight);
            if (textureWidth < viewWidth || textureHeight < viewHeight || !Float.isFinite(contentX) || !Float.isFinite(contentY)
                || contentX <= 0 || contentY <= 0 || !Double.isFinite(guiScale) || guiScale < 1
                || guiWidth != (int) Math.ceil(windowWidth / guiScale) || guiHeight != (int) Math.ceil(windowHeight / guiScale))
                throw new IllegalArgumentException("Invalid native UI geometry");
        }

        public boolean pixelAligned() {
            return physicalWidth == viewWidth && physicalHeight == viewHeight
                && windowWidth == physicalWidth && windowHeight == physicalHeight;
        }

        public static UiGeometry read(JsonObject data) {
            return new UiGeometry(integer(data, "physicalWidth"), integer(data, "physicalHeight"),
                integer(data, "windowWidth"), integer(data, "windowHeight"), integer(data, "viewWidth"), integer(data, "viewHeight"),
                integer(data, "textureWidth"), integer(data, "textureHeight"), integer(data, "logicalWidth"), integer(data, "logicalHeight"),
                data.get("contentX").getAsFloat(), data.get("contentY").getAsFloat(), data.get("guiScale").getAsDouble(),
                integer(data, "guiWidth"), integer(data, "guiHeight"));
        }
    }

    public static final class RenderLayout {
        public final long resourceEpoch, borderRevision;
        public final int width, height;

        public RenderLayout(long resourceEpoch, long borderRevision, int width, int height) {
            if (resourceEpoch < 0 || borderRevision < 0)
                throw new IllegalArgumentException("Invalid zone render layout");
            FrameLayout.requireViewport(width, height);
            this.resourceEpoch = resourceEpoch;
            this.borderRevision = borderRevision;
            this.width = width;
            this.height = height;
        }

        public boolean matches(ZoneCameraMath.CameraFramePacket camera) {
            return resourceEpoch == camera.resourceEpoch && borderRevision == camera.borderRev
                && width == camera.width && height == camera.height;
        }
    }

    public static final class RenderFrame {
        public final RenderLayout layout;
        public final ZoneBounds bounds;
        public final long playerEpoch;
        public final boolean special, ownsAuthority;
        public final ZoneCameraMath.CameraFramePacket camera;

        public RenderFrame(RenderLayout layout, ZoneBounds bounds, long playerEpoch, boolean special, boolean ownsAuthority,
                           ZoneCameraMath.CameraFramePacket camera) {
            if (playerEpoch < 0 || camera != null && (playerEpoch != camera.activeOwnerEpoch || !layout.matches(camera)))
                throw new IllegalArgumentException("Invalid zone render frame");
            this.layout = layout;
            this.bounds = bounds;
            this.playerEpoch = playerEpoch;
            this.special = special;
            this.ownsAuthority = ownsAuthority;
            this.camera = camera;
        }

        public boolean presents() { return ownsAuthority; }

        public ZoneBounds sceneBounds() { return camera == null ? bounds : camera.zoneBounds; }

        public boolean ownsScene(double x, double y, double z) {
            return special == sceneBounds().contains(x, y, z);
        }
    }

    private static long longInteger(JsonObject data, String key) {
        if (!data.has(key) || !data.get(key).isJsonPrimitive() || !data.getAsJsonPrimitive(key).isNumber())
            throw new IllegalArgumentException("Invalid zone frame integer " + key);
        return data.get(key).getAsBigDecimal().longValueExact();
    }

    private static int integer(JsonObject data, String key) { return Math.toIntExact(longInteger(data, key)); }

    private ZoneFrameWire() {}
}
