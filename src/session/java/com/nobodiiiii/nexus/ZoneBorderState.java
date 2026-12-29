package com.nobodiiiii.nexus;

import com.google.gson.JsonArray;
import com.nobodiiiii.nexus.box.BlockBoxManifest;

/**
 * Pure logical border display state published by world/session logic and consumed
 * asynchronously by client renderers without cross-layer direct calls.
 */
final class ZoneBorderState {
    record Columns(String mode, String phase, JsonArray columns, int x, int z) {}
    record Box(String mode, BlockBoxManifest manifest) {}

    private static volatile Columns columnState;
    private static volatile Box boxState;
    private static volatile String lastBoxMode = "auto";

    private ZoneBorderState() {}

    static boolean visible(String mode, String phase) {
        if ("ARCHIVED".equals(phase) || "off".equals(mode)) return false;
        return "on".equals(mode) || "ACTIVE".equals(phase) || "CREATING".equals(phase)
            || "DEGRADED".equals(phase) || "UNLOCKING".equals(phase);
    }

    static void setColumns(String mode, String phase, JsonArray columns, int x, int z) {
        if (!visible(mode, phase)) {
            clear();
            return;
        }
        columnState = new Columns(mode, phase, columns == null ? null : columns.deepCopy(), x, z);
    }

    static void setBox(String mode, BlockBoxManifest manifest) {
        String effective = mode == null ? "auto" : mode;
        lastBoxMode = effective;
        if (manifest == null || manifest.bounds().terrain().empty() || !visible(effective, manifest.state().name())) {
            boxState = null;
            return;
        }
        boxState = new Box(effective, manifest);
    }

    static void clearBox() { boxState = null; lastBoxMode = "auto"; }
    static void clear() { columnState = null; clearBox(); }

    static Columns columns() { return columnState; }
    static Box box() { return boxState; }
    static String boxMode() { return lastBoxMode; }
}
