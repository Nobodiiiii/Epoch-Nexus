package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

/** Checks menu content and geometry without a running game, window or input device. */
final class NexusPanelTest {
    static void run() {
        var target = new ZonePanelState.Target("internal-id", "internal-name", "1.18.2", "", "menu", true, false, "");
        var available = new ZonePanelState.View(List.of(target), Set.of(), "", "wgl", "", true, true);
        var chunk = new ChunkKey(-2, 4);
        var home = new NexusPanel(null, NexusScreen.Tab.GRID, null);
        home.position(chunk.x, chunk.z, 90);
        verify(home);
        home.state.update(available);
        home.state.select(target);
        verify(home);
        home.state.add(chunk);
        check(verify(home).slots.size() == 2 && home.back() && home.state.confirmation() == null,
            "The confirmation replaces the home controls and is cancellable");
        var draft = ZoneBounds.blockBox(-5, 61, 8, 4, 67, 13);
        for (String phase : List.of("CREATING", "ACTIVE", "DEGRADED", "UNLOCKING")) {
            var box = new ZonePanelState.Box(UUID.randomUUID(), draft, phase);
            home.state.update(new ZonePanelState.View(List.of(target), Set.of(), target.id(), "ext",
                "java.io.IOException: 127.0.0.1:49310", false, true, box));
            verify(home);
            if (box.creating()) {
                home.state.requestUnlockAll();
                check(verify(home).slots.size() == 2 && home.back(), "Cancel creation with a single prompt");
            }
        }
        var map = new NexusPanel(null, NexusScreen.Tab.CHUNKS, null);
        map.position(chunk.x, chunk.z, 90);
        map.state.update(new ZonePanelState.View(List.of(target), Set.of(chunk), target.id(), "ext", "", true, true));
        var grid = verify(map);
        check(grid.slots.size() == 82 && grid.slots.get(40).label().contains("←") && grid.slots.get(40).enabled(),
            "The map retains all 81 chunks, the player's heading and Back");
        check(map.back() && !map.back(), "Back returns to the menu before closing");
        var stored = new NexusPanel(null, NexusScreen.Tab.STORED, null);
        verify(stored);
        stored.updateStored(IntStream.range(0, 29).mapToObj(i -> "example:stored_item_" + i + " × 3").toList());
        var firstPage = verify(stored);
        check(stored.scroll(-1) && !verify(stored).labels.equals(firstPage.labels), "Stored items paginate");
        var versions = new NexusPanel(null, NexusScreen.Tab.INSTANCES, null);
        var targets = IntStream.range(0, 12).mapToObj(i -> new ZonePanelState.Target("internal-id-" + i,
            "internal-name", "1.18.2", "", "menu", true, false, "")).toList();
        versions.state.update(new ZonePanelState.View(targets, Set.of(), "", "ext", "", true, true));
        check(verify(versions).slots.get(0).label().contains("#1") && versions.scroll(-1),
            "Version list distinguishes and pages through identical versions");
        verify(versions);
        System.out.println("PASS 原版时区菜单布局、玩家信息、区块地图、确认和翻页");
    }

    private static NexusPanel.Menu verify(NexusPanel panel) {
        NexusPanel.Menu menu = null;
        for (int height : new int[]{180, 360, 240}) {
            int width = height * 4 / 3;
            menu = panel.build(width, height);
            String text = menu.labels.toString() + menu.slots;
            for (var detail : List.of("127.0.0.1", "49310", "IOException", "internal-id", "internal-name", "example:", "FPS"))
                check(!text.contains(detail), "Internal detail in menu: " + detail);
            for (var label : menu.labels)
                check(label.y() >= 0 && label.y() + 9 <= height, "Text outside menu");
            for (int i = 0; i < menu.slots.size(); i++) {
                var a = menu.slots.get(i);
                check(a.width() > 0 && a.height() > 0 && a.x() >= 0 && a.y() >= 0
                    && a.x() + a.width() <= width && a.y() + a.height() <= height, "Button outside menu: " + a);
                for (var label : menu.labels)
                    check(label.y() + 9 <= a.y() || label.y() >= a.y() + a.height(), "Button overlaps label");
                for (int j = 0; j < i; j++) {
                    var b = menu.slots.get(j);
                    check(a.x() + a.width() <= b.x() || b.x() + b.width() <= a.x()
                        || a.y() + a.height() <= b.y() || b.y() + b.height() <= a.y(), "Overlapping buttons");
                }
            }
        }
        return menu;
    }

    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
