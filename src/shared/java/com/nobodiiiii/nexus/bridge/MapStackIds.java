package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Portable filled-map item IDs share the current map file's integer allocation. */
public final class MapStackIds {
    public static final String ID = "minecraft:filled_map";

    private MapStackIds() {}

    public static String captureLegacy(String raw) {
        try {
            SnbtFields item = SnbtFields.parse(raw);
            if (!ID.equals(item.get("id"))) return raw;
            SnbtFields tag = item.compound("tag");
            int damage = item.has("Damage") ? getId(item, "Damage", "[-+]?[0-9]+[sS]") : 0;
            if (damage > Short.MAX_VALUE || tag.has("map") && getId(tag, "map", "[-+]?[0-9]+") != damage)
                return raw;
            tag.number("map", damage);
            item.remove("Damage");
            item.raw("tag", tag.toString());
            return item.toString();
        } catch (IOException invalid) {
            // Conflicting legacy encodings retain the full source stack for the unavailable-item path.
            return raw;
        }
    }

    public static String projectLegacy(String raw) {
        try {
            SnbtFields item = SnbtFields.parse(raw);
            SnbtFields tag = item.compound("tag");
            if (item.has("Damage")) throw new IOException("Conflicting map ID evidence");
            int id = getId(tag, "map", "[-+]?[0-9]+");
            if (id > Short.MAX_VALUE) throw new IOException("Map ID exceeds the legacy range");
            item.raw("Damage", id + "s");
            tag.remove("map");
            item.raw("tag", tag.empty() ? null : tag.toString());
            return item.toString();
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Filled map cannot use legacy Damage", invalid);
        }
    }

    public static void validateModern(String raw) {
        try {
            SnbtFields item = SnbtFields.parse(raw);
            if (item.has("Damage")) throw new IOException("Conflicting map ID evidence");
            SnbtFields tag = item.compound("tag");
            // Vanilla accepts a command-created filled map without a map reference.
            if (tag.has("map")) getId(tag, "map", "[-+]?[0-9]+");
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Filled map cannot use its portable map ID", invalid);
        }
    }

    private static int getId(SnbtFields tag, String key, String format) throws IOException {
        String raw = tag.raw(key);
        if (raw == null || !raw.matches(format)) throw new IOException("Invalid map ID type");
        int id = tag.integer(key, -1);
        if (id < 0) throw new IOException("Invalid map ID");
        return id;
    }
}
