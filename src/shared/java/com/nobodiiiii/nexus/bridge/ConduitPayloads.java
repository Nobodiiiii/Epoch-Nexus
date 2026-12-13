package com.nobodiiiii.nexus.bridge;

/** Checks the native conduit target UUID. */
public final class ConduitPayloads {
    public static final String ID = "minecraft:conduit";

    private ConduitPayloads() {}

    static boolean project(SnbtFields tag) throws java.io.IOException {
        if (!tag.has("Target")) return true;
        String raw = tag.raw("Target");
        if (!raw.startsWith("[I;") || !raw.endsWith("]")) return false;
        String[] parts = raw.substring(3, raw.length() - 1).split(",", -1);
        if (parts.length != 4) return false;
        try {
            for (String part : parts) Integer.parseInt(part.trim());
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }
}
