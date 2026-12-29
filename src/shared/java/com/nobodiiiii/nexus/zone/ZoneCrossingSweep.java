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
        for (ChunkKey column : bounds.columns()) clipColumn(hits,column,x,z,dx,dz);
        if (!bounds.generated().isEmpty()) bounds.generated().along(x,z,dx,dz,1,
            (cx,cz) -> clipColumn(hits,new ChunkKey(cx,cz),x,z,dx,dz));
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

    private static void clipColumn(List<Interval> hits, ChunkKey column, double x, double z, double dx, double dz) {
        Interval hit = new Interval(column);
        if (hit.clip(x, dx, column.x * 16.0, (column.x + 1) * 16.0, Face.WEST, Face.EAST)
            && hit.clip(z, dz, column.z * 16.0, (column.z + 1) * 16.0, Face.NORTH, Face.SOUTH)
            && hit.enter < hit.exit && hit.enter <= 1 && hit.exit >= 0) hits.add(hit);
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
        if (bounds.empty()) return List.of();
        if (!bounds.cells().isEmpty()) {
            if (Math.abs(endX - x) + Math.abs(endY - y) + Math.abs(endZ - z) <= 1024)
                return cellCrossings(bounds,x,y,z,endX,endY,endZ);
            return sparseCrossings(bounds,x,y,z,endX-x,endY-y,endZ-z,1,bounds.contains(endX,endY,endZ));
        }
        if (bounds.parts().size() > 1 || !bounds.generated().isEmpty()) {
            if (!bounds.generated().isEmpty() && ZoneBounds.chunk(x) == ZoneBounds.chunk(endX)
                    && ZoneBounds.chunk(z) == ZoneBounds.chunk(endZ)
                    && bounds.generated().contains(ZoneBounds.chunk(x),ZoneBounds.chunk(z))) return List.of();
            var cuts = new ArrayList<Crossing>();
            for (var part : bounds.parts()) cuts.addAll(boxCrossings(part, x, y, z, endX, endY, endZ));
            if (!bounds.generated().isEmpty()) bounds.generated().along(x,z,endX-x,endZ-z,1,
                (cx,cz) -> cuts.addAll(boxCrossings(bounds.generatedPart(cx,cz),x,y,z,endX,endY,endZ)));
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

    /** Short use rays and fast drops visit only the crossed cells. Simultaneous
     * faces form one event; a ray touching a corner doesn't enter either side. */
    private static List<Crossing> cellCrossings(ZoneBounds b, double x, double y, double z,
                                                 double endX, double endY, double endZ) {
        int a = (int)Math.floor(x), h = (int)Math.floor(y), c = (int)Math.floor(z);
        int lastX = (int)Math.floor(endX), lastY = (int)Math.floor(endY), lastZ = (int)Math.floor(endZ);
        int sx = Integer.compare(lastX,a), sy = Integer.compare(lastY,h), sz = Integer.compare(lastZ,c);
        boolean inside = b.ownsBlock(a,h,c);
        var result = new ArrayList<Crossing>(2);
        while (a != lastX || h != lastY || c != lastZ) {
            double tx = a == lastX ? Double.POSITIVE_INFINITY : (a + (sx > 0 ? 1.0 : 0.0) - x)/(endX-x);
            double ty = h == lastY ? Double.POSITIVE_INFINITY : (h + (sy > 0 ? 1.0 : 0.0) - y)/(endY-y);
            double tz = c == lastZ ? Double.POSITIVE_INFINITY : (c + (sz > 0 ? 1.0 : 0.0) - z)/(endZ-z);
            double t = Math.min(tx,Math.min(ty,tz));
            if (tx == t) a += sx;
            if (ty == t) h += sy;
            if (tz == t) c += sz;
            boolean after = b.ownsBlock(a,h,c);
            if (inside == after) continue;
            Face face = t == tx ? (sx > 0 == after ? Face.WEST : Face.EAST)
                : t == tz ? (sz > 0 == after ? Face.NORTH : Face.SOUTH) : (sy > 0 == after ? Face.DOWN : Face.UP);
            result.add(new Crossing(t == 0 ? 0 : t, x+(endX-x)*t, y+(endY-y)*t, z+(endZ-z)*t, face, after, null, b));
            inside = after;
        }
        return result;
    }

    private record Plane(double t, int axis, int coordinate) {}

    /** Only grid planes within occupied columns can change ownership. The work
     * is bounded by 34 planes per column plus one build-height interval even
     * for an infinite ray or a segment spanning millions of empty blocks. */
    static List<Crossing> sparseCrossings(ZoneBounds b, double x,double y,double z,
                                          double dx,double dy,double dz,double limit,boolean endInside) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz))
            throw new IllegalArgumentException("Invalid sweep coordinates");
        var planes = new ArrayList<Plane>();
        boolean touched = false;
        for (var key : b.columns()) {
            int west = key.x*16, north = key.z*16;
            var clip = new Interval(key);
            if (!clip.clip(x,dx,west,west+16,Face.WEST,Face.EAST)
                    || !clip.clip(z,dz,north,north+16,Face.NORTH,Face.SOUTH)
                    || clip.exit < 0 || clip.enter > limit) continue;
            touched = true;
            planes(planes,0,x,dx,west,west+16,limit);
            planes(planes,1,z,dz,north,north+16,limit);
        }
        if (!b.generated().isEmpty()) b.generated().along(x,z,dx,dz,limit,(cx,cz) -> {
            int west = cx*16, north = cz*16;
            if (b.solidColumnAt(cx,cz)) {
                planes(planes,0,x,dx,west,west,limit);
                planes(planes,0,x,dx,west+16,west+16,limit);
                planes(planes,1,z,dz,north,north,limit);
                planes(planes,1,z,dz,north+16,north+16,limit);
            } else {
                planes(planes,0,x,dx,west,west+16,limit);
                planes(planes,1,z,dz,north,north+16,limit);
            }
        });
        if (!touched && planes.isEmpty() && !b.generated().contains(ZoneBounds.chunk(x),ZoneBounds.chunk(z)))
            return List.of();
        planes(planes,2,y,dy,ZoneBounds.MIN_BOX_Y,ZoneBounds.MAX_BOX_Y,limit);
        planes.sort(Comparator.comparingDouble(Plane::t).thenComparingInt(Plane::axis));
        var result = new ArrayList<Crossing>();
        boolean inside = b.contains(x,y,z);
        for (int i=0; i<planes.size();) {
            var cut = planes.get(i++);
            while (i<planes.size() && planes.get(i).t == cut.t) i++;
            double next = i<planes.size() ? planes.get(i).t : limit;
            boolean after;
            if (cut.t == limit) after = endInside;
            else if (Double.isInfinite(next)) after = dx == 0 && dz == 0 && b.wholeColumnAt(ZoneBounds.chunk(x),ZoneBounds.chunk(z));
            else {
                double t = cut.t + (next-cut.t)*.5;
                after = b.contains(x+dx*t,y+dy*t,z+dz*t);
            }
            if (inside == after) continue;
            Face face = cut.axis == 0 ? (dx > 0 == after ? Face.WEST : Face.EAST)
                : cut.axis == 1 ? (dz > 0 == after ? Face.NORTH : Face.SOUTH) : (dy > 0 == after ? Face.DOWN : Face.UP);
            result.add(new Crossing(cut.t, cut.axis == 0 ? cut.coordinate : x+dx*cut.t,
                cut.axis == 2 ? cut.coordinate : y+dy*cut.t, cut.axis == 1 ? cut.coordinate : z+dz*cut.t, face, after, null, b));
            inside = after;
        }
        return result;
    }

    private static void planes(List<Plane> into,int axis,double start,double delta,int low,int high,double limit) {
        if (delta == 0) return;
        for (int coordinate=low; coordinate<=high; coordinate++) {
            double t = (coordinate-start)/delta;
            if (t >= 0 && t <= limit && Double.isFinite(t)) into.add(new Plane(t == 0 ? 0 : t,axis,coordinate));
        }
    }

    static Interval boxInterval(ZoneBounds bounds, double x, double y, double z, double dx, double dy, double dz, double pad) {
        var interval = new Interval(null);
        return interval.clip(x, dx, bounds.minX - pad, bounds.maxX + pad, Face.WEST, Face.EAST)
            && interval.clip(z, dz, bounds.minZ - pad, bounds.maxZ + pad, Face.NORTH, Face.SOUTH)
            && (bounds.isChunkPart() || interval.clip(y, dy, bounds.minY - pad, bounds.maxY + pad, Face.DOWN, Face.UP))
            ? interval : null;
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
