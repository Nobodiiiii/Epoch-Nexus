package com.nobodiiiii.nexus.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Persistent fields of vanilla hives and command blocks. Rejected payloads stay with their original block. */
public final class Phase2FunctionalPayloads {
    private static final String OLDEST = "1.7.10", NAMED = "1.12.2";
    private static final Gson LEGACY_COMPONENTS = new Gson();
    private static final Set<String> COMMAND_KEYS = new HashSet<>(Arrays.asList(
            "id", "x", "y", "z", "keepPacked", "Command", "SuccessCount", "CustomName", "TrackOutput", "LastOutput",
            "powered", "conditionMet", "auto", "UpdateLastExecution", "LastExecution"));
    private static final Set<String> HIVE_KEYS = new HashSet<>(Arrays.asList("id", "x", "y", "z", "keepPacked", "FlowerPos", "Bees"));
    private static final Set<String> OCCUPANT_KEYS = new HashSet<>(Arrays.asList("EntityData", "TicksInHive", "MinOccupationTicks"));
    private static final Set<String> BEE_FLAGS = new HashSet<>(Arrays.asList(
            "HasNectar", "HasStung", "CustomNameVisible", "Invulnerable", "Silent", "Glowing", "PersistenceRequired", "NoAI"));
    private static final Set<String> BEE_INTS = new HashSet<>(Arrays.asList("Age", "ForcedAge", "InLove", "AngerTime"));
    private static final Set<String> BEE_UUIDS = new HashSet<>(Arrays.asList("AngryAt", "LoveCause"));
    private static final Set<String> BEE_FLOATS = new HashSet<>(Arrays.asList("Health", "AbsorptionAmount"));
    private static final Set<String> BEE_ATTRIBUTES = new HashSet<>(Arrays.asList(
            "minecraft:generic.max_health", "minecraft:generic.follow_range", "minecraft:generic.knockback_resistance",
            "minecraft:generic.movement_speed", "minecraft:generic.flying_speed", "minecraft:generic.attack_damage",
            "minecraft:generic.attack_speed", "minecraft:generic.armor", "minecraft:generic.armor_toughness", "minecraft:generic.luck"));

    private Phase2FunctionalPayloads() {}

    public static SnbtFields project(String id, SnbtFields source, String sourceVersion, String target) throws IOException {
        if ("canonical".equals(target) || target.equals(sourceVersion)) return source.copy();
        try {
            if ("minecraft:command_block".equals(id)) return command(source, sourceVersion, target);
            if ("minecraft:beehive".equals(id)) return hive(source, target);
        } catch (IOException invalid) {
            // Leave an unverified payload with the original block.
        }
        return null;
    }

    private static SnbtFields command(SnbtFields source, String sourceVersion, String target) throws IOException {
        if (!COMMAND_KEYS.containsAll(source.keys()) || source.has("Command") && !quoted(source.raw("Command"))
                || source.has("SuccessCount") && !typedInt(source, "SuccessCount")) return null;
        String[] flags = {"TrackOutput", "powered", "conditionMet", "auto", "UpdateLastExecution"};
        for (String key : flags) if (source.has(key) && !bool(source, key)) return null;
        boolean toOldest = OLDEST.equals(target), fromOldest = OLDEST.equals(sourceVersion);
        if (source.has("LastExecution") && (toOldest || !enabled(source, "UpdateLastExecution", true)
                || !positiveLong(source.raw("LastExecution")))) return null;

        SnbtFields out = source.copy();
        if (toOldest) {
            for (String key : Arrays.asList("powered", "conditionMet", "auto")) {
                if (enabled(source, key, false)) return null;
                out.remove(key);
            }
            if (!enabled(source, "UpdateLastExecution", true)) return null;
            out.remove("UpdateLastExecution");
        }
        if (source.has("CustomName")) {
            if (!quoted(source.raw("CustomName")) || sourceVersion == null || sourceVersion.isEmpty()) return null;
            boolean fromPlain = fromOldest || NAMED.equals(sourceVersion), toPlain = toOldest || NAMED.equals(target);
            String name = source.get("CustomName");
            if (fromPlain && !toPlain) out.put("CustomName", SignPayloads.legacyLiteral(name));
            else if (!fromPlain) {
                String literal = plainComponent(name);
                if (literal == null && toPlain) return null;
                if (literal != null) out.put("CustomName", toPlain ? literal : SignPayloads.legacyLiteral(literal));
            }
        }
        if (source.has("LastOutput")) {
            if (!quoted(source.raw("LastOutput")) || !toOldest && !enabled(source, "TrackOutput", true)) return null;
            String text = plainComponent(source.get("LastOutput"));
            if (text != null) out.put("LastOutput", plainOutput(text, target));
            else if (toOldest || fromOldest) return null;
        }
        for (String key : Arrays.asList("Command", "CustomName", "LastOutput"))
            if (out.has(key) && NbtStringParts.split(out.get(key)).size() != 1) return null;
        return out;
    }

