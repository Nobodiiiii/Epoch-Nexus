package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/** Holds an imported End fight until the native manager and any attached actors can take it. */
public final class DragonFightTransfer {
    private static final int MAX_ATTEMPTS = 5;
    private static final Map<Object, Mounted> MOUNTS = new WeakHashMap<>();

    private static final class Mounted {
        DragonFightState pending, observed;
        long retryAfter;
        int attempts;
    }

    @FunctionalInterface public interface Capture { DragonFightState read() throws IOException; }
    @FunctionalInterface public interface Restore { boolean apply(DragonFightState state) throws IOException; }

    private DragonFightTransfer() {}

    public static synchronized void stage(Object server, DragonFightState state) throws IOException {
        if (state == null) return;
        state.validate();
        Mounted mounted = MOUNTS.computeIfAbsent(server, ignored -> new Mounted());
        mounted.pending = state.copy();
        mounted.retryAfter = 0;
        mounted.attempts = 0;
    }

    public static synchronized boolean waiting(Object server) {
        Mounted mounted = MOUNTS.get(server);
        return mounted != null && mounted.pending != null;
    }

    public static synchronized boolean awaitingDragon(Object server, UUID id) {
        Mounted mounted = MOUNTS.get(server);
        return mounted != null && mounted.pending != null && id != null
                && id.toString().equals(mounted.pending.dragonId);
    }

    private static synchronized DragonFightState nextAttempt(Object server) {
        Mounted mounted = MOUNTS.get(server);
        if (mounted == null || mounted.pending == null) return null;
        long now = System.nanoTime();
        if (mounted.retryAfter != 0 && now - mounted.retryAfter < 0) return null;
        mounted.retryAfter = now + 1_000_000_000L;
        mounted.attempts++;
        return mounted.pending;
    }

    private static synchronized void applied(Object server, DragonFightState state) {
        Mounted mounted = MOUNTS.get(server);
        if (mounted != null && mounted.pending == state) {
            mounted.observed = state;
            mounted.pending = null;
            }
    }

    /** Run on the authority's Forge server thread once the native worlds can be queried. */
    public static void restore(Object server, ChunkStore store, ChunkStore.Lease lease,
                               Restore install, Restore installDurable) {
        if (!WorldAccess.mayPublish()) return;
        DragonFightState state = nextAttempt(server);
        if (state == null) return;
        String reason = "the End manager or its actors are unavailable";
        try {
            if (authorized(state, store, lease) && install.apply(state)) {
                applied(server, state);
                return;
            }
        } catch (IOException | RuntimeException failure) {
            reason = failure.toString();
        }
        synchronized (DragonFightTransfer.class) {
            Mounted mounted = MOUNTS.get(server);
            if (mounted == null || mounted.pending != state || mounted.attempts < MAX_ATTEMPTS) return;
        }
        DragonFightState durable = state.copy();
        durable.respawn = null;
        try {
            // Without the original crystals the native manager can safely retain only durable state.
            if (!installDurable.apply(durable)) durable = state;
        } catch (IOException | RuntimeException failure) {
            reason += "; " + failure;
            durable = state;
        }
        synchronized (DragonFightTransfer.class) {
            Mounted mounted = MOUNTS.get(server);
            if (mounted == null || mounted.pending != state) return;
            mounted.pending = null;
            mounted.observed = durable;
        }
        System.err.println("[Epoch Nexus] End fight switched to native recovery: " + reason);
    }

    public static synchronized void remember(Object server, DragonFightState live) throws IOException {
        if (live == null || waiting(server)) return;
        live.validate();
        MOUNTS.computeIfAbsent(server, ignored -> new Mounted()).observed = live.copy();
    }

    public static DragonFightState capture(Object server, Capture nativeCapture, WorldExtras.Carry carry) throws IOException {
        synchronized (DragonFightTransfer.class) {
            Mounted mounted = MOUNTS.get(server);
            if (mounted != null && mounted.pending != null) return mounted.pending.copy();
        }
        DragonFightState live = nativeCapture.read();
        if (live != null) {
            remember(server, live);
            return live;
        }
        synchronized (DragonFightTransfer.class) {
            Mounted mounted = MOUNTS.get(server);
            if (mounted != null && mounted.observed != null) return mounted.observed.copy();
        }
        return carry == null || carry.dragonFight == null ? null : carry.dragonFight.copy();
    }

    /** Consult latest actor ownership in the same read view. Detached, moved or deleted actors leave the fight parked. */
    public static boolean authorized(DragonFightState state, ChunkStore store, ChunkStore.Lease lease) throws IOException {
        Map<String, DragonFightState.Crystal> actors = new LinkedHashMap<>();
        String defeated = state.dragonKilled && state.respawn != null ? state.dragonId : null;
        if (!state.dragonKilled && state.dragonId != null) actors.put(state.dragonId, null);
        if (defeated != null) actors.put(defeated, null);
        if (state.respawn != null) {
            if (state.exitPortal == null || state.respawn.crystals == null || state.respawn.crystals.isEmpty()) return false;
            for (DragonFightState.Crystal crystal : state.respawn.crystals) {
                if (crystal.id.equals(state.dragonId)) return false;
                DragonFightState.Crystal previous = actors.put(crystal.id, crystal);
                if (previous != null && !java.util.Arrays.equals(previous.position, crystal.position)) return false;
            }
        }
        if (actors.isEmpty()) return true;
        if (store == null || lease == null) return false;
        JsonObject authority = store.service.state();
        JsonElement owner = authority.get("owner");
        if (authority.get("epoch").getAsLong() != lease.epoch || owner == null || owner.isJsonNull()
                || !lease.owner.equals(owner.getAsString()))
            return false;
        JsonObject args = new JsonObject();
        args.addProperty("dim", DragonFightState.DIMENSION);
        args.addProperty("expectedHead", authority.get("head").getAsLong());
        args.addProperty("expectedEpoch", lease.epoch);
        JsonArray ids = new JsonArray();
        for (String id : actors.keySet()) ids.add(ChunkStore.JSON.toJsonTree(id));
        args.add("ids", ids);
        JsonObject records = store.service.call("dragonFightActors", args).getAsJsonObject();
        for (Map.Entry<String, DragonFightState.Crystal> actor : actors.entrySet()) {
            JsonElement value = records.get(actor.getKey());
            if (actor.getKey().equals(defeated)) {
                if (value == null) return false;
                if (value.isJsonNull()) continue;
                JsonObject defeatedRow = value.getAsJsonObject();
                if (!defeatedRow.get("gone").getAsBoolean() || defeatedRow.has("moved")) return false;
                continue;
            }
            if (value == null || value.isJsonNull()) return false;
            JsonObject row = value.getAsJsonObject();
            if (row.get("gone").getAsBoolean()) return false;
            DragonFightState.Crystal crystal = actor.getValue();
            if (crystal == null) {
                if (!"minecraft:ender_dragon".equals(row.get("type").getAsString())) return false;
            } else if (!"minecraft:end_crystal".equals(row.get("type").getAsString())
                    || row.get("x").getAsInt() != Math.floorDiv(crystal.position[0], 16)
                    || row.get("z").getAsInt() != Math.floorDiv(crystal.position[2], 16)) return false;
        }
        return true;
    }
}
