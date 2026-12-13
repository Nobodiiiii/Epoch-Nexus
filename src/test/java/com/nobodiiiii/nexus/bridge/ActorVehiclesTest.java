package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ActorVehiclesTest {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5", CAVES = "1.18.2", TRAILS = "1.20.1";
    private static final String GOLD = "{Name:'minecraft:gold_block'}";

    public static void main(String[] args) throws Exception {
        boats();
        minecarts();
        vehicleDisplay();
        inventory();
    }

    private static void boats() throws Exception {
        WorldObjects.Actor oak = actor("Boat", NUMERIC, "{}");
        for (String target : new String[]{NAMED, NETHER, CAVES, TRAILS})
            check("oak".equals(project(oak, target).get("Type")), "Numeric boat lost its oak identity");
        WorldObjects.Actor birch = actor("minecraft:boat", TRAILS, "{Type:'birch'}");
        for (String target : new String[]{NAMED, NETHER, CAVES})
            check("birch".equals(project(birch, target).get("Type")), "Birch boat was replaced");
        rejects(birch, NUMERIC);
        rejects(actor("minecraft:boat", TRAILS, "{Type:'bamboo'}"), CAVES);
        WorldObjects.Actor chest = actor("minecraft:chest_boat", TRAILS, "{Type:'spruce',Items:[]}");
        for (String target : new String[]{NUMERIC, NAMED, NETHER, CAVES}) rejects(chest, target);
        check(chest.payload.equals(new ActorNbt(chest, TRAILS).input()), "Opaque chest boat could not return");
    }

    private static void minecarts() throws Exception {
        WorldObjects.Actor hopper = actor("minecraft:hopper_minecart", CAVES, "{Enabled:0b,TransferCooldown:7,Items:[]}");
        ActorNbt projected = new ActorNbt(hopper, TRAILS);
        SnbtFields tag = SnbtFields.parse(projected.input());
        check(!tag.has("TransferCooldown") && tag.integer("Enabled", -1) == 0, "Hopper state failed to align");
        SnbtFields forge = new SnbtFields();
        forge.put(ActorNbt.CARRY, projected.remainder());
        tag.raw("ForgeData", forge.toString());
        hopper = actor(hopper.type, TRAILS, tag.toString());
        ActorNbt returned = new ActorNbt(hopper, NETHER);
        check(SnbtFields.parse(returned.input()).integer("TransferCooldown", -1) == 7 && returned.remainder() == null,
                "Hopper cooldown was not consumed on return");
        rejects(hopper, NUMERIC);
        tag.raw("Enabled", "1b");
        hopper.payload = tag.toString();
        check(!project(hopper, NUMERIC).has("Enabled") && project(hopper, NUMERIC).integer("TransferCooldown", -1) == 7,
                "Latest enabled state did not supersede the previous native state");

        WorldObjects.Actor furnace = actor("MinecartFurnace", NUMERIC, "{Fuel:180s,PushX:0.25d,PushZ:-0.5d}");
        for (String target : new String[]{NAMED, NETHER, CAVES, TRAILS})
            check(project(furnace, target).toString().equals(SnbtFields.parse(furnace.payload).toString()),
                    "Furnace minecart fuel or push lost");
        WorldObjects.Actor tnt = actor("minecraft:tnt_minecart", TRAILS, "{TNTFuse:37}");
        check(project(tnt, NUMERIC).integer("TNTFuse", -1) == 37, "Minecart fuse lost");

        WorldObjects.Actor spawner = actor("MinecartSpawner", NUMERIC,
                "{EntityId:'Pig',Delay:43s,MinSpawnDelay:200s,MaxSpawnDelay:800s,SpawnCount:4s}");
        SnbtFields modern = project(spawner, TRAILS);
        check("minecraft:pig".equals(modern.compound("SpawnData").compound("entity").get("id"))
                        && modern.integer("Delay", 0) == 43, "Spawner minecart did not follow its target schema");
        spawner = actor("minecraft:spawner_minecart", TRAILS, modern.toString());
        check("Pig".equals(project(spawner, NUMERIC).get("EntityId")), "Spawner minecart could not return");
        spawner.payload = "{SpawnData:{entity:{id:'minecraft:pig',CustomName:'not simple'}}}";
        rejects(spawner, NUMERIC);

        WorldObjects.Actor command = actor("minecraft:command_block_minecart", TRAILS,
                "{Command:'say epoch',SuccessCount:2,CustomName:'{\"text\":\"cart\"}',TrackOutput:1b}");
        SnbtFields old = project(command, NUMERIC);
        check("cart".equals(old.get("CustomName")) && "say epoch".equals(old.get("Command"))
                        && old.integer("SuccessCount", 0) == 2, "Command minecart state was changed or translated twice");
        old.raw("LastExecution", "55L");
        rejects(actor(command.type, NAMED, old.toString()), NUMERIC);
    }

    private static void vehicleDisplay() throws Exception {
        WorldObjects.Actor old = actor("MinecartRideable", NUMERIC,
                "{CustomDisplayTile:1b,DisplayTile:41,DisplayData:0,DisplayOffset:9}");
        ActorVehicles.captureDisplay(old, tag -> {
            check(tag.integer("DisplayTile", 0) == 41, "Source registry did not receive native evidence");
            return GOLD;
        });
        SnbtFields projected = SnbtFields.parse(new ActorNbt(old, TRAILS, null, null, state -> {
            check(SnbtFields.parse(state).get("Name").equals("minecraft:gold_block"), "Portable block identity lost");
            return SnbtFields.parse("{DisplayState:" + state + "}");
        }).input());
        check(!projected.has("DisplayTile") && !projected.has("DisplayData") && projected.has("DisplayState")
                        && projected.integer("DisplayOffset", 0) == 9, "Display and offset failed modern projection");
        WorldObjects.Actor modern = actor("minecraft:minecart", TRAILS, projected.toString());
        SnbtFields returned = SnbtFields.parse(new ActorNbt(modern, NAMED, null, null, state ->
                SnbtFields.parse("{DisplayTile:'minecraft:gold_block',DisplayData:0}")).input());
        check(!returned.has("DisplayState") && "minecraft:gold_block".equals(returned.get("DisplayTile")),
                "Display state failed return to named metadata");
        old.payload = old.payload.replace("DisplayTile:41", "DisplayTile:42");
        try {
            new ActorNbt(old, TRAILS, null, null, state -> {
                throw new AssertionError("Stale display evidence reached target registry");
            });
            throw new AssertionError("Stale display evidence was accepted");
        } catch (IOException expected) {
            check(old.payload.contains("DisplayTile:42"), "Opaque display lost latest native value");
        }
        old.payload = "{}";
        check(project(old, TRAILS).empty(), "Cleared display was restored from old evidence");
        check(!ActorVehicles.sameLegacyDisplay("{Name:'minecraft:oak_stairs',Properties:{waterlogged:'true'}}",
                "{Name:'minecraft:oak_stairs'}"), "Display projection dropped waterlogged state");
    }

    private static void inventory() throws Exception {
        WorldObjects.Actor chest = actor("MinecartChest", NUMERIC, "{Items:[{id:1s,Count:2b,Slot:26b}]}");
        ActorNbt.captureItems(chest, (stack, allowUnavailable) -> {
            check(allowUnavailable, "Storage slot cannot carry an unavailable stack");
            SnbtFields portable = SnbtFields.parse(stack);
            portable.put("id", "minecraft:stone");
            return portable.toString();
        });
        SnbtFields tag = SnbtFields.parse(new ActorNbt(chest, TRAILS, null, (stack, allowUnavailable) -> stack).input());
        SnbtFields stack = SnbtFields.parse(SnbtFields.list(tag.raw("Items")).get(0));
        check("minecraft:stone".equals(stack.get("id")) && stack.integer("Slot", 0) == 26, "Minecart stack or slot lost");
        chest.payload = "{Items:[]}";
        check(project(chest, NAMED).raw("Items").equals("[]"), "Removed minecart stack revived");
        WorldObjects.Actor invalid = actor("minecraft:hopper_minecart", TRAILS,
                "{Items:[{id:'minecraft:stone',Count:1b,Slot:5b}]}");
        try {
            new ActorNbt(invalid, NAMED, null, (raw, allowUnavailable) -> raw);
            throw new AssertionError("Out-of-bounds hopper slot was accepted");
        } catch (IOException expected) {
            check(invalid.payload.contains("Slot:5b"), "Opaque inventory lost its native payload");
        }
    }

    private static WorldObjects.Actor actor(String type, String version, String payload) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = type;
        actor.version = version;
        actor.payload = payload;
        return actor;
    }

    private static SnbtFields project(WorldObjects.Actor actor, String target) throws IOException {
        return SnbtFields.parse(new ActorNbt(actor, target).input());
    }

    private static void rejects(WorldObjects.Actor actor, String target) throws Exception {
        String original = actor.payload;
        try {
            new ActorNbt(actor, target);
            throw new AssertionError("Unsafe " + actor.type + " became active in " + target);
        } catch (IOException expected) {
            check(original.equals(actor.payload), "Opaque vehicle changed while rejecting projection");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
