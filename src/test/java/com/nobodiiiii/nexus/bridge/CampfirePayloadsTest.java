package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

public final class CampfirePayloadsTest {
    private static final String CAMPFIRE = "{Name:'minecraft:campfire',Properties:{facing:'east',lit:'true',signal_fire:'true',waterlogged:'false'}}";
    private static final String SOUL = "{Name:'minecraft:soul_campfire',Properties:{facing:'west',lit:'false',signal_fire:'false',waterlogged:'true'}}";
    private static final String FOOD = "Items:[{Slot:2b,id:'minecraft:potato',Count:1b}],CookingTimes:[I;71,0,220,0],CookingTotalTimes:[I;600,0,780,0]";
    private static final String EVIDENCE = ",NexusCampfireRecipes:[{Slot:2b,Recipe:'minecraft:baked_potato_from_campfire_cooking',Duration:600,Result:{id:'minecraft:baked_potato',Count:1b}}]";

    public static void main(String[] args) throws Exception {
        check(BlockPayloads.containerSlots(CampfirePayloads.ID) == 4, "Campfire capacity changed");
        CampfirePayloads.verifyTimers(new int[]{71, 0, 220, 0}, new int[]{600, 0, 780, 0}, 1 << 2);
        CampfirePayloads.verifyTimers(new int[]{601, 43, 0, 0}, new int[]{600, 600, 0, 0}, 0);
        invalidTimers(new int[]{71, 0, 220}, new int[]{600, 0, 780, 0}, 1 << 2);
        invalidTimers(new int[]{71, 0, 220, 0}, new int[]{600, 0, 780, 0, 0}, 1 << 2);
        invalidTimers(new int[]{71, 0, -1, 0}, new int[]{600, 0, 780, 0}, 1 << 2);
        invalidTimers(new int[]{71, 0, 220, 0}, new int[]{600, 0, 0, 0}, 1 << 2);

        check(BlockPayloads.cachedBlockEntityRequiresValidation(CampfirePayloads.ID, true, "", "1.20.1"), "Occupied campfire reused a recipe-blind cache");
        check(!BlockPayloads.cachedBlockEntityRequiresValidation(CampfirePayloads.ID, false, "", "1.20.1"), "Empty campfire excluded from the cache");
        check(BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, SOUL, "1.20.1"), "A parked soul campfire could not retry");
        check(!BlockPayloads.cachedBlockEntityRequiresValidation("epoch_nexus:unknown_block", false, "{Name:'minecraft:stone'}", "1.20.1"),
                "Unrelated placeholders were excluded from the cache");

        for (String state : new String[]{CAMPFIRE, SOUL}) {
            ChunkSnapshot original = snapshot(state, "1.20.1", FOOD + EVIDENCE);
            ChunkSnapshot projected = BlockPayloads.project(original, "1.16.5");
            SnbtFields tag = payload(projected);
            check("1.20.1".equals(tag.get(CampfirePayloads.SOURCE)), "The actual source version was lost");
            check(CampfirePayloads.ID.equals(tag.get("id")), "Soul campfire did not retain its shared entity ID");
            check(tag.raw(CampfirePayloads.RECIPES).equals(payload(original).raw(CampfirePayloads.RECIPES)),
                    "Recipe evidence changed during projection");
            check(tag.raw("CookingTotalTimes").equals(payload(original).raw("CookingTotalTimes")), "Saved totals changed");
            check(SnbtFields.parse(projected.palette.get(0)).compound("Properties").toString().equals(
                    SnbtFields.parse(state).compound("Properties").toString()), "The block state changed during projection");

            ChunkSnapshot old = BlockPayloads.project(original, "1.12.2");
            check(old.originalPayload(0).equals(original.blockEntities.get("0")), "Historical campfire changed in an old preparation");
            ChunkSnapshot carried = snapshot(state, "1.12.2", FOOD);
            carried.appearanceSources.put("0", "origin-instance");
            carried.blockEntities.put("0", BlockPayloads.placeholderPayload(old, 0));
            SnbtFields onReturn = payload(BlockPayloads.project(carried, "1.20.1"));
            check("1.20.1".equals(onReturn.get(CampfirePayloads.SOURCE)), "The old placeholder overwrote origin evidence");
            check(tag.raw(CampfirePayloads.RECIPES).equals(onReturn.raw(CampfirePayloads.RECIPES)), "An old placeholder lost recipe evidence");
            check(tag.raw("Items").equals(onReturn.raw("Items")), "An old placeholder changed the original slot stack");
            check(tag.raw("CookingTimes").equals(onReturn.raw("CookingTimes")), "An old placeholder changed progress");
        }

        ChunkSnapshot mixed = snapshot(CAMPFIRE, "1.20.1", FOOD);
        mixed.sectionVersions = Collections.singletonList("1.16.5");
        check("1.16.5".equals(payload(BlockPayloads.project(mixed, "1.18.2")).get(CampfirePayloads.SOURCE)),
                "Campfire source came from the chunk header instead of its section");
        ChunkSnapshot unknown = snapshot(SOUL, "1.12.2", FOOD);
        unknown.appearanceSources.put("0", "origin-without-version");
        check(!payload(BlockPayloads.project(unknown, "1.20.1")).has(CampfirePayloads.SOURCE),
                "Historical payload acquired unproven provenance");

        ChunkSnapshot conflict = snapshot(SOUL, "1.18.2", FOOD + ",NexusCampfireSource:'1.20.1'");
        check(rejected(BlockPayloads.project(conflict, "1.20.1")), "Conflicting recipe origin was accepted");
        ChunkSnapshot wrong = snapshot(SOUL, "1.18.2", FOOD);
        wrong.blockEntities.put("0", "{id:'minecraft:barrel',Items:[]}");
        check(rejected(BlockPayloads.project(wrong, "1.20.1")), "The soul campfire accepted a barrel payload");

        ChunkSnapshot empty = snapshot(CAMPFIRE, "1.16.5", "Items:[],CookingTimes:[I;0,0,780,0],CookingTotalTimes:[I;0,0,780,0]");
        SnbtFields recaptured = payload(BlockPayloads.project(empty, "1.20.1"));
        check(SnbtFields.list(recaptured.raw("Items")).isEmpty(), "An empty slot recovered removed food");
        check(!recaptured.has(CampfirePayloads.RECIPES), "A cleared slot recovered old recipe evidence");
    }

    private static ChunkSnapshot snapshot(String state, String version, String fields) {
        ChunkSnapshot chunk = new ChunkSnapshot();
        chunk.version = version;
        chunk.sizeY = 16;
        chunk.palette = Collections.singletonList(state);
        chunk.runs = new int[]{0, 4096};
        chunk.blockEntities.put("0", "{id:'minecraft:campfire'," + fields + "}");
        return chunk;
    }

    private static SnbtFields payload(ChunkSnapshot chunk) throws IOException {
        return SnbtFields.parse(chunk.blockEntities.get("0"));
    }

    private static boolean rejected(ChunkSnapshot chunk) throws IOException {
        return SnbtFields.parse(chunk.palette.get(0)).has("NexusMigrationFailure");
    }

    private static void invalidTimers(int[] times, int[] totals, int occupied) throws Exception {
        try {
            CampfirePayloads.verifyTimers(times, totals, occupied);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid campfire timers " + Arrays.toString(times));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
