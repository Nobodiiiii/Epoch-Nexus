package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Resource names for the six effects stock beacons can remember. */
public final class BeaconPayloads {
    public static final String ID = "minecraft:beacon";
    public static final String UNVERIFIED = "NexusUnverifiedBeaconEffects";
    private static final int[] NUMBERS = {1, 3, 11, 8, 5, 10};
    private static final String[] NAMES = {
            "minecraft:speed", "minecraft:haste", "minecraft:resistance", "minecraft:jump_boost",
            "minecraft:strength", "minecraft:regeneration"
    };

    private BeaconPayloads() {}

    public static String effectName(int vanillaId) {
        if (vanillaId == 0 || vanillaId == -1) return "";
        for (int i = 0; i < NUMBERS.length; i++) if (NUMBERS[i] == vanillaId) return NAMES[i];
        return null;
    }

    public static int effectId(String name) {
        if ("".equals(name)) return 0;
        for (int i = 0; i < NAMES.length; i++) if (NAMES[i].equals(name)) return NUMBERS[i];
        return -1;
    }

    static boolean project(SnbtFields tag) {
        if (tag.has(UNVERIFIED)) return false;
        try {
            if (tag.has("Levels")) {
                int levels = integer(tag.raw("Levels"));
                if (levels < -1 || levels > 4) return false;
            }
            return normalize(tag, "Primary") && normalize(tag, "Secondary");
        } catch (IOException | NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean normalize(SnbtFields tag, String field) throws IOException {
        String raw = tag.raw(field), name;
        if (raw == null) name = "";
        else if (raw.startsWith("\"") || raw.startsWith("'")) name = tag.get(field);
        else name = effectName(integer(raw));
        if (effectId(name) < 0) return false;
        tag.put(field, name);
        return true;
    }

    private static int integer(String raw) throws IOException {
        if (!raw.matches("[-+]?[0-9]+")) throw new IOException("Invalid native beacon integer");
        return Integer.parseInt(raw);
    }
}
