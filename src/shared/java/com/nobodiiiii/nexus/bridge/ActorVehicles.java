package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Cross-version schemas for native boat and minecart saves. */
public final class ActorVehicles {
    private static final String NUMERIC = "1.7.10", NAMED = "1.12.2", TRAILS = "1.20.1";
    private static final String[] DISPLAY = {"DisplayTile", "DisplayData", "DisplayState"};
    private static final String[] SPAWNER = {"EntityId", "SpawnData", "SpawnPotentials", "Delay", "MinSpawnDelay",
            "MaxSpawnDelay", "SpawnCount", "MaxNearbyEntities", "RequiredPlayerRange", "SpawnRange"};
    private static final String[] COMMAND = {"Command", "SuccessCount", "CustomName", "TrackOutput", "LastOutput",
            "UpdateLastExecution", "LastExecution"};
    private static final String COOLDOWN = "TransferCooldown", PARKED_COOLDOWN = "@hopperCooldown";
    private static final Set<String> TRAILS_WOODS = new HashSet<>(Arrays.asList("mangrove", "cherry", "bamboo"));

    @FunctionalInterface
    public interface DisplayCapture {
        String apply(SnbtFields nativeDisplay) throws Exception;
    }

    @FunctionalInterface
    public interface DisplayProject {
        SnbtFields apply(String state) throws Exception;
    }

    private ActorVehicles() {}

    static int slots(String type) {
        switch (type) {
            case "minecraft:chest_minecart":
            case "minecraft:chest_boat": return 27;
            case "minecraft:hopper_minecart": return 5;
            default: return 0;
        }
    }

    static void checkSlot(String type, String raw, Set<Integer> seen) throws IOException {
        int capacity = slots(type);
        if (capacity == 0) return;
        SnbtFields stack = SnbtFields.parse(raw);
        int slot = stack.integer("Slot", -1);
        if (slot < 0 || slot >= capacity || !stack.raw("Slot").matches("[0-9]+[bB]") || !seen.add(slot))
            throw new IOException("Invalid or duplicate vehicle inventory slot");
    }

    static boolean commandCart(String type) {
        return "minecraft:command_block_minecart".equals(type);
    }

    private static boolean cart(String type) {
        switch (type) {
            case "minecraft:minecart":
            case "minecraft:chest_minecart":
            case "minecraft:hopper_minecart":
            case "minecraft:furnace_minecart":
            case "minecraft:tnt_minecart":
            case "minecraft:spawner_minecart":
            case "minecraft:command_block_minecart": return true;
            default: return false;
        }
    }

    public static void captureDisplay(WorldObjects.Actor actor, DisplayCapture capture) {
        actor.portableVehicleDisplay = null;
        if (!cart(WorldObjects.canonicalType(actor.type, actor.version)) || !legacy(actor.version)
                || !actor.payload.contains("CustomDisplayTile")) return;
        try {
            SnbtFields tag = SnbtFields.parse(actor.payload);
            if (!enabled(tag, "CustomDisplayTile")) return;
            SnbtFields nativeDisplay = fields(tag, DISPLAY);
            String state = capture.apply(nativeDisplay);
            validateDisplayState(state);
            SnbtFields sidecar = new SnbtFields();
            sidecar.raw("native", nativeDisplay.toString());
            sidecar.raw("state", state);
            actor.portableVehicleDisplay = sidecar.toString();
        } catch (Exception unrepresentable) {
            // The native payload remains authoritative for same-version replay.
        }
    }

    static void project(String type, WorldObjects.Actor actor, String target, SnbtFields tag, SnbtFields carry,
                        DisplayProject display) throws IOException {
        boolean chestBoat = "minecraft:chest_boat".equals(type);
        if (chestBoat && !TRAILS.equals(target)) throw new IOException("Target has no chest boat");
        if (chestBoat || "minecraft:boat".equals(type)) {
            String variant = tag.has("Type") ? tag.get("Type") : "oak";
            if (!BlockSemantics.WOODS.contains(variant) && !(TRAILS.equals(target) && TRAILS_WOODS.contains(variant))
                    || NUMERIC.equals(target) && !"oak".equals(variant))
                throw new IOException("Target has no boat variant " + variant);
            if (NUMERIC.equals(target)) tag.remove("Type");
            else tag.put("Type", variant);
        }
        if (slots(type) > 0 && (tag.has("LootTable") || tag.has("LootTableSeed")))
            throw new IOException("Vehicle inventory depends on a source loot table");
        if (!cart(type)) return;

        projectDisplay(actor, target, tag, display);
        if ("minecraft:hopper_minecart".equals(type)) {
            if (NUMERIC.equals(target)) {
                if (tag.has("Enabled") && !enabled(tag, "Enabled"))
                    throw new IOException("Target cannot persist a disabled hopper minecart");
                tag.remove("Enabled");
            }
            if (TRAILS.equals(target)) {
                if (tag.has(COOLDOWN)) carry.raw(PARKED_COOLDOWN, tag.raw(COOLDOWN));
                tag.remove(COOLDOWN);
            } else {
                if (!tag.has(COOLDOWN)) tag.raw(COOLDOWN, carry.raw(PARKED_COOLDOWN));
                carry.remove(PARKED_COOLDOWN);
            }
        } else if ("minecraft:spawner_minecart".equals(type)) {
            replace(tag, SPAWNER, SpawnerPayloads.project(fields(tag, SPAWNER), actor.version, target));
        } else if (commandCart(type)) {
            replace(tag, COMMAND, Phase2FunctionalPayloads.project("minecraft:command_block", fields(tag, COMMAND),
                    actor.version, target));
        }
    }

