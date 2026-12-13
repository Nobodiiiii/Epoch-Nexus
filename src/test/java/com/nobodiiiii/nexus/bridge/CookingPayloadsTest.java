package com.nobodiiiii.nexus.bridge;

import java.util.Collections;

public final class CookingPayloadsTest {
    private static final String FURNACE = "minecraft:furnace";
    private static final String BREWING = "minecraft:brewing_stand";

    public static void main(String[] args) throws Exception {
        check(BlockPayloads.containerSlots(FURNACE) == 3, "Furnace slot count changed");
        check(BlockPayloads.containerSlots(BREWING, "1.7.10") == 4, "Old brew acquired a fuel slot");
        check(BlockPayloads.containerSlots(BREWING, "1.12.2") == 5, "New brew lost its fuel slot");

        String burning = "BurnTime:120s,CookTime:17s,Items:[{Slot:0b,id:'minecraft:sand',Count:1b}]";
        SnbtFields integerTimers = project(FURNACE, "1.7.10", "1.20.1", burning);
        check("120".equals(integerTimers.raw("BurnTime")) && "17".equals(integerTimers.raw("CookTime"))
                && "200".equals(integerTimers.raw("CookTimeTotal")), "Old furnace timers changed during widening");
        SnbtFields narrowed = project(FURNACE, "1.20.1", "1.7.10",
                "BurnTime:119,CookTime:18,CookTimeTotal:200,RecipesUsed:{},Lock:'',Items:[]");
        check("119s".equals(narrowed.raw("BurnTime")) && "18s".equals(narrowed.raw("CookTime")),
                "Current furnace timers changed during narrowing");
        check(!narrowed.has("CookTimeTotal") && !narrowed.has("RecipesUsed") && !narrowed.has("Lock"),
                "Equivalent empty or inferred fields were written twice");
        String fed = "Items:[{Slot:0b,id:'minecraft:sand',Count:1b}]";
        check("200".equals(project(FURNACE, "1.7.10", "1.12.2", "BurnTime:0s,CookTime:0s," + fed).raw("CookTimeTotal")),
                "Fed old furnace would wait indefinitely for a cooking total");
        fallback(FURNACE, "1.12.2", "1.7.10", "BurnTime:0,CookTime:0,CookTimeTotal:0," + fed);

        SnbtFields idle = project(FURNACE, "1.12.2", "1.7.10", "BurnTime:0,CookTime:0,CookTimeTotal:0,Items:[]");
        check("0s".equals(idle.raw("CookTime")), "Idle 1.12 furnace did not project");
        project("minecraft:hopper", "1.12.2", "1.20.1", "TransferCooldown:5,Lock:'',Items:[]");
        check(!project(FURNACE, "1.12.2", "1.20.1", "Lock:'',Items:[]").has("Lock"), "Unlocked 1.12 furnace became opaque");
        check("key".equals(project(FURNACE, "1.12.2", "1.20.1", "Lock:'key',Items:[]").get("Lock")), "Real lock was erased");

        fallback(FURNACE, "1.20.1", "1.7.10", "BurnTime:17,CookTime:12,CookTimeTotal:100,Items:[]");
        fallback(FURNACE, "1.20.1", "1.12.2", "BurnTime:32768,CookTime:0,CookTimeTotal:0,Items:[]");
        fallback(FURNACE, "1.20.1", "1.12.2", "BurnTime:0,CookTime:0,CookTimeTotal:32768,Items:[]");
        String output = "BurnTime:0,CookTime:0,CookTimeTotal:200,Items:[{Slot:2b,id:'minecraft:iron_ingot',Count:4b}]";
        fallback(FURNACE, "1.12.2", "1.20.1", output);
        fallback(FURNACE, "1.20.1", "1.12.2", output + ",RecipesUsed:{}");
        String ledger = "BurnTime:0,CookTime:0,CookTimeTotal:200,Items:[],RecipesUsed:{'minecraft:iron_ingot':3}";
        fallback(FURNACE, "1.20.1", "1.12.2", ledger);
        SnbtFields restored = afterPlaceholder(FURNACE, "1.20.1", "1.12.2", ledger);
        check(restored.compound("RecipesUsed").integer("minecraft:iron_ingot", 0) == 3, "Dormant recipe ledger was lost");
        check(!restored.has(CookingPayloads.SOURCE), "Cooking provenance leaked into native NBT");

        check("0b".equals(project(BREWING, "1.7.10", "1.20.1", "BrewTime:0s,Items:[]").raw("Fuel")),
                "Old brewing stand acquired a fuel charge");
        check(!project(BREWING, "1.20.1", "1.7.10", "BrewTime:0s,Fuel:0b,Items:[]").has("Fuel"),
                "Unused fuel field was written to 1.7");
        fallback(BREWING, "1.20.1", "1.7.10", "BrewTime:0s,Fuel:4b,Items:[]");
        fallback(BREWING, "1.20.1", "1.7.10", "BrewTime:0s,Fuel:0b,Items:[{Slot:4b,id:'minecraft:blaze_powder',Count:1b}]");
        String active = "BrewTime:160s,Fuel:7b,Items:[{Slot:3b,id:'minecraft:nether_wart',Count:1b}]";
        fallback(BREWING, "1.12.2", "1.20.1", active);
        SnbtFields returned = afterPlaceholder(BREWING, "1.12.2", "1.20.1", active);
        check("160s".equals(returned.raw("BrewTime")) && "7b".equals(returned.raw("Fuel")), "Pending brew did not recover in its source version");
    }

    private static ChunkSnapshot snapshot(String id, String source, String fields) {
        ChunkSnapshot chunk = new ChunkSnapshot();
        chunk.version = source;
        chunk.sizeY = 16;
        chunk.palette = Collections.singletonList("{Name:'" + id + "'}");
        chunk.runs = new int[]{0, 4096};
        chunk.blockEntities.put("0", "{id:'" + id + "'," + fields + "}");
        return chunk;
    }

    private static SnbtFields project(String id, String source, String target, String fields) throws Exception {
        ChunkSnapshot next = BlockPayloads.project(snapshot(id, source, fields), target);
        check(!SnbtFields.parse(next.palette.get(0)).has("NexusMigrationFailure"), "Unexpected fallback for " + id);
        return SnbtFields.parse(next.blockEntities.get("0"));
    }

    private static ChunkSnapshot fallback(String id, String source, String target, String fields) throws Exception {
        ChunkSnapshot start = snapshot(id, source, fields);
        ChunkSnapshot next = BlockPayloads.project(start, target);
        check("payload_not_equivalent".equals(SnbtFields.parse(next.palette.get(0)).get("NexusMigrationFailure")),
                "Accepted incompatible cooking state " + id + ' ' + fields);
        check(start.blockEntities.get("0").equals(next.originalPayload(0)), "Rejected device's original payload changed");
        return next;
    }

    private static SnbtFields afterPlaceholder(String id, String source, String interim, String fields) throws Exception {
        ChunkSnapshot rejected = fallback(id, source, interim, fields);
        ChunkSnapshot recaptured = snapshot(id, interim, fields);
        recaptured.appearanceSources.put("0", "origin-instance");
        recaptured.blockEntities.put("0", BlockPayloads.placeholderPayload(rejected, 0));
        ChunkSnapshot next = BlockPayloads.project(recaptured, source);
        check(!SnbtFields.parse(next.palette.get(0)).has("NexusMigrationFailure"), "Placeholder could not recover its original device");
        return SnbtFields.parse(next.blockEntities.get("0"));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
