package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.ArrayList;
import java.util.List;

/** 相机射线以视空间 Z 为参数，与 R32F 线性深度共用单位。 */
public final class ZoneCameraMath {
    // A complete pair crosses both render queues and the control channel before it can be sampled.
    public static final long HYBRID_PAIR_AGE = 150_000_000L;

    public static final class Vec3 {
        public final double x, y, z;

        public Vec3(double x, double y, double z) {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
                throw new IllegalArgumentException("Invalid camera vector");
            this.x = x;
            this.y = y;
            this.z = z;
        }

        Vec3 scaledAdd(Vec3 other, double factor) {
            return new Vec3(x + factor * other.x, y + factor * other.y, z + factor * other.z);
        }

        Vec3 times(double factor) { return new Vec3(x * factor, y * factor, z * factor); }

        double dot(Vec3 other) { return x * other.x + y * other.y + z * other.z; }
    }

    public static final class CameraFramePacket {
        public final long cameraSampleId, activeOwnerEpoch, resourceEpoch, borderRev;
        public final Vec3 position;
        public final float yaw, pitch, roll, fov, nearPlane, farPlane, partialTick;
        public final int width, height;
        public final ZoneBounds zoneBounds;
        public final ZoneViewTransform transform;
        private final Vec3 forward, right, up;
        private final double tanHalfFov;
        private volatile boolean scissorComputed;
        private ScissorRect scissor;

        public CameraFramePacket(long cameraSampleId, Vec3 position, float yaw, float pitch, float roll, float fov,
                                 float nearPlane, float farPlane, int width, int height, float partialTick,
                                 long activeOwnerEpoch, long resourceEpoch, long borderRev, ZoneBounds zoneBounds) {
            this(cameraSampleId, position, yaw, pitch, roll, fov, nearPlane, farPlane, width, height, partialTick,
                activeOwnerEpoch, resourceEpoch, borderRev, zoneBounds, null);
        }

        public CameraFramePacket(long cameraSampleId, Vec3 position, float yaw, float pitch, float roll, float fov,
                                 float nearPlane, float farPlane, int width, int height, float partialTick,
                                 long activeOwnerEpoch, long resourceEpoch, long borderRev, ZoneBounds zoneBounds,
                                 ZoneViewTransform transform) {
            if (cameraSampleId < 0 || activeOwnerEpoch < 0 || resourceEpoch < 0 || borderRev < 0 || width <= 0 || height <= 0
                || !Float.isFinite(yaw) || !Float.isFinite(pitch) || !Float.isFinite(roll) || !(fov > 0 && fov < 180)
                || !(nearPlane > 0 && farPlane > nearPlane) || !Float.isFinite(farPlane) || !(partialTick >= 0 && partialTick <= 1))
                throw new IllegalArgumentException("Invalid camera frame");
            this.cameraSampleId = cameraSampleId;
            this.position = java.util.Objects.requireNonNull(position);
            this.yaw = yaw;
            this.pitch = pitch;
            this.roll = roll;
            this.fov = fov;
            this.nearPlane = nearPlane;
            this.farPlane = farPlane;
            this.width = width;
            this.height = height;
            this.partialTick = partialTick;
            this.activeOwnerEpoch = activeOwnerEpoch;
            this.resourceEpoch = resourceEpoch;
            this.borderRev = borderRev;
            this.zoneBounds = java.util.Objects.requireNonNull(zoneBounds);
            this.transform = transform;
            double a = Math.toRadians(yaw), b = Math.toRadians(pitch), r = Math.toRadians(roll);
            double sinYaw = Math.sin(a), cosYaw = Math.cos(a), sinPitch = Math.sin(b), cosPitch = Math.cos(b);
            forward = new Vec3(-sinYaw * cosPitch, -sinPitch, cosYaw * cosPitch);
            Vec3 horizontal = new Vec3(-cosYaw, 0, -sinYaw);
            Vec3 vertical = new Vec3(-sinYaw * sinPitch, cosPitch, cosYaw * sinPitch);
            right = horizontal.times(Math.cos(r)).scaledAdd(vertical, Math.sin(r));
            up = vertical.times(Math.cos(r)).scaledAdd(horizontal, -Math.sin(r));
            tanHalfFov = Math.tan(Math.toRadians(fov) / 2);
        }

        public Vec3 ray(double pixelX, double pixelY) {
            if (transform != null) return transform.ray(2 * pixelX / width - 1, 1 - 2 * pixelY / height, nearPlane, farPlane);
            double horizontal = (2 * pixelX - width) / height * tanHalfFov;
            double vertical = (1 - 2 * pixelY / height) * tanHalfFov;
            return forward.scaledAdd(right, horizontal).scaledAdd(up, vertical);
        }

