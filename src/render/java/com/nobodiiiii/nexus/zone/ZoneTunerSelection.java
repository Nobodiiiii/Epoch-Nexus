package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;

import java.util.Objects;
import java.util.function.BiFunction;

/** Blueprint selection state. The loader supplies block ray hits and consumes the resulting UI action. */
public final class ZoneTunerSelection {
    public static final int RAY_RANGE = 75;
    public static final int FREE_RANGE_DEFAULT = 10, FREE_RANGE_MIN = 1, FREE_RANGE_MAX = 100;
    private static final int FACE_RANGE = 70;
    private static final double PICK_PADDING = 0.45, FACE_HYSTERESIS = 0.08;

    public enum State { IDLE, FIRST_SET, LOCKED }
    public enum Action { FIRST_SET, LOCKED, OPEN_CONFIRM_UI, CLEARED, REJECTED }
    public record BlockPoint(int x, int y, int z) {}
    public record RayHit(BlockPoint block, Face face, boolean replaceable) {
        public RayHit {
            Objects.requireNonNull(block);
            Objects.requireNonNull(face);
        }
    }
    public record Result(Action action, ZoneBounds draft, String reason) {}

    @FunctionalInterface
    public interface BlockRaycast { RayHit trace(Vec3 start, Vec3 end); }

    private final int minBuildY, maxBuildY;
    private final BiFunction<String, Object[], String> language;
    private int freeRange = FREE_RANGE_DEFAULT;
    private double scrollRemainder;
    private State state = State.IDLE;
    private BlockPoint firstPos, secondPos, selectedPos;
    private ZoneBounds draft;
    private Face selectedFace;
    private Vec3 lastEye;
    private boolean eyeInside;
    private String reason = "";

    public ZoneTunerSelection() { this(ZoneBounds.MIN_BOX_Y, ZoneBounds.MAX_BOX_Y); }

    public ZoneTunerSelection(int minBuildY, int maxBuildY) {
        this(minBuildY, maxBuildY, null);
    }

    public ZoneTunerSelection(int minBuildY, int maxBuildY, BiFunction<String, Object[], String> language) {
        if (minBuildY < ZoneBounds.MIN_BOX_Y || maxBuildY > ZoneBounds.MAX_BOX_Y || minBuildY >= maxBuildY)
            throw new IllegalArgumentException("时区调谐器读取的世界建造高度无效");
        this.minBuildY = minBuildY;
        this.maxBuildY = maxBuildY;
        this.language = language;
    }

    public String rejection(IllegalArgumentException invalid) {
        return language != null && invalid instanceof ZoneBounds.SelectionError error
            ? error.text(language) : invalid.getMessage();
    }

    public State state() { return state; }
    public BlockPoint firstPos() { return firstPos; }
    public BlockPoint secondPos() { return secondPos; }
    public BlockPoint selectedPos() { return selectedPos; }
    public Face selectedFace() { return selectedFace; }
    public int freeRange() { return freeRange; }
    public ZoneBounds draft() { return draft; }
    public String reason() { return reason; }

    public Preview preview() {
        if (state == State.LOCKED) return new Preview(ZoneBoxOutline.of(draft), selectedFace, true);
        BlockPoint a = firstPos == null ? selectedPos : firstPos;
        if (a == null) return null;
        BlockPoint b = selectedPos == null ? a : selectedPos;
        boolean valid = true;
        try { box(a, b); }
        catch (IllegalArgumentException invalid) { valid = false; }
        return new Preview(ZoneBoxOutline.between(a, b), null, valid);
    }

    public record Preview(ZoneBoxOutline outline, Face face, boolean valid) {}

    /** Pick the first visible volume, even if its face consists entirely of air. */
    public static ZoneBounds pick(ZoneBounds bounds, Vec3 eye, Vec3 look, double limit) {
        ZoneBounds selected = null;
        for (var part : bounds.terrain().parts()) {
            var hit = ZoneCameraMath.intersect(part, eye, look);
            if (hit != null && hit.enter <= limit) {
                selected = part;
                limit = hit.enter;
            }
        }
        return pickGenerated(bounds,eye,look,limit,selected);
    }

