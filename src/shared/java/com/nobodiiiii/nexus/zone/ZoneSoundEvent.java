package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;

import java.util.Objects;
import java.util.UUID;

/** Spatial one-shot audio, tied to the player grant at its point of origin. */
public final class ZoneSoundEvent {
    public static final int BATCH_LIMIT = 16;
    public enum Category { RECORDS, WEATHER, BLOCKS, HOSTILE, NEUTRAL, PLAYERS, AMBIENT, VOICE }

    public final UUID id;
    public final String event;
    public final Category category;
    public final long playerEpoch;
    public final double x, y, z;
    public final float volume, pitch;
    public final boolean linearAttenuation;

    public ZoneSoundEvent(UUID id, String event, Category category, long playerEpoch, double x, double y, double z,
                          float volume, float pitch, boolean linearAttenuation) {
        if (event.length() > 256 || !event.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || playerEpoch < 1
            || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000
            || Math.abs(y) > 4096 || !Float.isFinite(volume) || volume < 0 || volume > 64 || !Float.isFinite(pitch) || pitch <= 0 || pitch > 8)
            throw new IllegalArgumentException("Invalid zone sound event");
        this.id = Objects.requireNonNull(id);
        this.event = event;
        this.category = Objects.requireNonNull(category);
        this.playerEpoch = playerEpoch;
        this.x = x;
        this.y = y;
        this.z = z;
        this.volume = volume;
        this.pitch = pitch;
        this.linearAttenuation = linearAttenuation;
    }

    public JsonObject json() {
        JsonObject data = new JsonObject();
        data.addProperty("id", id.toString());
        data.addProperty("event", event);
        data.addProperty("category", category.name());
        data.addProperty("epoch", playerEpoch);
        data.addProperty("x", x);
        data.addProperty("y", y);
        data.addProperty("z", z);
        data.addProperty("volume", volume);
        data.addProperty("pitch", pitch);
        data.addProperty("linear", linearAttenuation);
        return data;
    }

    public static ZoneSoundEvent read(JsonObject data) {
        return new ZoneSoundEvent(UUID.fromString(data.get("id").getAsString()), data.get("event").getAsString(),
            Category.valueOf(data.get("category").getAsString()), data.get("epoch").getAsLong(), data.get("x").getAsDouble(),
            data.get("y").getAsDouble(), data.get("z").getAsDouble(), data.get("volume").getAsFloat(), data.get("pitch").getAsFloat(),
            data.get("linear").getAsBoolean());
    }

    public static final class Delivery {
        public final long sequence;
        public final ZoneSoundEvent sound;

        public Delivery(long sequence, ZoneSoundEvent sound) {
            if (sequence < 1) throw new IllegalArgumentException("Invalid zone sound sequence");
            this.sequence = sequence;
            this.sound = Objects.requireNonNull(sound);
        }

        public JsonObject json() {
            JsonObject data = new JsonObject();
            data.addProperty("sequence", sequence);
            data.add("sound", sound.json());
            return data;
        }

        public static Delivery read(JsonObject data) {
            return new Delivery(data.get("sequence").getAsLong(), ZoneSoundEvent.read(data.getAsJsonObject("sound")));
        }
    }
}
