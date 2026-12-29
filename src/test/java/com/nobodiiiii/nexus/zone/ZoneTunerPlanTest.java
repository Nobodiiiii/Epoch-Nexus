package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxManifest.State;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZonePanelState.Box;
import com.nobodiiiii.nexus.zone.ZonePanelState.Target;
import com.nobodiiiii.nexus.zone.ZonePanelState.View;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class ZoneTunerPlanTest {
    private static final Target PEER = new Target("peer", "Forge", "1.18.2", "", "menu", true, false, "");

    public static void main(String[] args) {
        var chunk = ZoneBounds.blockBox(-16, -64, 0, -1, 319, 15);
        var initial = new ZoneTunerPlan(chunk, true, null, new ChunkKey(3, 0));
        initial.update(new View(List.of(PEER), Set.of(), "", "connected", "", true, true));
        check(initial.action() == null && initial.canCycle(), "须先选版本");
        initial.cycle();
        check(initial.action().name().equals("createBox") && initial.action().bounds().isChunkPart()
            && initial.action().chunk().equals(new ChunkKey(-1, 0)), "全新存档的区块调谐器使用原生整列");
        var archived = new View(List.of(PEER), Set.of(), "", "connected", "", true, true, null, ZoneBounds.Kind.BLOCK_BOX);
        initial.update(archived);
        var a = initial.action();
        var grid = new ZonePanelState();
        grid.update(archived);
        grid.select(PEER);
        grid.add(initial.chunk());
        var archivedAdd = grid.confirm();
        check(archivedAdd.name().equals("createBox") && archivedAdd.bounds().isChunkPart()
            && archivedAdd.bounds().minY == -64 && archivedAdd.bounds().maxY == 320, "原生存档归档后地图仍使用原生区块");
        check(a.name().equals("createBox") && initial.chunk().equals(new ChunkKey(-1, 0)) && a.bounds().isChunkPart()
            && a.bounds().contains(-1, -64, 0) && a.bounds().contains(-16, 319, 15)
            && !a.bounds().contains(0, 80, 0) && a.request().equals(initial.action().request()), "锁定脚下完整区块和本次请求");
        var manifest = new BlockBoxManifest(a.request(), a.bounds(), "host", PEER.id(), PEER.version(), State.ACTIVE, 3, 1);
        var area = ZoneBounds.blockBox(4, 65, 1, 6, 68, 5);
        var second = new ZoneTunerPlan(area, false, null, null);
        second.update(view(manifest));
        second.cycle();
        var b = second.action();
        check(!b.request().equals(a.request()) && b.createsZone() && b.name().equals("createBox") && b.value().equals("peer"), "新草稿独立确认并共用实例");
        var columnPlan = new ZoneTunerPlan(chunk, true, null, null);
        columnPlan.update(new View(List.of(PEER), Set.of(), PEER.id(), "connected", "", true, true,
            new Box(UUID.randomUUID(), ZoneBounds.nativeColumn(new ChunkKey(1, 0), PEER.version(), UUID.randomUUID()), "ACTIVE")));
        columnPlan.cycle();
        check(columnPlan.action().name().equals("createBox") && columnPlan.action().createsZone(), "区块列新增同样在后台进行");
        var edit = BlockBoxManifest.read(manifest.edit(b.bounds(), true).json());
        var creating = view(edit);
        var failure = "目标版本缺少原生方块属性 minecraft:oak_leaves waterlogged";
        second.update(new View(List.of(PEER), Set.of(), PEER.id(), "connected", failure, true, true, creating.box()));
        check(second.action() == null && second.problem().equals(failure), "重新打开调谐器不能将迁移失败显示为等待");
        second.update(new View(List.of(), Set.of(), PEER.id(), "connected", "", true, true, creating.box()));
        check(second.action() == null && second.problem().equals("epoch_nexus.tuner.discover"), "等待断开的客端时提示返回主菜单");
        second.update(creating);
        check(second.action() == null && second.problem().equals("epoch_nexus.gui.box_phase.CREATING"), "创建过程中显示搬迁阶段并阻止重复操作");
        check(edit.transferBounds().partId().equals(b.request()) && edit.transition(State.ARCHIVED).bounds().parts().size() == 1,
            "取消新增只撤销本次范围");
        var live = BlockBoxManifest.read(edit.transition(State.ACTIVE).json());
        var bounds = live.bounds();
        var add = new ZonePanelState.Action("create", new ChunkKey(2, 0), PEER.id())
            .forNativeWorld(live.zoneId(), bounds, live.targetVersion());
        check(add.name().equals("createBox") && add.bounds().isChunkPart() && add.bounds().minX == 32
            && add.request().equals(add.bounds().partId()), "命令与调谐器使用同一整列规则");
        var remove = new ZonePanelState.Action("unlock", initial.chunk(), "")
            .forNativeWorld(live.zoneId(), bounds, live.targetVersion());
        check(remove.name().equals("releasePart") && remove.bounds().partId().equals(a.request())
            && remove.chunk() == null && remove.value().equals(live.zoneId().toString()), "按坐标释放仍锁定原生时区标识");
        try {
            new ZonePanelState.Action("unlock", new ChunkKey(0, 0), "").forNativeWorld(live.zoneId(), bounds, live.targetVersion());
            throw new AssertionError("不能按区块坐标释放三维范围");
        } catch (IllegalArgumentException expected) {}
        check(live.zoneId().equals(manifest.zoneId()) && bounds.parts().size() == 2 && bounds.contains(-1, 60, 5)
            && bounds.contains(5, 66, 4) && !bounds.contains(2, 66, 4) && !bounds.contains(5, 80, 4)
            && bounds.classifySection(0, 5, 0) == ZoneBounds.RegionRelation.OUTSIDE, "共享时区保留间隙和高度");
        check(ZoneTunerSelection.pick(bounds, new Vec3(2, 66, 4), new Vec3(1, 0, 0), 1) == null
            && ZoneTunerSelection.pick(bounds, new Vec3(2, 66, 4), new Vec3(1, 0, 0), 2).partId().equals(b.request()), "遮挡与空中边界命中");
        var release = new ZoneTunerPlan(b.bounds(), false, live.zoneId(), null);
        release.update(view(live));
        check(!release.canCycle() && !release.action().createsZone() && release.action().name().equals("releasePart") && release.action().bounds().partId().equals(b.request()),
            "只释放命中范围");
        var removed = BlockBoxManifest.read(live.edit(b.bounds(), false).json()).transition(State.ARCHIVED);
        check(removed.state() == State.ACTIVE && removed.bounds().partId().equals(a.request()), "保留原区块");
        var replacement = removed.edit(area.identified(UUID.randomUUID(), false), true).transition(State.ACTIVE);
        release.update(view(replacement));
        check(release.action() == null, "旧释放请求不能释放原地重建的新时区");
        second.update(view(replacement));
        check(second.action() == null, "拒绝覆盖");
        var above = ZoneBounds.blockBox(4, 72, 1, 6, 73, 5);
        var stacked = ZoneBounds.union(List.of(area, above));
        check(!stacked.contains(5, 70, 2) && stacked.contains(5, 73, 2)
            && ZoneCrossingSweep.crossings(stacked, 5, 60, 2, 5, 80, 2).size() == 4, "同列多层分离");
        var adjacent = ZoneBounds.union(List.of(chunk, ZoneBounds.blockBox(0, -64, 0, 15, 319, 15)));
        check(ZoneCrossingSweep.crossings(adjacent, -1, 66, 3, 3, 66, 3).isEmpty(), "共用面无交接");
        var through = ZoneMotionSignal.sweep(UUID.randomUUID(), UUID.randomUUID(), ZoneProtocol.scope(live.zoneId()), 1, 2,
            bounds, new ZoneMotionSignal.Point(-2, 67, 2), new ZoneMotionSignal.Point(6, 67, 2));
        check(through != null && !bounds.contains(through.landing.x, through.landing.y, through.landing.z),
            "跨越两块时首段落在主世界");
        System.out.println("PASS 原生调谐器确认、共享存档、精确命中、独立释放与跨界");
    }

    private static View view(BlockBoxManifest manifest) {
        return new View(List.of(PEER), Set.of(), PEER.id(), "connected", "", true, true,
            new Box(manifest.zoneId(), manifest.bounds(), manifest.state().name()));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