    private static String plainOutput(String text, String target) {
        if (OLDEST.equals(target)) return LEGACY_COMPONENTS.toJson(text);
        if (NAMED.equals(target)) {
            JsonObject component = new JsonObject();
            component.addProperty("text", text);
            return LEGACY_COMPONENTS.toJson(component);
        }
        return SignPayloads.legacyLiteral(text);
    }

    private static SnbtFields hive(SnbtFields source, String target) throws IOException {
        if (!Arrays.asList("1.16.5", "1.18.2", "1.20.1").contains(target) || !HIVE_KEYS.containsAll(source.keys())
                || source.has("FlowerPos") && !position(source.compound("FlowerPos"))) return null;
        if (!source.has("Bees")) return source.copy();
        List<String> occupants = SnbtFields.list(source.raw("Bees"));
        if (occupants.size() > 3) return null;
        for (String raw : occupants) {
            SnbtFields occupant = SnbtFields.parse(raw);
            if (!occupant.keys().equals(OCCUPANT_KEYS) || !nonnegativeInt(occupant, "TicksInHive")
                    || !nonnegativeInt(occupant, "MinOccupationTicks") || !simpleBee(occupant.compound("EntityData"))) return null;
        }
        return source.copy();
    }

    private static boolean simpleBee(SnbtFields bee) throws IOException {
        if (!"minecraft:bee".equals(bee.get("id"))) return false;
        for (String key : bee.keys()) {
            if (BEE_FLAGS.contains(key) && bool(bee, key) || BEE_INTS.contains(key) && typedInt(bee, key)
                    || BEE_FLOATS.contains(key) && finite(bee.raw(key), "fF") || BEE_UUIDS.contains(key) && uuid(bee, key)) continue;
            switch (key) {
                case "id": break;
                case "FlowerPos": if (!position(bee.compound(key))) return false; break;
                case "CustomName": if (!quoted(bee.raw(key)) || plainComponent(bee.get(key)) == null) return false; break;
                case "Attributes": if (!simpleAttributes(bee.raw(key))) return false; break;
                default: return false;
            }
        }
        return true;
    }

    private static boolean simpleAttributes(String raw) throws IOException {
        Set<String> seen = new HashSet<>();
        for (String attribute : SnbtFields.list(raw)) {
            SnbtFields value = SnbtFields.parse(attribute);
            String name = value.get("Name");
            if (!BEE_ATTRIBUTES.contains(name) || !seen.add(name) || value.keys().size() != 2 || !finite(value.raw("Base"), "dD"))
                return false;
        }
        return true;
    }

    private static boolean quoted(String raw) {
        return raw != null && (raw.startsWith("\"") || raw.startsWith("'"));
    }

    private static String plainComponent(String component) {
        try {
            JsonElement value = new JsonParser().parse(component);
            if (component.trim().startsWith("\"") && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString())
                return value.getAsString();
            if (value.isJsonObject() && value.getAsJsonObject().entrySet().size() == 1) {
                JsonElement text = value.getAsJsonObject().get("text");
                if (text != null && text.isJsonPrimitive() && text.getAsJsonPrimitive().isString()) return text.getAsString();
            }
        } catch (RuntimeException invalid) {
            return null;
        }
        return null;
    }

    private static boolean position(SnbtFields position) throws IOException {
        return position.keys().size() == 3 && typedInt(position, "X") && typedInt(position, "Y") && typedInt(position, "Z");
    }

    private static boolean typedInt(SnbtFields tag, String key) throws IOException {
        if (!tag.has(key) || !tag.raw(key).matches("[-+]?[0-9]+")) return false;
        tag.integer(key, 0); // Also enforce the signed 32-bit range.
        return true;
    }

    private static boolean nonnegativeInt(SnbtFields tag, String key) throws IOException {
        return typedInt(tag, key) && tag.integer(key, -1) >= 0;
    }

    private static boolean bool(SnbtFields tag, String key) {
        return tag.has(key) && tag.raw(key).matches("[01][bB]|true|false");
    }

    private static boolean enabled(SnbtFields tag, String key, boolean fallback) {
        if (!tag.has(key)) return fallback;
        return "true".equals(tag.raw(key)) || "1b".equalsIgnoreCase(tag.raw(key));
    }

    private static boolean positiveLong(String raw) {
        if (!raw.matches("[+]?[0-9]+[lL]")) return false;
        try { return Long.parseLong(raw.substring(0, raw.length() - 1)) > 0; }
        catch (NumberFormatException invalid) { return false; }
    }

    private static boolean finite(String raw, String suffix) {
        if (raw == null || raw.isEmpty() || suffix.indexOf(raw.charAt(raw.length() - 1)) < 0) return false;
        try { return Double.isFinite(Double.parseDouble(raw.substring(0, raw.length() - 1))); }
        catch (NumberFormatException invalid) { return false; }
    }

    private static boolean uuid(SnbtFields tag, String key) throws IOException {
        if (!tag.raw(key).startsWith("[I;")) return false;
        NbtUuid.read(tag, key);
        return true;
    }
}
