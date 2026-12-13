package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

public final class ActorHangingPayloadsTest {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", NETHER = "1.16.5";
    private static final String CAVES = "1.18.2", TRAILS = "1.20.1";
    private static final String SOUTH = "TileX:2,TileY:65,TileZ:5";

    public static void main(String[] args) throws Exception {
        paintings();
        frames();
        armorAndDisplays();
    }

    private static void paintings() throws Exception {
        String legacy = "Motive:\"SkullAndRoses\",Direction:0b,Dir:2b,TileX:2,TileY:65,TileZ:4,"
                + "Pos:[3.0d,66.0d,5.0625d],Rotation:[180f,0f]";
        WorldObjects.Actor art = actor("Painting", NUMERIC, legacy);
        for (String target : new String[] {NAMED, NETHER, CAVES, TRAILS}) {
            SnbtFields projected = project(art, target);
            String variant = TRAILS.equals(target) ? "variant" : "Motive";
            check(projected.get(variant).equals(NAMED.equals(target) ? "SkullAndRoses" : "minecraft:skull_and_roses"));
            check(projected.integer(TRAILS.equals(target) ? "facing" : "Facing", -1) == 0);
            check(projected.integer("TileZ", 0) == 5 && projected.raw("Pos").equals("[3.0d,66.0d,5.03125d]"));
            check(projected.raw("Rotation").equals("[0f,0f]"));
            SnbtFields returned = project(actor("minecraft:painting", target, projected), NUMERIC);
            SnbtFields starting = SnbtFields.parse(art.payload);
            check(returned.keys().equals(starting.keys()));
            for (String field : starting.keys()) check(returned.raw(field).equals(starting.raw(field)));
        }

        int[] directionAlias = {2, 1, 0, 3}, offsetX = {0, -1, 0, 1}, offsetZ = {1, 0, -1, 0};
        for (int face = 0; face < directionAlias.length; face++) {
            SnbtFields projected = project(actor("Painting", NUMERIC, "Motive:\"DonkeyKong\",TileX:-13,TileY:66,TileZ:25,"
                    + "Direction:" + face + "b,Dir:" + directionAlias[face] + "b"), TRAILS);
            check(projected.integer("facing", -1) == face && projected.integer("TileX", 0) == -13 + offsetX[face]
                    && projected.integer("TileY", 0) == 66 && projected.integer("TileZ", 0) == 25 + offsetZ[face]);
            check(projected.get("variant").equals("minecraft:donkey_kong"));
        }
        rejected(actor("Painting", NUMERIC, legacy.replace("Dir:2b", "Dir:0b")), TRAILS);
        rejected(actor("Painting", NUMERIC, legacy.replace("5.0625d", "5.0d")), TRAILS);
        rejected(actor("minecraft:painting", TRAILS, "variant:\"minecraft:earth\",facing:0b," + SOUTH), CAVES);
    }

