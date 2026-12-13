package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;

/** Whole-block source evidence remains valid through placeholder saves at another version. */
public final class BlockPersistenceGuardTest {
    private static final String AIR = "{Name:'minecraft:air'}";
    private static final String STONE = "{Name:'minecraft:stone'}";
    private static final String SCULK = "{Name:'minecraft:sculk_sensor'}";
    private static final String ORIGINAL = "{id:'minecraft:sculk_sensor',last_vibration_frequency:11," +
            "listener:{event_delay:2,selector:{tick:7L}}}";

    public static void main(String[] args) throws Exception {
        ChunkSnapshot source = snapshot("1.20.1", SCULK, ORIGINAL);
        ChunkSnapshot older = BlockPayloads.project(source, "1.18.2");
        check(parked(older), "A registered sculk sensor became usable in a different version");
        String retained = BlockPayloads.placeholderPayload(older, 0);
        check("1.20.1".equals(SnbtFields.parse(retained).get("NexusBlockPayloadVersion")),
                "Placeholder did not carry source format");
        ChunkSnapshot recaptured = snapshot("1.18.2", older.originalState(0), retained);
        recaptured.appearanceSources.put("0", "source-1-20");
        ChunkSnapshot another = BlockPayloads.project(recaptured, "1.16.5");
        check(parked(another) && "1.20.1".equals(BlockPayloads.placeholderVersion(another, 0)),
                "A second placeholder replaced original format evidence");
        ChunkSnapshot restored = BlockPayloads.project(recaptured, "1.20.1");
        check(!parked(restored) && SnbtFields.parse(ORIGINAL).toString().equals(
                SnbtFields.parse(restored.blockEntities.get("0")).toString()), "Source payload changed after recapture");

        ChunkSnapshot replaced = snapshot("1.18.2", STONE, null);
        ChunkSnapshot cleared = snapshot("1.18.2", AIR, null);
        for (ChunkSnapshot change : Arrays.asList(replaced, cleared)) {
            ChunkSnapshot target = BlockPayloads.project(change, "1.20.1");
            check(!parked(target) && target.blockEntities.isEmpty(), "Replaced or removed tile reappeared");
        }

        ChunkSnapshot unrelated = snapshot("1.18.2", SCULK, retained);
        check(parked(BlockPayloads.project(unrelated, "1.20.1")), "Conflicting source format was trusted");
        check(parked(BlockPayloads.project(snapshot("1.20.1", "{Name:'minecraft:spawner'}",
                "{id:'minecraft:mob_spawner',SpawnData:{entity:{id:'minecraft:pig',CustomName:'Example'}}}"), "1.18.2")),
                "A spawner with custom entity data left its source version");
        check(parked(BlockPayloads.project(snapshot("1.20.1", "{Name:'minecraft:spawner'}",
                "{id:'minecraft:mob_spawner',SpawnData:42}"), "1.18.2")),
                "A malformed spawner did not retain its whole source block");

        String command = "{Name:'minecraft:command_block',Properties:{facing:'down',conditional:'false'}}";
        String powered = "{id:'minecraft:command_block',Command:'say epoch',SuccessCount:1,TrackOutput:1b,powered:1b}";
        ChunkSnapshot legacy = BlockPayloads.project(snapshot("1.20.1", command, powered), "1.7.10");
        String nativeState = legacy.palette.get(legacy.runs[0]);
        check(SnbtFields.parse(nativeState).integer("NexusLegacyMeta", -1) == 1
                && !SnbtFields.parse(legacy.blockEntities.get("0")).has("powered"), "The legacy power bit lost its native representation");
        ChunkSnapshot current = BlockPayloads.project(snapshot("1.7.10", nativeState, legacy.blockEntities.get("0")), "1.20.1");
        check("1b".equals(SnbtFields.parse(current.blockEntities.get("0")).raw("powered")), "The command-block power bit was not recovered");
    }

    private static boolean parked(ChunkSnapshot snapshot) throws Exception {
        return SnbtFields.parse(snapshot.palette.get(snapshot.runs[0])).has("NexusMigrationFailure");
    }

    private static ChunkSnapshot snapshot(String version, String state, String payload) {
        ChunkSnapshot snapshot = new ChunkSnapshot();
        snapshot.version = version;
        snapshot.sizeY = 16;
        snapshot.palette.add(state);
        snapshot.palette.add(AIR);
        snapshot.runs = new int[]{0, 1, 1, snapshot.volume() - 1};
        if (payload != null) snapshot.blockEntities.put("0", payload);
        return snapshot;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
