package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Collections;

public final class BeaconConduitPayloadsTest {
    private static final String BEACON = "minecraft:beacon";
    private static final String CONDUIT = "minecraft:conduit";

    public static void main(String[] args) throws Exception {
        String[] versions = {"1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1"};
        int[] effects = {1, 3, 11, 8, 5, 10};
        for (int id : effects) {
            String name = BeaconPayloads.effectName(id);
            check(BeaconPayloads.effectId(name) == id, "Beacon effect lost its vanilla identity");
            for (String target : versions) {
                SnbtFields tag = projected(BEACON, "1.7.10", target,
                        "Primary:" + id + ",Secondary:" + id + ",Levels:-1,Lock:''");
                check(name.equals(tag.get("Primary")) && name.equals(tag.get("Secondary")), "Beacon effect changed in " + target);
                check("-1".equals(tag.raw("Levels")) && !tag.has("Lock"), "Default lock or measured tier was changed");
            }
        }
        SnbtFields blank = projected(BEACON, "1.12.2", "1.20.1", "Primary:-1,Secondary:0,Levels:0");
        check(blank.has("Primary") && blank.get("Primary").isEmpty() && blank.get("Secondary").isEmpty(), "Blank effects became active");
        SnbtFields changed = projected(BEACON, "1.18.2", "1.12.2", "Primary:'minecraft:haste',Secondary:'',Levels:2,Lock:'key'");
        check("minecraft:haste".equals(changed.get("Primary")) && changed.get("Secondary").isEmpty()
                && "key".equals(changed.get("Lock")), "Current beacon choices were not preserved");
        rejected(BEACON, "1.7.10", "1.20.1", "Primary:26,Secondary:0,Levels:1");
        rejected(BEACON, "1.7.10", "1.20.1", "Primary:1,Secondary:0,Levels:1,NexusUnverifiedBeaconEffects:1b");
        rejected(BEACON, "1.18.2", "1.20.1", "Primary:'minecraft:night_vision',Secondary:'',Levels:4");
        rejected(BEACON, "1.18.2", "1.20.1", "Primary:1,Levels:4b");
        rejected(BEACON, "1.18.2", "1.20.1", "Primary:1,Levels:5");

        String uuid = "[I;-2147483648,234,-91,2147483647]";
        for (String target : new String[]{"1.16.5", "1.18.2", "1.20.1"}) {
            SnbtFields projected = projected(CONDUIT, "1.20.1", target, "Target:" + uuid + ",ForgeData:{other:1L}");
            check(uuid.equals(projected.raw("Target")), "Conduit target was narrowed or rewritten in " + target);
            check("1L".equals(projected.compound("ForgeData").raw("other")), "Unrelated data was cleared");
            SnbtFields opaque = projected(CONDUIT, "1.16.5", target, "ForgeData:{NexusConduitTarget:" + uuid + "}");
            check(!opaque.has("Target") && uuid.equals(opaque.compound("ForgeData").raw("NexusConduitTarget")),
                    "Opaque Forge data became an active selector");
        }
        rejected(CONDUIT, "1.20.1", "1.16.5", "Target:[I;1,2,3]");
        rejected(CONDUIT, "1.20.1", "1.16.5", "Target:[I;1,2,3,2147483648]");
        rejected(CONDUIT, "1.20.1", "1.16.5", "Target:[L;1L,2L,3L,4L]");
        ChunkSnapshot old = BlockPayloads.project(snapshot(CONDUIT, "1.20.1", "Target:" + uuid), "1.12.2");
        check(uuid.equals(SnbtFields.parse(old.originalPayload(0)).raw("Target")), "Old projection lost the original target");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("Beacon", false, "", "1.7.10"), "Legacy beacon missed its cache check");
        check(BlockPayloads.cachedBlockEntityRequiresValidation(CONDUIT, false, "", "1.16.5"), "Native conduit missed its cache check");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false,
                "{Name:'minecraft:conduit'}", "1.20.1"), "Parked conduit could not retry");
    }

    private static ChunkSnapshot snapshot(String id, String version, String fields) {
        ChunkSnapshot chunk = new ChunkSnapshot();
        chunk.version = version;
        chunk.sizeY = 16;
        chunk.palette = Collections.singletonList("{Name:'" + id + "'}");
        chunk.runs = new int[]{0, 4096};
        chunk.blockEntities.put("0", "{id:'" + id + "'," + fields + "}");
        return chunk;
    }

    private static SnbtFields projected(String id, String from, String to, String fields) throws IOException {
        ChunkSnapshot result = BlockPayloads.project(snapshot(id, from, fields), to);
        check(!SnbtFields.parse(result.palette.get(0)).has("NexusMigrationFailure"), "Unexpected fallback for " + id);
        return SnbtFields.parse(result.blockEntities.get("0"));
    }

    private static void rejected(String id, String from, String to, String fields) throws IOException {
        ChunkSnapshot source = snapshot(id, from, fields);
        ChunkSnapshot result = BlockPayloads.project(source, to);
        check(SnbtFields.parse(result.palette.get(0)).has("NexusMigrationFailure"), "Unsupported payload was accepted for " + id);
        check(source.blockEntities.get("0").equals(result.originalPayload(0)), "Fallback lost original payload");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