    private static void frames() throws Exception {
        String tagged = SOUTH + ",Facing:3b,Pos:[2.5d,65.5d,5.03125d],Rotation:[0f,0f],"
                + "Item:{id:\"minecraft:echo_shard\",Count:1b},ItemRotation:2b,ItemDropChance:0.5f,Invisible:0b,Fixed:0b";
        WorldObjects.Actor frame = actor("minecraft:item_frame", TRAILS, tagged);
        SnbtFields old = SnbtFields.parse(new ActorNbt(frame, NUMERIC, null, (stack, allowUnavailable) -> {
            check(allowUnavailable && SnbtFields.parse(stack).get("id").equals("minecraft:echo_shard"));
            return "{id:700s,Count:1b,Damage:0s,tag:{Original:\"minecraft:echo_shard\"}}";
        }).input());
        check(old.integer("Direction", -1) == 0 && old.integer("Dir", -1) == 2 && old.integer("TileZ", 0) == 4);
        check(old.raw("Rotation").equals("[180f,0f]") && old.raw("Pos").equals("[2.5d,65.5d,5.0625d]"));
        check(old.integer("ItemRotation", -1) == 1 && old.raw("ItemDropChance").equals("0.5f"));
        check(!old.has("Invisible") && !old.has("Fixed"));
        WorldObjects.Actor displaced = actor("ItemFrame", NUMERIC, old);
        ActorNbt.captureItems(displaced, (stack, allowUnavailable) -> "{id:\"minecraft:echo_shard\",Count:1b}");
        SnbtFields restored = SnbtFields.parse(new ActorNbt(displaced, TRAILS, null, (stack, allowed) -> stack).input());
        check(restored.integer("Facing", -1) == 3 && restored.integer("ItemRotation", -1) == 2);
        check(restored.compound("Item").get("id").equals("minecraft:echo_shard"));
        old.remove("Item");
        old.remove("ItemRotation");
        old.remove("ItemDropChance");
        displaced.payload = old.toString();
        check(!project(displaced, TRAILS).has("Item"));
        old.raw("Item", "{id:1s,Count:1b,Damage:0s}");
        displaced.payload = old.toString();
        rejected(displaced, TRAILS); // An older witnessed item cannot overwrite the replacement slot.

        rejected(actor(frame.type, TRAILS, tagged.replace("ItemRotation:2b", "ItemRotation:3b")), NUMERIC);
        rejected(actor(frame.type, TRAILS, tagged.replace("Fixed:0b", "Fixed:1b")), NAMED);
        rejected(actor(frame.type, TRAILS, tagged.replace("Invisible:0b", "Invisible:1b")), NUMERIC);
        WorldObjects.Actor floor = actor(frame.type, TRAILS, SOUTH + ",Facing:1b,Fixed:0b,Invisible:0b");
        check(project(floor, NETHER).integer("Facing", -1) == 1);
        rejected(floor, NAMED);
        WorldObjects.Actor glow = actor("minecraft:glow_item_frame", TRAILS, SOUTH + ",Facing:3b");
        check(project(glow, CAVES).integer("Facing", -1) == 3);
        rejected(glow, NETHER);
    }

    private static void armorAndDisplays() throws Exception {
        WorldObjects.Actor stand = actor("minecraft:armor_stand", NAMED, "Health:20f,Pose:{Head:[5f,6f,7f]},"
                + "Small:1b,ShowArms:1b,NoBasePlate:1b,DisabledSlots:9,Invisible:1b,Marker:1b,"
                + "HandItems:[{id:\"minecraft:dye\",Count:1b,Damage:4s},{}],ArmorItems:[{},{},{},{}]");
        ActorNbt.captureItems(stand, (stack, allowUnavailable) -> "{id:\"minecraft:lapis_lazuli\",Count:1b}");
        ActorNbt view = new ActorNbt(stand, TRAILS, null, (stack, allowUnavailable) -> {
            check(!allowUnavailable);
            return stack;
        });
        SnbtFields projected = SnbtFields.parse(view.input());
        check(projected.compound("Pose").raw("Head").equals("[5f,6f,7f]") && projected.integer("DisabledSlots", 0) == 9);
        check(SnbtFields.parse(SnbtFields.list(projected.raw("HandItems")).get(0)).get("id").equals("minecraft:lapis_lazuli"));
        check(SnbtFields.parse(view.expected(view.input(), "{Health:20f}")).has("Marker"));
        rejected(stand, NUMERIC);

        for (String name : new String[] {"block_display", "item_display", "text_display", "interaction"}) {
            WorldObjects.Actor display = actor("minecraft:" + name, TRAILS, "width:1f,height:2f");
            for (String older : new String[] {NUMERIC, NAMED, NETHER, CAVES}) rejected(display, older);
            check(new ActorNbt(display, TRAILS).input().equals(display.payload));
        }
    }

    private static SnbtFields project(WorldObjects.Actor actor, String target) throws IOException {
        return SnbtFields.parse(new ActorNbt(actor, target).input());
    }

    private static WorldObjects.Actor actor(String type, String version, SnbtFields fields) {
        WorldObjects.Actor actor = new WorldObjects.Actor();
        actor.type = type;
        actor.version = version;
        actor.payload = fields.toString();
        return actor;
    }

    private static WorldObjects.Actor actor(String type, String version, String fields) throws IOException {
        return actor(type, version, SnbtFields.parse("{" + fields + "}"));
    }

    private static void rejected(WorldObjects.Actor actor, String target) throws IOException {
        try { project(actor, target); }
        catch (IOException expected) { return; }
        throw new AssertionError("Expected " + actor.type + " to be held in " + target);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }
}
