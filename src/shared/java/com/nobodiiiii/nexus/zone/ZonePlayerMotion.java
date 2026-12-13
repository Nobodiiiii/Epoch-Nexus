package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;

/** Motion captured with an accepted native movement sample. Values use blocks per tick. */
public final class ZonePlayerMotion {
    public static final int SPRINTING = 1, SHIFT = 2, SWIMMING = 4, FALL_FLYING = 8, FLYING = 16, ON_GROUND = 32;
    public final double vx, vy, vz;
    public final float fall;
    public final String pose;
    public final int flags;

    public ZonePlayerMotion(double vx, double vy, double vz, float fall, String pose, int flags) {
        if (!Double.isFinite(vx) || !Double.isFinite(vy) || !Double.isFinite(vz)
            || !Float.isFinite(fall) || fall < 0 || (flags & ~63) != 0)
            throw new IllegalArgumentException("时区玩家速度或姿态无效");
        this.vx = vx;
        this.vy = vy;
        this.vz = vz;
        this.fall = fall;
        this.pose = pose;
        this.flags = flags;
    }

    public boolean has(int flag) { return (flags & flag) != 0; }

    public void write(JsonObject snapshot) {
        snapshot.addProperty("vx", vx);
        snapshot.addProperty("vy", vy);
        snapshot.addProperty("vz", vz);
        snapshot.addProperty("fall", fall);
        snapshot.addProperty("pose", pose);
        snapshot.addProperty("movementFlags", flags);
    }

    public static ZonePlayerMotion read(JsonObject snapshot, boolean flying) {
        String pose = snapshot.get("pose").getAsString();
        int flags = snapshot.has("movementFlags") ? snapshot.get("movementFlags").getAsInt()
            : (flying ? FLYING : 0)
                | ("CROUCHING".equals(pose) ? SHIFT : 0) | ("SWIMMING".equals(pose) ? SWIMMING : 0);
        return new ZonePlayerMotion(snapshot.get("vx").getAsDouble(), snapshot.get("vy").getAsDouble(),
            snapshot.get("vz").getAsDouble(), snapshot.get("fall").getAsFloat(), pose, flags);
    }

    public ZonePlayerMotion withVelocity(double vx, double vy, double vz) {
        return new ZonePlayerMotion(vx, vy, vz, fall, pose, flags);
    }
}