        public Vec3 eye() {
            return transform == null ? position : position.scaledAdd(transform.eye(), 1);
        }

        public float[] rayProjection() {
            if (transform != null) return transform.rayProjection();
            var u = forward.times(0.5).scaledAdd(right, 0.5 * height / (width * tanHalfFov));
            var v = forward.times(0.5).scaledAdd(up, 0.5 / tanHalfFov);
            return new float[]{(float) u.x, (float) v.x, (float) forward.x,
                (float) u.y, (float) v.y, (float) forward.y, (float) u.z, (float) v.z, (float) forward.z};
        }

        public boolean matches(long sample, long resource, int frameWidth, int frameHeight, long border) {
            return cameraSampleId == sample && resourceEpoch == resource && width == frameWidth
                && height == frameHeight && borderRev == border;
        }
    }

    public static final class ScissorRect {
        public final int left, top, right, bottom;

        public ScissorRect(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    private static final int[][] BOX_FACES = {{0, 1, 3, 2}, {4, 6, 7, 5}, {0, 4, 5, 1}, {2, 3, 7, 6}, {0, 2, 6, 4}, {1, 5, 7, 3}};

    /** 裁剪盒面后再投影，涵盖相机入盒、掠过近平面及仅边缘可见的情形。 */
    public static ScissorRect scissor(CameraFramePacket frame) {
        if (frame.scissorComputed) return frame.scissor;
        var result = frame.zoneBounds.sceneScissor(frame);
        frame.scissor = result;
        frame.scissorComputed = true;
        return result;
    }

    static ScissorRect columnScissor(CameraFramePacket frame) {
        double[] rectangle = {frame.width, frame.height, 0, 0};
        for (ChunkKey column : frame.zoneBounds.columns()) {
            collect(frame, column, frame.zoneBounds.minY, frame.zoneBounds.maxY, rectangle);
            if (rectangle[0] <= 0 && rectangle[1] <= 0 && rectangle[2] >= frame.width && rectangle[3] >= frame.height) break;
        }
        return scissor(frame, rectangle);
    }

    static ScissorRect boxScissor(CameraFramePacket frame) {
        double[] rectangle = {frame.width, frame.height, 0, 0};
        collectBox(frame, 0, rectangle);
        return scissor(frame, rectangle);
    }

    public static boolean visibleSection(CameraFramePacket frame, ChunkKey column, int minY) {
        return frame.zoneBounds.sceneVisible(frame, column, minY, minY + 16);
    }

    public static boolean visibleColumn(CameraFramePacket frame, ChunkKey column) {
        return frame.zoneBounds.sceneVisible(frame, column, frame.zoneBounds.minY, frame.zoneBounds.maxY);
    }

    static boolean columnVisible(CameraFramePacket frame, ChunkKey column, int low, int high) {
        double[] rectangle = {frame.width, frame.height, 0, 0};
        collect(frame, column, low, high, rectangle);
        return scissor(frame, rectangle) != null;
    }

    static boolean boxVisible(CameraFramePacket frame, ChunkKey column, int low, int high) {
        for (var box : frame.zoneBounds.parts()) if (boxVisible(frame, column, low, high, box)) return true;
        return false;
    }

    private static boolean boxVisible(CameraFramePacket frame, ChunkKey column, int low, int high, ZoneBounds box) {
        double west = Math.max(box.minX, column.x * 16), east = Math.min(box.maxX, (column.x + 1) * 16);
        double north = Math.max(box.minZ, column.z * 16), south = Math.min(box.maxZ, (column.z + 1) * 16);
        double bottom = Math.max(box.minY, low), top = Math.min(box.maxY, high);
        if (west >= east || north >= south || bottom >= top) return false;
        double[] rectangle = {frame.width, frame.height, 0, 0};
        collect(frame, west, north, east - west, south - north, bottom, top, rectangle);
        return scissor(frame, rectangle) != null;
    }

    /** Bounds every near/far-plane corner. Only a fully owned enclosing volume proves single-world coverage. */
    public static boolean entirelySpecial(CameraFramePacket frame) {
        Vec3 eye = frame.eye();
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        for (int y : new int[]{0, frame.height}) for (int x : new int[]{0, frame.width}) {
            Vec3 ray = frame.ray(x, y);
            for (int z : new int[]{-1, 1}) {
                Vec3 point;
                if (frame.transform == null) point = eye.scaledAdd(ray, z < 0 ? frame.nearPlane : frame.farPlane);
                else {
                    var absolute = frame.transform.corner(x == 0 ? -1 : 1, y == 0 ? 1 : -1, z);
                    if (absolute == null) return false;
                    point = frame.position.scaledAdd(absolute, 1);
                }
                minX = Math.min(minX, point.x); minY = Math.min(minY, point.y); minZ = Math.min(minZ, point.z);
                maxX = Math.max(maxX, point.x); maxY = Math.max(maxY, point.y); maxZ = Math.max(maxZ, point.z);
            }
        }
        var bounds = frame.zoneBounds;
        double guard = 0.01;
        if (bounds.parts().size() > 1) {
            var start = bounds.partAt(minX - guard, minY - guard, minZ - guard);
            return start != null && start == bounds.partAt(maxX + guard, maxY + guard, maxZ + guard);
        }
        if (minX - guard < bounds.minX() || maxX + guard >= bounds.maxX() || minZ - guard < bounds.minZ()
            || maxZ + guard >= bounds.maxZ() || minY - guard < bounds.minY || maxY + guard >= bounds.maxY) return false;
        for (int x = ZoneBounds.chunk(minX - guard); x <= ZoneBounds.chunk(maxX + guard); x++)
            for (int z = ZoneBounds.chunk(minZ - guard); z <= ZoneBounds.chunk(maxZ + guard); z++)
                if (!bounds.ownsColumn(x, z)) return false;
        return true;
    }

    /** A swept-view bound expands the boxes by the maximal camera translation and arc displacement. */
    public static boolean predictedOverlap(CameraFramePacket frame, double travel, double angleDegrees) {
        if (scissor(frame) != null) return true;
        double rayLength = 1;
        for (int y : new int[]{0, frame.height}) for (int x : new int[]{0, frame.width}) {
            var ray = frame.ray(x, y);
            rayLength = Math.max(rayLength, Math.sqrt(ray.dot(ray)));
        }
        double angle = Math.min(180, Math.max(0, angleDegrees));
        double pad = Math.max(0, travel) + 2 * frame.farPlane * rayLength * Math.sin(Math.toRadians(angle) / 2);
        if (pad == 0) return false;
        return frame.zoneBounds.scenePredictedOverlap(frame, pad);
    }

    static boolean columnPredictedOverlap(CameraFramePacket frame, double pad) {
        for (ChunkKey column : frame.zoneBounds.columns()) {
            double[] rectangle = {frame.width, frame.height, 0, 0};
            collect(frame, column, frame.zoneBounds.minY, frame.zoneBounds.maxY, pad, rectangle);
            if (rectangle[0] <= rectangle[2] && rectangle[1] <= rectangle[3]) return true;
        }
        return false;
    }

    static boolean boxPredictedOverlap(CameraFramePacket frame, double pad) {
        double[] rectangle = {frame.width, frame.height, 0, 0};
        collectBox(frame, pad, rectangle);
        return rectangle[0] <= rectangle[2] && rectangle[1] <= rectangle[3];
    }

    public static ScissorRect peerArea(CameraFramePacket frame, boolean activeSpecial) {
        if (!activeSpecial) return scissor(frame);
        return entirelySpecial(frame) ? null : new ScissorRect(0, 0, frame.width, frame.height);
    }

    public static double angleChange(CameraFramePacket a, CameraFramePacket b) {
        double heading = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, a.forward.dot(b.forward)))));
        return heading + Math.abs(Math.IEEEremainder(a.roll - b.roll, 360)) + Math.abs(a.fov - b.fov) / 2;
    }

    private static void collect(CameraFramePacket frame, ChunkKey column, int minY, int maxY, double[] rectangle) {
        collect(frame, column, minY, maxY, 0, rectangle);
    }

    private static void collect(CameraFramePacket frame, ChunkKey column, int minY, int maxY, double pad, double[] rectangle) {
        double west = column.x * 16.0 - pad, north = column.z * 16.0 - pad, size = 16 + 2 * pad;
        collect(frame, west, north, size, size, minY - pad, maxY + pad, rectangle);
    }

    private static void collectBox(CameraFramePacket frame, double pad, double[] rectangle) {
        for (var box : frame.zoneBounds.parts())
            collect(frame, box.minX - pad, box.minZ - pad, box.maxX - box.minX + 2 * pad, box.maxZ - box.minZ + 2 * pad,
                box.minY - pad, box.maxY + pad, rectangle);
    }

    private static void collect(CameraFramePacket frame, double west, double north, double width, double length,
                                double low, double high, double[] rectangle) {
        if (frame.transform != null) {
            collectExact(frame, west, north, width, length, low, high, rectangle);
            return;
        }
        Vec3[] corner = new Vec3[8];
        for (int i = 0; i < corner.length; i++) {
            Vec3 relative = new Vec3(west + ((i & 1) == 0 ? 0 : width) - frame.position.x,
                ((i & 2) == 0 ? low : high) - frame.position.y,
                north + ((i & 4) == 0 ? 0 : length) - frame.position.z);
            corner[i] = new Vec3(relative.dot(frame.right), relative.dot(frame.up), relative.dot(frame.forward));
        }
        double u = frame.tanHalfFov, r = u * frame.width / frame.height;
        Vec3[] normals = {new Vec3(0, 0, 1), new Vec3(0, 0, -1), new Vec3(1, 0, r), new Vec3(-1, 0, r),
            new Vec3(0, 1, u), new Vec3(0, -1, u)};
        double[] offsets = {-frame.nearPlane, frame.farPlane, 0, 0, 0, 0};
        for (int[] face : BOX_FACES) {
            List<Vec3> polygon = new ArrayList<>(4);
            for (int index : face) polygon.add(corner[index]);
            for (int i = 0; i < normals.length && !polygon.isEmpty(); i++) polygon = clipPolygon(polygon, normals[i], offsets[i]);
            for (Vec3 point : polygon) {
                double x = frame.width * (1 + point.x / (point.z * r)) / 2;
                double y = frame.height * (1 - point.y / (point.z * u)) / 2;
                expand(rectangle, x, y);
            }
        }
        // 当视锥角在盒内时，屏幕角也属于投影。完全包含时盒面可能全被裁掉。
        collectCorners(frame, west, north, width, length, low, high, rectangle);
    }

    private static void collectCorners(CameraFramePacket frame, double west, double north, double width, double length,
                                       double minY, double maxY, double[] rectangle) {
        Vec3 eye = frame.eye();
        for (int y : new int[] {0, frame.height}) {
            for (int x : new int[] {0, frame.width}) {
                RayInterval hit = intersect(west, north, width, length, minY, maxY, eye, frame.ray(x, y));
                if (hit != null && hit.exit >= frame.nearPlane && hit.enter <= frame.farPlane) expand(rectangle, x, y);
            }
        }
    }

    private static ScissorRect scissor(CameraFramePacket frame, double[] rectangle) {
        if (rectangle[0] > rectangle[2] || rectangle[1] > rectangle[3]) return null;
        int padding = frame.transform == null ? 0 : 6;
        int left = (int) Math.max(0, Math.floor(rectangle[0]) - padding);
        int top = (int) Math.max(0, Math.floor(rectangle[1]) - padding);
        int right = (int) Math.min(frame.width, Math.ceil(rectangle[2]) + padding);
        int bottom = (int) Math.min(frame.height, Math.ceil(rectangle[3]) + padding);
        return left < right && top < bottom ? new ScissorRect(left, top, right, bottom) : null;
    }

    private static void collectExact(CameraFramePacket frame, double west, double north, double width, double length,
                                     double minY, double maxY, double[] rectangle) {
        double[][] corners = new double[8][];
        for (int i = 0; i < corners.length; i++)
            corners[i] = frame.transform.clip(west + ((i & 1) == 0 ? 0 : width) - frame.position.x,
                ((i & 2) == 0 ? minY : maxY) - frame.position.y, north + ((i & 4) == 0 ? 0 : length) - frame.position.z);
        for (int[] face : BOX_FACES) {
            List<double[]> polygon = new ArrayList<>(4);
            for (int i : face) polygon.add(corners[i]);
            for (int plane = 0; plane < 6 && !polygon.isEmpty(); plane++) polygon = homogeneousClip(polygon, plane);
            for (double[] point : polygon) if (point[3] > 0)
                expand(rectangle, frame.width * (1 + point[0] / point[3]) / 2, frame.height * (1 - point[1] / point[3]) / 2);
        }
        collectCorners(frame, west, north, width, length, minY, maxY, rectangle);
    }

    private static List<double[]> homogeneousClip(List<double[]> polygon, int plane) {
        List<double[]> result = new ArrayList<>(polygon.size() + 1);
        double[] previous = polygon.get(polygon.size() - 1);
        int axis = plane / 2, sign = (plane & 1) == 0 ? 1 : -1;
        double before = previous[3] + sign * previous[axis];
        for (double[] point : polygon) {
            double distance = point[3] + sign * point[axis];
            if ((distance >= 0) != (before >= 0)) {
                double t = before / (before - distance);
                double[] corner = new double[4];
                for (int i = 0; i < 4; i++) corner[i] = previous[i] + (point[i] - previous[i]) * t;
                result.add(corner);
            }
            if (distance >= 0) result.add(point);
            previous = point;
            before = distance;
        }
        return result;
    }

    private static void expand(double[] rect, double x, double y) {
        rect[0] = Math.min(rect[0], x);
        rect[1] = Math.min(rect[1], y);
        rect[2] = Math.max(rect[2], x);
        rect[3] = Math.max(rect[3], y);
    }

    private static List<Vec3> clipPolygon(List<Vec3> polygon, Vec3 normal, double offset) {
        List<Vec3> result = new ArrayList<>(polygon.size() + 1);
        Vec3 previous = polygon.get(polygon.size() - 1);
        double previousDistance = previous.dot(normal) + offset;
        for (Vec3 point : polygon) {
            double distance = point.dot(normal) + offset;
            if ((distance >= 0) != (previousDistance >= 0)) {
                double fraction = previousDistance / (previousDistance - distance);
                result.add(previous.times(1 - fraction).scaledAdd(point, fraction));
            }
            if (distance >= 0) result.add(point);
            previous = point;
            previousDistance = distance;
        }
        return result;
    }

    public static final class RayInterval {
        public final double enter, exit;

        private RayInterval(double enter, double exit) { this.enter = enter; this.exit = exit; }
    }

    public enum TransparentLayer { A_NEAR, B, A_FAR }

    public static RayInterval intersect(ZoneBounds zone, Vec3 origin, Vec3 direction) {
        return zone.sceneIntersect(origin, direction);
    }

    static RayInterval intersectColumns(ZoneBounds zone, Vec3 origin, Vec3 direction) {
        double enter = Double.POSITIVE_INFINITY, exit = 0;
        for (ChunkKey column : zone.columns()) {
            RayInterval hit = intersect(column.x * 16.0, column.z * 16.0, 16, 16, zone.minY, zone.maxY, origin, direction);
            if (hit == null) continue;
            enter = Math.min(enter, hit.enter);
            exit = Math.max(exit, hit.exit);
        }
        return enter < exit ? new RayInterval(enter, exit) : null;
    }

    static RayInterval intersectBox(ZoneBounds zone, Vec3 origin, Vec3 direction) {
        RayInterval nearest = null;
        for (var b : zone.parts()) {
            var hit = intersect(b.minX, b.minZ, b.maxX - b.minX, b.maxZ - b.minZ, b.minY, b.maxY, origin, direction);
            if (hit != null && (nearest == null || hit.enter < nearest.enter)) nearest = hit;
        }
        return nearest;
    }

    private static RayInterval intersect(double west, double north, double width, double length, double minY, double maxY, Vec3 origin, Vec3 direction) {
        double[] depth = {0, Double.POSITIVE_INFINITY};
        if (!clip(depth, origin.x - west, direction.x, width)
            || !clip(depth, origin.y - minY, direction.y, maxY - minY)
            || !clip(depth, origin.z - north, direction.z, length)
            || depth[0] == depth[1] || !Double.isFinite(depth[1])) return null;
        return new RayInterval(depth[0], depth[1]);
    }

    private static boolean clip(double[] depth, double coordinate, double velocity, double size) {
        if (velocity == 0) return coordinate >= 0 && coordinate < size;
        double first = -coordinate / velocity, last = (size - coordinate) / velocity;
        depth[0] = Math.max(depth[0], Math.min(first, last));
        depth[1] = Math.min(depth[1], Math.max(first, last));
        return depth[0] <= depth[1];
    }

    public static TransparentLayer classify(RayInterval hit, double linearDepth) {
        if (!(linearDepth >= 0) || !Double.isFinite(linearDepth)) throw new IllegalArgumentException("Invalid fragment depth");
        if (hit == null || linearDepth < hit.enter) return TransparentLayer.A_NEAR;
        return linearDepth > hit.exit ? TransparentLayer.A_FAR : TransparentLayer.B;
    }

    public static double linearDepth(double depth, double near, double far) {
        if (!(depth >= 0 && depth <= 1 && near > 0 && far > near) || !Double.isFinite(far))
            throw new IllegalArgumentException("Invalid window depth");
        return depth == 1 ? Double.POSITIVE_INFINITY : near / (1 - depth * (1 - near / far));
    }

    private ZoneCameraMath() {}
}
