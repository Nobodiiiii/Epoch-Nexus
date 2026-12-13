package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldService;

import java.io.IOException;
import java.util.UUID;

/** Commands sent by an integrated game to the coordinator of that mounted session. */
public final class ZoneControlChannel {
    private final WorldService service;
    private final String session;

    public ZoneControlChannel(WorldService service, String session) {
        if (session == null || !session.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("当前存档未连接时区宿主");
        this.service = service;
        this.session = session;
    }

    public static boolean relayed(String operation) {
        switch (operation) {
            case "zoneSubmitControl": case "zoneNextControl": case "zoneFinishControl": case "zoneControlResult": return true;
            default: return false;
        }
    }

    public boolean submit(UUID id, String source, String action, JsonObject arguments) throws IOException {
        JsonObject args = envelope(id);
        args.addProperty("source", source);
        args.addProperty("action", action);
        args.add("arguments", arguments);
        return call("zoneSubmitControl", args, id).getAsBoolean();
    }

    public JsonObject next() throws IOException {
        JsonElement result = call("zoneNextControl", envelope(null), UUID.randomUUID());
        return result.isJsonObject() ? result.getAsJsonObject() : null;
    }

    public void finish(UUID id, boolean success, String message) throws IOException {
        JsonObject args = envelope(id);
        args.addProperty("success", success);
        args.addProperty("message", message);
        call("zoneFinishControl", args, id);
    }

    public JsonObject result(UUID id) throws IOException {
        JsonElement result = call("zoneControlResult", envelope(id), UUID.randomUUID());
        return result.isJsonObject() ? result.getAsJsonObject() : null;
    }

    private JsonObject envelope(UUID id) {
        JsonObject args = new JsonObject();
        args.addProperty("session", session);
        args.addProperty("instance", "nexus-zone-host");
        if (id != null) args.addProperty("requestId", id.toString());
        return args;
    }

    private JsonElement call(String operation, JsonObject args, UUID id) throws IOException {
        return service.callZone(operation, args, id);
    }
}
