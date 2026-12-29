package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.regex.Pattern;

/** Fields of simple tiles whose identity and orientation are projected by BlockPayloads. */
public final class Phase2DecorativePayloads {
    private static final String BANNER = "minecraft:banner";
    private static final String ENCHANTING_TABLE = "minecraft:enchanting_table";
    private static final String LEGACY_NAME = "NexusLegacyBlockCustomNameV1";
    private static final String NAME = "CustomName";
    private static final String SKULL = "minecraft:skull";
    private static final String SKULL_SOUND = "note_block_sound";
    private static final Pattern SOUND_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    private Phase2DecorativePayloads() {}

    public static void markLegacyName(SnbtFields data, String source) throws IOException {
        String id = data.get("id");
        if (legacy(source) && (BANNER.equals(id) || ENCHANTING_TABLE.equals(id))
                && data.has(NAME) && !data.has(LEGACY_NAME)) {
            data.put(LEGACY_NAME, ItemMetadata.text(data, NAME));
            data.remove(NAME);
        }
    }

    /** The caller retains the pre-projection state and tile whenever this check fails. */
    public static boolean project(String id, SnbtFields data, String source, String target) {
        try {
            boolean canonical = "canonical".equals(target);
            switch (id) {
                case BANNER:
                    if ("1.7.10".equals(target)) return false;
                    if (!canonical) ItemMetadata.bannerPatterns(data, false, legacy(target), true);
                    return name(data, source, target);
                case ENCHANTING_TABLE:
                    return name(data, source, target);
                case SKULL:
                    return canonical || skull(data, target);
                case "minecraft:comparator":
                    return canonical || comparator(data);
                case "minecraft:bell":
                    return !legacy(target);
                // The unlisted tile payloads pass through the native reader and verifier unchanged.
                default:
                    return true;
            }
        } catch (IOException | IllegalArgumentException malformed) {
            return false;
        }
    }

    private static boolean name(SnbtFields data, String source, String target) throws IOException {
        boolean marked = data.has(LEGACY_NAME);
        if (marked && data.has(NAME)) return false;
        if ("canonical".equals(target)) {
            markLegacyName(data, source);
            return true;
        }
        if (!marked && !data.has(NAME)) return true;
        String name = ItemMetadata.text(data, marked ? LEGACY_NAME : NAME);
        boolean literal = marked || legacy(source);
        boolean old = legacy(target);
        String plain = literal ? name : ItemMetadata.plain(name);
        if (old && plain == null) return false;
        String projected = old ? plain : modernName(name, plain);
        if (NbtStringParts.split(projected).size() != 1) return false;
        data.remove(LEGACY_NAME);
        if (old && projected.isEmpty()) data.remove(NAME);
        else data.put(NAME, projected);
        return true;
    }

    private static String modernName(String source, String plain) {
        return plain == null ? ItemMetadata.modernText(source) : SignPayloads.legacyLiteral(plain);
    }

    private static boolean skull(SnbtFields data, String target) throws IOException {
        if (data.has(SKULL_SOUND) && (!GameVersion.supports(target, GameVersion.Feature.SKULL_SOUND)
                || !SOUND_ID.matcher(ItemMetadata.text(data, SKULL_SOUND)).matches())) return false;
        String sourceKey = null;
        for (String candidate : new String[] {"Owner", "SkullOwner", "ExtraType"}) {
            if (!data.has(candidate)) continue;
            if (sourceKey != null) return false;
            sourceKey = candidate;
        }
        if (sourceKey != null) {
            boolean old = legacy(target);
            SnbtFields profile = ItemMetadata.profile(data, sourceKey, old);
            data.remove(sourceKey);
            data.raw(old ? "Owner" : "SkullOwner", profile.toString());
        }
        return true;
    }

    private static boolean comparator(SnbtFields data) throws IOException {
        if (!data.has("OutputSignal")) return true;
        String raw = data.raw("OutputSignal");
        if (!raw.matches("[-+]?[0-9]+[bBsSlL]?")) return false;
        int signal = data.integer("OutputSignal", -1);
        if (signal < 0 || signal > 15) return false;
        data.number("OutputSignal", signal);
        return true;
    }

    private static boolean legacy(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }
}
