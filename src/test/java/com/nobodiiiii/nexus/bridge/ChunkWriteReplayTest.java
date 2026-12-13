package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Exercises native save generation and authority terrain publication. */
public final class ChunkWriteReplayTest {
    private static final String STONE = "{Name:\"minecraft:stone\"}", GLASS = "{Name:\"minecraft:glass\"}";

    public static void main(String[] args) throws Exception {
        String world = UUID.randomUUID().toString();
        Path root = Files.createTempDirectory("nexus-chunk-replay-");
        try {
            ChunkStore store = new ChunkStore(root, world);
            ChunkStore.Lease lease = store.transfer(0, "fixture");
            gatewayRuntimeAtSaveBoundaries(store, lease);
            nativeSaveDuringAcknowledgement(store, lease);
            ChunkStore end = new ChunkStore(root, world, DragonFightState.DIMENSION, 0, 16);
            dragonFightActorCut(end, store, lease);
        } finally {
            WorldService.release(root);
            TestFiles.deleteTree(root);
        }
        System.out.println("Native save generations, gateway state and actor cuts passed");
    }
    private static void dragonFightActorCut(ChunkStore end, ChunkStore overworld, ChunkStore.Lease lease) throws Exception {
        ChunkKey portal = new ChunkKey(-1, 2);
        WorldObjects objects = new WorldObjects(end);
        DragonFightState state = new DragonFightState();
        state.dragonKilled = true;
        state.dragonId = new UUID(4, 4).toString();
        state.exitPortal = new int[]{-12, 65, 40};
        state.respawn = new DragonFightState.Respawn();
        state.respawn.phase = "SUMMONING_DRAGON";
        state.respawn.ticks = 100;
        state.respawn.crystals = new ArrayList<>();
        List<WorldObjects.Actor> actors = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            DragonFightState.Crystal crystal = new DragonFightState.Crystal();
            crystal.id = new UUID(3, index).toString();
            crystal.position = new int[]{-11 + index, 66, 40};
            state.respawn.crystals.add(crystal);
            WorldObjects.Actor actor = new WorldObjects.Actor();
            actor.uuid = crystal.id;
            actor.type = "minecraft:end_crystal";
            actor.version = "1.20.1";
            actor.payload = "{id:'minecraft:end_crystal'}";
            actors.add(actor);
        }
        check(!DragonFightTransfer.authorized(state, end, lease), "Unknown crystals were treated as current End actors");
        objects.actors(portal, actors, lease);
        objects.flush(lease);

        WorldObjects.Actor priorDragon = new WorldObjects.Actor();
        priorDragon.uuid = state.dragonId;
        priorDragon.type = "minecraft:ender_dragon";
        priorDragon.version = "1.20.1";
        priorDragon.payload = "{id:'minecraft:ender_dragon'}";
        priorDragon.dragonState = "{Phase:9,DeathTicks:175,History:{Index:63}}";
        ChunkKey dragonColumn = new ChunkKey(-2, 2);
        objects.actors(dragonColumn, Collections.singletonList(priorDragon), lease);
        objects.flush(lease);
        check(priorDragon.dragonState.equals(new WorldObjects(end).actors(dragonColumn).get(0).dragonState),
                "The actor service lost the immutable dragon cursor record");
        check(!DragonFightTransfer.authorized(state, end, lease), "The old dragon was still alive when the incoming ritual was accepted");
        WorldObjects other = new WorldObjects(overworld);
        other.actors(dragonColumn, Collections.singletonList(priorDragon), lease);
        other.flush(lease);
        check(!DragonFightTransfer.authorized(state, end, lease), "A displaced old dragon was considered killed");
        other.actors(dragonColumn, Collections.emptyList(), lease);
        other.flush(lease);

        Object target = new Object();
        DragonFightTransfer.stage(target, state);
        DragonFightState[] installed = {null};
        DragonFightTransfer.restore(target, end, lease, checked -> {
            installed[0] = checked;
            return true;
        }, checked -> false);
        check(!DragonFightTransfer.waiting(target) && installed[0].respawn.ticks == 100,
                "The restore path could not use the authoritative actor read view");
        installed[0].respawn.ticks--;
        check(DragonFightTransfer.capture(target, () -> installed[0].copy(), null).respawn.ticks == 99,
                "Capture ignored a later live respawn tick");