    /** Only columns along the visible tuner ray can beat the nearest physical hit. */
    public static ZoneBounds pickGenerated(ZoneBounds bounds, Vec3 eye, Vec3 look, double limit, ZoneBounds selected) {
        if (bounds.generated().isEmpty()) return selected;
        var end = eye.scaledAdd(look,limit);
        int x = ZoneBounds.chunk(eye.x), z = ZoneBounds.chunk(eye.z);
        int u = ZoneBounds.chunk(end.x), v = ZoneBounds.chunk(end.z);
        for (int cx = Math.min(x,u); cx <= Math.max(x,u); cx++)
            for (int cz = Math.min(z,v); cz <= Math.max(z,v); cz++) {
                var part = bounds.generatedPart(cx,cz);
                if (part == null) continue;
                var hit = ZoneCameraMath.intersect(part,eye,look);
                if (hit != null && hit.enter <= limit) {
                    selected = part;
                    limit = hit.enter;
                }
            }
        return selected;
    }

    public void aim(Vec3 eye, Vec3 look, boolean ctrl, BlockRaycast raycast) {
        double length = Math.hypot(Math.hypot(look.x, look.y), look.z);
        if (!(length > 0) || !Double.isFinite(length)) {
            selectedPos = null;
            selectedFace = null;
            return;
        }
        var direction = new Vec3(look.x / length, look.y / length, look.z / length);
        if (state == State.LOCKED) {
            lastEye = eye;
            eyeInside = draft.contains(eye.x, eye.y, eye.z);
            Face face = faceAt(eye, direction, 0);
            if (face == null) face = faceAt(eye, direction, PICK_PADDING);
            if (face != selectedFace) scrollRemainder = 0;
            selectedFace = face;
        } else if (ctrl) {
            Vec3 point = eye.scaledAdd(direction, freeRange);
            selectedPos = new BlockPoint(floor(point.x), floor(point.y), floor(point.z));
        } else {
            var hit = raycast.trace(eye, eye.scaledAdd(direction, RAY_RANGE));
            selectedPos = hit == null ? null : hit.block;
            if (hit != null && !hit.replaceable) {
                if (hit.face == Face.UP) selectedPos = new BlockPoint(hit.block.x, Math.addExact(hit.block.y, 1), hit.block.z);
                if (hit.face == Face.DOWN) selectedPos = new BlockPoint(hit.block.x, Math.subtractExact(hit.block.y, 1), hit.block.z);
            }
        }
    }

    public Result rightClick(boolean shift) {
        if (shift) {
            clear();
            return result(Action.CLEARED, "");
        }
        if (state == State.LOCKED) return result(Action.OPEN_CONFIRM_UI, "");
        if (selectedPos == null) return result(Action.REJECTED, language == null
            ? "没有可选目标，按住 Ctrl 可在空中选点" : language.apply("epoch_nexus.tuner.no_target", new Object[0]));
        try {
            if (state == State.IDLE) {
                box(selectedPos, selectedPos);
                firstPos = selectedPos;
                state = State.FIRST_SET;
                return result(Action.FIRST_SET, "");
            }
            draft = box(firstPos, selectedPos);
            secondPos = selectedPos;
            state = State.LOCKED;
            scrollRemainder = 0;
            return result(Action.LOCKED, "");
        } catch (IllegalArgumentException invalid) {
            return result(Action.REJECTED, rejection(invalid));
        }
    }

    /** True when the tuner consumed the wheel event. */
    public boolean scroll(boolean ctrl, double delta) {
        if (!ctrl || !Double.isFinite(delta) || delta == 0) return false;
        if (state == State.LOCKED && selectedFace == null) {
            reason = language == null ? "请先瞄准要推拉的选区面" : language.apply("epoch_nexus.tuner.aim_face", new Object[0]);
            return true;
        }
        double wheel = scrollRemainder + delta;
        double integral = Math.copySign(Math.floor(Math.abs(wheel)), wheel);
        scrollRemainder = wheel - integral;
        int steps = (int) Math.max(-ZoneBounds.MAX_COLUMNS * 16, Math.min(integral, ZoneBounds.MAX_COLUMNS * 16));
        if (steps == 0) return true;
        reason = "";
        if (state != State.LOCKED) {
            freeRange = Math.max(FREE_RANGE_MIN, Math.min(freeRange + steps, FREE_RANGE_MAX));
        } else {
            pushFace(eyeInside ? steps : -steps);
        }
        return true;
    }

