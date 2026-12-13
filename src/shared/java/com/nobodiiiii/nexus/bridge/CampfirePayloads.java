package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Wire fields for campfire recipe evidence. The adapters consume them before native load. */
public final class CampfirePayloads {
    public static final String ID = "minecraft:campfire";
    public static final int SLOTS = 4;
    public static final String RECIPES = "NexusCampfireRecipes";
    public static final String SOURCE = "NexusCampfireSource";

    private CampfirePayloads() {}

    static String containerId(String block) {
        return block.equals("minecraft:soul_campfire") ? ID : block;
    }

    static boolean supported(String version) {
        return "1.16.5".equals(version) || "1.18.2".equals(version) || "1.20.1".equals(version);
    }

    static boolean projectSource(SnbtFields tag, String source, String target) throws IOException {
        if (!supported(target)) return true;
        if (!tag.has(SOURCE)) {
            if (supported(source)) tag.put(SOURCE, source);
            return true;
        }
        String raw = tag.raw(SOURCE);
        String carried = tag.get(SOURCE);
        return (raw.startsWith("\"") || raw.startsWith("'")) && supported(carried)
                && (!CookingPayloads.knownVersion(source) || source.equals(carried));
    }

    /** Vanilla retains old counters on empty slots and resets them on the next insertion. */
    public static void verifyTimers(int[] times, int[] totals, int occupiedSlots) throws IOException {
        if (times.length != SLOTS || totals.length != SLOTS) throw new IOException("Campfire requires four timer pairs");
        for (int slot = 0; slot < SLOTS; slot++) {
            if (times[slot] < 0 || totals[slot] < 0 || (occupiedSlots & (1 << slot)) != 0 && totals[slot] == 0)
                throw new IOException("Invalid campfire timer at slot " + slot);
        }
    }
}
