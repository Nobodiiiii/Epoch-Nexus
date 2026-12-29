package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.Features;

/** Shared bounds for the cross-zone interaction ray and the screen viewport. */
public final class ZoneInteractionRules {
    public static final double MAX_REACH = 6;
    private static final double EPSILON = 1e-5;

    /** The owner checks the actual native hit again, including entities in front of a support. */
    public static boolean enabled(boolean attack, boolean entity, boolean inSpace) {
        if (inSpace && !Features.SPACE_INTERACTION) return false;
        if (entity) return attack ? Features.ENTITY_ATTACK : Features.ENTITY_RIGHT_CLICK;
        return attack ? Features.BLOCK_MINE : Features.BLOCK_USE;
    }

    /** The presence directory identifies roamers only. On an ordinary ray
     * the closest hit can still be an entity in its own territory. */
    public static boolean canAim(boolean attack, boolean roaming, boolean inSpace, boolean repeatDig) {
        if (roaming) return enabled(attack, true, false);
        return enabled(attack, false, inSpace)
            || !inSpace && !repeatDig && enabled(attack, true, false);
    }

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
        return reach > 0 && distance >= 0 && distance <= reach && reach <= MAX_REACH && distance + EPSILON < localHit;
    }

    /** Use the nearest point of the current native hitbox, including large moving actors. */
    public static boolean inReach(double x, double y, double z, double reach,
                                  double x0, double y0, double z0, double x1, double y1, double z1) {
        double dx = x - Math.max(x0, Math.min(x1, x));
        double dy = y - Math.max(y0, Math.min(y1, y));
        double dz = z - Math.max(z0, Math.min(z1, z));
        return reach > 0 && reach <= MAX_REACH && dx*dx + dy*dy + dz*dz <= (reach+.001)*(reach+.001);
    }

    public static boolean placeOnPeer(boolean ownsClicked, boolean ownsDestination, boolean adjacent) {
        return ownsClicked && !ownsDestination && adjacent;
    }

    public static boolean placementItem(boolean sealed, boolean remoteSelected, boolean nativeBlockItem) {
        return sealed || remoteSelected && nativeBlockItem;
    }

    public static boolean clearOfBox(ZoneBounds bounds, double x1, double y1, double z1, double x2, double y2, double z2) {
        if (bounds.empty()) return true;
        if (!bounds.generated().isEmpty()) {
            if (x2 <= x1 || y2 <= y1 || z2 <= z1) return true;
            int west = (int)Math.floor(x1), east = (int)Math.ceil(x2)-1;
            int north = (int)Math.floor(z1), south = (int)Math.ceil(z2)-1;
            var generated = bounds.generated();
            if (bounds.cells().isEmpty() || y1 < generated.minY() || y2 > generated.maxY()) {
                if (generated.intersects(west>>4,north>>4,(east>>4)+1,(south>>4)+1)) return false;
            } else if (generated.intersects(west>>4,north>>4,(east>>4)+1,(south>>4)+1,
                    (cx,cz) -> bounds.solidColumnAt(cx,cz) || bounds.spatial().inColumn(true,cx,cz,
                        west,(int)Math.floor(y1),north,east,(int)Math.ceil(y2)-1,south))) return false;
            if (bounds.cells().isEmpty()) return clearOfBox(bounds.manual(),x1,y1,z1,x2,y2,z2);
        }
        if (!bounds.cells().isEmpty()) {
            if (x2 <= x1 || y2 <= y1 || z2 <= z1) return true;
            // Whole columns remain unbounded above and below their native storage.
            for (var b : bounds.terrain().parts()) if (b.isChunkPart() && (y1 < b.minY || y2 > b.maxY)
                    && x2 > b.minX && x1 < b.maxX && z2 > b.minZ && z1 < b.maxZ) return false;
            if (x2 <= bounds.minX || y2 <= bounds.minY || z2 <= bounds.minZ
                    || x1 >= bounds.maxX || y1 >= bounds.maxY || z1 >= bounds.maxZ) return true;
            int low = (int)Math.floor(Math.max(y1,bounds.minY)), high = (int)Math.ceil(Math.min(y2,bounds.maxY))-1;
            int west = (int)Math.floor(x1), east = (int)Math.ceil(x2)-1;
            int north = (int)Math.floor(z1), south = (int)Math.ceil(z2)-1;
            for (var c : bounds.columns()) if (bounds.spatial().inColumn(true,c.x,c.z,west,low,north,east,high,south))
                return false;
            return true;
        }
        if (bounds.parts().size() > 1) {
            for (var b : bounds.parts()) if (!clearOfBox(b, x1, y1, z1, x2, y2, z2)) return false;
            return true;
        }
        return x2 <= bounds.minX || x1 >= bounds.maxX || z2 <= bounds.minZ || z1 >= bounds.maxZ
            || !bounds.isChunkPart() && (y2 <= bounds.minY || y1 >= bounds.maxY);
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
