package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import com.nobodiiiii.nexus.zone.ZoneUse.Ray;

import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongPredicate;

/** Per-loan coordinates. A null id is the identity frame. Only the spatial
 * host converts a ray. The player's authority always uses physical feet. */
final class ZoneInteractionFrame {
    final UUID id;
    final boolean physical;
    final Long cell;
    boolean reserving;
    Ray pose;
    Point physicalOrigin;

    ZoneInteractionFrame(UUID id, boolean physical, Long cell) {
        this.id = id;
        this.physical = physical;
        this.cell = cell;
    }

    static ZoneInteractionFrame world() { return new ZoneInteractionFrame(null,false,null); }

    // A projection can mark the first foreign cell before its preview arrives.
    // It supplies neither a support nor an obstruction. Complete the original
    // pick on the server, without changing any already confirmed cursor hit.
    static <T> T resolveProjection(Object player,Object level,Ray ray,LongPredicate owns,
                                   T local,Function<SpaceMotion.Hit,T> remote) {
        var hit=ZoneWorld.clipSpace(player,level,false,ray.eye(),ray.end(),false,true,null);
        if (hit==null) return null;
        var p=hit.physical();
        if (!hit.block() || !ZoneInteractionRules.admits(ray.eye().distance(new Point(p.x(),p.y(),p.z())),
                ray.blockReach(),ray.blocker())) return local;
        // A moving support requires its own verified pose and binding.
        return hit.space()==null && !owns.test(hit.cell()) ? remote.apply(hit) : null;
    }

    static ZoneInteractionFrame read(JsonObject data) {
        if (data == null) return world();
        if (!data.has("plotId")) {
            if (data.has("plotCell") || data.has("physicalPlot"))
                throw new IllegalArgumentException("Missing interaction space");
            return world();
        }
        boolean physical = data.has("physicalPlot");
        Long cell = data.has("plotCell") ? data.get("plotCell").getAsLong() : null;
        if (physical && cell == null) throw new IllegalArgumentException("Missing physical hit cell");
        return new ZoneInteractionFrame(UUID.fromString(data.get("plotId").getAsString()),physical,cell);
    }

    boolean moving() { return id != null; }
    boolean localRay() { return moving() && !physical; }

    void write(JsonObject data, Point feet) {
        if (!moving()) return;
        data.addProperty("plotId", id.toString());
        data.addProperty("blockOnly", true);
        if (physical) data.addProperty("physicalPlot", true);
        if (cell != null) data.addProperty("plotCell", cell);
        writeOrigin(data, feet);
    }

    static void writeOrigin(JsonObject data, Point feet) {
        data.addProperty("px", feet.x());
        data.addProperty("py", feet.y());
        data.addProperty("pz", feet.z());
    }

    Point origin(JsonObject data, Ray ray) {
        return localRay() ? Point.read(data, "p") : ray.origin();
    }

    Point feet(Ray local) { return moving() ? physicalOrigin : local.origin(); }

    static boolean remoteOrigin(com.nobodiiiii.nexus.zone.ZoneBounds bounds,Point feet,boolean guest) {
        // Box player authority can be retained across the boundary, including during a loan.
        return bounds.isBlockBox() || bounds.owns(feet.x(),feet.z())!=guest;
    }

    JsonObject heartbeat(Ray ray,long epoch,Point physicalFeet) {
        var data=ray.hold(epoch);
        if (localRay()) writeOrigin(data,physicalFeet);
        return data;
    }

    /** Keep the eye on the clipped ray while the native actor stands upright. */
    static Ray upright(Point eye, Point look, double height, double blocks, double entities, double blocker) {
        float yaw = (float)Math.toDegrees(Math.atan2(-look.x(), look.z()));
        float pitch = (float)Math.toDegrees(Math.atan2(-look.y(), Math.hypot(look.x(), look.z())));
        return new Ray(new Point(eye.x(), eye.y() - height, eye.z()), eye, look, yaw, pitch, blocks, entities, blocker);
    }
}
