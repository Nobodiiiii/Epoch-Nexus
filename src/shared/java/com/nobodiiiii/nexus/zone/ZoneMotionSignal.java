package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A native crossing, an explicit in-place handoff, or first input under a new grant. */
public final class ZoneMotionSignal {
    public enum Kind { CROSS, INPUT_ACK, MANUAL }

    public static final class Point {
        public final double x, y, z;

        public Point(double x, double y, double z) {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000)
                throw new IllegalArgumentException("Invalid native player position");
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public JsonObject json() {
            JsonObject out = new JsonObject();
            out.addProperty("x", x);
            out.addProperty("y", y);
            out.addProperty("z", z);
            return out;
        }

        public static Point read(JsonObject data) {
            return new Point(data.get("x").getAsDouble(), data.get("y").getAsDouble(), data.get("z").getAsDouble());
        }
    }

    public final Kind kind;
    public final UUID crossing, player;
    public final String scope;
    public final long epoch, input, qpc;
    public final Point from, through, landing, remainder;
    public final boolean openInventory;

    private ZoneMotionSignal(Kind kind, UUID crossing, UUID player, String scope, long epoch, long input,
                             Point from, Point through, Point landing, Point remainder) {
        this(kind, crossing, player, scope, epoch, input, from, through, landing, remainder, -1, false);
    }

    private ZoneMotionSignal(Kind kind, UUID crossing, UUID player, String scope, long epoch, long input,
                             Point from, Point through, Point landing, Point remainder, long qpc, boolean openInventory) {
        if (epoch < 1 || input < 0 || qpc < -1) throw new IllegalArgumentException("Invalid native motion sequence");
        this.kind = Objects.requireNonNull(kind);
        this.crossing = Objects.requireNonNull(crossing);
        this.player = Objects.requireNonNull(player);
        this.scope = ZoneProtocol.requireScope(scope);
        this.epoch = epoch;
        this.input = input;
        this.qpc = qpc;
        this.from = from;
        this.through = through;
        this.landing = landing;
        this.remainder = remainder;
        this.openInventory = kind == Kind.MANUAL && openInventory;
    }

    public static ZoneMotionSignal sweep(UUID crossing, UUID player, String scope, long epoch, long input,
                                         ZoneBounds bounds, Point from, Point through) {
        return bounds.playerSweep(crossing, player, scope, epoch, input, from, through);
    }

    static ZoneMotionSignal sweepColumns(UUID crossing, UUID player, String scope, long epoch, long input,
                                         ZoneBounds bounds, Point from, Point through) {
        boolean main = ZoneProtocol.MAIN.equals(scope);
        if (bounds.owns(from.x, from.z) == main) return null;
        List<ZoneCrossingSweep.Crossing> cuts = ZoneCrossingSweep.crossings(bounds, from.x, from.z, through.x, through.z);
        if (cuts.isEmpty() || cuts.get(0).entering != main) return null;
        Point landing = through;
        Point remainder = null;
        if (cuts.size() > 1) {
            ZoneCrossingSweep.Crossing first = cuts.get(0);
            // Take the first representable point on the admitted side, keeping the rest of the segment.
            double x, z;
            if (first.entering) {
                x = inside(first.x, first.column.x);
                z = inside(first.z, first.column.z);
            } else {
                x = after(first.x, through.x - from.x);
                z = after(first.z, through.z - from.z);
            }
            double y = from.y + (through.y - from.y) * first.time;
            landing = new Point(x, y, z);
            remainder = through;
        }
        return new ZoneMotionSignal(Kind.CROSS, crossing, player, scope, epoch, input, from, through, landing, remainder);
    }

