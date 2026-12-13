package com.nobodiiiii.nexus.zone;

/** Shared bounds for the cross-zone interaction ray and the screen viewport. */
public final class ZoneInteractionRules {
    public static final double MAX_REACH = 6;
    private static final double EPSILON = 1e-5;

    public static boolean reachesPeer(ZoneBounds bounds, double x, double z, double dx, double dz,
                                      double reach, double localHit) {
        double limit = Math.min(reach, localHit - EPSILON);
        if (!(limit > 0 && limit <= MAX_REACH)) return false;
        return !ZoneCrossingSweep.crossings(bounds, x, z, x + dx * limit, z + dz * limit).isEmpty();
    }

    public static boolean reachesPeer(ZoneBounds bounds, double x, double y, double z, double dx, double dy, double dz,
                                      double reach, double localHit) {
        return reachesPeer(bounds, bounds.contains(x, y, z), x, y, z, dx, dy, dz, reach, localHit);
    }

    /** The player's owner can differ from the eye's side when looking over a horizontal boundary. */
    public static boolean reachesPeer(ZoneBounds bounds, boolean special, double x, double y, double z,
                                      double dx, double dy, double dz, double reach, double localHit) {
        if (!bounds.isBlockBox()) return reachesPeer(bounds, x, z, dx, dz, reach, localHit);
        double limit = Math.min(reach, localHit - EPSILON);
        double directionLength = Math.hypot(Math.hypot(dx, dy), dz);
        if (!(limit > 0 && limit <= MAX_REACH && directionLength > 0) || !Double.isFinite(directionLength)) return false;
        var cuts = ZoneCrossingSweep.boxCrossings(bounds, x, y, z,
            x + dx / directionLength * limit, y + dy / directionLength * limit, z + dz / directionLength * limit);
        boolean firstInside = !cuts.isEmpty() && cuts.get(0).time == 0 ? cuts.get(0).entering : bounds.contains(x, y, z);
        if (firstInside != special) return true;
        for (var cut : cuts) if (cut.time > 0 && cut.entering != special) return true;
        return false;
    }

    public static boolean admits(double distance, double reach, double localHit) {
        return distance >= 0 && distance <= reach && reach <= MAX_REACH && distance + EPSILON < localHit;
    }

    public static boolean placeOnPeer(boolean ownsClicked, boolean ownsDestination, boolean adjacent) {
        return ownsClicked && !ownsDestination && adjacent;
    }

    public static boolean clearOfBox(ZoneBounds bounds, double x1, double y1, double z1, double x2, double y2, double z2) {
        if (bounds.parts().size() > 1) {
            for (var b : bounds.parts()) if (!clearOfBox(b, x1, y1, z1, x2, y2, z2)) return false;
            return true;
        }
        return x2 <= bounds.minX || x1 >= bounds.maxX || y2 <= bounds.minY || y1 >= bounds.maxY || z2 <= bounds.minZ || z1 >= bounds.maxZ;
    }

    public static double normalize(double coordinate, int extent) {
        if (!Double.isFinite(coordinate) || extent <= 0) throw new IllegalArgumentException("Invalid screen coordinate");
        return Math.max(0, Math.min(1, coordinate / extent));
    }

    public static double scale(double coordinate, int extent) {
        if (!(coordinate >= 0 && coordinate <= 1) || extent <= 0) throw new IllegalArgumentException("Invalid screen coordinate");
        return Math.min(Math.nextDown((double) extent), coordinate * extent);
    }

    private ZoneInteractionRules() {}
}
