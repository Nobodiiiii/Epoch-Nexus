package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.Snapshot;
import java.util.UUID;

/** Only a binding crosses with the player. The saved native payload stays on its own level. */
record PlayerCompanion(String origin,UUID actor,long token) {
    static void write(JsonObject snapshot,String version,UUID actor,long token) {
        if (token==0) return;
        var data=new JsonObject();
        data.addProperty("origin",Snapshot.extensionOwner(version));
        data.addProperty("actor",actor.toString());
        data.addProperty("token",token);
        snapshot.add("actorCompanion",data);
    }

    static PlayerCompanion read(JsonObject snapshot) {
        var data=snapshot.getAsJsonObject("actorCompanion");
        return data==null ? null : new PlayerCompanion(data.get("origin").getAsString(),
            UUID.fromString(data.get("actor").getAsString()),data.get("token").getAsLong());
    }

    boolean returning(String version) { return !origin.equals(Snapshot.extensionOwner(version)); }
    static String key(UUID uuid,long token) { return "player/"+uuid+"/"+token; }
    String key() { return key(actor,token); }
}
