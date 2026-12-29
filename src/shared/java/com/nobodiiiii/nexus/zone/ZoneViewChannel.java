package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldService;

import java.io.IOException;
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

    public boolean publish(ZoneEnvironmentWire.Environment environment) throws IOException {
        return publish("zonePostEnvironment", "environment", environment.json());
    }

    public ZoneEnvironmentWire.Environment environmentAfter(long sample) throws IOException {
        JsonElement result = read("zoneReadEnvironment", sample);
        return result.isJsonObject() ? ZoneEnvironmentWire.Environment.read(result.getAsJsonObject()) : null;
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
