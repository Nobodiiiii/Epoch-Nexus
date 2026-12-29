package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.GameVersion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** The right edge follows the native advancement tabs. */
record InventoryTab(InventoryTarget target, int index, int count, boolean selected) {
    static final String TOOLTIP = "epoch_nexus.inventory.switch";
    static final int WIDTH = 32, HEIGHT = 28, OVERLAP = 4;
    static final int ICON_X = 6, ICON_Y = 5;

    // Only the tab strip includes the native inventory being drawn. Handoff and
    // connection code still see just the actual destinations.
    static List<InventoryTab> entries() {
        var platform = ZoneLocalSession.platform();
        String version = platform.version(), loader = platform.loader();
        var current = new InventoryTarget(version, loader, System.getProperty("nexus.instanceId", ""),
            GameVersion.display(version, loader));
        var targets = new ArrayList<>(ZoneLocalSession.inventoryTargets());
        targets.add(current);
        // Stable sort preserves discovery's loader and instance order within each version.
        targets.sort(Comparator.comparing(InventoryTarget::version, InventoryTab::newestFirst));
        var tabs = new ArrayList<InventoryTab>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            var target = targets.get(i);
            tabs.add(new InventoryTab(target, i, targets.size(), target == current));
        }
        return tabs;
    }

    private static int newestFirst(String left, String right) {
        String[] a = left.split("\\."), b = right.split("\\.");
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            int order = Integer.compare(Integer.parseInt(b[i]), Integer.parseInt(a[i]));
            if (order != 0) return order;
        }
        return Integer.compare(b.length, a.length);
    }

    String tooltipKey() { return selected ? "epoch_nexus.inventory.current" : TOOLTIP; }

    int left(int right, int screenWidth) {
        return Math.min(right - OVERLAP, screenWidth - WIDTH);
    }

    int top(int guiTop, int screenHeight) {
        // The creative categories also own the pixel at guiTop.
        return Math.max(0, Math.min(guiTop + 1, screenHeight - count * HEIGHT)) + index * HEIGHT;
    }

    int part() { return index == 0 ? 0 : index == count - 1 ? 2 : 1; }

    String shortVersion() {
        String version = target.version();
        int patch = version.lastIndexOf('.');
        return patch > 0 ? version.substring(0, patch) : version;
    }
}
