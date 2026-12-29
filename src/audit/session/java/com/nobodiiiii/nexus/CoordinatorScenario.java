package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxMounts;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.box.BoxWire;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.LevelNbt;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/** Exercises the real coordinator, authenticated relay, native command boundaries and persisted box records. */
final class CoordinatorScenario {
    private record Position(int getX, int getY, int getZ) {
        Position above() { return new Position(getX,getY+1,getZ); }
        long asLong() { return ZoneCells.pack(getX,getY,getZ); }
    }
    private static List<Position> positions(ZoneBounds bounds) { return BoxMigration.positions(bounds,Position::new); }

    private static final ZoneBounds BOUNDS = ZoneBounds.blockBox(1, 60, 1, 3, 63, 3);
    private static final Position INSIDE = new Position(2, 62, 2), OUTSIDE = new Position(2, 64, 2);
    private static final String STONE = "minecraft:stone", PROXY = "epoch_nexus:zone_proxy", AIR = "minecraft:air", GLASS = "minecraft:glass";

    static void checkPair(String guestVersion) throws Exception {
        Path world = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "nexus-box-coordinator-").toRealPath();
        try { run(world,guestVersion); }
        finally {
            com.nobodiiiii.nexus.bridge.TestFiles.deleteTree(world);
        }
        System.out.println("PASS "+ZoneLocalSession.platform().version()+" -> "+guestVersion+" coordinator, mounts, deltas, relay disconnect, recovery and return");
    }

    private static void run(Path world, String guestVersion) throws Exception {
        String source = ZoneLocalSession.platform().version();
        var binding = WorldBinding.open(world, source, "host");
        Path authority = Files.createDirectories(Path.of(binding.authority));
        var metadata = com.nobodiiiii.nexus.bridge.GameVersion.supports(source,com.nobodiiiii.nexus.bridge.GameVersion.Feature.LEGACY_LEVEL_DATA)
            ? new LevelNbt.Compound().setLong("RandomSeed",117)
            : new LevelNbt.Compound().setCompound("WorldGenSettings", new LevelNbt.Compound().setLong("seed", 117));
        new LevelNbt.Document(new LevelNbt.Compound().setCompound("Data", metadata)).write(world.resolve("level.dat"));
        System.setProperty("nexus.ipcAuthority", authority.toString());
        System.setProperty("nexus.worldId", binding.worldId);
        try (var port = new ServerSocket(0)) { System.setProperty("nexus.hubPort", Integer.toString(port.getLocalPort())); }
        var service = WorldService.open(authority, binding.worldId);
        var nativeWorlds = new NativeFixtures(world);
        var threads = Executors.newFixedThreadPool(2);
        try (var host = new ZoneCoordinator(world, "host", "fixture", nativeWorlds.player)) {
            var main = threads.submit(() -> nativeWorlds.serveMain(host, service));
            var guest = threads.submit(() -> nativeWorlds.servePeer(guestVersion));
            await(() -> host.hub.instances().stream().anyMatch(item -> item.id().equals("guest")));
            var cancelled = nativeWorlds.zone;
            var endpoint = new ZonePanelService.Endpoint(host, nativeWorlds.player, null);
            var creation = new ZoneCreation();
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
            check(creation.poll(endpoint, selection.draft(), selection::reset).key().equals("epoch_nexus.gui.box_phase.CREATING")
                && creation.poll(endpoint, selection.draft(), selection::reset) == null && creation.pending() && host.online(),
                "客端加载期间只提示一次进度，界面无需等待原生就绪");
            creation.start(endpoint, ZonePanelState.Action.createBox("guest", draft), draft, closed::incrementAndGet);
            host.submit("cancelBox", objectOf("zoneId", cancelled.toString())).get(6, TimeUnit.SECONDS);
            check(creation.poll(endpoint, selection.draft(), selection::reset).key().equals("epoch_nexus.tuner.cancelled") && !creation.pending()
                && selection.draft() == draft && closed.get() == 2 && nativeWorlds.parked && !host.online() && host.box() == null
                && BlockBoxManifest.load(world, cancelled).state() == BlockBoxManifest.State.ARCHIVED
                && nativeWorlds.main.get(INSIDE).equals(STONE), "重复提交未排队，取消保留选区，归档并关闭旧客端，未接管源方块");
            var offline = new ZonePanelService.Endpoint(null, nativeWorlds.player, null);
            creation.start(offline, opening, draft, closed::incrementAndGet);
            var failure = creation.poll(offline, selection.draft(), selection::reset);
            check(failure.key().equals("epoch_nexus.tuner.failed") && failure.failure().contains("unavailable")
                && selection.draft() == draft, "关闭后报告失败原因并保留草稿");
            creation.start(offline, opening, draft, closed::incrementAndGet);
            check(creation.poll(endpoint, selection.draft(), selection::reset) == null && !creation.pending(), "切换会话丢弃旧结果");
            nativeWorlds.zone = UUID.randomUUID();
            var create = objectOf("target", "guest", "geometry", BOUNDS.writeGeometry(), "requestId", nativeWorlds.zone.toString());
            var retry = new ZonePanelState.Action("createBox", null, "guest", draft, nativeWorlds.zone);
            creation.start(endpoint, retry, draft, closed::incrementAndGet);
            awaitCreated(creation, endpoint, selection);
            check(selection.draft() == null && closed.get() == 5 && !creation.pending(), "创建成功只清除已提交选区，不再操作界面");
            check(host.submit("cancelBox", objectOf("zoneId", cancelled.toString())).isCompletedExceptionally()
                && BlockBoxManifest.load(world, cancelled).state() == BlockBoxManifest.State.ARCHIVED,
                "原区域重新创建后旧的取消请求不能影响新挂载");
            check(host.nativePeerReady() && host.state().current().bounds().writeGeometry().equals(BOUNDS.writeGeometry()),
                "原生就绪后才发布三轴逻辑会话状态");
            check(nativeWorlds.main.get(INSIDE).equals(PROXY) && nativeWorlds.main.get(OUTSIDE).equals(STONE)
                && nativeWorlds.peer.get(INSIDE).equals(STONE), "真实协调顺序只切换盒内权威");
            host.submit("createBox", create).get(10, TimeUnit.SECONDS);
            check(nativeWorlds.opens.get() == 1, "重复确认复用原生挂载");
            nativeWorlds.changeToAir();
            check(nativeWorlds.main.get(INSIDE).equals(AIR) && nativeWorlds.main.get(OUTSIDE).equals(STONE), "增量保持盒外");

            int beforeLoss = nativeWorlds.recoveries.get();
            host.state().localPaused(true);
            var loss = objectOf("status", objectOf("phase", "STOPPED", "zoneLifecycle", "CLOSING", "zoneFailure", "fixture disconnected"));
            LoopbackHub.call(nativeWorlds.live.get(), "postStatus", loss, id());
            await(() -> host.box() != null && host.box().state() == BlockBoxManifest.State.DEGRADED && !host.online());
            check(nativeWorlds.dormant && host.state().current() == null, "失效中继撤掉会话状态并冻结边界");
            await(() -> nativeWorlds.recoveries.get() > beforeLoss);
            Thread.sleep(650); // More than two offline status polls.
            check(nativeWorlds.recoveries.get() == beforeLoss + 1 && host.state().localPaused(),
                "客端退出后玩家仅恢复一次，暂停菜单保留");
            host.state().localPaused(false);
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
            var another = new Position(-27, 67, -9);
            nativeWorlds.main.put(another, STONE);
            var partId = UUID.randomUUID();
            var part = ZoneBounds.blockBox(-28, 65, -10, -26, 68, -8).identified(partId, false);
            var addition = objectOf("target", "guest", "geometry", part.writeGeometry(), "requestId", partId.toString());
            host.submit("mapping",objectOf("mapping","preview")).get(5,TimeUnit.SECONDS);
            String preview = host.submit("createBox",addition).get(10,TimeUnit.SECONDS);
            check(preview.equals("preview-only") && host.online() && host.nativePeerReady()
                    && host.box().bounds().terrain().parts().size() == 1 && !nativeWorlds.peer.containsKey(another)
                    && !com.nobodiiiii.nexus.box.MappingControl.pending(world), "预览撤销新区域且原有客端继续运行");
            nativeWorlds.holdProjections = true;
            creation.start(endpoint, new ZonePanelState.Action("createBox", null, "guest", part, partId),
                part, closed::incrementAndGet);
            await(() -> host.box().bounds().parts().size() == 2);
            check(closed.get() == 6 && !host.nativePeerReady() && creation.pending()
                && creation.poll(endpoint, selection.draft(), selection::reset).key().equals("epoch_nexus.tuner.syncing"),
                "新增范围时确认框已关闭，双端未同步完成前保持边界保护");
            nativeWorlds.holdProjections = false;
            awaitCreated(creation, endpoint, selection);
            host.submit("createBox", addition).get(10, TimeUnit.SECONDS);
            var shared = BlockBoxManifest.load(world, nativeWorlds.zone);
            check(shared.peerWorld(world).equals(save) && shared.bounds().parts().size() == 2
                && host.state().current().bounds().contains(-27, 67, -9) && host.state().current().bounds().contains(2, 62, 2)
                && !host.state().current().bounds().contains(-5, 62, -5) && nativeWorlds.opens.get() == 2
                && nativeWorlds.peer.get(INSIDE).equals(GLASS) && nativeWorlds.peer.get(another).equals(STONE),
                "新增范围与原时区共用运行中的客端和存档，重复确认不重复迁移");
            var release = objectOf("zoneId", nativeWorlds.zone.toString(), "geometry", part.writeGeometry());
            nativeWorlds.peer.put(another, GLASS);
            host.submit("releasePart", release).get(10, TimeUnit.SECONDS);
            check(host.online() && host.nativePeerReady() && host.box().bounds().parts().size() == 1
                && host.box().bounds().contains(2, 62, 2) && !host.state().current().bounds().contains(-27, 67, -9)
                && nativeWorlds.main.get(another).equals(GLASS) && nativeWorlds.peer.get(INSIDE).equals(GLASS),
                "局部迁回不关闭原时区");
            host.submit("create", objectOf("target", "guest", "chunkX", -2, "chunkZ", -1)).get(12, TimeUnit.SECONDS);
            var column = host.box().bounds().partAt(-27, 4096, -9);
            var height = com.nobodiiiii.nexus.bridge.GameVersion.height(guestVersion);
            check(column != null && column.isChunkPart() && column.minY == height.minY() && column.maxY == height.maxY()
                && host.state().current().bounds().contains(-27, -4096, -9)
                && !host.state().current().bounds().contains(2, 4096, 2)
                && host.box().peerWorld(world).equals(save) && nativeWorlds.opens.get() == 2
                && nativeWorlds.peer.get(another).equals(GLASS), "整列与有限区域共用原生世界，任意高度保持归属");
            host.submit("releasePart", objectOf("zoneId", nativeWorlds.zone.toString(), "geometry", column.writeGeometry()))
                .get(12, TimeUnit.SECONDS);
            check(host.online() && host.nativePeerReady() && host.box().bounds().parts().size() == 1
                && !host.state().current().bounds().contains(-27, -4096, -9)
                && nativeWorlds.main.get(another).equals(GLASS), "整列独立迁回");
            var placed = host.box().single(OUTSIDE.above().asLong(),true);
            placed.replace(world,host.box());
            host.nativeLayout(placed);
            await(() -> !host.state().current().bounds().cells().isEmpty());
            host.submit("unlockBox", new JsonObject()).get(15, TimeUnit.SECONDS);
            var singleOnly = host.box();
            check(host.online() && host.nativePeerReady() && singleOnly.bounds().terrain().empty()
                && singleOnly.bounds().cells().contains(OUTSIDE.above().asLong())
                && host.state().current().bounds().terrain().empty() && singleOnly.peerWorld(world).equals(save),
                "撤销最后的手动区域后，独立方块继续在原生存档中运行");
            var cleared = singleOnly.single(OUTSIDE.above().asLong(),false);
            cleared.replace(world,singleOnly);
            host.nativeLayout(cleared);
            await(() -> host.state().current().bounds().empty());
            host.submit("unlockBox", new JsonObject()).get(15, TimeUnit.SECONDS);
            check(BlockBoxManifest.load(world, nativeWorlds.zone).state() == BlockBoxManifest.State.ARCHIVED && !host.online()
                && host.box() == null && nativeWorlds.main.get(INSIDE).equals(GLASS) && nativeWorlds.main.get(OUTSIDE).equals(STONE),
                "整盒迁回后停止远端并保留盒外数据");
            await(() -> host.hub.instances().stream().anyMatch(item -> item.id().equals("guest")
                && item.status() == LoopbackHub.Status.MENU));
            if (guestVersion.equals("1.12.2")) {
                var separate = new LoopbackHub.Instance("clean", guestVersion, "other", LoopbackHub.Status.MENU, "Cleanroom");
                LoopbackHub.discover(separate, LoopbackHub.secret());
                var choices = InventoryTarget.choices(source, host.hub.instances());
                check(choices.size() == 2 && choices.get(0).caption().equals("1.12.2 Forge")
                    && choices.get(0).instance().equals("guest") && !choices.get(0).matches(separate)
                    && choices.get(1).caption().equals("1.12.2 Cleanroom")
                    && choices.get(1).instance().equals("clean") && choices.get(1).matches(separate),
                    "同版本 Forge 和 Cleanroom 必须分开选择并分别绑定实例");
                var beforeDiscovery = InventoryTarget.choices(source, List.of());
                var defaults = new java.util.HashSet<>(List.of("1.20.1", "1.21.1", "1.12.2"));
                defaults.remove(source);
                check(beforeDiscovery.size() == defaults.size() && beforeDiscovery.stream().noneMatch(t -> t.matches(separate))
                    && beforeDiscovery.stream().map(InventoryTarget::version).collect(java.util.stream.Collectors.toSet()).equals(defaults),
                    "发现前仅展示除本版以外的默认环境");
            }
            var destination = new InventoryTarget(guestVersion, com.nobodiiiii.nexus.bridge.GameVersion.loaders(guestVersion).get(0), "guest", guestVersion);
            host.inventorySession(destination, OUTSIDE.getX(), OUTSIDE.getY(), OUTSIDE.getZ()).get(14, TimeUnit.SECONDS);
            var inventory = host.box();
            check(inventory.targetInstanceId().equals("guest"), "背包必须绑定已选实例");
            var owners = com.nobodiiiii.nexus.box.WorldOwners.load(world);
            check(owners.slots().size() == 2 && owners.peer(inventory).slot() == 1
                && inventory.peerWorld(world).equals(save), "归档后同版本新会话必须复用原生目录和实例槽");
            if (guestVersion.equals("1.12.2")) {
                try {
                    host.inventorySession(new InventoryTarget(guestVersion, "Cleanroom", "clean", guestVersion), 0, 60, 0)
                        .get(3, TimeUnit.SECONDS);
                    throw new AssertionError("已有存档被其他加载器接管");
                } catch (java.util.concurrent.ExecutionException expected) {
                    check(expected.getCause() instanceof IOException, "已绑定实例应明确拒绝新选择");
                }
            }
            check(inventory.bounds().empty() && host.nativePeerReady() && host.state().current().bounds().empty()
                && inventory.bounds().columns().isEmpty(), "首个背包连接不占用玩家脚下的地形");
            int opens = nativeWorlds.opens.get(), recoveries = nativeWorlds.recoveries.get();
            var initial = host.state().current();
            var actionType = com.nobodiiiii.nexus.runtime.ZoneHandoffControl.Type.CROSS_ACTION;
            check(ZoneLocalSession.settlement(actionType,objectOf("kind","actionResult"))
                && ZoneLocalSession.settlement(actionType,objectOf("kind","hold","down",false))
                && ZoneLocalSession.settlement(actionType,objectOf("kind","cancel"))
                && !ZoneLocalSession.settlement(actionType,objectOf("kind","hold","down",true))
                && !ZoneLocalSession.settlement(actionType,objectOf("kind","use"))
                && !ZoneLocalSession.settlement(actionType,objectOf("kind","reserveCell")),
                "保存期间仅允许既有操作的结算消息");
            host.nativeLayout(inventory);
            var first = inventory.single(OUTSIDE.above().asLong(), true);
            first.replace(world, inventory);
            host.nativeLayout(first);
            await(() -> host.state().current().bounds().cells().size() == 1);
            var next = first.single(another.asLong(), true);
            next.replace(world, first);
            host.nativeLayout(next);
            host.nativeLayout(first); // delayed receipt must not replace the queued edit
            await(() -> host.state().current().bounds().cells().size() == 2);
            var latest = host.state().current();
            check(initial.epoch() == latest.epoch() && latest.regionRevision() == inventory.geometryRevision()
                && latest.layoutRevision() == next.layoutRevision(), "放置时仅交互代次递增，保留区域与玩家写权");
            host.inventorySession(host.inventoryTarget(), another.getX(), another.getY(), another.getZ()).get(4, TimeUnit.SECONDS);
            check(host.nativePeerReady() && nativeWorlds.opens.get() == opens && nativeWorlds.recoveries.get() == recoveries
                && host.box().peerWorld(world).equals(inventory.peerWorld(world))
                && host.state().current().bounds().terrain().empty(), "同版本单方块共用存档，原生玩家无需重新接管");
            try {
                host.submit("unlockBox", new JsonObject()).get(4, TimeUnit.SECONDS);
                throw new AssertionError("单方块尚存时不应整体归档");
            } catch (java.util.concurrent.ExecutionException expected) {
                check(expected.getCause().getMessage().contains("独立方块"), "拒绝归档应说明原因");
            }
            var cleaned = next.single(another.asLong(), false).single(OUTSIDE.above().asLong(), false);
            cleaned.replace(world, next);
            host.nativeLayout(cleaned);
            await(() -> host.state().current().bounds().empty());
            host.submit("unlockBox", new JsonObject()).get(14, TimeUnit.SECONDS);
            check(!host.online() && host.box() == null && nativeWorlds.main.get(OUTSIDE).equals(STONE), "释放空背包挂载保留原地形");
            check(!main.isDone() && !guest.isDone(), "离线原生夹具保持可服务");
            System.out.println("PASS inventory session, two live placements without reloading, cleanup and release");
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
        final ConcurrentHashMap<Position, String> main = new ConcurrentHashMap<>(), peer = new ConcurrentHashMap<>();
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
            old.transition(state).replace(world, old);
        }

        private JsonObject readPhase() throws IOException {
            var state = BlockBoxManifest.load(world,zone).state();
            String refusal = state == BlockBoxManifest.State.CREATING && com.nobodiiiii.nexus.box.MappingControl.pending(world)
                    ? com.nobodiiiii.nexus.box.BoxMigration.PREVIEW + "preview-only" : "";
            return objectOf("state",state.name(),"ready",!holdProjections,"problem","","refusal",refusal);
        }

        void changeToAir() throws IOException {
            var manifest = BlockBoxManifest.load(world, zone);
            peer.put(INSIDE, AIR);
            var mask = new java.util.BitSet();
            mask.set(ZoneSpatialIndex.local(INSIDE.getX(), INSIDE.getY(), INSIDE.getZ()));
            var key = new ZoneSpatialIndex.Section(INSIDE.getX() >> 4, INSIDE.getY() >> 4, INSIDE.getZ() >> 4);
            var batch = new BoxWire.Delta(1, List.of(new BoxWire.Page(key, 1, mask, new short[]{0})));
            var received = (BoxWire.Delta) BoxWire.decode(manifest, BoxWire.encode(manifest, batch));
            var change = received.pages().get(0);
            int cell = change.next(0);
            var section = change.section();
            if (!manifest.bounds().spatial().slice(section).includes(true, cell)) throw new AssertionError("非授权占位更新");
            var pos = new Position(section.blockX(cell), section.blockY(cell), section.blockZ(cell));
            main.put(pos, change.value(0) == 0 ? AIR : PROXY);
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
                            zone = UUID.fromString(cmd.get("zoneScope").getAsString().substring(5));
                            try (var ignored = BlockBoxMounts.prepare(world, zone, false)) { }
                            reply = readPhase();
                        }
                        case "zoneBoxStatus", "zoneBoxCloseInteractions", "zoneBoxReleaseMain" -> reply = readPhase();
                        case "zoneBoxEdit" -> {
                            var old = BlockBoxManifest.load(world, zone);
                            check(old.layoutRevision() == cmd.get("zoneRevision").getAsLong(), "变更核验几何代次");
                            var adding = cmd.get("zoneActivation").getAsBoolean();
                            var next = old.edit(ZoneBounds.readGeometry(cmd.getAsJsonObject("zonePart")), adding);
                            next.save(world);
                            if (com.nobodiiiii.nexus.box.MappingControl.pending(world)) {
                                reply = readPhase();
                                break;
                            }
                            var edit = BlockBoxManifest.load(world, zone);
                            for (var at : positions(edit.transferBounds())) {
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
                            com.nobodiiiii.nexus.box.MappingControl.run(world,"",null,"preview off");
                            reply = readPhase();
                        }
                        case "zoneBoxOnline" -> {
                            dormant = false;
                            phase(BlockBoxManifest.State.ACTIVE);
                            reply = readPhase();
                        }
                        case "zoneBoxCheckpoint" -> reply = readPhase();
                        case "zoneBoxDegrade" -> {
                            dormant = true;
                            phase(BlockBoxManifest.State.DEGRADED);
                            reply = readPhase();
                        }
                        case "zonePlayerSnapshot" -> reply = objectOf("playerUuid", player.toString(), "dimension", "minecraft:overworld",
                            "x", 0.5, "y", 64, "z", 2.5, "zoneSafeMainPosition", objectOf("dimension", "minecraft:overworld", "x", .5, "y", 64, "z", 2.5));
                        case "zoneBoxUnlock" -> {
                            phase(BlockBoxManifest.State.UNLOCKING);
                            for (var at : positions(BlockBoxManifest.load(world, zone).transferBounds()))
                                main.put(at, peer.getOrDefault(at, AIR));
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
                            for (var at : positions(BOUNDS)) {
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

    private static void awaitCreated(ZoneCreation creation, ZonePanelService.Endpoint endpoint,
                                     ZoneTunerSelection selection) throws InterruptedException {
        await(() -> {
            var notice = creation.poll(endpoint, selection.draft(), selection::reset);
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
