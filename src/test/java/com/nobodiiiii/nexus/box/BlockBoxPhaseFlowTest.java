package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZonePlayerHandoff;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

public final class BlockBoxPhaseFlowTest {
    private static final ZoneBounds BOUNDS = ZoneBounds.blockBox(1, 63, 1, 2, 64, 2);

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("box-phase-flow");
        var zone = UUID.randomUUID();
        try {
            var manifest = phase(root, zone, BlockBoxManifest.State.CREATING);
            var outside = new Cell(1, 65, 1);
            var inside = new Cell(1, 64, 1);
            var main = new HashMap<Cell, String>();
            var peer = new HashMap<Cell, String>();
            main.put(outside, "main:unique_state_and_nbt");
            main.put(inside, "minecraft:chest");
            for (var pos : List.of(outside, inside)) {
                if (BOUNDS.ownsBlock(pos.x, pos.y, pos.z)) peer.put(pos, main.put(pos, "epoch_nexus:zone_proxy"));
            }
            check(main.get(outside).equals("main:unique_state_and_nbt") && !peer.containsKey(outside), "同一列只搬盒内");
            manifest = phase(root, zone, BlockBoxManifest.State.ACTIVE);
            var mask = new java.util.BitSet();
            mask.set(ZoneSpatialIndex.local(1, 64, 1));
            var page = new BoxWire.Page(new ZoneSpatialIndex.Section(0, 4, 0), 1, mask, new short[]{0});
            var changed = new BoxWire.Delta(1, List.of(page));
            var wire = (BoxWire.Delta) BoxWire.decode(manifest, BoxWire.encode(manifest, changed));
            check(wire.pages().get(0).cells().equals(mask) && wire.pages().get(0).value(0) == 0, "在线增量可移除占位块");
            phase(root, zone, BlockBoxManifest.State.DEGRADED);
            check(BlockBoxManifest.load(root, zone).state() == BlockBoxManifest.State.DEGRADED && Files.isDirectory(manifest.peerWorld(root)),
                "掉线保留客端原生目录");
            phase(root, zone, BlockBoxManifest.State.ACTIVE);
            verifyHandoff(root, manifest);
            phase(root, zone, BlockBoxManifest.State.UNLOCKING);
            peer.put(inside, "minecraft:furnace");
            peer.forEach((pos, state) -> { if (BOUNDS.ownsBlock(pos.x, pos.y, pos.z)) main.put(pos, state); });
            try {
                new BlockBoxManifest(zone, BOUNDS, "main-instance", "peer-instance", "1.18.2",
                    BlockBoxManifest.State.ARCHIVED, 2, 1);
                throw new AssertionError("不能保存仍有写权的归档");
            } catch (IllegalArgumentException expected) { }
            var archived = phase(root, zone, BlockBoxManifest.State.ARCHIVED);
            check(archived.bounds().empty() && archived.layoutRevision() > manifest.layoutRevision(),
                "归档时收回写权并发布新修订");
            check(main.get(inside).equals("minecraft:furnace") && main.get(outside).equals("main:unique_state_and_nbt"), "迁回保持盒外原样");
            check(ZoneInteractionRules.reachesPeer(BOUNDS, false, 1.5, 66, 1.5, 0, -1, 0, 4, 3.5)
                && ZoneInteractionRules.placeOnPeer(true, false, true)
                && !ZoneInteractionRules.placeOnPeer(false, true, true), "同一列的盒顶点击与放置按目标归属路由");
            check(ZoneInteractionRules.clearOfBox(BOUNDS, 1.2, 65, 1.2, 1.8, 66.8, 1.8)
                && !ZoneInteractionRules.clearOfBox(BOUNDS, 1.2, 64.8, 1.2, 1.8, 66.6, 1.8), "撤离用完整站姿包围盒");
            System.out.println("PASS 方块盒目录阶段、增量、六面交接日志、落脚位置和整盒迁回模型");
        } finally {
            TestFiles.deleteTree(root);
        }
    }

    private static BlockBoxManifest phase(Path root, UUID id, BlockBoxManifest.State state) throws IOException {
        if (state == BlockBoxManifest.State.CREATING) {
            new BlockBoxManifest(id, BOUNDS, "main-instance", "peer-instance", "1.18.2", state, 2, 1).save(root);
        } else {
            var current = BlockBoxManifest.load(root, id);
            current.transition(state).replace(root, current);
        }
        var loaded = BlockBoxManifest.load(root, id);
        check(loaded.state() == state, "阶段原子落盘 " + state);
        return loaded;
    }

    private static void verifyHandoff(Path root, BlockBoxManifest manifest) throws Exception {
        var player = UUID.randomUUID();
        var journal = new BlockBoxPlayerStore(root, manifest, player);
        var scope = ZoneProtocol.scope(manifest.zoneId());
        var grounded = new ZoneMotionSignal.Point(0.5, 63, 1.5);
        var above = new ZoneMotionSignal.Point(1.5, 70, 1.5);
        var inside = new ZoneMotionSignal.Point(1.5, 64, 1.5);
        var below = new ZoneMotionSignal.Point(1.5, 61, 1.5);
        var source = new Resident(journal);
        var destination = new Resident(journal);
        var main = new ZonePlayerHandoff.Endpoint(ZoneProtocol.MAIN, 1, source);
        var peer = new ZonePlayerHandoff.Endpoint(scope, 1, destination);
        var driver = new ZonePlayerHandoff(journal, player, "main-instance", 1);
        try {
            source.lease = journal.claimNative();
            try { journal.claimNative().close(); throw new AssertionError("本机原生玩家锁不能同时持有"); }
            catch (IOException expected) { }
            driver.start(main, snapshot(player, grounded), position(grounded));
            var in = ZoneMotionSignal.sweep(UUID.randomUUID(), player, ZoneProtocol.MAIN, 1, 1, BOUNDS, above, inside);
            check(in != null && in.landing.y == 64, "脚底从盒顶落入");
            source.next = snapshot(player, in.landing);
            var guest = driver.cross(main, peer, in.crossing, 1, position(grounded));
            check(guest.authority().scope.equals(scope) && destination.lease != null && source.lease == null,
                "先降级和释放写锁，再确认唯一客端玩家");
            driver.acknowledgeNativeInput(scope, 2, 2);
            var out = ZoneMotionSignal.sweep(UUID.randomUUID(), player, scope, 2, 3, BOUNDS, inside, below);
            check(out != null && ZoneMotionSignal.sweep(UUID.randomUUID(), player, scope, 2, 3, BOUNDS, inside, above) != null,
                "跨盒底和向上出盒顶都产生交接");
            destination.next = snapshot(player, out.landing);
            driver.cross(peer, main, out.crossing, 3, null);
            driver.acknowledgeNativeInput(ZoneProtocol.MAIN, 3, 4);
            var reloaded = new BlockBoxPlayerStore(root, manifest, player);
            check(reloaded.read().get("playerEpoch").getAsLong() == 3
                && reloaded.read().getAsJsonObject("lastSafeMainPosition").get("y").getAsDouble() == 63,
                "落脚点与悬空的原始进入点分别持久化");
            var restored = reloaded.recoverMain(position(grounded));
            check(restored.get("playerEpoch").getAsLong() == 4 && restored.getAsJsonObject("state").get("vy").getAsDouble() == 0,
                "重启撤离采用支持面并清零坠落速度");
        } finally {
            source.release();
            destination.release();
        }
    }

    private static final class Resident implements ZonePlayerHandoff.NativePlayer {
        final BlockBoxPlayerStore store;
        FileChannel lease;
        JsonObject next;
        Resident(BlockBoxPlayerStore store) { this.store = store; }
        @Override public JsonObject fence(UUID crossing, long finalInput) { return next.deepCopy(); }
        @Override public void prepare(UUID crossing, JsonObject snapshot) { check(lease == null, "目标准备时是观察者"); }
        @Override public void demote(UUID crossing) throws Exception { release(); }
        @Override public void promote(UUID crossing, long epoch, JsonObject snapshot) throws Exception { lease = store.claimNative(); }
        @Override public void cancelPreparation(UUID crossing) {}
        @Override public void resumeFencedSource(UUID crossing, long epoch) throws Exception { if (lease == null) lease = store.claimNative(); }
        void release() throws IOException { if (lease != null) { lease.close(); lease = null; } }
    }

    private static JsonObject snapshot(UUID player, ZoneMotionSignal.Point point) {
        var out = position(point);
        out.addProperty("playerUuid", player.toString());
        out.addProperty("vy", -0.7);
        return out;
    }

    private static JsonObject position(ZoneMotionSignal.Point point) {
        return AtomicFiles.objectOf("dimension", "minecraft:overworld", "x", point.x, "y", point.y, "z", point.z);
    }

    private record Cell(int x, int y, int z) {}

    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
}
