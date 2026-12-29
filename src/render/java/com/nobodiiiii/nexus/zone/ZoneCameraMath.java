package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.terrain.Presence;
import java.util.List;

/** 相机射线以视空间 Z 为参数，与 R32F 线性深度共用单位。 */
public final class ZoneCameraMath {
    // A complete pair crosses both render queues and the control channel before it can be sampled.
    public static final long HYBRID_PAIR_AGE = 150_000_000L;
    // World-space allowance for overhanging models, riders and animated parts. This
    // only affects supply/capture; it never grants ownership to neighbouring blocks.
    public static final int MODEL_REACH = 2;

    public static final class Vec3 {
        public final double x, y, z;

        public Vec3(double x, double y, double z) {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
                throw new IllegalArgumentException("Invalid camera vector");
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public Vec3 scaledAdd(Vec3 other, double factor) {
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
        /** Drawing uses zoneBounds. Live ownership still fences input, layout revisions and old images. */
        public final ZoneBounds zoneBounds, liveBounds;
        public final ZoneViewTransform transform;
        /** Visibility hint for roaming actors and moving spaces. Never part of terrain ownership. */
        public final ScissorRect actors;
        private final Vec3 forward, right, up;
        private final double tanHalfFov;
        private volatile boolean scissorComputed, modelScissorComputed, exteriorComputed;
        private ScissorRect scissor, modelScissor, exterior;
        private volatile Vec3 opticalEye;
        private volatile Vec3[] screenRays;
        private volatile ColumnWindow generated;
        public ColumnWindow generated() {
            if (zoneBounds.generated().isEmpty()) return ColumnWindow.EMPTY;
            var result=generated;
            if (result==null) generated=result=columnWindow(MODEL_REACH);
            return result;
        }
        private ColumnWindow columnWindow(double pad) {
            var rays=screenRays();
            double length=1;
            for (int n=1;n<=4;n++) length=Math.max(length,Math.sqrt(rays[n].dot(rays[n])));
            return ColumnWindow.at(zoneBounds,ZoneBounds.chunk(rays[0].x),ZoneBounds.chunk(rays[0].z),
                1+(int)Math.min(2*ChunkKey.LIMIT,Math.ceil((length*farPlane+pad)/16)));
        }
        private Vec3[] screenRays() {
            var cached = screenRays;
            if (cached != null) return cached;
            return screenRays = new Vec3[]{eye(),ray(0,0),ray(width,0),ray(0,height),ray(width,height)};
        }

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
            this(cameraSampleId, position, yaw, pitch, roll, fov, nearPlane, farPlane, width, height, partialTick,
                activeOwnerEpoch, resourceEpoch, borderRev, zoneBounds, transform, zoneBounds);
        }

        public CameraFramePacket(long cameraSampleId, Vec3 position, float yaw, float pitch, float roll, float fov,
                                 float nearPlane, float farPlane, int width, int height, float partialTick,
                                 long activeOwnerEpoch, long resourceEpoch, long borderRev, ZoneBounds zoneBounds,
                                 ZoneViewTransform transform, ZoneBounds liveBounds) {
            this(cameraSampleId,position,yaw,pitch,roll,fov,nearPlane,farPlane,width,height,partialTick,
                activeOwnerEpoch,resourceEpoch,borderRev,zoneBounds,transform,liveBounds,null);
        }

        public CameraFramePacket(long cameraSampleId, Vec3 position, float yaw, float pitch, float roll, float fov,
                                 float nearPlane, float farPlane, int width, int height, float partialTick,
                                 long activeOwnerEpoch, long resourceEpoch, long borderRev, ZoneBounds zoneBounds,
                                 ZoneViewTransform transform, ZoneBounds liveBounds, ScissorRect actors) {
            this(cameraSampleId,position,yaw,pitch,roll,fov,nearPlane,farPlane,width,height,partialTick,
                activeOwnerEpoch,resourceEpoch,borderRev,zoneBounds,transform,liveBounds,actors,null);
        }

        /** Only the stamp and the drawing bounds change. Never carry a layout-dependent crop across. */
        public CameraFramePacket stamped(long id, ZoneBounds scene, ScissorRect actors) {
            return new CameraFramePacket(id,position,yaw,pitch,roll,fov,nearPlane,farPlane,width,height,partialTick,
                activeOwnerEpoch,resourceEpoch,borderRev,scene,transform,liveBounds,actors,this);
        }

        private CameraFramePacket(long cameraSampleId, Vec3 position, float yaw, float pitch, float roll, float fov,
                                  float nearPlane, float farPlane, int width, int height, float partialTick,
                                  long activeOwnerEpoch, long resourceEpoch, long borderRev, ZoneBounds zoneBounds,
                                  ZoneViewTransform transform, ZoneBounds liveBounds, ScissorRect actors, CameraFramePacket source) {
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
            this.liveBounds = java.util.Objects.requireNonNull(liveBounds);
            this.transform = transform;
            this.actors = actors;
            if (actors != null && (actors.left < 0 || actors.top < 0 || actors.right > width || actors.bottom > height
                || actors.left >= actors.right || actors.top >= actors.bottom))
                throw new IllegalArgumentException("Invalid actor crop");
            if (source != null) {
                forward = source.forward;
                right = source.right;
                up = source.up;
                tanHalfFov = source.tanHalfFov;
                opticalEye = source.opticalEye;
                screenRays = source.screenRays;
                return;
            }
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
            if (transform == null) return position;
            var cached = opticalEye;
            return cached != null ? cached : (opticalEye = position.scaledAdd(transform.eye(), 1));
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
        var result = frame.zoneBounds.isBlockBox() ? boxScissor(frame, 0) : columnScissor(frame, 0);
        frame.scissor = result;
        frame.scissorComputed = true;
        return result;
    }

    static ScissorRect columnScissor(CameraFramePacket frame, double reach) {
        var rectangle = rectangle(frame);
        for (ChunkKey column : frame.zoneBounds.columns()) {
            collect(frame, column.x, column.z, frame.zoneBounds.minY, frame.zoneBounds.maxY, reach, rectangle);
            if (rectangle[0] <= 0 && rectangle[1] <= 0 && rectangle[2] >= frame.width && rectangle[3] >= frame.height) break;
        }
        return scissor(frame, rectangle);
    }

    static ScissorRect boxScissor(CameraFramePacket frame, double reach) {
        var rectangle = rectangle(frame);
        collectBox(frame, reach, rectangle);
        return scissor(frame, rectangle);
    }

    public static boolean visibleSection(CameraFramePacket frame, ChunkKey column, int minY) {
        return frame.zoneBounds.isBlockBox()
            ? boxVisible(frame, column, minY, minY + 16)
            : columnVisible(frame, column, minY, minY + 16);
    }

    public static boolean visibleColumn(CameraFramePacket frame, ChunkKey column) {
        return frame.zoneBounds.isBlockBox()
            ? boxVisible(frame, column, frame.zoneBounds.minY, frame.zoneBounds.maxY)
            : columnVisible(frame, column, frame.zoneBounds.minY, frame.zoneBounds.maxY);
    }

    public static boolean columnVisible(CameraFramePacket frame, ChunkKey column, int low, int high) {
        return columnVisible(frame, column.x, column.z, low, high);
    }

    public static boolean columnVisible(CameraFramePacket frame, int cx, int cz, int low, int high) {
        var rectangle = rectangle(frame);
        collect(frame, cx, cz, low, high, MODEL_REACH, rectangle);
        return crop(frame, rectangle);
    }

    static boolean boxVisible(CameraFramePacket frame, ChunkKey column, int low, int high) {
        if (frame.zoneBounds.generated().contains(column.x,column.z))
            return columnVisible(frame,column,low,high);
        if (!frame.zoneBounds.cells().isEmpty()) {
            var index = frame.zoneBounds.spatial();
            for (int sy = low >> 4; sy <= (high - 1) >> 4; sy++) {
                var slice = index.slice(column.x,sy,column.z);
                if (slice == null || slice.count(true) == 0) continue;
                int bottom = Math.max(low,slice.minY()), top = Math.min(high,slice.maxY());
                if (bottom >= top) continue;
                var rectangle = rectangle(frame);
                collectSlice(frame,slice,bottom,top,MODEL_REACH,rectangle);
                if (crop(frame,rectangle)) return true;
            }
            return false;
        }
        for (var box : frame.zoneBounds.renderParts()) if (boxVisible(frame, column, low, high, box)) return true;
        return false;
    }

    private static boolean boxVisible(CameraFramePacket frame, ChunkKey column, int low, int high, ZoneBounds box) {
        double west = Math.max(box.minX, column.x * 16), east = Math.min(box.maxX, (column.x + 1) * 16);
        double north = Math.max(box.minZ, column.z * 16), south = Math.min(box.maxZ, (column.z + 1) * 16);
        double bottom = Math.max(box.minY, low), top = Math.min(box.maxY, high);
        if (west >= east || north >= south || bottom >= top) return false;
        var rectangle = rectangle(frame);
        // Keep the intersection with the owned section exact before allowing its
        // contents to protrude; a neighbouring section is never made resident here.
        collect(frame, west - MODEL_REACH, north - MODEL_REACH, east - west + 2 * MODEL_REACH,
            south - north + 2 * MODEL_REACH, bottom - MODEL_REACH, top + MODEL_REACH, rectangle);
        return crop(frame, rectangle);
    }

    /** Bounds every near/far-plane corner. Only a fully owned enclosing volume proves single-world coverage. */
    public static boolean entirelySpecial(CameraFramePacket frame) {
        return entirelySpecial(frame, 0);
    }

    private static boolean entirelySpecial(CameraFramePacket frame, double reach) {
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        var rays = frame.transform == null ? frame.screenRays() : null;
        for (int i=0; i<4; i++) {
            for (int z=-1; z<=1; z+=2) {
                Vec3 point;
                if (rays != null) point = rays[0].scaledAdd(rays[i+1], z < 0 ? frame.nearPlane : frame.farPlane);
                else {
                    var absolute = frame.transform.corner((i&1) == 0 ? -1 : 1, (i&2) == 0 ? 1 : -1, z);
                    if (absolute == null) return false;
                    point = frame.position.scaledAdd(absolute, 1);
                }
                minX = Math.min(minX, point.x); minY = Math.min(minY, point.y); minZ = Math.min(minZ, point.z);
                maxX = Math.max(maxX, point.x); maxY = Math.max(maxY, point.y); maxZ = Math.max(maxZ, point.z);
            }
        }
        var bounds = frame.zoneBounds;
        if (bounds.empty()) return false;
        double guard = 0.01 + reach;
        if (!bounds.cells().isEmpty()) {
            // Never cull the other frame through an inverse cell, even when it is
            // completely enclosed by a larger owner. Empty pages cost no work.
            for (var key : bounds.cells().sections()) {
                if (key.x()*16 <= maxX+guard && (key.x()+1)*16 > minX-guard
                    && key.y()*16 <= maxY+guard && (key.y()+1)*16 > minY-guard
                    && key.z()*16 <= maxZ+guard && (key.z()+1)*16 > minZ-guard) return false;
            }
            bounds = bounds.terrain();
            if (bounds.empty()) return false;
        }
        if (!bounds.generated().isEmpty()) {
            for (var area:frame.generated().rectangles)
                if (!area.mixed() && minX-guard>=area.x()*16 && maxX+guard<area.endX()*16
                        && minZ-guard>=area.z()*16 && maxZ+guard<area.endZ()*16) return true;
            bounds=bounds.manual();
            if (bounds.empty()) return false;
        }
        if (bounds.parts().size() > 1) {
            for (var part : bounds.renderParts()) if (part.contains(minX - guard, minY - guard, minZ - guard)
                && part.contains(maxX + guard, maxY + guard, maxZ + guard)) return true;
            return false;
        }
        if (minX - guard < bounds.minX() || maxX + guard >= bounds.maxX() || minZ - guard < bounds.minZ()
            || maxZ + guard >= bounds.maxZ() || !bounds.isChunkPart() && (minY - guard < bounds.minY || maxY + guard >= bounds.maxY)) return false;
        for (int x = ZoneBounds.chunk(minX - guard); x <= ZoneBounds.chunk(maxX + guard); x++)
            for (int z = ZoneBounds.chunk(minZ - guard); z <= ZoneBounds.chunk(maxZ + guard); z++)
                if (!bounds.ownsColumn(x, z)) return false;
        return true;
    }

    /** A swept-view bound expands the boxes by the maximal camera translation and arc displacement. */
    public static boolean predictedOverlap(CameraFramePacket frame, double travel, double angleDegrees) {
        return predictedOverlap(frame, false, travel, angleDegrees);
    }

    public static boolean predictedOverlap(CameraFramePacket frame, boolean activeSpecial, double travel, double angleDegrees) {
        if (peerArea(frame, activeSpecial) != null) return true;
        double rayLength = 1;
        var rays = frame.screenRays();
        for (int i=1; i<=4; i++) {
            var ray = rays[i];
            rayLength = Math.max(rayLength, Math.sqrt(ray.dot(ray)));
        }
        double angle = Math.min(180, Math.max(0, angleDegrees));
        double pad = Math.max(0, travel) + 2 * frame.farPlane * rayLength * Math.sin(Math.toRadians(angle) / 2);
        if (pad == 0) return false;
        if (activeSpecial) return !entirelySpecial(frame, pad + MODEL_REACH);
        return frame.zoneBounds.isBlockBox()
            ? boxPredictedOverlap(frame, pad + MODEL_REACH)
            : columnPredictedOverlap(frame, pad + MODEL_REACH);
    }

    static boolean columnPredictedOverlap(CameraFramePacket frame, double pad) {
        for (ChunkKey column : frame.zoneBounds.columns()) {
            var rectangle = rectangle(frame);
            collect(frame, column.x, column.z, frame.zoneBounds.minY, frame.zoneBounds.maxY, pad, rectangle);
            if (rectangle[0] <= rectangle[2] && rectangle[1] <= rectangle[3]) return true;
        }
        return false;
    }

    static boolean boxPredictedOverlap(CameraFramePacket frame, double pad) {
        var rectangle = rectangle(frame);
        collectBox(frame, pad, rectangle);
        return rectangle[0] <= rectangle[2] && rectangle[1] <= rectangle[3];
    }

    public static ScissorRect actorArea(CameraFramePacket frame, List<Presence> bodies) {
        if (bodies.isEmpty()) return null;
        var rectangle = rectangle(frame);
        var eye = frame.eye();
        float[] m = frame.rayProjection();
        double pad = MODEL_REACH;
        for (var body : bodies) {
            // Project the eight corners without allocating polygons for each occupied section.
            double near = Double.POSITIVE_INFINITY, far = Double.NEGATIVE_INFINITY;
            double left = 1, right = 0, top = 1, bottom = 0;
            int outside = 15;
            for (int i=0; i<8; i++) {
                double x = ((i&1)==0 ? body.x0()-pad : body.x1()+pad) - eye.x;
                double y = ((i&2)==0 ? body.y0()-pad : body.y1()+pad) - eye.y;
                double z = ((i&4)==0 ? body.z0()-pad : body.z1()+pad) - eye.z;
                double u = m[0]*x + m[3]*y + m[6]*z, v = m[1]*x + m[4]*y + m[7]*z, d = m[2]*x + m[5]*y + m[8]*z;
                outside &= (u < 0 ? 1 : 0) | (u > d ? 2 : 0) | (v < 0 ? 4 : 0) | (v > d ? 8 : 0);
                near = Math.min(near,d);
                far = Math.max(far,d);
                if (d < frame.nearPlane) continue;
                left = Math.min(left,u/d);
                right = Math.max(right,u/d);
                top = Math.min(top,1-v/d);
                bottom = Math.max(bottom,1-v/d);
            }
            if (outside != 0 || far < frame.nearPlane || near > frame.farPlane) continue;
            if (near < frame.nearPlane) {
                collect(frame, body.x0()-pad, body.z0()-pad, body.x1()-body.x0()+2*pad, body.z1()-body.z0()+2*pad,
                    body.y0()-pad, body.y1()+pad, rectangle);
            } else {
                expand(rectangle,left*frame.width,top*frame.height);
                expand(rectangle,right*frame.width,bottom*frame.height);
            }
            if (rectangle[0] <= 0 && rectangle[1] <= 0 && rectangle[2] >= frame.width && rectangle[3] >= frame.height) break;
        }
        return scissor(frame,rectangle);
    }

    private static ScissorRect union(ScissorRect scene, ScissorRect actors) {
        if (scene == null) return actors;
        if (actors == null) return scene;
        return new ScissorRect(Math.min(scene.left,actors.left), Math.min(scene.top,actors.top),
            Math.max(scene.right,actors.right), Math.max(scene.bottom,actors.bottom));
    }

    public static ScissorRect peerArea(CameraFramePacket frame, boolean activeSpecial) {
        // The scheduler and renderers use the same visibility decision, even when
        // only a moving space or a roaming actor is in the frustum.
        if (activeSpecial) {
            if (frame.exteriorComputed) return frame.exterior;
            var result = entirelySpecial(frame, MODEL_REACH) ? frame.actors : new ScissorRect(0, 0, frame.width, frame.height);
            frame.exterior = result;
            frame.exteriorComputed = true;
            return result;
        }
        if (frame.modelScissorComputed) return frame.modelScissor;
        var result = union(frame.zoneBounds.isBlockBox() ? boxScissor(frame, MODEL_REACH) : columnScissor(frame, MODEL_REACH), frame.actors);
        frame.modelScissor = result;
        frame.modelScissorComputed = true;
        return result;
    }

    public static double angleChange(CameraFramePacket a, CameraFramePacket b) {
        double heading = Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, a.forward.dot(b.forward)))));
        return heading + Math.abs(Math.IEEEremainder(a.roll - b.roll, 360)) + Math.abs(a.fov - b.fov) / 2;
    }

    private static void collect(CameraFramePacket frame, int cx, int cz, int minY, int maxY, double pad, double[] rectangle) {
        double west = cx * 16.0 - pad, north = cz * 16.0 - pad, size = 16 + 2 * pad;
        collect(frame, west, north, size, size, minY - pad, maxY + pad, rectangle);
    }

    private static void collectBox(CameraFramePacket frame, double pad, double[] rectangle) {
        // Frustum-bounded working coordinates keep the projection finite at any player altitude.
        double span = 1;
        double eye = 0;
        if (frame.zoneBounds.hasWholeColumns()) {
            var rays = frame.screenRays();
            for (int i=1; i<=4; i++) span = Math.max(span, Math.abs(rays[i].y));
            span = span * frame.farPlane + 1;
            eye = rays[0].y;
        }
        if (!frame.zoneBounds.generated().isEmpty()) {
            var window=pad<=MODEL_REACH ? frame.generated() : frame.columnWindow(pad);
            for (var box:window.rectangles) {
                collect(frame,box.x()*16-pad,box.z()*16-pad,(box.endX()-box.x())*16+2*pad,
                    (box.endZ()-box.z())*16+2*pad,eye-span-pad,eye+span+pad,rectangle);
                if (rectangle[0]<=0 && rectangle[1]<=0 && rectangle[2]>=frame.width && rectangle[3]>=frame.height) return;
            }
        }
        if (!frame.zoneBounds.cells().isEmpty()) {
            if (frame.zoneBounds.empty()) return;
            // A tight section envelope is conservative for holes. Its contents
            // are tested against the actual owner mask when resolving depth.
            var boxes = frame.zoneBounds.envelopes();
            for (int i=0; i<boxes.length; i+=6) {
                collect(frame,boxes[i]-pad,boxes[i+1]-pad,boxes[i+2]-boxes[i]+2*pad,boxes[i+3]-boxes[i+1]+2*pad,
                    boxes[i+4]-pad,boxes[i+5]+pad,rectangle);
                if (rectangle[0] <= 0 && rectangle[1] <= 0 && rectangle[2] >= frame.width && rectangle[3] >= frame.height) return;
            }
            if (!frame.zoneBounds.hasWholeColumns()) return;
        }
        for (var box : frame.zoneBounds.terrain().renderParts()) {
            if (!box.isChunkPart() && !frame.zoneBounds.cells().isEmpty()) continue;
            collect(frame, box.minX - pad, box.minZ - pad, box.maxX - box.minX + 2 * pad, box.maxZ - box.minZ + 2 * pad,
                (box.isChunkPart() ? eye - span : box.minY) - pad, (box.isChunkPart() ? eye + span : box.maxY) + pad, rectangle);
        }
    }

    private static void collectSlice(CameraFramePacket frame, ZoneSpatialIndex.Slice slice, int low, int high,
                                     double pad, double[] rectangle) {
        collect(frame, slice.minX() - pad, slice.minZ() - pad,
            slice.maxX() - slice.minX() + 2*pad, slice.maxZ() - slice.minZ() + 2*pad,
            low - pad, high + pad, rectangle);
    }

    private static void collect(CameraFramePacket frame, double west, double north, double width, double length,
                                double low, double high, double[] rectangle) {
        if (frame.transform != null) {
            collectExact(frame, west, north, width, length, low, high, rectangle);
            return;
        }
        var buffer = CLIP.get();
        for (int i = 0; i < 8; i++) {
            double x = west + ((i & 1) == 0 ? 0 : width) - frame.position.x;
            double y = ((i & 2) == 0 ? low : high) - frame.position.y;
            double z = north + ((i & 4) == 0 ? 0 : length) - frame.position.z;
            var p = buffer.corners[i];
            p[0] = x*frame.right.x + y*frame.right.y + z*frame.right.z;
            p[1] = x*frame.up.x + y*frame.up.y + z*frame.up.z;
            p[2] = x*frame.forward.x + y*frame.forward.y + z*frame.forward.z;
        }
        double u = frame.tanHalfFov, r = u * frame.width / frame.height;
        for (int[] face : BOX_FACES) {
            var input = buffer.a;
            var output = buffer.b;
            for (int i=0; i<4; i++) System.arraycopy(buffer.corners[face[i]],0,input[i],0,3);
            int count = 4;
            for (int plane=0; plane<6 && count!=0; plane++) {
                count = buffer.cutView(input,output,count,plane,frame,r,u);
                var temp = input;
                input = output;
                output = temp;
            }
            for (int i=0; i<count; i++) {
                var point = input[i];
                double x = frame.width * (1 + point[0] / (point[2] * r)) / 2;
                double y = frame.height * (1 - point[1] / (point[2] * u)) / 2;
                expand(rectangle, x, y);
            }
        }
        // 当视锥角在盒内时，屏幕角也属于投影。完全包含时盒面可能全被裁掉。
        collectCorners(frame, west, north, width, length, low, high, rectangle);
    }

    private static void collectCorners(CameraFramePacket frame, double west, double north, double width, double length,
                                       double minY, double maxY, double[] rectangle) {
        var rays = frame.screenRays();
        var eye = rays[0];
        var depth = CLIP.get().distance;
        for (int i=0;i<4;i++) {
            var d = rays[i+1];
            depth[0] = 0;
            depth[1] = Double.POSITIVE_INFINITY;
            if (clip(depth,eye.x-west,d.x,width) && clip(depth,eye.y-minY,d.y,maxY-minY)
                    && clip(depth,eye.z-north,d.z,length) && depth[0] < depth[1] && Double.isFinite(depth[1])
                    && depth[1] >= frame.nearPlane && depth[0] <= frame.farPlane)
                expand(rectangle,(i&1)*frame.width,(i>>1)*frame.height);
        }
    }

    private static double[] rectangle(CameraFramePacket frame) {
        var rect = CLIP.get().rectangle;
        rect[0] = frame.width;
        rect[1] = frame.height;
        rect[2] = rect[3] = 0;
        return rect;
    }

    private static boolean crop(CameraFramePacket frame, double[] rectangle) {
        if (rectangle[0] > rectangle[2] || rectangle[1] > rectangle[3]) return false;
        int padding = frame.transform == null ? 0 : 6;
        rectangle[0] = (int) Math.max(0, Math.floor(rectangle[0]) - padding);
        rectangle[1] = (int) Math.max(0, Math.floor(rectangle[1]) - padding);
        rectangle[2] = (int) Math.min(frame.width, Math.ceil(rectangle[2]) + padding);
        rectangle[3] = (int) Math.min(frame.height, Math.ceil(rectangle[3]) + padding);
        return rectangle[0] < rectangle[2] && rectangle[1] < rectangle[3];
    }

    private static ScissorRect scissor(CameraFramePacket frame, double[] rectangle) {
        return crop(frame, rectangle) ? new ScissorRect((int)rectangle[0], (int)rectangle[1],
            (int)rectangle[2], (int)rectangle[3]) : null;
    }

    /** Six half-space clips of a convex quad produce at most ten vertices.
     * Keep the two polygon buffers per rendering thread, never per section. */
    private static final class ClipBuffer {
        final double[][] corners = new double[8][4];
        final double[][] a = new double[16][4], b = new double[16][4];
        final double[] distance = new double[2];
        final double[] rectangle = new double[4];

        // Preserve the perspective path's plane order and interpolation rounding.
        int cutView(double[][] in,double[][] out,int count,int plane,CameraFramePacket frame,double r,double u) {
            int axis = plane < 2 ? 2 : plane < 4 ? 0 : 1;
            int sign = (plane & 1) == 0 ? 1 : -1;
            double slope = plane < 2 ? 0 : plane < 4 ? r : u;
            double offset = plane == 0 ? -frame.nearPlane : plane == 1 ? frame.farPlane : 0;
            var previous = in[count-1];
            double before = sign*previous[axis] + slope*previous[2] + offset;
            int n = 0;
            for (int j=0; j<count; j++) {
                var point = in[j];
                double distance = sign*point[axis] + slope*point[2] + offset;
                if ((distance >= 0) != (before >= 0)) {
                    double t = before / (before - distance);
                    var cross = out[n++];
                    for (int i=0; i<3; i++) cross[i] = previous[i]*(1-t) + t*point[i];
                }
                if (distance >= 0) System.arraycopy(point,0,out[n++],0,3);
                previous = point;
                before = distance;
            }
            return n;
        }

        int cut(double[][] in,double[][] out,int count,int plane) {
            int n = 0;
            var previous = in[count-1];
            int axis = plane >> 1, sign = (plane & 1) == 0 ? 1 : -1;
            double before = previous[3] + sign * previous[axis];
            for (int j=0; j<count; j++) {
                var point = in[j];
                double distance = point[3] + sign * point[axis];
                if ((distance >= 0) != (before >= 0)) {
                    double t = before / (before - distance);
                    var cross = out[n++];
                    for (int i=0; i<4; i++) cross[i] = previous[i] + (point[i]-previous[i])*t;
                }
                if (distance >= 0) System.arraycopy(point,0,out[n++],0,4);
                previous = point;
                before = distance;
            }
            return n;
        }
    }
    private static final ThreadLocal<ClipBuffer> CLIP = ThreadLocal.withInitial(ClipBuffer::new);

    private static void project(CameraFramePacket frame,double[] point,double[] rectangle) {
        if (point[3] > 0)
            expand(rectangle,frame.width*(1+point[0]/point[3])/2,frame.height*(1-point[1]/point[3])/2);
    }

    private static void collectExact(CameraFramePacket frame, double west, double north, double width, double length,
                                     double minY, double maxY, double[] rectangle) {
        var buffer = CLIP.get();
        int common = 63, any = 0;
        for (int i=0; i<8; i++) {
            var p = buffer.corners[i];
            frame.transform.clip(west + ((i&1)==0 ? 0 : width) - frame.position.x,
                ((i&2)==0 ? minY : maxY) - frame.position.y, north + ((i&4)==0 ? 0 : length) - frame.position.z,p);
            int code = (p[3]+p[0]<0 ? 1 : 0) | (p[3]-p[0]<0 ? 2 : 0)
                | (p[3]+p[1]<0 ? 4 : 0) | (p[3]-p[1]<0 ? 8 : 0)
                | (p[3]+p[2]<0 ? 16 : 0) | (p[3]-p[2]<0 ? 32 : 0);
            common &= code;
            any |= code;
        }
        if (common != 0) return;
        if (any == 0) {
            for (var point : buffer.corners) project(frame,point,rectangle);
            return;
        }
        for (int[] face : BOX_FACES) {
            var input = buffer.a;
            for (int i=0; i<4; i++) System.arraycopy(buffer.corners[face[i]],0,input[i],0,4);
            var output = buffer.b;
            int count = 4;
            for (int plane=0; plane<6 && count!=0; plane++) if ((any & 1 << plane) != 0) {
                count = buffer.cut(input,output,count,plane);
                var temp = input;
                input = output;
                output = temp;
            }
            for (int i=0; i<count; i++) project(frame,input[i],rectangle);
        }
        collectCorners(frame,west,north,width,length,minY,maxY,rectangle);
    }

    private static void expand(double[] rect, double x, double y) {
        rect[0] = Math.min(rect[0], x);
        rect[1] = Math.min(rect[1], y);
        rect[2] = Math.max(rect[2], x);
        rect[3] = Math.max(rect[3], y);
    }

    public static final class RayInterval {
        public final double enter, exit;

        private RayInterval(double enter, double exit) { this.enter = enter; this.exit = exit; }
    }

    public enum TransparentLayer { A_NEAR, B, A_FAR }

    public static RayInterval intersect(ZoneBounds zone, Vec3 origin, Vec3 direction) {
        return zone.isBlockBox() ? intersectBox(zone, origin, direction) : intersectColumns(zone, origin, direction);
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
        if (!zone.cells().isEmpty() || !zone.generated().isEmpty()) {
            if (direction.x == 0 && direction.y == 0 && direction.z == 0) return null;
            double start = zone.contains(origin.x,origin.y,origin.z) ? 0 : -1;
            for (var cut : ZoneCrossingSweep.sparseCrossings(zone,origin.x,origin.y,origin.z,
                    direction.x,direction.y,direction.z,Double.POSITIVE_INFINITY,false)) {
                if (cut.entering) start = cut.time;
                else if (start >= 0 && cut.time > start) return new RayInterval(start,cut.time);
                else start = -1;
            }
            return start >= 0 ? new RayInterval(start,Double.POSITIVE_INFINITY) : null;
        }
        RayInterval nearest = null;
        for (var b : zone.parts()) {
            RayInterval hit;
            if (b.isChunkPart()) {
                var clip = ZoneCrossingSweep.boxInterval(b, origin.x, origin.y, origin.z, direction.x, direction.y, direction.z, 0);
                if (clip == null || clip.exit <= Math.max(0, clip.enter)) continue;
                hit = new RayInterval(Math.max(0, clip.enter), clip.exit);
            } else hit = intersect(b.minX, b.minZ, b.maxX - b.minX, b.maxZ - b.minZ, b.minY, b.maxY, origin, direction);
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
