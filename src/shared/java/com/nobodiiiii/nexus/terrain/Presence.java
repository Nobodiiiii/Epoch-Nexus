package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import java.util.*;

/** Broad-phase hint for visibility, aim and moving spaces. Never a solid collider or a spawned entity. */
public record Presence(int actor, double x0, double y0, double z0, double x1, double y1, double z1, boolean pickable) {
    public static final int SPACE=Integer.MIN_VALUE;
    public Presence(int actor,double x0,double y0,double z0,double x1,double y1,double z1) {
        this(actor,x0,y0,z0,x1,y1,z1,true);
    }
    public Presence {
        if (!(x0 >= -30001000 && x1 <= 30001000 && z0 >= -30001000 && z1 <= 30001000 &&
            y0 >= -30001000 && y1 <= 30001000 && x0 <= x1 && y0 <= y1 && z0 <= z1
            && x1-x0 <= 1024 && y1-y0 <= 1024 && z1-z0 <= 1024))
            throw new IllegalArgumentException("Invalid roaming bounds");
    }

    /** Project at most one envelope per occupied section per frame for ordinary herds.
     * Individual bodies remain separate for aiming. Large actors keep their own envelope. */
    public static List<Presence> group(List<Presence> bodies) {
        if (bodies.size() <= 16) return bodies;
        var groups = new LinkedHashMap<Section,Presence>();
        var result = new ArrayList<Presence>();
        for (var b : bodies) {
            if (b.x1-b.x0 > 16 || b.y1-b.y0 > 16 || b.z1-b.z0 > 16) result.add(b);
            else groups.merge(new Section((int)Math.floor(b.x0/16),(int)Math.floor(b.y0/16),(int)Math.floor(b.z0/16)),b,
                (a,c) -> new Presence(0, Math.min(a.x0,c.x0),Math.min(a.y0,c.y0),Math.min(a.z0,c.z0),
                    Math.max(a.x1,c.x1),Math.max(a.y1,c.y1),Math.max(a.z1,c.z1)));
        }
        result.addAll(groups.values());
        return List.copyOf(result);
    }

    public static Integer aim(List<Presence> bodies, Point eye, Point direction, double distance) {
        if (!(distance > 0)) return null;
        Integer nearest = null;
        for (var body : bodies) {
            if (!body.pickable) continue;
            double hit = body.hit(eye,direction,distance);
            if (Double.isFinite(hit) && hit <= distance) {
                nearest = body.actor;
                distance = hit;
            }
        }
        return nearest;
    }

    public boolean intersects(Point from,Point to) {
        return Double.isFinite(hit(from,new Point(to.x()-from.x(),to.y()-from.y(),to.z()-from.z()),1));
    }

    private double hit(Point eye, Point direction, double distance) {
        double from = 0, to = distance;
        for (int i = 0; i < 3; i++) {
            double pos = i == 0 ? eye.x() : i == 1 ? eye.y() : eye.z();
            double d = i == 0 ? direction.x() : i == 1 ? direction.y() : direction.z();
            double low = (i == 0 ? x0 : i == 1 ? y0 : z0) - .125;
            double high = (i == 0 ? x1 : i == 1 ? y1 : z1) + .125;
            if (Math.abs(d) < 1e-9) {
                if (pos < low || pos > high) return Double.POSITIVE_INFINITY;
            } else {
                double a = (low - pos) / d, b = (high - pos) / d;
                from = Math.max(from, Math.min(a,b));
                to = Math.min(to, Math.max(a,b));
                if (from > to) return Double.POSITIVE_INFINITY;
            }
        }
        return from;
    }
}