    public void reset() {
        clear();
        freeRange = FREE_RANGE_DEFAULT;
        reason = "";
    }

    private void clear() {
        state = State.IDLE;
        firstPos = secondPos = selectedPos = null;
        selectedFace = null;
        lastEye = null;
        draft = null;
        eyeInside = false;
        scrollRemainder = 0;
    }

    private Result result(Action action, String message) {
        reason = message;
        return new Result(action, draft, message);
    }

    private ZoneBounds box(BlockPoint a, BlockPoint b) {
        if (Math.min(a.y, b.y) < minBuildY || Math.max(a.y, b.y) >= maxBuildY)
            throw new ZoneBounds.SelectionError("height_limit", "选区 Y 须在 [%s, %s) 内", minBuildY, maxBuildY);
        return ZoneBounds.blockBox(a.x, a.y, a.z, b.x, b.y, b.z);
    }

    private void pushFace(int outward) {
        ZoneBounds resized;
        try {
            resized = resized(outward);
        } catch (IllegalArgumentException invalid) {
            reason = rejection(invalid);
            // Expansion is monotonic. Keep the largest valid step if the wheel crossed a limit.
            resized = draft;
            int low = 1, high = outward - 1;
            while (low <= high) {
                int step = (low + high) / 2;
                try {
                    resized = resized(step);
                    low = step + 1;
                } catch (IllegalArgumentException capped) {
                    high = step - 1;
                }
            }
        }
        draft = resized;
        firstPos = new BlockPoint(draft.minX, draft.minY, draft.minZ);
        secondPos = new BlockPoint(draft.maxX - 1, draft.maxY - 1, draft.maxZ - 1);
        eyeInside = draft.contains(lastEye.x, lastEye.y, lastEye.z);
    }

    private ZoneBounds resized(int outward) {
        int x = draft.minX, y = draft.minY, z = draft.minZ;
        int endX = draft.maxX - 1, endY = draft.maxY - 1, endZ = draft.maxZ - 1;
        switch (selectedFace) {
            case WEST -> x = Math.min(x - outward, endX);
            case EAST -> endX = Math.max(endX + outward, x);
            case DOWN -> y = Math.min(y - outward, endY);
            case UP -> endY = Math.max(endY + outward, y);
            case NORTH -> z = Math.min(z - outward, endZ);
            case SOUTH -> endZ = Math.max(endZ + outward, z);
        }
        return box(new BlockPoint(x, y, z), new BlockPoint(endX, endY, endZ));
    }

    private Face faceAt(Vec3 eye, Vec3 ray, double pad) {
        var hit = ZoneCrossingSweep.boxInterval(draft, eye.x, eye.y, eye.z, ray.x, ray.y, ray.z, pad);
        if (hit == null || hit.enter >= hit.exit) return null;
        boolean inside = pad == 0 ? eyeInside : hit.enter < 0 && hit.exit >= 0;
        double time = inside ? hit.exit : hit.enter;
        if (time < 0 || time > FACE_RANGE) return null;
        Face face = inside ? hit.exitFace : hit.enterFace;
        if (selectedFace == null || selectedFace == face) return face;

        // Retain an adjacent face through small changes in aim while the hit remains at that edge.
        Vec3 at = eye.scaledAdd(ray, time);
        double gap = switch (selectedFace) {
            case WEST -> nearFace(at.x, draft.minX - pad, -ray.x, inside);
            case EAST -> nearFace(at.x, draft.maxX + pad, ray.x, inside);
            case DOWN -> nearFace(at.y, draft.minY - pad, -ray.y, inside);
            case UP -> nearFace(at.y, draft.maxY + pad, ray.y, inside);
            case NORTH -> nearFace(at.z, draft.minZ - pad, -ray.z, inside);
            case SOUTH -> nearFace(at.z, draft.maxZ + pad, ray.z, inside);
        };
        return gap <= FACE_HYSTERESIS ? selectedFace : face;
    }

    private static double nearFace(double coordinate, double face, double outward, boolean inside) {
        return (inside ? outward > 0 : outward < 0) ? Math.abs(coordinate - face) : Double.POSITIVE_INFINITY;
    }

    private static int floor(double coordinate) {
        return (int) Math.floor(coordinate);
    }
}
