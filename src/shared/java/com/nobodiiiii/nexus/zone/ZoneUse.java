package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

/** Only an input edge, a bounded pick ray and optional placement intent cross the process boundary. */
public final class ZoneUse {
    private ZoneUse() {}

    public record Point(double x, double y, double z) {
        public Point {
            if (!Double.isFinite(x*x + y*y + z*z)) throw new IllegalArgumentException("Invalid interaction vector");
        }
        public double distance(Point p) {
            double a = x-p.x, b = y-p.y, c = z-p.z;
            return Math.sqrt(a*a + b*b + c*c);
        }
        public Point along(Point look, double distance) {
            return new Point(x + look.x * distance, y + look.y * distance, z + look.z * distance);
        }
        public static Point read(JsonObject value, String prefix) {
            return new Point(value.get(prefix + "x").getAsDouble(), value.get(prefix + "y").getAsDouble(),
                value.get(prefix + "z").getAsDouble());
        }
    }

    public enum Face {
        DOWN(0,-1,0), UP(0,1,0), NORTH(0,0,-1), SOUTH(0,0,1), WEST(-1,0,0), EAST(1,0,0);
        final int x, y, z;
        Face(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
        public long offset(long from) {
            return ZoneCells.pack(ZoneCells.x(from) + x, ZoneCells.y(from) + y, ZoneCells.z(from) + z);
        }
    }

    /** The click is authoritative. The native item chooses its write positions during use. */
    public record Placement(long support, Face face, boolean offhand, Point hit,
                            long revision, int supportFlags) {
        public Placement {
            ZoneCells.pack(ZoneCells.x(support), ZoneCells.y(support), ZoneCells.z(support));
            if (face == null || Math.abs(ZoneCells.x(support) + .5 - hit.x) > .501
                || Math.abs(ZoneCells.y(support) + .5 - hit.y) > .501 || Math.abs(ZoneCells.z(support) + .5 - hit.z) > .501
                || revision < 0 || (supportFlags & ~511) != 0)
                throw new IllegalArgumentException("Invalid native placement intent");
        }
        public JsonObject json() {
            return AtomicFiles.objectOf("support", support, "face", face.name(),
                "hand", offhand ? "OFF_HAND" : "MAIN_HAND", "hx", hit.x, "hy", hit.y, "hz", hit.z,
                "revision", revision, "supportFlags", supportFlags);
        }
        public static Placement read(JsonObject data) {
            String hand = data.get("hand").getAsString();
            if (!"OFF_HAND".equals(hand) && !"MAIN_HAND".equals(hand)) throw new IllegalArgumentException("Invalid hand");
            return new Placement(data.get("support").getAsLong(),
                Face.valueOf(data.get("face").getAsString()), "OFF_HAND".equals(hand), Point.read(data, "h"),
                data.get("revision").getAsLong(), data.get("supportFlags").getAsInt());
        }
    }

    /** A block dispatch starts at firstHand. Item dispatch starts AFTER the
     * support's native hook. Projection flags describe material, never routing. */
    public enum Start { BLOCK, ITEM, AIR, RETURN_ITEM }
    public enum Route { NATIVE, CAPTURE, OWNER }
    public record Plan(Start start, Placement target, Route main, Route off) {
        public Plan {
            if (start != Start.BLOCK && target == null || target != null
                    && (start == Start.BLOCK) != (target.supportFlags() == 0))
                throw new IllegalArgumentException("Invalid use plan");
        }
        public static Plan block(Placement target, Route main, Route off) {
            return new Plan(Start.BLOCK,target,main,off);
        }
        public static Plan item(Placement target, Start start) {
            return new Plan(start,target,Route.NATIVE,Route.NATIVE);
        }
        public boolean block() { return start==Start.BLOCK; }
        public boolean offhand() { return target!=null && target.offhand(); }
        public Route route(boolean offhand) { return offhand ? off : main; }
        public JsonObject request(Ray ray,long epoch,int mode,ZonePlayGate.Edge edge,boolean attack,boolean secondary) {
            var data=ray.request(epoch,mode,edge,attack,secondary,target);
            data.addProperty("start",start.name());
            data.addProperty("mainRoute",main.name());
            data.addProperty("offRoute",off.name());
            return data;
        }
        public static Plan read(JsonObject data) {
            return new Plan(Start.valueOf(data.get("start").getAsString()),
                data.has("placement") ? Placement.read(data.getAsJsonObject("placement")) : null,
                Route.valueOf(data.get("mainRoute").getAsString()),Route.valueOf(data.get("offRoute").getAsString()));
        }
    }

