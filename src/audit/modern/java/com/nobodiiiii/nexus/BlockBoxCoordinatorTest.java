package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxMigrator;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxyDeltaBatch;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.LevelNbt;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/** Exercises the real coordinator, authenticated relay, native command boundaries and persisted box records. */
public final class BlockBoxCoordinatorTest {
    private static final ZoneBounds BOUNDS = ZoneBounds.blockBox(1, 60, 1, 3, 63, 3);
    private static final BlockPos INSIDE = new BlockPos(2, 62, 2), OUTSIDE = new BlockPos(2, 64, 2);
    private static final String STONE = "minecraft:stone", PROXY = "epoch_nexus:zone_proxy", AIR = "minecraft:air", GLASS = "minecraft:glass";

    public static void main(String[] args) throws Exception {
        Path world = Files.createTempDirectory(Path.of("."), "nexus-box-coordinator-").toRealPath();
        try { run(world); }
        finally {
            try (var files = Files.walk(world)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("PASS 方块盒协调器完成双端挂载、增量、真实中继掉线、恢复及迁回");
    }

    private static void run(Path world) throws Exception {
        String guestVersion = Nexus.VERSION.equals("1.18.2") ? "1.20.1" : "1.18.2";
        var binding = WorldBinding.open(world, Nexus.VERSION, "host");
        Path authority = Files.createDirectories(Path.of(binding.authority));
        var metadata = new LevelNbt.Compound().setCompound("WorldGenSettings", new LevelNbt.Compound().setLong("seed", 117));
        new LevelNbt.Document(new LevelNbt.Compound().setCompound("Data", metadata)).write(world.resolve("level.dat"));
        System.setProperty("nexus.ipcAuthority", authority.toString());
        System.setProperty("nexus.worldId", binding.worldId);
        try (var port = new ServerSocket(0)) { System.setProperty("nexus.hubPort", Integer.toString(port.getLocalPort())); }
        var service = WorldService.open(authority, binding.worldId);
        var nativeWorlds = new NativeFixtures(world);
        var threads = Executors.newFixedThreadPool(2);
        try (var host = new ZoneCoordinator(world, "host", "fixture", nativeWorlds.player)) {
            host.viewport(new ZoneFrameWire.UiGeometry(640, 360, 640, 360, 640, 360, 640, 360, 640, 360, 1, 1, 2, 320, 180));
            var main = threads.submit(() -> nativeWorlds.serveMain(host, service));
            var guest = threads.submit(() -> nativeWorlds.servePeer(guestVersion));
            await(() -> host.hub.instances().stream().anyMatch(item -> item.id().equals("guest")));
            var cancelled = nativeWorlds.zone;
            var endpoint = new ZoneUiRuntime.Endpoint(host, nativeWorlds.player, null);
            var creation = new ZoneTunerClient.Creation();
            var selection = new ZoneTunerSelection();
            selection.aim(new Vec3(1, 60, -9), new Vec3(0, 0, 1), true, null);
            selection.rightClick(false);
            selection.aim(new Vec3(3, 63, -7), new Vec3(0, 0, 1), true, null);
            var draft = selection.rightClick(false).draft();
            check(draft.writeGeometry().equals(BOUNDS.writeGeometry()), "调谐器锁定原始范围");
            var closed = new java.util.concurrent.atomic.AtomicInteger();
            var opening = new ZonePanelState.Action("createBox", null, "guest", draft, cancelled);
            creation.start(endpoint, opening, draft, closed::incrementAndGet);
            check(closed.get() == 1 && creation.pending(), "提交创建即关闭确认框");
            await(() -> nativeWorlds.loading);
            check(creation.poll(endpoint, selection).key().equals("epoch_nexus.gui.box_phase.CREATING")
                && creation.poll(endpoint, selection) == null && creation.pending() && host.online(),
                "客端加载期间只提示一次进度，界面无需等待原生就绪");
            creation.start(endpoint, ZonePanelState.Action.createBox("guest", draft), draft, closed::incrementAndGet);
            host.submit("cancelBox", objectOf("zoneId", cancelled.toString())).get(6, TimeUnit.SECONDS);
            check(creation.poll(endpoint, selection).key().equals("epoch_nexus.tuner.cancelled") && !creation.pending()
                && selection.draft() == draft && closed.get() == 2 && nativeWorlds.parked && !host.online() && host.box() == null
                && BlockBoxManifest.load(world, cancelled).state() == BlockBoxManifest.State.ARCHIVED
                && nativeWorlds.main.get(INSIDE).equals(STONE), "重复提交未排队，取消保留选区，归档并关闭旧客端，未接管源方块");
            var offline = new ZoneUiRuntime.Endpoint(null, nativeWorlds.player, null);
            creation.start(offline, opening, draft, closed::incrementAndGet);
            var failure = creation.poll(offline, selection);
            check(failure.key().equals("epoch_nexus.tuner.failed") && failure.failure().contains("unavailable")
                && selection.draft() == draft, "关闭后报告失败原因并保留草稿");
            creation.start(offline, opening, draft, closed::incrementAndGet);
            check(creation.poll(endpoint, selection) == null && !creation.pending(), "切换会话丢弃旧结果");
            nativeWorlds.zone = UUID.randomUUID();
            var create = objectOf("target", "guest", "geometry", BOUNDS.writeGeometry(), "requestId", nativeWorlds.zone.toString());
            var retry = new ZonePanelState.Action("createBox", null, "guest", draft, nativeWorlds.zone);
            creation.start(endpoint, retry, draft, closed::incrementAndGet);
            awaitCreated(creation, endpoint, selection);
            check(selection.draft() == null && closed.get() == 5 && !creation.pending(), "创建成功只清除已提交选区，不再操作界面");
            check(host.submit("cancelBox", objectOf("zoneId", cancelled.toString())).isCompletedExceptionally()
                && BlockBoxManifest.load(world, cancelled).state() == BlockBoxManifest.State.ARCHIVED,
                "原区域重新创建后旧的取消请求不能影响新挂载");
            check(host.nativePeerReady() && host.frames().config().bounds().writeGeometry().equals(BOUNDS.writeGeometry()),
                "原生就绪后才发布三轴画面配置");
            check(nativeWorlds.main.get(INSIDE).equals(PROXY) && nativeWorlds.main.get(OUTSIDE).equals(STONE)
                && nativeWorlds.peer.get(INSIDE).equals(STONE), "真实协调顺序只切换盒内权威");
            host.submit("createBox", create).get(10, TimeUnit.SECONDS);
            check(nativeWorlds.opens.get() == 1, "重复确认复用原生挂载");
            nativeWorlds.changeToAir();
            check(nativeWorlds.main.get(INSIDE).equals(AIR) && nativeWorlds.main.get(OUTSIDE).equals(STONE), "增量保持盒外");

            int beforeLoss = nativeWorlds.recoveries.get();
            host.frames().localPaused(true);
            var loss = objectOf("status", objectOf("phase", "STOPPED", "zoneLifecycle", "CLOSING", "zoneFailure", "fixture disconnected"));
            LoopbackHub.call(nativeWorlds.live.get(), "postStatus", loss, id());
            await(() -> host.box() != null && host.box().state() == BlockBoxManifest.State.DEGRADED && !host.online());
            check(nativeWorlds.dormant && host.frames().config() == null, "失效中继撤掉画面并冻结边界");
            await(() -> nativeWorlds.recoveries.get() > beforeLoss);
            Thread.sleep(650); // More than two offline status polls.
            check(nativeWorlds.recoveries.get() == beforeLoss + 1 && host.frames().localPaused(),
                "客端退出后玩家仅恢复一次，暂停菜单保留");
            host.frames().localPaused(false);
            await(() -> host.hub.instances().stream().anyMatch(item -> item.id().equals("guest")));
            nativeWorlds.failReopen = true;
            try {
                host.submit("unlockBox", new JsonObject()).get(12, TimeUnit.SECONDS);
                throw new AssertionError("打开客端失败时不可提交迁回");
            } catch (java.util.concurrent.ExecutionException expected) {
                check(expected.getCause().getMessage().contains("fixture timeout"), "保留后台加载失败的具体原因");
            }
            check(nativeWorlds.failedOpenParked && !host.online() && host.box().state() == BlockBoxManifest.State.DEGRADED
                && nativeWorlds.main.get(INSIDE).equals(AIR), "重开失败先停泊客端再释放通道，保留时区供重试");
            host.submit("reconnect", objectOf("target", "guest")).get(15, TimeUnit.SECONDS);
            check(nativeWorlds.opens.get() == 2 && !nativeWorlds.dormant && host.nativePeerReady(), "恢复使用原存档和新中继");
            nativeWorlds.peer.put(INSIDE, GLASS);
            var save = host.box().peerWorld(world);
            var another = new BlockPos(-27, 67, -9);
            nativeWorlds.main.put(another, STONE);
            var partId = UUID.randomUUID();
            var part = ZoneBounds.blockBox(-28, 65, -10, -26, 68, -8).identified(partId, false);
            var addition = objectOf("target", "guest", "geometry", part.writeGeometry(), "requestId", partId.toString());
            nativeWorlds.holdProjections = true;
            creation.start(endpoint, new ZonePanelState.Action("createBox", null, "guest", part, partId),
                part, closed::incrementAndGet);
            await(() -> host.box().bounds().parts().size() == 2);
            check(closed.get() == 6 && !host.nativePeerReady() && creation.pending()
                && creation.poll(endpoint, selection).key().equals("epoch_nexus.tuner.syncing"),
                "新增范围时确认框已关闭，双端未同步完成前保持边界保护");
            nativeWorlds.holdProjections = false;
            awaitCreated(creation, endpoint, selection);
            host.submit("createBox", addition).get(10, TimeUnit.SECONDS);
            var shared = BlockBoxManifest.load(world, nativeWorlds.zone);
            check(shared.peerWorld(world).equals(save) && shared.bounds().parts().size() == 2
                && host.frames().config().bounds().contains(-27, 67, -9) && host.frames().config().bounds().contains(2, 62, 2)
                && !host.frames().config().bounds().contains(-5, 62, -5) && nativeWorlds.opens.get() == 2
                && nativeWorlds.peer.get(INSIDE).equals(GLASS) && nativeWorlds.peer.get(another).equals(STONE),
                "新增范围与原时区共用运行中的客端和存档，重复确认不重复迁移");
            var release = objectOf("zoneId", nativeWorlds.zone.toString(), "geometry", part.writeGeometry());
            nativeWorlds.peer.put(another, GLASS);
            host.submit("releasePart", release).get(10, TimeUnit.SECONDS);
            check(host.online() && host.nativePeerReady() && host.box().bounds().parts().size() == 1
                && host.box().bounds().contains(2, 62, 2) && !host.frames().config().bounds().contains(-27, 67, -9)
                && nativeWorlds.main.get(another).equals(GLASS) && nativeWorlds.peer.get(INSIDE).equals(GLASS),
                "局部迁回不关闭原时区");
            host.submit("unlockBox", new JsonObject()).get(15, TimeUnit.SECONDS);
            check(BlockBoxManifest.load(world, nativeWorlds.zone).state() == BlockBoxManifest.State.ARCHIVED && !host.online()
                && host.box() == null && nativeWorlds.main.get(INSIDE).equals(GLASS) && nativeWorlds.main.get(OUTSIDE).equals(STONE),
                "整盒迁回后停止远端并保留盒外数据");
            check(!main.isDone() && !guest.isDone(), "离线原生夹具保持可服务");
        } finally {
            threads.shutdownNow();
            check(threads.awaitTermination(6, TimeUnit.SECONDS), "原生夹具线程关闭");
            WorldService.release(authority);
        }
    }

    private static final class NativeFixtures {
        final Path world;
        final UUID player = UUID.randomUUID();
        volatile UUID zone = UUID.randomUUID();
        final ConcurrentHashMap<BlockPos, String> main = new ConcurrentHashMap<>(), peer = new ConcurrentHashMap<>();
        final AtomicReference<LoopbackHub.Lease> live = new AtomicReference<>();
        final java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger recoveries = new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean dormant, loading, parked, failReopen, failedOpenParked, holdProjections;

        NativeFixtures(Path world) {
            this.world = world;
            main.put(INSIDE, STONE);
            main.put(OUTSIDE, STONE);
        }

        private void phase(BlockBoxManifest.State state) throws IOException {
            var old = BlockBoxManifest.load(world, zone);
            new BlockBoxManifest(zone, old.bounds(), old.mainInstanceId(), old.targetInstanceId(), old.targetVersion(),
                state, old.geometryRevision(), old.scopeEpoch()).save(world);
        }

        private JsonObject readPhase() throws IOException {
            return objectOf("state", BlockBoxManifest.load(world, zone).state().name(), "ready", !holdProjections, "problem", "");
        }

        void changeToAir() throws IOException {
            var manifest = BlockBoxManifest.load(world, zone);
            peer.put(INSIDE, AIR);
            var batch = new ProxyDeltaBatch(zone, manifest.geometryRevision(), manifest.scopeEpoch(), 1,
                List.of(new ProxyDeltaBatch.Change(INSIDE.getX(), INSIDE.getY(), INSIDE.getZ(), ProxyBlockFlags.AIR)));
            var received = ProxyDeltaBatch.read(batch.json());
            received.validateFor(manifest);
            received.changes().forEach(change -> {
                if (manifest.bounds().ownsBlock(change.x(), change.y(), change.z()))
                    main.put(new BlockPos(change.x(), change.y(), change.z()), change.flags().equals(ProxyBlockFlags.AIR) ? AIR : PROXY);
            });
        }

        void serveMain(ZoneCoordinator host, WorldService service) {
            var address = objectOf("session", host.id(), "instance", "host");
            long sequence = 0;
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    address.addProperty("after", sequence);
                    var offer = service.call("nextCommand", address).getAsJsonObject();
                    long n = offer.get("seq").getAsLong();
                    if (n == sequence) continue;
                    sequence = n;
                    var cmd = offer.getAsJsonObject("command");
                    String action = cmd.get("action").getAsString();
                    JsonObject reply;
                    switch (action) {
                        case "zoneBoxMountMain" -> {
                            try (var ignored = BlockBoxWorldStore.prepare(world, zone, false)) { }
                            reply = readPhase();
                        }
                        case "zoneBoxStatus", "zoneBoxCloseInteractions", "zoneBoxReleaseMain" -> reply = readPhase();
                        case "zoneBoxEdit" -> {
                            var old = BlockBoxManifest.load(world, zone);
                            check(old.geometryRevision() == cmd.get("zoneRevision").getAsLong(), "变更核验几何代次");
                            var adding = cmd.get("zoneActivation").getAsBoolean();
                            var next = old.edit(ZoneBounds.readGeometry(cmd.getAsJsonObject("zonePart")), adding);
                            next.save(world);
                            var edit = BlockBoxManifest.load(world, zone);
                            for (var at : BlockBoxMigrator.positions(edit.transferBounds())) {
                                if (adding) {
                                    peer.put(at, main.getOrDefault(at, AIR));
                                    main.put(at, PROXY);
                                } else {
                                    main.put(at, peer.getOrDefault(at, AIR));
                                    peer.remove(at);
                                }
                            }
                            edit.transition(adding ? BlockBoxManifest.State.ACTIVE : BlockBoxManifest.State.ARCHIVED).save(world);
                            reply = readPhase();
                        }
                        case "zoneBoxRecover" -> {
                            recoveries.incrementAndGet();
                            reply = readPhase();
                        }
                        case "zoneBoxCancelCreate" -> {
                            check(BlockBoxManifest.load(world, zone).state() == BlockBoxManifest.State.CREATING, "只取消未接管的方块盒");
                            phase(BlockBoxManifest.State.ARCHIVED);
                            reply = readPhase();
                        }
                        case "zoneBoxOnline" -> {
                            dormant = false;
                            phase(BlockBoxManifest.State.ACTIVE);
                            reply = readPhase();
                        }
                        case "zoneBoxDegrade" -> {
                            dormant = true;
                            phase(BlockBoxManifest.State.DEGRADED);
                            reply = readPhase();
                        }
                        case "zonePlayerSnapshot" -> reply = objectOf("playerUuid", player.toString(), "dimension", "minecraft:overworld",
                            "x", 0.5, "y", 64, "z", 2.5, "zoneSafeMainPosition", objectOf("dimension", "minecraft:overworld", "x", .5, "y", 64, "z", 2.5));
                        case "zoneBoxUnlock" -> {
                            phase(BlockBoxManifest.State.UNLOCKING);
                            for (var at : BlockBoxMigrator.positions(BOUNDS)) main.put(at, peer.getOrDefault(at, AIR));
                            phase(BlockBoxManifest.State.ARCHIVED);
                            reply = readPhase();
                        }
                        default -> throw new AssertionError(action);
                    }
                    address.add("status", objectOf("commandId", cmd.get("id"), "phase",
                        action.startsWith("zoneBox") ? "ZONE_BOX_ACK" : "ZONE_PLAYER_ACK", "detail", "", "zoneResponse", reply));
                    service.call("postStatus", address);
                    address.remove("status");
                }
            } catch (IOException unavailable) {
                if (!Thread.currentThread().isInterrupted()) throw new java.io.UncheckedIOException(unavailable);
            }
        }

        void servePeer(String version) {
            var endpoint = new LoopbackHub.Instance("guest", version, "fixture", LoopbackHub.Status.MENU);
            byte[] proof = LoopbackHub.secret();
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var lease = LoopbackHub.discover(endpoint, proof);
                    if (lease != null) {
                        live.set(lease);
                        listen(lease, version, proof);
                    }
                } catch (IOException retry) { }
                try { Thread.sleep(20); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }
        }

