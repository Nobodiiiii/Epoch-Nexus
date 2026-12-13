package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A single native viewpoint's access to the bound two-instance session. */
public final class ZoneViewChannel {
    private final WorldService service;
    private final String session, instance;

    public ZoneViewChannel(WorldService service, String session, String instance) {
        this.service = Objects.requireNonNull(service);
        if (!session.matches("[A-Za-z0-9_-]{1,80}") || !instance.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("Invalid zone view identity");
        this.session = session;
        this.instance = instance;
    }

    public boolean publish(ZoneFrameWire.Environment environment) throws IOException {
        return publish("zonePostEnvironment", "environment", environment.json());
    }

    public ZoneFrameWire.Environment environmentAfter(long sample) throws IOException {
        JsonElement result = read("zoneReadEnvironment", sample);
        return result.isJsonObject() ? ZoneFrameWire.Environment.read(result.getAsJsonObject()) : null;
    }

    public boolean publishSounds(List<ZoneSoundEvent> sounds) throws IOException {
        JsonArray batch = new JsonArray();
        for (ZoneSoundEvent sound : sounds) batch.add(sound.json());
        JsonObject args = envelope();
        args.add("sounds", batch);
        JsonElement result = service.callZone("zonePostSoundBatch", args, UUID.randomUUID());
        return !result.isJsonNull() && result.getAsBoolean();
    }

    public List<ZoneSoundEvent.Delivery> soundsAfter(long sequence) throws IOException {
        List<ZoneSoundEvent.Delivery> result = new ArrayList<ZoneSoundEvent.Delivery>();
        JsonElement batch = read("zoneReadSoundBatch", sequence);
        if (batch.isJsonArray())
            for (JsonElement item : batch.getAsJsonArray()) result.add(ZoneSoundEvent.Delivery.read(item.getAsJsonObject()));
        return result;
    }

    private boolean publish(String op, String name, JsonObject payload) throws IOException {
        JsonObject args = envelope();
        args.add(name, payload);
        JsonElement result = service.callZone(op, args, UUID.randomUUID());
        return !result.isJsonNull() && result.getAsBoolean();
    }

    private JsonElement read(String op, long sample) throws IOException {
        JsonObject args = envelope();
        args.addProperty("after", sample);
        return service.callZone(op, args, UUID.randomUUID());
    }

    private JsonObject envelope() {
        JsonObject args = new JsonObject();
        args.addProperty("session", session);
        args.addProperty("instance", instance);
        return args;
    }
}
