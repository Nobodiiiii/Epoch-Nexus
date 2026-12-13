package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class PearlDeathSnapshotTest {
    public static void main(String[] args) throws Exception {
        UUID player = UUID.randomUUID(), projectile = UUID.randomUUID();
        Snapshot snapshot = new Snapshot();
        snapshot.version = "1.12.2";
        snapshot.playerUuid = player.toString();
        snapshot.settings = new WorldProfile();
        snapshot.settings.set("Difficulty", 2);
        snapshot.settings.set("GameType", 0);
        snapshot.settings.set("SpawnX", 0);
        snapshot.settings.set("SpawnY", 64);
        snapshot.settings.set("SpawnZ", 0);
        snapshot.extras = new WorldExtras();
        snapshot.extras.weather = new WorldExtras.Weather();
        snapshot.extras.gameRules.put("keepInventory", "true");
        snapshot.extras.player = "{Health:20.0f,DeathTime:0s}";
        snapshot.extras.worldFiles = new WorldFileData();
        snapshot.extras.worldFiles.sequence = 1;
        snapshot.extras.worldFiles.scoreboard = "{}";

        reject(snapshot::validate);
        snapshot.playerAlive = true;
        if (!Boolean.TRUE.equals(roundTrip(snapshot).playerAlive)) throw new AssertionError("Living player state was lost");

        for (boolean accepted : new boolean[] {true, false}) {
            snapshot.extras.player = "{Health:0.0f,DeathTime:19s}";
            snapshot.playerPearlImpact = null;
            snapshot.capturePearlDeath(projectile, 19, false, accepted);
            reject(() -> snapshot.requirePearlDeathVersion("1.12.2"));
            snapshot.playerPearlImpact = projectile.toString();
            Snapshot loaded = roundTrip(snapshot);
            loaded.requirePearlPlayer(player);
            loaded.requirePearlDeathVersion("1.12.2");
            reject(() -> loaded.requirePearlPlayer(UUID.randomUUID()));
            reject(() -> loaded.requirePearlDeathVersion("1.20.1"));
            Snapshot.PearlDeath death = loaded.playerPearlDeath;
            if (!Boolean.FALSE.equals(loaded.playerAlive) || !projectile.toString().equals(death.projectile)
                    || death.ticks != 19 || death.removed || death.deathAccepted != accepted)
                throw new AssertionError("Native death state changed in storage");
            loaded.extras.gameRules.put("keepInventory", "false");
            loaded.requirePearlDeathVersion("1.12.2");
            Gson gson = new Gson();
            for (String field : new String[]{"projectile", "ticks", "removed", "deathAccepted"}) {
                JsonObject incomplete = gson.toJsonTree(loaded).getAsJsonObject();
                incomplete.getAsJsonObject("playerPearlDeath").remove(field);
                reject(gson.fromJson(incomplete, Snapshot.class)::validate);
            }
            loaded.extras.player = "{Health:0.0f,DeathTime:19}";
            reject(loaded::validate);
            loaded.extras.player = "{Health:0.0f,DeathTime:18s}";
            reject(loaded::validate);
            loaded.extras.player = "{Health:0.0d,DeathTime:19s}";
            reject(loaded::validate);
            loaded.extras.player = "{Health:1.0f,DeathTime:19s}";
            reject(loaded::validate);
        }
        for (int elapsed : new int[] {32777, 65536, Integer.MAX_VALUE}) {
            snapshot.extras.player = "{Health:0.0f,DeathTime:"+(short)elapsed+"s}";
            reject(() -> snapshot.capturePearlDeath(projectile, elapsed, false));
            snapshot.capturePearlDeath(projectile, elapsed, true);
            Snapshot idle = roundTrip(snapshot);
            if (idle.playerPearlDeath.ticks != elapsed || !idle.playerPearlDeath.removed)
                throw new AssertionError("The native SHORT wrap discarded the removed player's full death timer");
            idle.extras.player = "{Health:0.0f,DeathTime:"+((short)elapsed+1)+"s}";
            reject(idle::validate);
        }
        Map<String,String> original = Collections.singletonMap("LastDeathLocation",
                "{dimension:\"minecraft:overworld\",pos:[I;32,65,-1]}");
        Map<String,String> current = new HashMap<>();
        PlayerCompatibility.restoreMissing(current,original,Collections.emptyMap());
        if (!current.equals(original)) throw new AssertionError("Older native player discarded the retained death location");
        current.clear();
        PlayerCompatibility.restoreMissing(current,original,original);
        if (!current.isEmpty()) throw new AssertionError("A real native clear was overwritten by the cached death location");
    }

    private static Snapshot roundTrip(Snapshot snapshot) throws IOException {
        snapshot.validate();
        Gson gson = new Gson();
        Snapshot restored = gson.fromJson(gson.toJson(snapshot), Snapshot.class);
        restored.validate();
        return restored;
    }

    private static void reject(Checked check) throws Exception {
        try {
            check.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Invalid native death state was accepted");
    }

    private interface Checked {
        void run() throws Exception;
    }
}
