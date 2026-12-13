package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonParser;
import java.util.Collections;

public final class ContainerPayloadsTest {
    private static final String NAME = "{\"text\":\"矿石\"}";

    public static void main(String[] args) throws Exception {
        check(BlockPayloads.containerSlots("minecraft:hopper") == 5, "Hopper capacity");
        check(BlockPayloads.containerSlots("minecraft:dispenser") == 9, "Dispenser capacity");
        check(BlockPayloads.containerSlots("minecraft:dropper") == 9, "Dropper capacity");
        check(BlockPayloads.containerSlots("minecraft:barrel") == 27, "Barrel capacity");
        check(BlockPayloads.containerSlots("minecraft:chest") == 27, "Chest capacity");
        check(BlockPayloads.containerSlots("minecraft:trapped_chest") == 27, "Trapped chest capacity");
        check(BlockPayloads.containerSlots("minecraft:hopper_minecart") == 0, "Unrelated entity treated as a container block");
        check(BlockPayloads.containerSlots("example:hopper") == 0, "Modded ID treated as a vanilla block");

        for (String type : new String[]{"hopper", "dispenser", "dropper", "trapped_chest"}) {
            String id = type.equals("trapped_chest") ? "minecraft:chest" : "minecraft:" + type;
            SnbtFields historical = SnbtFields.parse("{id:'" + id + "',Items:[]}");
            historical.put("CustomName", NAME);
            for (String source : new String[]{"1.7.10", "1.12.2"}) {
                for (String modern : new String[]{"1.16.5", "1.18.2", "1.20.1"}) {
                    SnbtFields projected = forward(type, source, modern, historical);
                    check(NAME.equals(new JsonParser().parse(projected.get("CustomName")).getAsJsonObject()
                            .get("text").getAsString()), "Legacy text that looks like JSON changed for " + type);
                    check(("minecraft:" + type).equals(projected.get("id")), "Modern identity changed for " + type);
                    projected.put("CustomName", "{\"text\":\"Edited\"}");
                    SnbtFields edited = forward(type, modern, source, projected);
                    check("Edited".equals(edited.get("CustomName")), "Current name did not survive return");
                    check(id.equals(edited.get("id")), "Legacy identity changed for " + type);
                    projected.remove("CustomName");
                    check(!forward(type, modern, source, projected).has("CustomName"), "Deleted name returned");
                }
            }
        }

        SnbtFields marked = SnbtFields.parse("{id:'minecraft:hopper',Items:[],TransferCooldown:13}");
        marked.put(BlockPayloads.LEGACY_CHEST_NAME, NAME);
        ChunkSnapshot carried = snapshot("hopper", "1.20.1", marked);
        carried.appearanceSources.put("0", "old-instance");
        carried = BlockPayloads.project(carried, "1.12.2");
        SnbtFields restored = SnbtFields.parse(carried.blockEntities.get("0"));
        check(NAME.equals(restored.get("CustomName")), "Carried legacy name lost its origin");
        check("13".equals(restored.raw("TransferCooldown")), "Hopper cooldown changed type or value");

        SnbtFields oldLoot = SnbtFields.parse("{id:'minecraft:hopper',LootTable:'minecraft:chests/simple_dungeon',LootTableSeed:7L}");
        oldLoot.put("CustomName", NAME);
        ChunkSnapshot historicalChunk = new ChunkSnapshot();
        historicalChunk.version = "1.12.2";
        historicalChunk.sizeY = 16;
        historicalChunk.palette = Collections.singletonList("{Name:'minecraft:hopper'}");
        historicalChunk.runs = new int[]{0, 4096};
        historicalChunk.blockEntities.put("0", oldLoot.toString());
        ChunkSnapshot forLegacy = BlockPayloads.project(historicalChunk, "1.7.10");
        SnbtFields fallback = SnbtFields.parse(BlockPayloads.placeholderPayload(forLegacy, 0));
        check(NAME.equals(fallback.get(BlockPayloads.LEGACY_CHEST_NAME)) && !fallback.has("CustomName"),
                "Historical placeholder forgot that the name was literal");
        check("7L".equals(fallback.raw("LootTableSeed")), "Placeholder changed unrelated fields");
        ChunkSnapshot recaptured = snapshot("hopper", "1.7.10", fallback);
        recaptured.appearanceSources.put("0", "old-instance");
        recaptured = BlockPayloads.project(recaptured, "1.20.1");
        String recoveredName = SnbtFields.parse(recaptured.blockEntities.get("0")).get("CustomName");
        check(NAME.equals(new JsonParser().parse(recoveredName).getAsJsonObject().get("text").getAsString()),
                "Historical name was interpreted after placeholder recovery");

        SnbtFields rich = SnbtFields.parse("{id:'minecraft:hopper',Items:[],TransferCooldown:13,Lock:'key'}");
        rich.put("CustomName", "{\"text\":\"Ore\",\"italic\":true}");
        preserved("hopper", "1.20.1", "1.12.2", rich);
        SnbtFields mixed = SnbtFields.parse(marked.toString());
        mixed.put("CustomName", "Rival name");
        preserved("hopper", "1.7.10", "1.20.1", mixed);
        preserved("dropper", "1.12.2", "1.7.10", SnbtFields.parse("{id:'minecraft:dispenser',Items:[]}"));

        SnbtFields pendingLoot = SnbtFields.parse("{id:'minecraft:barrel',LootTable:'minecraft:chests/simple_dungeon',LootTableSeed:-2L,Lock:'token'}");
        pendingLoot.put("CustomName", "{\"text\":\"Barrel\"}");
        SnbtFields barrel = forward("barrel", "1.20.1", "1.16.5", pendingLoot);
        check(barrel.toString().equals(pendingLoot.toString()), "Barrel fields changed during projection");
    }

    private static ChunkSnapshot snapshot(String type, String source, SnbtFields payload) {
        ChunkSnapshot snapshot = new ChunkSnapshot();
        snapshot.version = source;
        snapshot.sizeY = 16;
        snapshot.palette = Collections.singletonList("{Name:'minecraft:" + type + "'}");
        snapshot.runs = new int[]{0, 4096};
        snapshot.blockEntities.put("0", payload.toString());
        return snapshot;
    }

    private static SnbtFields forward(String type, String source, String target, SnbtFields payload) throws Exception {
        ChunkSnapshot snapshot = snapshot(type, source, payload);
        snapshot = BlockPayloads.project(snapshot, target);
        check(!SnbtFields.parse(snapshot.palette.get(0)).has("NexusMigrationFailure"), "Unexpected fallback for " + type);
        return SnbtFields.parse(snapshot.blockEntities.get("0"));
    }

    private static void preserved(String type, String source, String target, SnbtFields payload) throws Exception {
        ChunkSnapshot snapshot = snapshot(type, source, payload);
        snapshot = BlockPayloads.project(snapshot, target);
        check("payload_not_equivalent".equals(SnbtFields.parse(snapshot.palette.get(0)).get("NexusMigrationFailure")),
                "Conflicting payload was accepted for " + type);
        check(payload.toString().equals(snapshot.originalPayload(0)), "Fallback replaced original payload for " + type);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
