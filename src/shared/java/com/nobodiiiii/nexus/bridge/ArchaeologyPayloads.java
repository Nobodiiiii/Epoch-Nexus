package com.nobodiiiii.nexus.bridge;

/** Stock archaeology block entities and their placeable item IDs. */
public final class ArchaeologyPayloads {
    public static final String BRUSHABLE_BLOCK = "minecraft:brushable_block";
    public static final String DECORATED_POT = "minecraft:decorated_pot";

    private ArchaeologyPayloads() {}

    public static boolean supported(String version) {
        return GameVersion.supports(version, GameVersion.Feature.ARCHAEOLOGY);
    }

    public static String tileIdForBlock(String block) {
        if ("minecraft:suspicious_sand".equals(block) || "minecraft:suspicious_gravel".equals(block))
            return BRUSHABLE_BLOCK;
        return DECORATED_POT.equals(block) ? DECORATED_POT : "";
    }

    public static boolean isTile(String id) {
        return BRUSHABLE_BLOCK.equals(id) || DECORATED_POT.equals(id);
    }

    public static boolean isBlockItem(String id) {
        return !tileIdForBlock(id).isEmpty();
    }
}