        WorldObjects.Actor moved = actors.get(3);
        objects.actors(new ChunkKey(0, 2), Collections.singletonList(moved), lease);
        objects.flush(lease);
        check(!DragonFightTransfer.authorized(state, end, lease), "A crystal at a different column still authorized the old phase");
        objects.actors(portal, Collections.emptyList(), lease);
        objects.flush(lease);
        check(!DragonFightTransfer.authorized(state, end, lease), "A crystal tombstone revived an old fight");
        System.out.println("End fight actor cut survived Java transport, crystal move and tombstone");
    }

    private static void gatewayRuntimeAtSaveBoundaries(ChunkStore store, ChunkStore.Lease lease) throws Exception {
        GatewaySession session = new GatewaySession();
        session.store = store;
        session.becomeWriter(lease);
        try (ChunkWriteQueue ignored = session.writes) {
            ChunkKey key = new ChunkKey(4, 0);
            TerrainSession.Projection projection = new TerrainSession.Projection();
            projection.revision = store.commit(lease, Collections.singletonList(new ChunkStore.Write(0, session.captureNative(key, projection))));
            session.loaded.put(key, new TerrainSession.Resident<>(key, projection));

            // Native evidence omits the remaining cooldown. Repeated observations in a tick do no terrain writes.
            SectionEvidence identicalNative = new SectionEvidence(0, 1, Collections.singletonMap(0, new byte[] {1}));
            session.cooldown = 40;
            session.runtimeTerrainChanged(key);
            session.nativeSaved(key, projection, () -> identicalNative);
            session.flush();
            check(gatewayCooldown(store, key) == 40, "The first native save omitted the live cooldown");

            int captures = session.captures;
            long previousRevision = projection.revision;
            for (int left = 39; left >= 35; left--) {
                session.cooldown = left;
                session.runtimeTerrainChanged(key);
            }
            session.drainChanges();
            check(!session.writes.isPending(key) && session.captures == captures && store.read(key).revision == previousRevision,
                    "Loaded gateway ticks entered the ordinary terrain write queue");
            session.nativeSaved(key, projection, () -> identicalNative);
            session.flushKey(key);
            check(gatewayCooldown(store, key) == 35 && session.captures == captures + 1,
                    "Matching native evidence hid the new runtime value or caused repeated captures");

            session.cooldown = 29;
            session.runtimeTerrainChanged(key);
            session.flushKey(key);
            check(gatewayCooldown(store, key) == 29, "Single-column save omitted the live timer");

            session.cooldown = 0;
            session.runtimeTerrainChanged(key);
            session.flush();
            check(!SnbtFields.parse(store.read(key).chunk.blockEntities.get("0")).has(EndGatewayPayloads.COOLDOWN),
                    "Checkpoint resurrected the completed cooldown");

            session.runtimeTerrainChanged(key);
            session.gatewayPresent = false;
            session.detach(key);
            session.flush();
            ChunkSnapshot replacement = store.read(key).chunk;
            check(GLASS.equals(replacement.palette.get(0)) && replacement.blockEntities.isEmpty(),
                    "Detach preserved the old gateway alongside its replacement");
        }
        System.out.println("Gateway runtime tracked once through native save, checkpoint and unload");
    }

    private static int gatewayCooldown(ChunkStore store, ChunkKey key) throws Exception {
        return SnbtFields.parse(store.read(key).chunk.blockEntities.get("0")).integer(EndGatewayPayloads.COOLDOWN, 0);
    }

    private static final class GatewaySession extends TerrainSession<ChunkKey> {
        boolean gatewayPresent = true;
        int cooldown, captures;

        @Override protected ChunkKey key(ChunkKey key) { return key; }

        @Override protected ChunkSnapshot captureSection(ChunkKey key, Projection projection, int section) {
            throw new AssertionError("A runtime gateway change cannot use native section evidence");
        }

        @Override protected ChunkSnapshot captureNative(ChunkKey key, Projection projection) {
            captures++;
            ChunkSnapshot snapshot = chunk(key, gatewayPresent ? "{Name:'" + EndGatewayPayloads.ID + "'}" : GLASS);
            if (gatewayPresent) {
                SnbtFields tag = new SnbtFields();
                tag.put("id", EndGatewayPayloads.ID);
                tag.raw("Age", "3041L");
                if (cooldown > 0) tag.number(EndGatewayPayloads.COOLDOWN, cooldown);
                snapshot.blockEntities.put("0", tag.toString());
            }
            return snapshot;
        }

        @Override protected boolean matchesImportedTerrain(ChunkKey key, Resident<ChunkKey> resident) { return true; }

        @Override public void saveFailed(Exception error) { throw new AssertionError(error); }
    }


    private static void nativeSaveDuringAcknowledgement(ChunkStore store, ChunkStore.Lease lease) throws Exception {
        ChunkKey key = new ChunkKey(7, 0);
        List<Long> acknowledgements = new ArrayList<>();
        try (ChunkWriteQueue queue = new ChunkWriteQueue(store, lease, 4,
                (selected, revision, snapshot) -> acknowledgements.add(revision))) {
            queue.saved(key, 0, selected -> chunk(selected, STONE));
            var saving = ChunkWriteQueue.class.getDeclaredField("saving");
            saving.setAccessible(true);
            // Let the previous commit finish while the native callback still carries its old revision.
            ((Future<?>) saving.get(queue)).get(8, TimeUnit.SECONDS);
            check(acknowledgements.isEmpty(), "The server thread must apply the first acknowledgement inside the second save");
            queue.saved(key, 0, selected -> chunk(selected, GLASS));
            queue.flush(ChunkWriteReplayTest::unexpectedCapture, 8000);
            check(acknowledgements.size() == 2 && GLASS.equals(store.read(key).chunk.palette.get(0)),
                "A native save arriving with the old base must follow the acknowledged revision");
        }
    }


    private static ChunkSnapshot unexpectedCapture(ChunkKey key) {
        throw new AssertionError("Replay re-captured " + key);
    }



    private static ChunkSnapshot chunk(ChunkKey key, String state) {
        ChunkSnapshot chunk=new ChunkSnapshot();
        chunk.chunkX=key.x; chunk.chunkZ=key.z; chunk.version="1.20.1"; chunk.sizeY=16;
        chunk.palette.add(state); chunk.runs=new int[]{0, 4096};
        chunk.biomes=new WorldExtras.Biomes();
        chunk.biomes.palette.add("minecraft:plains"); chunk.biomes.runs=new int[]{0, 1024};
        return chunk;
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

}