        private void listen(LoopbackHub.Lease lease, String version, byte[] proof) throws IOException {
            long sequence = 0;
            while (!Thread.currentThread().isInterrupted()) {
                var offer = LoopbackHub.call(lease, "nextCommand", objectOf("after", sequence), id()).getAsJsonObject();
                long n = offer.get("seq").getAsLong();
                if (n == sequence) continue;
                sequence = n;
                var cmd = offer.getAsJsonObject("command");
                String action = cmd.get("action").getAsString();
                String response = switch (action) {
                    case "zoneopen" -> {
                        var box = BlockBoxManifest.load(world, zone);
                        check(Files.isRegularFile(box.peerWorld(world).resolve("level.dat")) && lease.settings().has("boxNative"),
                            "先准备嵌套客端原生目录，再授予打开许可");
                        if (!parked) {
                            LoopbackHub.discover(new LoopbackHub.Instance("guest", version, "fixture", LoopbackHub.Status.HIDDEN), proof);
                            loading = true;
                            yield "ZONE_OPENING";
                        }
                        if (failReopen) {
                            failReopen = false;
                            LoopbackHub.discover(new LoopbackHub.Instance("guest", version, "fixture", LoopbackHub.Status.HIDDEN), proof);
                            yield "ERROR";
                        }
                        opens.incrementAndGet();
                        yield "ZONE_READY";
                    }
                    case "zoneBoxActivatePeer" -> {
                        if (BlockBoxManifest.load(world, zone).state() == BlockBoxManifest.State.CREATING) {
                            for (var at : BlockBoxMigrator.positions(BOUNDS)) {
                                var block = main.getOrDefault(at, AIR);
                                peer.put(at, block);
                                if (!block.equals(AIR)) main.put(at, PROXY);
                            }
                            phase(BlockBoxManifest.State.ACTIVE);
                        }
                        yield "ZONE_BOX_ACK";
                    }
                    case "zoneBoxStatus", "zoneBoxCloseInteractions" -> "ZONE_BOX_ACK";
                    case "zonepark" -> {
                        var state = BlockBoxManifest.load(world, zone).state();
                        if (state == BlockBoxManifest.State.DEGRADED) failedOpenParked = true;
                        else check(state == BlockBoxManifest.State.ARCHIVED, "归档后再关闭客端");
                        parked = true;
                        yield "PARKED";
                    }
                    default -> throw new AssertionError(action);
                };
                var status = objectOf("commandId", cmd.get("id"), "phase", response, "detail", response.equals("ERROR") ? "fixture timeout" : "", "zoneResponse", readPhase(),
                    "zoneLifecycle", action.equals("zonepark") ? "STANDBY" : response.equals("ZONE_OPENING") ? response : "ZONE_ACTIVE");
                LoopbackHub.call(lease, "postStatus", objectOf("status", status), id());
            }
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }

    private static void awaitCreated(ZoneTunerClient.Creation creation, ZoneUiRuntime.Endpoint endpoint,
                                     ZoneTunerSelection selection) throws InterruptedException {
        await(() -> {
            var notice = creation.poll(endpoint, selection);
            if (creation.pending()) return false;
            check(notice != null && notice.key().equals("epoch_nexus.tuner.created"), "创建未成功 " + notice);
            return true;
        });
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() < limit, "等待方块盒生命周期超时");
            Thread.sleep(20);
        }
    }

    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
}
