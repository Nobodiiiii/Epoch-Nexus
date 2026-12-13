package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Translates only fields with equivalent meanings in the destination cooking device. */
final class CookingPayloads {
    static final String SOURCE = "NexusCookingSource";

    private CookingPayloads() {}

    static boolean furnace(String id) {
        return id.equals("minecraft:furnace") || id.equals("minecraft:blast_furnace") || id.equals("minecraft:smoker");
    }

    static boolean device(String id) {
        return furnace(id) || id.equals("minecraft:brewing_stand");
    }

    static boolean knownVersion(String version) {
        return old(version) || "1.16.5".equals(version) || "1.18.2".equals(version) || "1.20.1".equals(version);
    }

    private static boolean old(String version) {
        return "1.7.10".equals(version) || "1.12.2".equals(version);
    }

    static boolean project(String id, SnbtFields tag, String source, String target) {
        try {
            if (tag.has(SOURCE)) {
                String carried = tag.get(SOURCE);
                String raw = tag.raw(SOURCE);
                if (!(raw.startsWith("\"") || raw.startsWith("'")) || !knownVersion(carried)
                        || knownVersion(source) && !source.equals(carried)) return false;
                source = carried;
                tag.remove(SOURCE);
            }
            return furnace(id) ? furnace(tag, source, target) : brew(tag, source, target);
        } catch (IOException | NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean furnace(SnbtFields tag, String source, String target) throws IOException {
        boolean sourceShort = "1.7.10".equals(source) || !knownVersion(source) && shortTimers(tag);
        boolean targetShort = "1.7.10".equals(target);
        boolean usesLedger = knownVersion(source) ? !old(source) : tag.has("RecipesUsed");
        // The old slot pays XP by output item. The newer slot pays and clears a recipe ledger.
        boolean targetUsesLedger = !old(target);
        if (usesLedger != targetUsesLedger && slotPresent(tag, 2)) return false;
        if (old(target) && tag.has("RecipesUsed")) {
            if (!tag.compound("RecipesUsed").empty()) return false;
            tag.remove("RecipesUsed");
        }

        int cook = timer(tag, "CookTime", sourceShort, targetShort, old(target));
        timer(tag, "BurnTime", sourceShort, targetShort, old(target));
        // A fed 1.7 furnace starts its fixed 200-tick recipe without an input-slot edit.
        int derived = cook > 0 || slotPresent(tag, 0) ? 200 : 0;
        if (targetShort && tag.has("CookTimeTotal")) {
            if (number(tag, "CookTimeTotal", "", 0) != derived) return false;
            tag.remove("CookTimeTotal");
        } else if (!targetShort && sourceShort && !tag.has("CookTimeTotal")) {
            tag.number("CookTimeTotal", derived);
        } else if (!targetShort && old(target) && tag.has("CookTimeTotal")
                && !withinShort(number(tag, "CookTimeTotal", "", 0))) {
            return false;
        }
        return true;
    }

    private static boolean brew(SnbtFields tag, String source, String target) throws IOException {
        int ticks = number(tag, "BrewTime", "[sS]", 0);
        // Vanilla reload does not retain the ingredient witness used by the running brew.
        if (!withinShort(ticks) || ticks > 0 && !target.equals(source)) return false;
        int fuel = number(tag, "Fuel", "[bB]", 0);
        if (fuel < Byte.MIN_VALUE || fuel > Byte.MAX_VALUE) return false;
        if ("1.7.10".equals(target)) {
            if (fuel != 0 || slotPresent(tag, 4)) return false;
            tag.remove("Fuel");
        } else if ("1.7.10".equals(source) && !tag.has("Fuel")) {
            tag.raw("Fuel", "0b");
        }
        return true;
    }

    private static int timer(SnbtFields tag, String key, boolean sourceShort, boolean targetShort,
                             boolean targetNarrow) throws IOException {
        if (!tag.has(key)) return 0;
        int value = number(tag, key, sourceShort ? "[sS]" : "", 0);
        if ((sourceShort || targetNarrow) && !withinShort(value)) throw new IOException("Furnace timer out of range");
        if (sourceShort != targetShort) tag.raw(key, Integer.toString(value) + (targetShort ? "s" : ""));
        return value;
    }

    private static boolean shortTimers(SnbtFields tag) {
        for (String key : new String[]{"BurnTime", "CookTime"})
            if (tag.has(key)) return tag.raw(key).matches("[-+]?[0-9]+[sS]");
        return false;
    }

    private static boolean withinShort(int value) { return value >= Short.MIN_VALUE && value <= Short.MAX_VALUE; }

    private static int number(SnbtFields tag, String key, String suffix, int fallback) throws IOException {
        if (!tag.has(key)) return fallback;
        String raw = tag.raw(key);
        if (!raw.matches("[-+]?[0-9]+" + suffix)) throw new IOException("Unexpected cooking field type: " + key);
        return Integer.parseInt(suffix.isEmpty() ? raw : raw.substring(0, raw.length() - 1));
    }

    private static boolean slotPresent(SnbtFields tag, int slot) throws IOException {
        if (!tag.has("Items")) return false;
        for (String entry : SnbtFields.list(tag.raw("Items")))
            if (number(SnbtFields.parse(entry), "Slot", "[bB]", -1) == slot) return true;
        return false;
    }
}