    static ZoneMotionSignal sweepBox(UUID crossing, UUID player, String scope, long epoch, long input,
                                     ZoneBounds bounds, Point from, Point through) {
        boolean main = ZoneProtocol.MAIN.equals(scope);
        if (bounds.contains(from.x, from.y, from.z) == main) return null;
        var cuts = ZoneCrossingSweep.boxCrossings(bounds, from.x, from.y, from.z, through.x, through.y, through.z);
        if (cuts.isEmpty() || cuts.get(0).entering != main) return null;
        if (cuts.size() == 1)
            return new ZoneMotionSignal(Kind.CROSS, crossing, player, scope, epoch, input, from, through, through, null);

        // Admit just the first transition. Later cuts can belong to a different part.
        var first = cuts.get(0);
        Point landing;
        if (first.entering) {
            var part = first.part;
            double y = part.isChunkPart() ? first.y : Math.max(part.minY, Math.min(first.y, Math.nextDown((double) part.maxY)));
            landing = new Point(part.interiorX(first.x), y, part.interiorZ(first.z));
        } else {
            double y = first.part.isChunkPart() ? first.y : after(first.y, through.y - from.y);
            landing = new Point(after(first.x, through.x - from.x), y, after(first.z, through.z - from.z));
        }
        return new ZoneMotionSignal(Kind.CROSS, crossing, player, scope, epoch, input, from, through, landing, through);
    }

    private static double inside(double point, int column) {
        return Math.max(column * 16.0, Math.min(point, Math.nextDown((double) column + 1) * 16));
    }

    private static double after(double point, double direction) {
        return direction == 0 ? point : Math.nextAfter(point / 16,
            Math.copySign(Double.POSITIVE_INFINITY, direction)) * 16;
    }

    public boolean inPlace() { return kind == Kind.MANUAL; }

    public static ZoneMotionSignal manual(UUID crossing, UUID player, String scope, long epoch, long input, Point foot,
                                          boolean openInventory) {
        return new ZoneMotionSignal(Kind.MANUAL, crossing, player, scope, epoch, input,
            Objects.requireNonNull(foot), null, foot, null, -1, openInventory);
    }

    public static ZoneMotionSignal acknowledge(UUID crossing, UUID player, String scope, long epoch, long input) {
        return new ZoneMotionSignal(Kind.INPUT_ACK, crossing, player, scope, epoch, input, null, null, null, null);
    }

    public boolean newerThan(long previousEpoch, long previousInput) {
        return epoch > previousEpoch || epoch == previousEpoch && input > previousInput;
    }

    public ZoneMotionSignal atQpc(long qpc) {
        return new ZoneMotionSignal(kind, crossing, player, scope, epoch, input, from, through, landing, remainder, qpc, openInventory);
    }

    public static boolean relayed(String op) { return "zonePostMotion".equals(op) || "zoneMotionAfter".equals(op); }

    public JsonObject json() {
        JsonObject out = new JsonObject();
        out.addProperty("kind", kind.name());
        out.addProperty("crossing", crossing.toString());
        out.addProperty("player", player.toString());
        out.addProperty("scope", scope);
        out.addProperty("epoch", epoch);
        out.addProperty("input", input);
        if (qpc >= 0) out.addProperty("qpc", qpc);
        if (inPlace()) {
            out.add("foot", from.json());
            if (openInventory) out.addProperty("openInventory", true);
        }
        if (kind == Kind.CROSS) {
            out.add("from", from.json());
            out.add("through", through.json());
            out.add("landing", landing.json());
            if (remainder != null) out.add("remainder", remainder.json());
        }
        return out;
    }

    public static ZoneMotionSignal read(JsonObject data) {
        Kind kind = Kind.valueOf(data.get("kind").getAsString());
        UUID id = UUID.fromString(data.get("crossing").getAsString());
        UUID player = UUID.fromString(data.get("player").getAsString());
        String scope = data.get("scope").getAsString();
        long epoch = data.get("epoch").getAsLong(), input = data.get("input").getAsLong();
        long qpc = data.has("qpc") ? data.get("qpc").getAsLong() : -1;
        if (kind == Kind.INPUT_ACK) return acknowledge(id, player, scope, epoch, input).atQpc(qpc);
        if (kind == Kind.MANUAL) return manual(id, player, scope, epoch, input, Point.read(data.getAsJsonObject("foot")),
            data.has("openInventory") && data.get("openInventory").getAsBoolean()).atQpc(qpc);
        return new ZoneMotionSignal(kind, id, player, scope, epoch, input,
            Point.read(data.getAsJsonObject("from")), Point.read(data.getAsJsonObject("through")),
            Point.read(data.getAsJsonObject("landing")), data.has("remainder") ? Point.read(data.getAsJsonObject("remainder")) : null, qpc, false);
    }
}
