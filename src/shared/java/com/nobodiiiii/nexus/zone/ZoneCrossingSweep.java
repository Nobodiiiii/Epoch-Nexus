package com.nobodiiiii.nexus.zone;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import com.nobodiiiii.nexus.bridge.ChunkKey;

/** 顺序返回一段脚点轨迹的全部穿面事件。角点同时命中时 X 优先。 */
public final class ZoneCrossingSweep {
    public enum Face { WEST, EAST, NORTH, SOUTH, DOWN, UP }

    public static final class Crossing {
        public final double time, x, y, z;
        public final Face face;
        public final boolean entering;
        final ChunkKey column;
        final ZoneBounds part;

        private Crossing(double time, double x, double y, double z, Face face, boolean entering, ChunkKey column, ZoneBounds part) {
            this.time = time;
            this.x = x;
            this.y = y;
            this.z = z;
            this.face = face;
            this.entering = entering;
            this.column = column;
            this.part = part;
        }
    }

    public static List<Crossing> crossings(ZoneBounds bounds, double x, double z, double endX, double endZ) {
        double dx = endX - x, dz = endZ - z;
        if (!Double.isFinite(x) || !Double.isFinite(z) || !Double.isFinite(dx) || !Double.isFinite(dz))
            throw new IllegalArgumentException("Invalid sweep coordinates");
        List<Interval> hits = new ArrayList<>();
        for (ChunkKey column : bounds.columns()) {
            Interval hit = new Interval(column);
            if (hit.clip(x, dx, column.x * 16.0, (column.x + 1) * 16.0, Face.WEST, Face.EAST)
                && hit.clip(z, dz, column.z * 16.0, (column.z + 1) * 16.0, Face.NORTH, Face.SOUTH)
                && hit.enter < hit.exit && hit.enter <= 1 && hit.exit >= 0) hits.add(hit);
        }
        hits.sort(Comparator.comparingDouble(hit -> hit.enter));
        List<Crossing> result = new ArrayList<>(2);
        boolean startsInside = bounds.owns(x, z), endsInside = bounds.owns(endX, endZ);
        for (int i = 0; i < hits.size();) {
            Interval start = hits.get(i++), end = start;
            while (i < hits.size() && hits.get(i).enter <= end.exit) {
                Interval next = hits.get(i++);
                if (next.exit > end.exit) end = next;
            }
            if ((start.enter > 0 || start.enter == 0 && !startsInside) && (start.enter < 1 || endsInside))
                result.add(crossing(start.column, x, z, dx, dz, start.enter, start.enterFace, true));
            if ((end.exit > 0 || end.exit == 0 && startsInside) && (end.exit < 1 || end.exit == 1 && !endsInside))
                result.add(crossing(end.column, x, z, dx, dz, end.exit, end.exitFace, false));
        }
        return result;
    }

    private static Crossing crossing(ChunkKey column, double x, double z, double dx, double dz,
                                     double time, Face face, boolean entering) {
        double atX = x + dx * time, atZ = z + dz * time;
        switch (face) {
            case WEST: atX = column.x * 16.0; break;
            case EAST: atX = (column.x + 1) * 16.0; break;
            case NORTH: atZ = column.z * 16.0; break;
            case SOUTH: atZ = (column.z + 1) * 16.0; break;
            default: throw new AssertionError(face);
        }
        return new Crossing(time == 0 ? 0 : time, atX, Double.NaN, atZ, face, entering, column, null);
    }

    public static List<Crossing> crossings(ZoneBounds bounds, double x, double y, double z, double endX, double endY, double endZ) {
        if (!bounds.isBlockBox()) return crossings(bounds, x, z, endX, endZ);
        return boxCrossings(bounds, x, y, z, endX, endY, endZ);
    }

    static List<Crossing> boxCrossings(ZoneBounds bounds, double x, double y, double z, double endX, double endY, double endZ) {
        if (bounds.parts().size() > 1) {
            var cuts = new ArrayList<Crossing>();
            for (var part : bounds.parts()) cuts.addAll(boxCrossings(part, x, y, z, endX, endY, endZ));
            cuts.sort(Comparator.comparingDouble(c -> c.time));
            var result = new ArrayList<Crossing>();
            for (var cut : cuts) {
                int last = result.size() - 1;
                // Touching parts have no crossing between them.
                if (last >= 0 && result.get(last).time == cut.time && result.get(last).entering != cut.entering)
                    result.remove(last);
                else result.add(cut);
            }
            return result;
        }
        double dx = endX - x, dy = endY - y, dz = endZ - z;
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
            || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz))
            throw new IllegalArgumentException("Invalid sweep coordinates");
        Interval hit = boxInterval(bounds, x, y, z, dx, dy, dz, 0);
        if (hit == null || hit.enter > 1 || hit.exit < 0) return List.of();
        boolean startsInside = bounds.contains(x, y, z), endsInside = bounds.contains(endX, endY, endZ);
        boolean enters = (hit.enter > 0 || hit.enter == 0 && !startsInside) && (hit.enter < 1 || endsInside);
        boolean exits = (hit.exit > 0 || hit.exit == 0 && startsInside) && (hit.exit < 1 || hit.exit == 1 && !endsInside);
        if (hit.enter == hit.exit && startsInside == endsInside) return List.of();
        List<Crossing> result = new ArrayList<>(2);
        if (enters) result.add(boxCrossing(bounds, hit.enter, x, y, z, dx, dy, dz, hit.enterFace, true));
        if (exits) result.add(boxCrossing(bounds, hit.exit, x, y, z, dx, dy, dz, hit.exitFace, false));
        return result;
    }

    static Interval boxInterval(ZoneBounds bounds, double x, double y, double z, double dx, double dy, double dz, double pad) {
        var interval = new Interval(null);
        return interval.clip(x, dx, bounds.minX - pad, bounds.maxX + pad, Face.WEST, Face.EAST)
            && interval.clip(z, dz, bounds.minZ - pad, bounds.maxZ + pad, Face.NORTH, Face.SOUTH)
            && interval.clip(y, dy, bounds.minY - pad, bounds.maxY + pad, Face.DOWN, Face.UP) ? interval : null;
    }

    private static Crossing boxCrossing(ZoneBounds box, double time, double x, double y, double z,
                                        double dx, double dy, double dz, Face face, boolean entering) {
        double atX = x + dx * time, atY = y + dy * time, atZ = z + dz * time;
        switch (face) {
            case WEST -> atX = box.minX;
            case EAST -> atX = box.maxX;
            case DOWN -> atY = box.minY;
            case UP -> atY = box.maxY;
            case NORTH -> atZ = box.minZ;
            case SOUTH -> atZ = box.maxZ;
        }
        return new Crossing(time == 0 ? 0 : time, atX, atY, atZ, face, entering, null, box);
    }

    static final class Interval {
        final ChunkKey column;
        double enter = Double.NEGATIVE_INFINITY, exit = Double.POSITIVE_INFINITY;
        Face enterFace, exitFace;

        Interval(ChunkKey column) { this.column = column; }

        boolean clip(double start, double delta, double low, double high, Face lowFace, Face highFace) {
            if (delta == 0) return start >= low && start < high;
            double near = ((delta > 0 ? low : high) - start) / delta;
            double far = ((delta > 0 ? high : low) - start) / delta;
            if (near > enter) { enter = near; enterFace = delta > 0 ? lowFace : highFace; }
            if (far < exit) { exit = far; exitFace = delta > 0 ? highFace : lowFace; }
            return enter <= exit;
        }
    }

    private ZoneCrossingSweep() {}
}