    /** The cursor can see a remote block without the owner's entities. Both
     * native picks already enforce the local obstruction and the owner's shapes.
     * A repeat or continuation cannot acquire a new target. */
    public static boolean entityBeforeSupport(JsonObject request, double distance, double reach, double supportDistance) {
        return !request.has("blockOnly") && !request.has("expected") && !request.has("roamingId")
            && ZoneInteractionRules.admits(distance,reach,supportDistance);
    }

    /** Bound to the same atomic receipt as the inventory. The hit may have
     * changed since the initial press, so never reconstruct it from the offer. */
    public enum Stage { USE_ON, AIR, NEXT_HAND }
    public record Resume(Stage stage, Placement hit) {
        public Resume {
            if (stage==Stage.NEXT_HAND && hit.offhand()) throw new IllegalArgumentException("No further hand");
        }
        public JsonObject json() {
            var data=hit.json();
            data.addProperty("stage",stage.name());
            return data;
        }
        public static Resume read(JsonObject data) {
            return new Resume(Stage.valueOf(data.get("stage").getAsString()),Placement.read(data));
        }
    }

    public record Ray(Point origin, Point eye, Point look, float yaw, float pitch, double blockReach,
                      double entityReach, double blocker) {
        public Ray {
            if (origin.distance(eye) > 3 || look.distance(direction(yaw, pitch)) > .001
                || !(blockReach >= 0 && blockReach <= ZoneInteractionRules.MAX_REACH)
                || !(entityReach >= 0 && entityReach <= ZoneInteractionRules.MAX_REACH)
                || !(blockReach > 0 || entityReach > 0) || !(blocker >= 0 && blocker <= 7))
                throw new IllegalArgumentException("Invalid zone interaction ray");
        }
        public boolean sameReach(Ray other) {
            return blockReach==other.blockReach && entityReach==other.entityReach;
        }
        public double limit() { return Math.max(blockReach, entityReach); }
        public Point end() { return eye.along(look, limit()); }
        /** Reject a stale cursor before consulting placement state. The owner
         * still resolves the exact shape, face and nearest obstruction. */
        public boolean reachesCell(int x,int y,int z) {
            return ZoneInteractionRules.inReach(eye.x,eye.y,eye.z,blockReach,x,y,z,x+1d,y+1d,z+1d);
        }
        public boolean reaches(ZoneBounds shape, boolean special) {
            return ZoneInteractionRules.reachesPeer(shape, special, eye.x, eye.y, eye.z, look.x, look.y, look.z, limit(), blocker);
        }
        public boolean aimsAt(Point hit) {
            double distance = eye.distance(hit);
            return blockReach > 0 && distance <= blockReach && distance <= blocker + .001 &&
                (hit.x-eye.x)*look.x + (hit.y-eye.y)*look.y + (hit.z-eye.z)*look.z >= distance - .001;
        }
        public static Ray read(JsonObject data) {
            return new Ray(Point.read(data, ""), Point.read(data, "e"), Point.read(data, "d"), data.get("yaw").getAsFloat(),
                data.get("pitch").getAsFloat(), data.get("blockReach").getAsDouble(), data.get("entityReach").getAsDouble(),
                data.get("blocker").getAsDouble());
        }
        public JsonObject hold(long epoch) {
            return AtomicFiles.objectOf("kind","hold","epoch",epoch,"down",true,
                "blockReach",blockReach,"entityReach",entityReach,"blocker",blocker,"yaw",yaw,"pitch",pitch,
                "ex",eye.x,"ey",eye.y,"ez",eye.z,"dx",look.x,"dy",look.y,"dz",look.z,
                "x",origin.x,"y",origin.y,"z",origin.z);
        }
        public JsonObject request(long epoch, int mode, ZonePlayGate.Edge edge, boolean attack, boolean secondary, Placement placement) {
            var data = hold(epoch);
            data.remove("down");
            data.addProperty("kind","use");
            data.addProperty("attack",attack);
            data.addProperty("mode",mode);
            data.addProperty("generation",edge.generation());
            data.addProperty("edge",edge.sequence());
            data.addProperty("secondary",secondary);
            if (placement != null) data.add("placement", placement.json());
            return data;
        }
    }

    public static Point direction(float yaw, float pitch) {
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90)
            throw new IllegalArgumentException("Invalid interaction aim");
        double a = Math.toRadians(yaw), p = Math.toRadians(pitch);
        return new Point(-Math.sin(a)*Math.cos(p), -Math.sin(p), Math.cos(a)*Math.cos(p));
    }

    public static ZonePlayGate.Edge edge(JsonObject data) {
        return new ZonePlayGate.Edge(data.get("generation").getAsLong(), data.get("edge").getAsLong());
    }

    public static JsonObject inventory(long epoch, int mode, ZonePlayGate.Edge edge) {
        return AtomicFiles.objectOf("kind", "inventory", "mode", mode, "epoch", epoch,
            "generation", edge.generation(), "edge", edge.sequence());
    }
}
