package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.nobodiiiii.nexus.bridge.GameVersion.Feature.*;

/** Codec support and runnable adapters are deliberately separate. No version ordering or guesses. */
public enum GameVersion {
    CLASSIC("1.7.10", 0, 0, 256, 23, NATIVE_BOX, SYNC_TERRAIN, BLOCK_CALLS, LEGACY_LEVEL_DATA),
    COLOR("1.12.2", 1343, 0, 256, 27, NATIVE_BOX, SYNC_TERRAIN, BLOCK_CALLS, LEGACY_LEVEL_DATA, END_GATEWAY),
    NETHER("1.16.5", 2586, 0, 256, 32, NATIVE_BOX, SYNC_TERRAIN, BLOCK_CALLS, FLAT_STRUCTURES, END_GATEWAY, BEEHIVES, CAMPFIRES, VILLAGER_DATA, ARROW_ANCHORS),
    CAVES("1.18.2", 2975, -64, 320, 32, COLUMNS, NATIVE_BOX, BLOCK_CALLS, FLAT_STRUCTURES,
        END_GATEWAY, BEEHIVES, CAMPFIRES, VILLAGER_DATA, ARROW_ANCHORS, FILTERED_BOOKS,
        FORGE_EFFECT_IDS, GROUPED_XP, PROJECTILE_SHOT, BYTE_FIREBALL_POWER, DRAGON_DEATH, ENDERMITE, REMOVAL_REASON),
    TRAILS("1.20.1", 3465, -64, 320, 33, COLUMNS, NATIVE_BOX, BLOCK_CALLS,
        END_GATEWAY, BEEHIVES, CAMPFIRES, VILLAGER_DATA, ARROW_ANCHORS, FILTERED_BOOKS,
        FORGE_EFFECT_IDS, GROUPED_XP, PROJECTILE_SHOT, BYTE_FIREBALL_POWER, DRAGON_DEATH, ENDERMITE, ARCHAEOLOGY,
        TWO_SIDED_SIGNS, ARMOR_TRIMS, INTEGER_EFFECT_IDS, JUKEBOX_PLAYBACK, SKULL_SOUND, CHISELED_BOOKSHELVES, REMOVAL_REASON),
    TRIALS("1.21.1", 3955, -64, 320, 39, COLUMNS, NATIVE_BOX, BLOCK_CALLS,
        END_GATEWAY, BEEHIVES, CAMPFIRES, VILLAGER_DATA, ARROW_ANCHORS, FILTERED_BOOKS,
        GROUPED_XP, PROJECTILE_SHOT, BYTE_FIREBALL_POWER, DRAGON_DEATH, ENDERMITE,
        TWO_SIDED_SIGNS, ARMOR_TRIMS, SKULL_SOUND, CHISELED_BOOKSHELVES, ITEM_COMPONENTS, SCORE_FORMATS, EFFECT_EVENTS, REMOVAL_REASON);

    public enum Feature {
        BLOCK_CALLS, SYNC_TERRAIN,
        COLUMNS, NATIVE_BOX, LEGACY_LEVEL_DATA, FLAT_STRUCTURES, END_GATEWAY, BEEHIVES, CAMPFIRES, VILLAGER_DATA, ARROW_ANCHORS,
        FILTERED_BOOKS, FORGE_EFFECT_IDS, GROUPED_XP, PROJECTILE_SHOT, BYTE_FIREBALL_POWER, DRAGON_DEATH, ENDERMITE, ARCHAEOLOGY,
        TWO_SIDED_SIGNS, ARMOR_TRIMS, INTEGER_EFFECT_IDS, JUKEBOX_PLAYBACK, SKULL_SOUND, CHISELED_BOOKSHELVES, ITEM_COMPONENTS, SCORE_FORMATS,
        EFFECT_EVENTS, REMOVAL_REASON
    }

    private static final Map<String, GameVersion> BY_ID = Arrays.stream(values())
        .collect(Collectors.toUnmodifiableMap(GameVersion::id, Function.identity()));
    public static final List<String> CODECS = Arrays.stream(values()).map(GameVersion::id).toList();

    // Offer only default builds before discovery. A live peer supplies its actual loader.
    public static final List<String> ACTIVE = List.of(TRAILS.id, TRIALS.id, COLOR.id);
    public static boolean terrainPair(String host,String peer) {
        return supports(host,NATIVE_BOX) && supports(peer,NATIVE_BOX) && !host.equals(peer);
    }
    public static boolean active(String version, String loader) {
        return runnable(version) && loaders(version).contains(loader);
    }

    public record Height(int minY, int maxY) {
        public int firstSection() { return minY >> 4; }
        public int endSection() { return maxY >> 4; }
        public boolean includes(int section) { return section >= firstSection() && section < endSection(); }
    }

    private final String id;
    private final int dataVersion, effectLimit;
    private final Height height;
    private final Set<Feature> features;

    GameVersion(String id, int dataVersion, int floor, int ceiling, int effectLimit, Feature... features) {
        this.id = id;
        this.dataVersion = dataVersion;
        this.height = new Height(floor, ceiling);
        this.effectLimit = effectLimit;
        this.features = Set.of(features);
    }

    public String id() { return id; }
    public static boolean persistentPickupOwner(String version) {
        return find(version) == TRAILS || find(version) == TRIALS;
    }

    public int effectLimit() { return effectLimit; }
    public int dataVersion() {
        if (dataVersion == 0 && this != CLASSIC) throw new IllegalArgumentException("Unsupported save format version: " + id);
        return dataVersion;
    }
    public boolean supports(Feature feature) { return features.contains(feature); }
    public static boolean supports(String version, Feature feature) {
        GameVersion profile = find(version);
        return profile != null && profile.supports(feature);
    }
    public static boolean runnable(String version) { return supports(version, COLUMNS) || supports(version, NATIVE_BOX); }
    public static List<String> targets(String local) {
        return ACTIVE.stream().filter(id -> !id.equals(local)).toList();
    }

    /** Runtime alternatives share the same world format and game identity. */
    public static List<String> loaders(String version) {
        if (find(version) == TRIALS) return List.of("NeoForge");
        return find(version) == COLOR ? List.of("Forge", "Cleanroom") : List.of("Forge");
    }

    public static String display(String version, String loader) {
        return loaders(version).size() > 1 && loader != null && !loader.isEmpty() ? version + " " + loader : version;
    }

    public static Height sharedHeight(String local, String remote) {
        Height a = require(local).height, b = require(remote).height;
        return new Height(Math.max(a.minY, b.minY), Math.min(a.maxY, b.maxY));
    }

    public static GameVersion find(String version) { return version == null ? null : BY_ID.get(version); }
    public static GameVersion require(String version) {
        var profile = find(version);
        if (profile == null) throw new IllegalArgumentException("Unknown game version: " + version);
        return profile;
    }
    /** Historical pages without a version have the legacy height. Never use this fallback to admit a peer. */
    public static Height height(String version) {
        GameVersion profile = find(version);
        return profile == null ? CLASSIC.height : profile.height;
    }
}