    private static void projectDisplay(WorldObjects.Actor actor, String target, SnbtFields tag, DisplayProject display)
            throws IOException {
        if (!enabled(tag, "CustomDisplayTile")) {
            if (!fields(tag, DISPLAY).empty() || tag.has("DisplayOffset"))
                throw new IOException("Vehicle display state has no active display");
            tag.remove("CustomDisplayTile");
            return;
        }
        if (display == null || !tag.has("DisplayOffset")) throw new IOException("Missing native vehicle display projection");
        SnbtFields nativeDisplay = fields(tag, DISPLAY);
        String state;
        if (legacy(actor.version)) {
            if (actor.portableVehicleDisplay == null) throw new IOException("Missing source registry for vehicle display");
            SnbtFields evidence = SnbtFields.parse(actor.portableVehicleDisplay);
            if (!evidence.compound("native").toString().equals(nativeDisplay.toString()))
                throw new IOException("Vehicle display changed after native capture");
            state = evidence.raw("state");
        } else {
            if (nativeDisplay.keys().size() != 1) throw new IOException("Ambiguous native vehicle display");
            state = nativeDisplay.raw("DisplayState");
        }
        validateDisplayState(state);
        try {
            SnbtFields projected = display.apply(state);
            if (projected == null || (legacy(target)
                    ? projected.keys().size() != 2 || !projected.has("DisplayTile") || !projected.has("DisplayData")
                    : projected.keys().size() != 1 || !projected.has("DisplayState")))
                throw new IOException("Target cannot persist vehicle display");
            replace(tag, DISPLAY, projected);
        } catch (Exception unrepresentable) {
            throw new IOException("Vehicle display failed native projection", unrepresentable);
        }
    }

    private static void validateDisplayState(String raw) throws IOException {
        if (raw == null) throw new IOException("Missing vehicle display state");
        SnbtFields state = SnbtFields.parse(raw);
        if (!state.get("Name").matches("minecraft:[a-z0-9_/]+")
                || !Arrays.asList("Name", "Properties").containsAll(state.keys()))
            throw new IOException("Vehicle display has no portable vanilla state");
        BlockSemantics.properties(state);
    }

    /** Terrain decoding may discard derived states. The minecart has no surrounding blocks to restore them. */
    public static boolean sameLegacyDisplay(String requested, String encoded) throws IOException {
        SnbtFields first = SnbtFields.parse(BlockSemantics.normalize(requested));
        SnbtFields second = SnbtFields.parse(BlockSemantics.normalize(encoded));
        if (second.has("NexusLegacyVersion") || !first.get("Name").equals(second.get("Name"))) return false;
        Map<String, String> before = BlockSemantics.properties(first);
        Map<String, String> after = BlockSemantics.properties(second);
        before.remove("waterlogged", "false");
        after.remove("waterlogged", "false");
        return before.equals(after);
    }

    private static boolean enabled(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key)) return false;
        String raw = tag.raw(key);
        if (!raw.matches("[01][bB]|true|false")) throw new IOException("Invalid vehicle flag " + key);
        return "1b".equalsIgnoreCase(raw) || "true".equals(raw);
    }

    private static SnbtFields fields(SnbtFields tag, String[] names) {
        SnbtFields result = new SnbtFields();
        for (String name : names) result.raw(name, tag.raw(name));
        return result;
    }

    private static void replace(SnbtFields target, String[] names, SnbtFields replacement) throws IOException {
        if (replacement == null) throw new IOException("Vehicle payload cannot change schemas");
        for (String name : names) target.raw(name, replacement.raw(name));
    }

    private static boolean legacy(String version) {
        return NUMERIC.equals(version) || NAMED.equals(version);
    }
}
