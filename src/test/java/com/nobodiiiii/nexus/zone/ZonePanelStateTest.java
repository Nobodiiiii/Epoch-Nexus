package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.List;
import java.util.Set;

public final class ZonePanelStateTest {
    public static void main(String[] args) {
        var state = new ZonePanelState();
        var center = new ChunkKey(-12, 4);
        check(ZonePanelState.cell(center, 4, 4).equals(center), "grid center");
        check(ZonePanelState.cell(center, 0, 8).equals(new ChunkKey(-16, 8)), "negative and positive grid offsets");
        check(ZonePanelState.cell(new ChunkKey(-ChunkKey.LIMIT, 0), 0, 4) == null, "world edge cell");
        check(state.add(center) == null && state.confirmation() == null, "disconnected");
        var classic = new ZonePanelState.Target("A", "A", "1.12.2", "Forge", "menu", true, false, "");
        var clean = new ZonePanelState.Target("B", "B", "1.12.2", "Cleanroom", "menu", true, false, "");
        state.update(new ZonePanelState.View(List.of(clean, classic), Set.of(), "", "connected", "", true, true));
        check(state.versionLabel(classic).equals("1.12.2 Forge") && state.versionLabel(clean).equals("1.12.2 Cleanroom"),
            "显示加载器，避免两个 1.12.2 实例混淆");
        state.select(clean);
        check(state.toggle(center) == null && state.confirm().value().equals("B"), "选择须绑定到实例而非版本");
        var first = new ZonePanelState.Target("one", "First", "1.18.2", "40.3.12", "local", true, false, "");
        var second = new ZonePanelState.Target("two", "Second", "1.18.2", "40.3.12", "external", true, false, "");
        state.update(new ZonePanelState.View(List.of(first, second), Set.of(), "", "connected", "", true, true));
        check(state.versionLabel(first).equals("1.18.2 #1") && state.versionLabel(second).equals("1.18.2 #2"),
            "同版本多个实例仅显示版本和序号");
        state.update(new ZonePanelState.View(List.of(second, first), Set.of(), "", "connected", "", true, true));
        check(state.versionLabel(second).equals("1.18.2 #2"), "刷新列表顺序不改变序号");
        state.select(second);
        check(state.toggle(center) == null && state.confirmation().value().equals("two"), "first add needs confirmation");
        state.cancel();
        check(state.confirm() == null, "cancelled confirmation");
        state.add(center);
        check(state.confirm().name().equals("createBox") && state.confirm() == null, "one-shot confirmation");
        state.update(new ZonePanelState.View(List.of(first, second), Set.of(center), "one", "gpu", "", false, true));
        state.select(second);
        check(state.selected().equals(first), "bound partner stays selected");
        check(state.toggle(center).name().equals("unlock"), "occupied cell removes");
        check(state.toggle(new ChunkKey(-11, 4)) == null, "a journal layout cannot receive new native columns");
        check(state.border().value().equals("on"), "border toggle");
        state.requestUnlockAll();
        check(state.confirm().name().equals("unlockAll"), "unlock all confirmation");
        var owner = java.util.UUID.randomUUID();
        var column = ZoneBounds.nativeColumn(center, first.version(), owner);
        state.update(new ZonePanelState.View(List.of(first, second), Set.of(), "one", "gpu", "", true, true,
            new ZonePanelState.Box(owner, column, "ACTIVE")));
        check(state.toggle(center).name().equals("releasePart") && state.toggle(center).bounds().partId().equals(owner),
            "whole column is released by stable identity");
        check(state.toggle(new ChunkKey(-11, 4)).bounds().isChunkPart() && state.confirmation() == null,
            "add a second native column to an active layout");

        var draft = ZoneBounds.blockBox(-12, 8, 15, -6, 10, 19);
        var blueprint = new ZonePanelState(draft);
        blueprint.update(new ZonePanelState.View(List.of(first, second), Set.of(), "", "connected", "", true, true));
        blueprint.select(first);
        var create = blueprint.createBox();
        check(blueprint.boxMode() && create.bounds() == draft && create.request().equals(blueprint.createBox().request())
            && blueprint.add(center) == null, "方块盒确认和重试使用同一份草稿与请求 UUID");
        blueprint.select(second);
        check(!blueprint.createBox().request().equals(create.request()) && blueprint.createBox().value().equals("two"),
            "更换目标有独立请求");
        var initial = blueprint.createBox().request();
        var pending = new ZonePanelState.Box(initial, draft, "CREATING");
        blueprint.update(new ZonePanelState.View(List.of(second), Set.of(), "two", "warming", "", false, true, pending));
        check(blueprint.versionLabel(second).equals("1.18.2"), "单个版本不重复显示标签或实例编号");
        blueprint.requestUnlockAll();
        check(blueprint.confirmation().name().equals("cancelBox") && blueprint.confirmation().value().equals(initial.toString()),
            "取消创建必须指向原来的方块盒");
        var hidden = new ZonePanelState.Target("two", "Second", "1.18.2", "", "hidden", false, false, "");
        blueprint.update(new ZonePanelState.View(List.of(hidden), Set.of(), "", "connected", "", true, true));
        check(blueprint.confirm() == null && blueprint.createBox() == null, "旧确认失效且等待客端退出");
        blueprint.update(new ZonePanelState.View(List.of(first, second), Set.of(), "", "connected", "", true, true));
        var retry = blueprint.createBox();
        check(!initial.equals(retry.request()) && retry.equals(blueprint.createBox()), "取消后重新创建用新编号，重复确认仍幂等");
        var active = new ZonePanelState.Box(retry.request(), draft, "DEGRADED");
        blueprint.update(new ZonePanelState.View(List.of(first, second), Set.of(), "two", "warming", "", false, true, active));
        check(blueprint.createBox() == null, "已有方块盒优先显示管理");
        blueprint.requestUnlockAll();
        check(blueprint.confirm().name().equals("unlockBox") && blueprint.confirm() == null, "整盒解锁一次确认");
        blueprint.update(new ZonePanelState.View(List.of(first, second), Set.of(center), "one", "gpu", "", true, true));
        check(!blueprint.boxMode() && blueprint.toggle(center).name().equals("unlock"), "已存在列型区时管理入口始终使用原网格");
        System.out.println("PASS 区块网格与方块盒面板双模式和幂等确认");
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }
}
