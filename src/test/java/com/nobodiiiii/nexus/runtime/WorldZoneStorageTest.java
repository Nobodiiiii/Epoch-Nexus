package com.nobodiiiii.nexus.runtime;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.ChunkSnapshot;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.ChunkWriteQueue;
import com.nobodiiiii.nexus.bridge.TerrainSession;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.bridge.WorldSession;
import com.nobodiiiii.nexus.bridge.SavedWorld;
import com.nobodiiiii.nexus.bridge.ZoneMountSpec;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneControlChannel;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneViewChannel;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;
import com.nobodiiiii.nexus.zone.ZoneSoundEvent;
import com.nobodiiiii.nexus.bridge.WorldService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

public final class WorldZoneStorageTest {
    private static final String DIM = WorldStore.OVERWORLD, ZONE = id(), SCOPE = "zone:" + ZONE, PLAYER = id(), ACTOR = id();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("nexus-zone-storage-");
        try {
            storage(root);
            for (String phase : List.of("FENCED", "PREPARED", "COMMITTED", "RECOVERING", "READY"))
                reopenMain(Files.createDirectory(root.resolve("reopen-" + phase)), phase);
            multiColumn(Files.createDirectory(root.resolve("group")));
            appendAfterPlayerReturn(Files.createDirectory(root.resolve("append-adjacent")), 1);
            appendAfterPlayerReturn(Files.createDirectory(root.resolve("append-remote")), 40);
            transport(Files.createDirectory(root.resolve("rpc")));
        } finally { TestFiles.deleteTree(root); }
    }

    private static void reopenMain(Path root, String phase) throws Exception {
        var binding = new WorldBinding();
        binding.worldId = id();
        WorldStore.initialize(root, binding.worldId);
        var safe = object("dimension", DIM, "x", 16.5, "y", 64, "z", 8);
        int oldEpoch;
        try (JournalTables db = WorldStore.connect(root)) {
            call(db, "transfer", object("owner", "A", "expected", 0));
            var writer = object("owner", "A", "epoch", 1);
            long revision = write(db, writer, chunk(0, "A", "1.20.1", 0, 1, "minecraft:stone"), 0);
            call(db, "zoneCreate", host("zoneId", ZONE, "targetInstanceId", "B", "targetVersion", "1.18.2",
                "profileFingerprint", "fixture", "chunkX", 0, "chunkZ", 0));
            lifecycle(db, "zoneActivate", 1, revision);
            lifecycle(db, "zoneArmActivation", 2, revision);
            call(db, "zonePlayerStart", host("playerUuid", PLAYER, "state", object("items", 1), "safePosition", safe));
            String crossing = id();
            call(db, "zonePlayerStep", step(crossing, "fence", 1, "sourceScopeEpoch", 2, "targetScope", SCOPE,
                "targetScopeEpoch", 2, "inputSeq", 10, "state", object("items", 42, "x", 15.9, "vx", .2)));
            if (!phase.equals("FENCED")) call(db, "zonePlayerStep", step(crossing, "prepare", 1));
            if (!List.of("FENCED", "PREPARED").contains(phase)) call(db, "zonePlayerStep", step(crossing, "commit", 1));
            if (phase.equals("RECOVERING")) call(db, "zonePlayerStep", step(crossing, "recover", 2));
            if (phase.equals("READY")) call(db, "zonePlayerStep", step(crossing, "resume", 2, "targetScopeEpoch", 2, "inputSeq", 11));
            var saved = player(db);
            oldEpoch = integer(saved, "playerEpoch");
            check(phase.equals(string(saved, "phase")), "fixture reaches the selected persisted phase");
            conflict(() -> call(db, "zoneRestoreMainPlayer", host("playerUuid", PLAYER, "playerEpoch", oldEpoch)),
                "开着旧时区租约时不得抢玩家写权");
        }
        var service = WorldService.open(root, binding.worldId);
        try (var world = WorldSession.open(root, "A", false); var saves = new SavedWorld.Publisher()) {
            var main = new ChunkStore(root, binding.worldId, DIM, 0, 1, "main", "A");
            var startup = world.initialize(binding, main, saves, "A", false);
            check(startup.writer.scopeEpoch == 3, "独占重开先撤销客端租约，刷新主区租约");
            var request = host("playerUuid", PLAYER, "playerEpoch", oldEpoch);
            var receipt = UUID.randomUUID();
            var restored = service.callZone("zoneRestoreMainPlayer", request, receipt).getAsJsonObject();
            var state = restored.getAsJsonObject("state");
            check(string(restored, "phase").equals("READY") && string(restored, "ownerScope").equals("main")
                && number(restored, "playerEpoch") == oldEpoch + 1 && number(state, "items") == 42
                && state.get("x").getAsDouble() == 16.5 && state.get("vx").getAsDouble() == 0,
                "从 " + phase + " 恢复主区安全脚点、最新库存和唯一可玩代次");
            check(restored.equals(service.callZone("zoneRestoreMainPlayer", request, receipt)), "重开恢复回执幂等");
        } finally { WorldService.release(root); }
        System.out.println("PASS 重开 " + phase + " 自动恢复主区 READY，新代次隔离上次时区写权");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void appendAfterPlayerReturn(Path root, int x) throws Exception {
        var binding = new WorldBinding();
        binding.worldId = id();
        WorldStore.initialize(root, binding.worldId);
        var role = WorldAccess.class.getDeclaredField("role");
        var projection = WorldAccess.class.getDeclaredField("projection");
        role.setAccessible(true);
        projection.setAccessible(true);
        var originalRole = role.get(null);
        var originalProjection = projection.get(null);
        var mount = ZoneMountSpec.class.getDeclaredConstructor(Path.class, String.class, WorldBinding.class,
            String.class, long.class, String.class, int.class, int.class, ZoneBounds.class);
        mount.setAccessible(true);
        try (JournalTables db = WorldStore.connect(root)) {
            call(db, "transfer", object("owner", "A", "expected", 0));
            var writer = object("owner", "A", "epoch", 1);
            long first = write(db, writer, chunk(0, "A", "1.20.1", 0, 1, "minecraft:stone"), 0);
            long addition = write(db, writer, chunk(x, "A", "1.20.1", 0, 1, "minecraft:glass"), 0);
            call(db, "zoneCreate", host("zoneId", ZONE, "targetInstanceId", "B", "targetVersion", "1.18.2",
                "profileFingerprint", "fixture", "chunkX", 0, "chunkZ", 0));
            var resident = mount.newInstance(root, SCOPE, binding, "B", 1L, DIM, 0, 0, new ZoneBounds(0, 1, 0, 1, -64, 320));
            projection.set(null, resident);
            role.set(null, Enum.valueOf((Class) role.getType(), "ZONE_READY"));
            lifecycle(db, "zoneActivate", 1, first);
            lifecycle(db, "zoneArmActivation", 2, first);
            WorldAccess.activateZone();
            var originalSafe = object("dimension", DIM, "x", x * 16 + 2, "y", 64, "z", 8);
            call(db, "zonePlayerStart", host("playerUuid", PLAYER, "state", object("items", 2), "safePosition", originalSafe));
            for (int epoch = 1; epoch <= 2; epoch++) {
                String crossing = id(), target = epoch == 1 ? SCOPE : "main";
                call(db, "zonePlayerStep", step(crossing, "fence", epoch, "sourceScopeEpoch", 2, "targetScope", target,
                    "targetScopeEpoch", 2, "inputSeq", 2 * epoch - 1, "state", object("items", 2)));
                call(db, "zonePlayerStep", step(crossing, "prepare", epoch));
                call(db, "zonePlayerStep", step(crossing, "commit", epoch, "sourceScopeEpoch", 2));
                WorldAccess.zonePlayerOwner(epoch == 1);
                call(db, "zonePlayerStep", step(crossing, "resume", epoch + 1, "targetScopeEpoch", 2, "inputSeq", 2 * epoch));
            }
            check(WorldAccess.zoneObserver() && WorldAccess.mayPublish() && number(player(db), "playerEpoch") == 3
                && string(player(db), "ownerScope").equals("main"), "折返回主区只 demote 玩家，常驻时区仍是写者");
            conflict(() -> call(db, "zoneAppendColumn", membership(2, x, addition + 1)), "过期追加前置校验失败");
            var previous = zone(call(db, "zoneStatus", protocol()).getAsJsonObject());
            check(string(previous, "state").equals("ACTIVE") && number(previous, "scopeEpoch") == 2
                && previous.getAsJsonArray("columns").size() == 1, "前置失败保留原列和租约");

            var safe = object("dimension", DIM, "x", -2, "y", 64, "z", 8);
            String request = id();
            call(db, "zoneAppendColumn", join(membership(2, x, addition), object("playerUuid", PLAYER, "safePosition", safe)), request);
            WorldAccess.activateZone();
            check(WorldAccess.zoneProjection() == resident && WorldAccess.zoneObserver() && WorldAccess.mayPublish(),
                "追加续租复用激活后的观察端");
            var undo = join(membership(3, x, addition), object("appendRequest", request));
            conflict(() -> call(db, "zoneUndoAppend", join(undo, object("chunkX", 0))), "无法借新增回执撤销旧列");
            String undoRequest = id();
            var restored = call(db, "zoneUndoAppend", undo, undoRequest).getAsJsonObject();
            check(restored.equals(call(db, "zoneUndoAppend", undo, undoRequest)), "提交后安装失败可重放撤销回执");
            var state = zone(restored);
            check(string(state, "state").equals("ACTIVE") && number(state, "scopeEpoch") == 4 && state.getAsJsonArray("columns").size() == 1
                && number(restored, "restoredRevision") == addition && player(db).get("lastSafeMainPosition").equals(originalSafe),
                "撤销只归还追加列并恢复旧安全点");
            conflict(() -> stage(db, lease("B", SCOPE, 3), chunk(0, "B", "1.18.2", 0, 1, "minecraft:stone")), "撤销后的旧租约失效");
            var sameWriter = lease("B", SCOPE, 4);
            write(db, sameWriter, chunk(0, "B", "1.18.2", 0, 1, "minecraft:dirt"), first);
            var readded = zone(call(db, "zoneAppendColumn", membership(4, x, addition)).getAsJsonObject());
            WorldAccess.activateZone();
            check(readded.getAsJsonArray("columns").equals(array(array(0, 0), array(x, 0)))
                && string(readded, "targetInstanceId").equals("B"), "回滚后可再次追加到同一实例");
        } finally {
            WorldAccess.clearZonePlayerOwner();
            projection.set(null, originalProjection);
            role.set(null, originalRole);
        }
    }

    private static void multiColumn(Path root) throws Exception {
        String world = id(), group = "zone:" + ZONE;
        WorldStore.initialize(root, world);
        long first, adjacent, remote;
        try (JournalTables db = WorldStore.connect(root)) {
            call(db, "transfer", object("owner", "A", "expected", 0));
            var old = object("owner", "A", "epoch", 1);
            first = write(db, old, chunk(0, "A", "1.20.1", 0, 1, "minecraft:stone"), 0);
            adjacent = write(db, old, chunk(1, "A", "1.20.1", 0, 1, "minecraft:glass"), 0);
            remote = write(db, old, chunk(4, "A", "1.20.1", 0, 1, "minecraft:dirt"), 0);
            call(db, "zoneCreate", host("zoneId", ZONE, "targetInstanceId", "B", "targetVersion", "1.18.2",
                "profileFingerprint", "fixture", "chunkX", 0, "chunkZ", 0));
            lifecycle(db, "zoneActivate", 1, first);
            lifecycle(db, "zoneArmActivation", 2, first);
            String request = id();
            var append = membership(2, 1, adjacent);
            check(call(db, "zoneAppendColumn", append, request).equals(call(db, "zoneAppendColumn", append, request)), "热追加回执可重放");
            conflict(() -> call(db, "zoneAppendColumn", membership(3, 1, adjacent)), "拒绝重复追加");
            conflict(() -> call(db, "zoneAppendColumn", membership(3, 4, remote + 1)), "拒绝过期封存修订");
            var joined = call(db, "zoneAppendColumn", membership(3, 4, remote)).getAsJsonObject();
            var registered = zone(joined);
            check(number(registered, "scopeEpoch") == 4 && string(registered, "targetInstanceId").equals("B")
                && registered.getAsJsonArray("columns").equals(array(array(0, 0), array(1, 0), array(4, 0))),
                "相邻与不相邻的三列共享原目标实例、作用域和代次");
            conflict(() -> stage(db, lease("B", group, 3), chunk(4, "B", "1.18.2", 0, 1, "minecraft:stone")), "旧时区代次拒写");
            conflict(() -> stage(db, lease("A", "main", 4), chunk(1, "A", "1.20.1", 0, 1, "minecraft:stone")), "主区拒写新增列");
            conflict(() -> stage(db, lease("B", group, 4), chunk(2, "B", "1.18.2", 0, 1, "minecraft:stone")), "时区拒写两组之间的空隙");
            var checkpoint = call(db, "zoneCheckpointScope", lease("B", group, 4)).getAsJsonObject();
            check(checkpoint.getAsJsonArray("columns").size() == 3, "同一检查点保留全部成员");
            var read = call(db, "zoneRootRead", protocol("rootId", string(checkpoint, "rootId"), "dimension", DIM,
                "x", 4, "z", 0, "minSection", 0, "maxSection", 1)).getAsJsonObject();
            check(number(read.getAsJsonObject("terrain"), "revision") == remote, "可从同组根读取远端列");
            lifecycle(db, "zoneDegrade", 4, first);
        }
        try (JournalTables db = WorldStore.connect(root)) {
            var reopened = zone(lifecycle(db, "zoneReopen", 5, first));
            check(reopened.getAsJsonArray("columns").size() == 3 && string(reopened, "targetInstanceId").equals("B"),
                "关闭数据库和世界服务后全部列仍映射到原实例");
            lifecycle(db, "zoneBeginUnlock", 6, first);
            var removed = zone(call(db, "zoneRemoveColumn", membership(6, 0, first)).getAsJsonObject());
            check(removed.getAsJsonArray("columns").size() == 2 && number(removed, "mountChunkX") == 0
                && number(removed, "minChunkX") == 1 && string(removed, "state").equals("ACTIVE"),
                "单独移除首列仍保留投影身份和其余列");
            check(WorldZones.columnScope(db, new WorldStore.ChunkKey(DIM, 0, 0)).equals("main")
                && WorldZones.columnScope(db, new WorldStore.ChunkKey(DIM, 4, 0)).equals(group), "单列解锁只移交被选中的列");
            lifecycle(db, "zoneBeginUnlock", 7, remote);
            call(db, "zoneRemoveColumn", membership(7, 4, remote));
            lifecycle(db, "zoneBeginUnlock", 8, adjacent);
            check(string(zone(lifecycle(db, "zoneArchive", 8, adjacent)), "state").equals("ARCHIVED")
                && WorldZones.columnScope(db, new WorldStore.ChunkKey(DIM, 1, 0)).equals("main"), "最后一列归档并归还主区");
        }
    }

    private static JsonObject membership(long epoch, int x, long revision) {
        return host("zoneId", ZONE, "scopeEpoch", epoch, "chunkX", x, "chunkZ", 0,
            "expectedRevision", revision, "profileFingerprint", "fixture");
    }

    private static void storage(Path root) throws Exception {
        String world = id();
        WorldStore.initialize(root, world);
        String sealed, oldStage;
        long column, mainColumn;
        try (JournalTables db = WorldStore.connect(root)) {
            check(!WorldZones.enabled(db), "普通世界保持 schema 3");
            call(db, "transfer", object("owner", "A", "expected", 0));
            JsonObject unscoped = object("owner", "A", "epoch", 1);
            column = write(db, unscoped, chunk(0, "A", "1.20.1", -16, 2, "minecraft:stone"), 0);
            mainColumn = write(db, unscoped, chunk(1, "A", "1.20.1", 0, 1, "minecraft:sand"), 0);
            oldStage = stage(db, unscoped, chunk(0, "A", "1.20.1", 0, 1, "minecraft:glass"));
            page(db, unscoped, "actors", 0, array(object("uuid", ACTOR, "type", "minecraft:pig")));
            page(db, unscoped, "ticks", 0, array(object("block", "minecraft:stone", "due", 4)));
            JsonObject create = host("zoneId", ZONE, "targetInstanceId", "B", "targetVersion", "1.18.2",
                "profileFingerprint", "fixture", "chunkX", 0, "chunkZ", 0);
            JsonObject unsupportedTarget = create.deepCopy();
            unsupportedTarget.addProperty("targetVersion", "1.16.5");
            boolean unsupported = false;
            try { call(db, "zoneCreate", unsupportedTarget); }
            catch (IllegalArgumentException expected) { unsupported = true; }
            check(unsupported, "新时区只接受已发布的双版适配器");

            String request = id();
            check(call(db, "zoneCreate", create, request).equals(call(db, "zoneCreate", create, request)), "创建回执丢失可原样重试");
            conflict(() -> call(db, "zoneCreate", host("zoneId", id()), request), "请求标识复用");
            conflict(() -> call(db, "state", new JsonObject()), "未协商协议时拒绝打开时区世界");
            check(java.nio.ByteBuffer.wrap(Files.readAllBytes(root.resolve(WorldStore.DATABASE))).getInt()
                == JournalTables.MAGIC, "时区权威存储使用带校验和的 Java 日志");
            conflict(() -> call(db, "zoneActivate", host("zoneId", ZONE, "scopeEpoch", 1, "profileFingerprint", "fixture",
                "expectedRevision", 0)), "创建预热期间拒绝过期修订");
            JsonObject activated = lifecycle(db, "zoneActivate", 1, column);
            sealed = zone(activated).get("sealedRoot").getAsString();
            check(zone(activated).get("dormantHeightRoot").isJsonNull(), "双版相同高度不需要休眠范围");
            String mainRoot = string(activated.getAsJsonObject("scopeHeads").getAsJsonObject("main"), "rootId");
            conflict(() -> call(db, "zoneRootRead", protocol("rootId", mainRoot, "dimension", DIM,
                "x", 0, "z", 0, "minSection", 0, "maxSection", 1)), "主区根排除时区权威列");
            JsonObject mainRead = call(db, "zoneRootRead", protocol("rootId", mainRoot, "dimension", DIM,
                "x", 1, "z", 0, "minSection", 0, "maxSection", 1)).getAsJsonObject();
            check(number(mainRead.getAsJsonObject("terrain"), "revision") == mainColumn, "主区权威列可从自身检查点根重建");
            JsonObject main = lease("A", "main", 2), special = lease("B", SCOPE, 2);
            check(string(call(db, "zoneScope", protocol("scopeId", SCOPE)).getAsJsonObject(), "state").equals("ACTIVATING"),
                "新列已排除主区，但目标仍在等待原生安装回执");
            conflict(() -> stage(db, special, chunk(0, "B", "1.18.2", 0, 1, "minecraft:glass")), "原生安装期间目标不能写");
            conflict(() -> lifecycle(db, "zoneBeginUnlock", 2, column), "原生安装期间不能从解锁旁路获得写权");
            lifecycle(db, "zoneArmActivation", 2, column);
            conflict(() -> lifecycle(db, "zoneCancelActivation", 2, column), "开始模拟获准后不能撤销原始封存");
            conflict(() -> commit(db, main, oldStage, column), "源端迟到暂存拒写");
            conflict(() -> stage(db, special, chunk(1, "B", "1.18.2", 0, 1, "minecraft:glass")), "时区不能写入相邻列");
            conflict(() -> stage(db, special, chunk(0, "B", "1.18.2", -80, 1, "minecraft:glass")), "拒绝低于双版原生高度的写入");
            conflict(() -> write(db, lease("B", SCOPE, 1), chunk(0, "B", "1.18.2", 0, 1, "minecraft:glass"), column), "拒绝旧 scopeEpoch");
            conflict(() -> page(db, main, "actors", 1, array(object("uuid", ACTOR, "type", "minecraft:pig"))), "拒绝跨域复制实体");
            conflict(() -> call(db, "putPages", join(main, object("pages", array(0, 0, 0, 0, 0)))), "后台事务最多四列");
        }
        // 两个连接主动争用同一个 SQLite 写槽，各自只提交所拥有的列。
        WorldWriteLanes lanes = new WorldWriteLanes();
        ExecutorService jobs = Executors.newFixedThreadPool(2);
        try {
            Future<Long> a = jobs.submit(() -> {
                try (JournalTables db = WorldStore.connect(root, lanes)) {
                    return write(db, lease("A", "main", 2), chunk(1, "A", "1.20.1", 0, 1, "minecraft:gravel"), mainColumn);
                }
            });
            Future<Long> b = jobs.submit(() -> {
                try (JournalTables db = WorldStore.connect(root, lanes)) {
                    return write(db, lease("B", SCOPE, 2), chunk(0, "B", "1.18.2", 0, 2, "minecraft:glass"), column);
                }
            });
            check(a.get(10, TimeUnit.SECONDS) != b.get(10, TimeUnit.SECONDS), "双域并行写入且共享全局修订时钟");
        } finally { jobs.shutdownNow(); }

        playerRecovery(root);
        String effect = id();
        try (JournalTables db = WorldStore.connect(root)) {
            JsonObject special = lease("B", SCOPE, 2);
            db.update("INSERT INTO boundary_mailboxes VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL)",
                effect, SCOPE, 2, "main", 2, DIM, 16, 64, 0, revision(db, 1), 10, "REDSTONE",
                encode(object("power", 12)), sealed);
            conflict(() -> call(db, "zoneBoundaryAck", join(special, object("effectId", effect))), "旧客户端不可重放跨缝事务");
        }
        try (JournalTables db = WorldStore.connect(root)) {
            JsonObject special = lease("B", SCOPE, 2);
            page(db, special, "ticks", 0, array(object("block", "minecraft:glass", "due", 8)));
            page(db, special, "actors", 0, array());
            lifecycle(db, "zoneDegrade", 2, revision(db, 0));
        }
        try (JournalTables db = WorldStore.connect(root)) {
            JsonObject exact = call(db, "zoneRootRead", protocol("rootId", sealed, "minSection", -1, "maxSection", 2)).getAsJsonObject();
            check(exact.getAsJsonArray("actors").size() == 1 && exact.getAsJsonArray("ticks").get(0).getAsJsonObject().get("due").getAsInt() == 4,
                "整理后仍可精确恢复封存的实体页与计划刻");
            call(db, "zoneRollback", host("scopeId", SCOPE, "scopeEpoch", 3, "rootId", sealed));
            long restored = revision(db, 0);
            JsonObject terrain = call(db, "read", protocol("dimension", DIM, "x", 0, "z", 0, "minSection", -1, "maxSection", 2))
                .getAsJsonObject().getAsJsonObject("chunk");
            check(terrain.get("sizeY").getAsInt() == 32 && terrain.getAsJsonArray("palette").get(0).getAsString().equals("minecraft:stone"),
                "回滚覆盖已修改区段与旧分支新增区段");
            lifecycle(db, "zoneReopen", 4, restored);
            long latest = write(db, lease("B", SCOPE, 5), chunk(0, "B", "1.18.2", 0, 1, "minecraft:water"), restored);
            lifecycle(db, "zoneBeginUnlock", 5, latest);
            check(string(zone(lifecycle(db, "zoneArchive", 5, latest)), "state").equals("ARCHIVED"), "时区释放后归档");
            JsonObject after = call(db, "read", protocol("dimension", DIM, "x", 0, "z", 0, "minSection", -1, "maxSection", 2))
                .getAsJsonObject().getAsJsonObject("chunk");
            check(after.get("sizeY").getAsInt() == 32 && after.getAsJsonArray("palette").get(0).getAsString().equals("minecraft:stone")
                && after.getAsJsonArray("palette").get(1).getAsString().equals("minecraft:water"), "合并时保留目标版本未编辑的原生区段");
        }
        WorldStore.initialize(root, world);
    }

    private static void playerRecovery(Path root) {
        String crossing = id(), committedRequest = id();
        JsonObject fence = host("playerUuid", PLAYER, "playerEpoch", 1, "crossingId", crossing, "step", "fence",
            "sourceScopeEpoch", 2, "targetScope", SCOPE, "targetScopeEpoch", 2, "inputSeq", 9, "state", object("items", 47, "mining", object("active", true), "itemUse", object("active", true)));
        JsonObject commit = step(crossing, "commit", 1, "sourceScopeEpoch", 2);
        try (JournalTables db = WorldStore.connect(root)) {
            call(db, "zonePlayerStart", host("playerUuid", PLAYER, "state", object("items", 46),
                "safePosition", object("dimension", DIM, "x", 17, "y", 64, "z", 8)));
            String loan = id();
            var custody = join(lease("A", "main", 2), object("playerUuid", PLAYER, "playerEpoch", 1));
            call(db, "zoneCheckpointPlayer", join(custody, object("inventoryLoan", loan,
                "state", object("items", 0, "inventoryLoan", loan))));
            conflict(() -> call(db, "zonePlayerStep", fence), "借用中禁止封存写权");
            conflict(() -> call(db, "zoneCheckpointPlayer", join(custody, object("state", object("items", 46)))),
                "旧背包快照不能清除借用凭据");
            call(db, "zoneCheckpointPlayer", join(custody, object("inventoryLoan", loan, "state", object("items", 46))));
            check(!player(db).getAsJsonObject("state").has("inventoryLoan"), "匹配的归还回执允许再次交接");
            conflict(() -> call(db, "zonePlayerStep", step(crossing, "commit", 1, "sourceScopeEpoch", 2)), "封存前拒绝提交");
            call(db, "zonePlayerStep", fence);
            call(db, "zonePlayerStep", step(crossing, "prepare", 1));
        }
        try (JournalTables db = WorldStore.connect(root)) {
            check(string(player(db), "phase").equals("PREPARED"), "预备后断连保持记录");
            call(db, "zonePlayerStep", commit, committedRequest);
        }
        try (JournalTables db = WorldStore.connect(root)) {
            check(string(player(db), "ownerScope").equals(SCOPE), "提交后断连仅目标持有写权");
            check(call(db, "zonePlayerStep", commit, committedRequest).equals(player(db)), "回执丢失安全重放");
            call(db, "zonePlayerStep", step(crossing, "recover", 2));
        }
        try (JournalTables db = WorldStore.connect(root)) {
            check(string(player(db), "phase").equals("RECOVERING"), "恢复过程中断后仍可继续");
            conflict(() -> call(db, "zonePlayerStep", step(crossing, "resume", 2, "targetScopeEpoch", 2, "inputSeq", 9)), "拒绝围栏前输入");
            call(db, "zonePlayerStep", step(crossing, "resume", 2, "targetScopeEpoch", 2, "inputSeq", 10));
            var recovered = player(db).getAsJsonObject("state");
            check(number(recovered, "items") == 47 && !recovered.has("mining") && !recovered.has("itemUse"),
                "故障恢复保留库存并清除瞬时挖掘和物品使用状态");
            String returning = id();
            call(db, "zonePlayerStep", step(returning, "fence", 2, "sourceScopeEpoch", 2, "targetScope", "main", "targetScopeEpoch", 2,
                "inputSeq", 10, "state", object("items", 47)));
            call(db, "zonePlayerStep", step(returning, "prepare", 2));
            call(db, "zonePlayerStep", step(returning, "commit", 2, "sourceScopeEpoch", 2));
            call(db, "zonePlayerStep", step(returning, "resume", 3, "targetScopeEpoch", 2, "inputSeq", 11));
        }
    }

    private static final class PreviewTerrain extends TerrainSession<ChunkKey> {
        @Override protected ChunkKey key(ChunkKey key) { return key; }
        @Override protected ChunkSnapshot captureNative(ChunkKey key, Projection projection) {
            return WorldZoneStorageTest.capture(key.x, "A", "1.20.1", "minecraft:dirt");
        }
        @Override protected ChunkSnapshot captureSection(ChunkKey key, Projection projection, int section) {
            return captureNative(key, projection);
        }
        @Override public void saveFailed(Exception error) { throw new AssertionError(error); }
    }

    private static void transport(Path root) throws Exception {
        String world = id();
            WorldService client = WorldService.open(root, world);
            try {
                nativePlayerReceipt(root, world, client);
                nativeMotionRelay(client);
                check(number(client.callZone("zoneStatus", new JsonObject(), UUID.randomUUID()).getAsJsonObject(), "schema") == 3,
                    "协议 7 可查询旧世界的时区状态");
                client.call("transfer", object("owner", "A", "expected", 0));
                ChunkStore original = new ChunkStore(root, world, DIM, 0, 1);
                ChunkStore main = new ChunkStore(root, world, DIM, 0, 1, "main", "A");
                ChunkKey specialColumn = new ChunkKey(-1, 0);
                ChunkStore.Lease ordinary = original.lease();
                long beforeFence = original.commit(ordinary, List.of(new ChunkStore.Write(0,
                    capture(-1, "A", "1.20.1", "minecraft:stone"))));
                WorldObjects pages = new WorldObjects(original);
                PreviewTerrain projection = new PreviewTerrain();
                projection.store = original;
                TerrainSession.Projection column = new TerrainSession.Projection();
                column.revision = beforeFence;
                projection.loaded.put(specialColumn, new TerrainSession.Resident<>(specialColumn, column));
                projection.becomeWriter(ordinary);
                projection.runtimeTerrainChanged(specialColumn);
                try {
                    projection.replaceStore(main, pages);
                    throw new AssertionError("旧队列仍运行时不得重绑定作用域");
                } catch (java.io.IOException expected) {
                    check(projection.store == original, "租约拒绝时保留旧原生投影");
                }
                projection.pausePublication(pages);
                long initialRevision = column.revision;
                check(initialRevision > beforeFence, "封存先排空未写地形再退休旧队列");
                var mailbox = new ZoneControlChannel(client, "zone-fixture-host");
                var otherMailbox = new ZoneControlChannel(client, "zone-fixture-other");
                UUID createCommand = UUID.randomUUID(), borderCommand = UUID.randomUUID();
                check(mailbox.submit(createCommand, "A", "create", object("chunkX", -1, "chunkZ", 0))
                    && mailbox.submit(createCommand, "A", "create", object("chunkX", 999))
                    && mailbox.submit(borderCommand, "A", "border", object("mode", "auto"))
                    && otherMailbox.next() == null && integer(mailbox.next().getAsJsonObject("arguments"), "chunkX") == -1,
                    "普通协议世界的宿主信箱保留 FIFO 和首份请求，并隔离会话");
                mailbox.finish(createCommand, true, "created");
                mailbox.finish(createCommand, false, "late");
                check(string(mailbox.result(createCommand), "message").equals("created")
                    && string(mailbox.next(), "requestId").equals(borderCommand.toString()), "命令结果可重放且后续请求保留");
                mailbox.finish(borderCommand, true, "border");
                UUID unlockAll = UUID.randomUUID();
                check(mailbox.submit(unlockAll, "A", "unlockAll", object("playerUuid", PLAYER))
                    && string(mailbox.next(), "action").equals("unlockAll"), "面板解锁全部可进入宿主信箱");
                mailbox.finish(unlockAll, true, "unlocked");
                check(mailbox.result(unlockAll).get("success").getAsBoolean(), "解锁全部返回命令回执");
                UUID request = UUID.randomUUID();
                JsonObject create = object("zoneId", id(), "targetInstanceId", "B", "targetVersion", "1.18.2",
                    "profileFingerprint", "rpc-fixture", "chunkX", -1, "chunkZ", 0);
                JsonObject wrongField = create.deepCopy();
                wrongField.addProperty("owner", "A");
                wrongField.addProperty("nexus", 1);
                try {
                    client.callZone("zoneCreate", wrongField, request);
                    throw new AssertionError("错误协议字段不应获得写权");
                } catch (WorldService.Conflict expected) {
                    check(expected.getMessage().equals("Writer lease expired"), "复现现场代次字段缺失");
                }
                JsonElement created = client.callZoneAsWriter("A", "zoneCreate", create, request);
                check(created.equals(client.callZoneAsWriter("A", "zoneCreate", create, request)), "跨协议重试使用原回执");
                check(!create.has("owner") && !create.has("epoch"), "宿主写权不会修改调用者请求");

                boolean rejected = false;
                try { client.state(); }
                catch (WorldService.Conflict conflict) { rejected = conflict.getMessage().contains("协议 7"); }
                check(rejected, "协议 6 客户端经真实 WorldServer RPC 拒绝挂载");

                client.enableZoneReads();
                check(original.read(specialColumn).revision == initialRevision, "主区打开后采用分区读取");
                ChunkStore.Lease staging = main.lease();
                check(staging.scopeEpoch == 1 && "A".equals(staging.owner), "预热时主区仍持有列写权");
                projection.replaceStore(main, pages);
                projection.becomeWriter(staging);
                String abandoned = string(create, "zoneId");
                String prewarm = "fixture-preview";
                var mainClimate = new ZoneViewChannel(client, prewarm, "A");
                var specialClimate = new ZoneViewChannel(client, prewarm, "B");
                client.callZone("zoneBindPreview", host("session", prewarm, "zoneId", abandoned, "scopeEpoch", 1), UUID.randomUUID());
                var weather = new ZoneFrameWire.Environment(1, 620, 0.8f, 0.2f, true, true);
                check(mainClimate.publish(weather) && specialClimate.environmentAfter(0).dayTime == 620
                    && !specialClimate.publish(weather),
                    "未激活时区只转发主区环境");
                UUID abortId = UUID.randomUUID();
                JsonObject abort = host("zoneId", abandoned, "scopeEpoch", 1);
                projection.pausePublication(pages);
                JsonElement archived = client.callZone("zoneAbortCreate", abort, abortId);
                check(archived.equals(client.callZone("zoneAbortCreate", abort, abortId)), "预热取消回执可安全重放");
                check(specialClimate.environmentAfter(-1) == null, "取消预热会撤销旧环境通道");
                projection.replaceStore(original, pages);
                projection.becomeWriter(original.lease());
                check(original.lease().scopeId == null && original.read(specialColumn).revision == initialRevision,
                    "预热取消后同一原生投影恢复普通租约并保留封存列");
                projection.pausePublication(pages);
                create.addProperty("zoneId", id());
                client.callZoneAsWriter("A", "zoneCreate", create, UUID.randomUUID());
                String rolledBack = string(create, "zoneId"), rollbackScope = "zone:" + rolledBack;
                client.callZone("zoneActivate", host("zoneId", rolledBack, "scopeEpoch", 1, "profileFingerprint", "rpc-fixture",
                    "expectedRevision", initialRevision), UUID.randomUUID());
                ChunkStore unarmed = new ChunkStore(root, world, DIM, 0, 1, rollbackScope, "B");
                try {
                    unarmed.lease();
                    throw new AssertionError("预装后、原生启动确认前授予了时区写权");
                } catch (ChunkStore.Conflict expected) {
                    check(expected.getMessage().contains("ACTIVATING"), "未确认原生安装时拒绝获取时区租约");
                }
                JsonObject initial = object("x", -8, "y", 64, "z", 8, "items", 17);
                JsonObject safe = object("dimension", DIM, "x", 0.5, "y", 64, "z", 8);
                var source = new ResidentPlayer(initial);
                var target = new ResidentPlayer(null);
                source.other = target;
                target.other = source;
                UUID initialUuid = UUID.randomUUID();
                var initialPlayer = new ZonePlayerHandoff(client, initialUuid, "A", client.requireWriter("A").epoch);
                var endpoint = new ZonePlayerHandoff.Endpoint("main", main.lease().scopeEpoch, source);
                initialPlayer.start(endpoint, initial, safe);
                target.failPrepare = true;
                try {
                    initialPlayer.crossInitial(endpoint, new ZonePlayerHandoff.Endpoint(rollbackScope, 2, target), initialRevision, safe);
                    throw new AssertionError("脚下时区目标预备失败后仍提交");
                } catch (java.io.IOException expected) {
                    check(source.active && !source.frozen && !target.active, "初始晋升前的目标失败原位恢复主区玩家");
                    check(string(client.callZone("zoneScope", protocol("scopeId", rollbackScope), UUID.randomUUID()).getAsJsonObject(),
                        "state").equals("ACTIVATING"), "首位玩家预备失败不会开放目标列写权");
                }
                UUID cancelId = UUID.randomUUID();
                JsonObject cancel = host("zoneId", rolledBack, "scopeEpoch", 2, "expectedRevision", initialRevision);
                JsonElement restored = client.callZone("zoneCancelActivation", cancel, cancelId);
                check(restored.equals(client.callZone("zoneCancelActivation", cancel, cancelId)), "已转移归属后的回滚回执可重放");
                check(original.read(specialColumn).revision == initialRevision, "原子回滚保留原生列封存修订");
                create.addProperty("zoneId", id());
                client.callZoneAsWriter("A", "zoneCreate", create, UUID.randomUUID());
                String zone = string(create, "zoneId"), scope = "zone:" + zone;
                client.callZone("zoneActivate", host("zoneId", zone, "scopeEpoch", 1, "profileFingerprint", "rpc-fixture",
                    "expectedRevision", initialRevision), UUID.randomUUID());
                endpoint = new ZonePlayerHandoff.Endpoint("main", main.lease().scopeEpoch, source);
                var first = initialPlayer.crossInitial(endpoint, new ZonePlayerHandoff.Endpoint(scope, 2, target), initialRevision, safe);
                check(first.authority().scope.equals(scope) && first.authority().playerEpoch == 2 && target.active && !source.active
                    && first.snapshot().equals(initial), "首位玩家原位晋升与原生列写权在一次提交中开放");
                initialPlayer.acknowledgeNativeInput(scope, 2, 0);
                ChunkStore special = new ChunkStore(root, world, DIM, 0, 1, scope, "B");
                ChunkStore.Lease specialLease = special.lease();
                check(specialLease.scopeEpoch == 2 && specialLease.owner.equals("B"), "原生适配取得时区作用域租约");
                check(main.read(specialColumn).revision == initialRevision, "主区可读取时区镜像初始修订");
                long changed = special.commit(specialLease, List.of(new ChunkStore.Write(initialRevision,
                    capture(-1, "B", "1.18.2", "minecraft:glass"))));
                JsonObject updatedPlayer = initial.deepCopy();
                updatedPlayer.addProperty("items", 23);
                var savedPlayer = protocol("owner", "B", "epoch", 1, "scopeId", scope, "scopeEpoch", 2,
                    "playerUuid", initialUuid.toString(), "playerEpoch", 2, "state", updatedPlayer);
                client.callZone("zoneCheckpointPlayer", savedPlayer, UUID.randomUUID());
                var rooted = client.callZone("zoneCheckpointScope",
                    protocol("owner", "B", "epoch", 1, "scopeId", scope, "scopeEpoch", 2), UUID.randomUUID()).getAsJsonObject();
                check(number(rooted, "columnRevision") == changed, "时区原生保存登记当前列与对象页根");
                UUID remount = UUID.randomUUID();
                var recovering = client.callZone("zoneRemountPlayer", host("playerUuid", initialUuid.toString(),
                    "playerEpoch", 2, "targetScopeEpoch", 2, "crossingId", remount.toString()), remount).getAsJsonObject();
                check(string(recovering, "phase").equals("RECOVERING") && number(recovering, "playerEpoch") == 3,
                    "重开递增玩家代次并保留原有输入序号");
                try {
                    client.callZone("zoneCheckpointPlayer", savedPlayer, UUID.randomUUID());
                    throw new AssertionError("重开后旧玩家代次仍能保存");
                } catch (WorldService.Conflict expected) {
                    check(expected.getMessage().contains("写权"), "重开拒绝旧玩家保存");
                }
                var returnObserver = new ResidentPlayer(null);
                returnObserver.other = source;
                source.other = returnObserver;
                var remounted = new ZonePlayerHandoff(client, initialUuid, "A", client.requireWriter("A").epoch);
                var remountGrant = remounted.recover(new ZonePlayerHandoff.Endpoint(scope, 2, returnObserver));
                check(returnObserver.active && remountGrant.snapshot().equals(updatedPlayer), "重开用新观察句柄应用最新玩家封存");
                remounted.acknowledgeNativeInput(scope, 3, 1);
                check(main.revision(specialColumn) == changed && main.read(specialColumn).chunk.palette.contains("minecraft:glass"),
                    "对侧镜像读回跨进程提交后的最新修订");
                try {
                    special.commit(specialLease, List.of(new ChunkStore.Write(0, capture(0, "B", "1.18.2", "minecraft:glass"))));
                    throw new AssertionError("时区适配不得写入只读邻列");
                } catch (ChunkStore.Conflict expected) { check(expected.getMessage().contains("只读邻列"), "服务端拦截跨域写入"); }

                List<Long> acknowledged = new ArrayList<>();
                List<ChunkKey> columns = new ArrayList<>();
                try (ChunkWriteQueue queue = new ChunkWriteQueue(main, main.lease(), 8, (key, revision, snapshot) -> acknowledged.add(revision))) {
                    for (int x = 0; x < 6; x++) {
                        ChunkKey key = new ChunkKey(x, 0);
                        queue.mark(key, 0);
                        columns.add(key);
                    }
                    queue.flushKeys(columns, key -> capture(key.x, "A", "1.20.1", "minecraft:water"), 10000);
                }
                check(acknowledged.size() == 6 && acknowledged.stream().distinct().count() == 6,
                    "原生写队列分片，保留每列自己的修订回执");
                WorldObjects stalePages = new WorldObjects(special);
                stalePages.ticks(specialColumn, new ArrayList<>(), specialLease);
                client.callZone("zoneDegrade", host("zoneId", zone, "scopeEpoch", 2), UUID.randomUUID());
                UUID evacuation = UUID.randomUUID();
                JsonObject requestEvac = host("playerUuid", initialUuid.toString(), "playerEpoch", 3, "crossingId", evacuation.toString());
                JsonObject recovered = client.callZone("zoneEvacuate", requestEvac, evacuation).getAsJsonObject();
                check(recovered.equals(client.callZone("zoneEvacuate", requestEvac, evacuation))
                    && string(recovered, "ownerScope").equals("main") && string(recovered, "phase").equals("RECOVERING")
                    && number(recovered, "lastInputSeq") == 1 && recovered.getAsJsonObject("state").get("x").getAsDouble() == 0.5
                    && recovered.getAsJsonObject("state").get("items").getAsInt() == 23,
                    "撤离先持久化最后安全脚点与原输入序号，允许同一请求重放");
                var settled = client.callZone("zonePlayerStep", host("playerUuid", initialUuid.toString(), "playerEpoch", 4,
                    "crossingId", evacuation.toString(), "step", "finishEvacuation"), UUID.randomUUID()).getAsJsonObject();
                check(string(settled, "phase").equals("READY") && number(settled, "lastInputSeq") == 1,
                    "撤离原生确认独立于新的设备输入");
                try {
                    special.commit(specialLease, List.of(new ChunkStore.Write(changed, capture(-1, "B", "1.18.2", "minecraft:dirt"))));
                    throw new AssertionError("失效租约仍可写入");
                } catch (ChunkStore.Conflict expected) { check(expected.getMessage().contains("代次"), "适配器保留远端旧代次错误"); }
                client.callZone("zoneReopen", host("zoneId", zone, "scopeEpoch", 3, "profileFingerprint", "rpc-fixture",
                    "expectedRevision", changed), UUID.randomUUID());
                ChunkStore.Lease reopened = special.lease();
                try {
                    stalePages.flush(reopened);
                    throw new AssertionError("旧对象页可借用新作用域租约");
                } catch (ChunkStore.Conflict expected) { check(reopened.scopeEpoch == 4, "重开后的作用域代次必须递增"); }
                residentCrossings(client, main.lease(), reopened);
            } finally { WorldService.release(root); }
    }

    private static void nativePlayerReceipt(Path root, String world, WorldService client) throws Exception {
        Map<String, String> settings = Map.of("nexus.ipcAuthority", root.toString(), "nexus.worldId", world,
            "nexus.sessionId", "fixture-player", "nexus.instanceId", "A");
        Map<String, String> previous = new LinkedHashMap<>();
        Path control = Files.createDirectory(root.resolve("fixture-control"));
        try {
            settings.forEach((key, value) -> previous.put(key, System.setProperty(key, value)));
            BridgeFiles nativeBus = new BridgeFiles(control, "fixture");
            JsonObject snapshot = object("playerUuid", PLAYER, "inventory", "fixture");
            String command = id();
            nativeBus.status(command, "ZONE_PLAYER_ACK", "fixture", snapshot);
            JsonObject channel = object("session", "fixture-player", "instance", "A", "commandId", command,
                "waitFor", array("ZONE_PLAYER_ACK"));
            JsonObject status = client.call("getStatus", channel).getAsJsonObject();
            check(command.equals(string(status, "commandId")) && snapshot.equals(status.get("zoneResponse")), "原生玩家快照随正确命令回执上传");
            JsonObject mirror = JsonParser.parseString(Files.readString(control.resolve("status.json"))).getAsJsonObject();
            check(!mirror.has("zoneResponse"), "本地状态镜像只公布玩家操作结果");
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private static void nativeMotionRelay(WorldService client) throws Exception {
        String session = "physical-fixture", scope = SCOPE;
        UUID crossing = UUID.randomUUID();
        var firstInput = ZoneMotionSignal.acknowledge(crossing, UUID.fromString(PLAYER), scope, 2, 25);
        JsonObject address = object("session", session, "instance", "B");
        client.callZone("zonePostMotion", join(address, object("motion", firstInput.json())), UUID.randomUUID());
        var stale = ZoneMotionSignal.acknowledge(crossing, UUID.fromString(PLAYER), scope, 1, 99);
        client.callZone("zonePostMotion", join(address, object("motion", stale.json())), UUID.randomUUID());
        JsonElement admitted = client.callZone("zoneMotionAfter", join(address, object("afterEpoch", 2, "afterInput", 24)), UUID.randomUUID());
        check(admitted.equals(firstInput.json()), "旧玩家代次无法覆盖获权端首条真实输入回执");
        check(client.callZone("zoneMotionAfter", join(address, object("afterEpoch", 2, "afterInput", 25)), UUID.randomUUID()).isJsonNull(),
            "已处理的首条输入回执不会再次交付");
    }

    private static void residentCrossings(WorldService client, ChunkStore.Lease mainLease, ChunkStore.Lease specialLease) throws Exception {
        JsonObject state = object("items", 31, "selected", 4, "velocityX", 0.22);
        JsonObject safe = object("dimension", DIM, "x", 1, "y", 64, "z", 0);
        ResidentPlayer main = new ResidentPlayer(state), special = new ResidentPlayer(null);
        main.other = special;
        special.other = main;
        var a = new ZonePlayerHandoff.Endpoint(mainLease.scopeId, mainLease.scopeEpoch, main);
        var b = new ZonePlayerHandoff.Endpoint(specialLease.scopeId, specialLease.scopeEpoch, special);
        UUID playerId = UUID.randomUUID();
        var coordinator = new ZonePlayerHandoff(client, playerId, mainLease.owner, mainLease.epoch);
        var grant = coordinator.start(a, state, safe);
        String views = "crossing-" + UUID.randomUUID();
        var mainView = coordinator.bindViews(views, specialLease.scopeId);
        var specialView = new ZoneViewChannel(client, views, specialLease.owner);
        var specialSound = sound(-8, 1);
        check(!mainView.publishSounds(List.of(specialSound)) && !specialView.publishSounds(List.of(sound(8, 1), sound(-8, 2))),
            "声源位置和玩家代次必须与当前绑定一致");
        check(specialView.publishSounds(List.of(specialSound, specialSound)) && specialView.publishSounds(List.of(specialSound))
            && specialView.soundsAfter(0).isEmpty(), "只转发被动侧的声源并按事件标识去重");
        var sounds = mainView.soundsAfter(0);
        check(sounds.size() == 1 && sounds.get(0).sound.id.equals(specialSound.id)
            && mainView.soundsAfter(sounds.get(0).sequence).isEmpty(), "当前监听者只收到一次空间音频");
        var waitingSound = sound(-8, 1);
        check(specialView.publishSounds(List.of(waitingSound)), "越界前允许暂存当前代次的声音");
        var weather = new ZoneFrameWire.Environment(10, 192, 0.4f, 0.2f, true, true);
        check(!specialView.publish(weather) && mainView.publish(weather) && !mainView.publish(weather)
            && specialView.environmentAfter(0).dayTime == 192 && specialView.environmentAfter(10) == null,
            "昼夜与天气只由主区发布，旧天气样本丢弃");
        long input = 0;
        for (int i = 0; i < 20; i++) {
            var source = i % 2 == 0 ? a : b;
            var target = i % 2 == 0 ? b : a;
            long oldEpoch = grant.authority().playerEpoch;
            check(coordinator.route(source.scope(), oldEpoch, input), "源端接受最后输入");
            grant = coordinator.cross(source, target, input++, safe);
            check(grant.authority().playerEpoch == oldEpoch + 1 && target.scope().equals(grant.authority().scope)
                && grant.snapshot().equals(state) && main.active != special.active, "折返保持单玩家写权与原位状态");
            if (i == 0) {
                coordinator.bindViews(views, specialLease.scopeId);
                var newSound = sound(8, 2);
                check(specialView.soundsAfter(0).isEmpty() && !mainView.publishSounds(List.of(sound(8, 1)))
                    && mainView.publishSounds(List.of(newSound)) && mainView.soundsAfter(0).isEmpty(),
                    "交接清空旧声场，源端不能作为监听者读取新声场");
                var newSounds = specialView.soundsAfter(sounds.get(0).sequence);
                check(newSounds.size() == 1 && newSounds.get(0).sound.id.equals(newSound.id), "新代次接管时反向转发保持唯一序号");
            }
            check(!coordinator.route(source.scope(), oldEpoch, input) && coordinator.route(target.scope(), oldEpoch + 1, input)
                && !coordinator.route(target.scope(), oldEpoch + 1, input), "新拥有者接收一次输入，旧代次和重复序号均拒绝");
            grant = coordinator.acknowledge(target.scope(), oldEpoch + 1, input++);
        }
        check(main.active && main.residentState.equals(state) && !special.active, "往返保留同一个源端原生句柄和玩家状态");
        main.loseFenceReply = true;
        try { coordinator.cross(a, b, input++, safe); throw new AssertionError("未传播源端围栏回执丢失"); }
        catch (java.io.IOException expected) {
            check(main.active && !main.frozen && !special.active && state.equals(main.residentState), "未登记围栏也要解冻已经封存的原生源玩家");
        }
        special.failPrepare = true;
        special.loseCancelReply = true;
        try { coordinator.cross(a, b, input++, safe); throw new AssertionError("未传播准备故障"); }
        catch (java.io.IOException expected) {
            check(main.active && !main.frozen && !special.active && coordinator.authority() != null
                && expected.getSuppressed().length == 1, "观察端取消回执丢失仍须恢复源端写权和输入");
        }
        main.loseDemoteReply = true;
        main.failResume = true;
        try { coordinator.cross(a, b, input++, safe); throw new AssertionError("未传播源端降级回执丢失"); }
        catch (java.io.IOException expected) {
            check(!main.active && !special.active && coordinator.authority() == null && expected.getSuppressed().length == 1,
                "源端未确认解围栏时，禁止路由输入");
        }
        coordinator.retryInterrupted();
        check(main.active && !main.frozen && !special.active && special.prepared == null && state.equals(main.residentState),
            "宿主从已撤销的持久状态重新解围栏，只恢复源端真人");
        int promotionsBeforeRecovery = special.promotions;
        special.failPromote = true;
        try { coordinator.cross(a, b, input++, safe); throw new AssertionError("未传播晋升故障"); }
        catch (java.io.IOException expected) {
            check(!main.active && !special.active && !coordinator.route(a.scope(), grant.authority().playerEpoch, input),
                "提交后失败不得把写权重交旧端");
        }
        special.losePromoteReply = true;
        try { coordinator.retryInterrupted(); throw new AssertionError("未传播晋升已应用但回执丢失"); }
        catch (java.io.IOException expected) {
            check(special.active && !main.active && coordinator.authority() == null, "恢复中的回执丢失保留目标状态并暂缓输入");
        }
        coordinator.retryInterrupted();
        coordinator.retryInterrupted();
        long recoveredEpoch = coordinator.authority().playerEpoch;
        check(special.active && special.promotions == promotionsBeforeRecovery + 1 && state.equals(special.residentState)
            && !coordinator.route(a.scope(), recoveredEpoch - 1, input) && coordinator.route(b.scope(), recoveredEpoch, input),
            "目标通过同一回执重放恢复，晋升只应用一次，首条输入只到新端");
        grant = coordinator.acknowledge(b.scope(), recoveredEpoch, input);
        String zoneId = b.scope().substring(5);
        client.callZone("zoneBeginUnlock", host("zoneId", zoneId, "scopeEpoch", b.scopeEpoch()), UUID.randomUUID());
        UUID unlockReturn = UUID.randomUUID();
        grant = coordinator.cross(b, a, unlockReturn, grant.authority().lastInputSeq, null);
        var ready = client.callZone("zonePlayerStep", host("playerUuid", playerId.toString(),
            "playerEpoch", grant.authority().playerEpoch, "crossingId", unlockReturn.toString(), "sourceScope", b.scope(),
            "step", "finishUnlockReturn"), UUID.randomUUID()).getAsJsonObject();
        check(main.active && !special.active && string(ready, "phase").equals("READY") && number(ready, "lastInputSeq") == input,
            "解锁迁回原位玩家，管理回执不会伪造设备输入");
        long revision = client.callZone("revision", protocol("x", -1, "z", 0), UUID.randomUUID()).getAsLong();
        client.callZone("zoneArchive", host("zoneId", zoneId, "scopeEpoch", b.scopeEpoch(), "expectedRevision", revision), UUID.randomUUID());
    }

    private static ZoneSoundEvent sound(double x, long epoch) {
        return new ZoneSoundEvent(UUID.randomUUID(), "minecraft:block.stone.step", ZoneSoundEvent.Category.BLOCKS,
            epoch, x, 64, 8, 0.8f, 1.25f, true);
    }


    private static final class ResidentPlayer implements ZonePlayerHandoff.NativePlayer {
        private JsonObject residentState;
        private JsonObject prepared;
        private ResidentPlayer other;
        private UUID promoted;
        private int promotions;
        private boolean active, frozen, failPrepare, failPromote, failResume, loseFenceReply, loseDemoteReply,
            loseCancelReply, losePromoteReply;

        ResidentPlayer(JsonObject snapshot) {
            active = snapshot != null;
            residentState = snapshot;
        }

        @Override public JsonObject fence(UUID crossing, long finalInput) throws java.io.IOException {
            check(active && !frozen, "只有活跃源玩家可封存");
            frozen = true;
            if (loseFenceReply) { loseFenceReply = false; throw new java.io.IOException("injected lost fence reply"); }
            return residentState.deepCopy();
        }

        @Override public void prepare(UUID crossing, JsonObject snapshot) throws java.io.IOException {
            if (active && crossing.equals(promoted)) return;
            check(!active, "目标必须在观察态预备");
            if (failPrepare) { failPrepare = false; throw new java.io.IOException("injected prepare failure"); }
            prepared = snapshot.deepCopy();
        }

        @Override public void demote(UUID crossing) throws java.io.IOException {
            check(active && frozen, "必须先封存再降级");
            active = false;
            if (loseDemoteReply) { loseDemoteReply = false; throw new java.io.IOException("injected lost demotion reply"); }
        }

        @Override public void promote(UUID crossing, long epoch, JsonObject snapshot) throws java.io.IOException {
            if (active && crossing.equals(promoted)) return;
            check(!active && !other.active && snapshot.equals(prepared), "晋升必须消费预备快照且没有另一个真玩家");
            if (failPromote) { failPromote = false; throw new java.io.IOException("injected promote failure"); }
            prepared = null;
            residentState = snapshot.deepCopy();
            active = true;
            frozen = false;
            promoted = crossing;
            promotions++;
            if (losePromoteReply) { losePromoteReply = false; throw new java.io.IOException("injected lost promotion reply"); }
        }

        @Override public void cancelPreparation(UUID crossing) throws java.io.IOException {
            prepared = null;
            if (loseCancelReply) { loseCancelReply = false; throw new java.io.IOException("injected lost cancellation reply"); }
        }

        @Override public void resumeFencedSource(UUID crossing, long playerEpoch) throws java.io.IOException {
            check(residentState != null && !other.active, "源恢复不得复制玩家");
            if (failResume) { failResume = false; throw new java.io.IOException("injected resume failure"); }
            active = true;
            frozen = false;
        }
    }

    private static void waitQueued(WorldWriteLanes lanes, int high, int low) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (lanes.metrics().controlDepth() != high || lanes.metrics().bulkDepth() != low) {
            check(System.nanoTime() < limit, "写队列等待超时");
            Thread.sleep(1);
        }
    }

    private static void await(CountDownLatch latch) {
        try { check(latch.await(5, TimeUnit.SECONDS), "写槽夹具同步超时"); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new AssertionError(stopped); }
    }

    private static JsonObject player(JournalTables db) { return call(db, "zonePlayerStatus", protocol("playerUuid", PLAYER)).getAsJsonObject(); }
    private static JsonObject zone(JsonObject status) { return status.getAsJsonArray("zones").get(0).getAsJsonObject(); }
    private static long revision(JournalTables db, int x) { return call(db, "revision", protocol("x", x, "z", 0)).getAsLong(); }

    private static JsonObject lifecycle(JournalTables db, String op, long epoch, long column) {
        return call(db, op, host("zoneId", ZONE, "scopeEpoch", epoch, "expectedRevision", column, "profileFingerprint", "fixture")).getAsJsonObject();
    }

    private static void page(JournalTables db, JsonObject lease, String kind, int x, JsonElement records) {
        call(db, "putPage", join(lease, object("dimension", DIM, "x", x, "z", 0, "kind", kind, "records", records)));
    }

    private static JsonObject chunk(int x, String instance, String version, int y, int sections, String block) {
        return object("dimension", DIM, "chunkX", x, "chunkZ", 0, "sourceInstance", instance, "version", version, "y0", y,
            "palette", array(block), "runs", array(0, sections * 4096), "biomes", object("palette", array("minecraft:plains"), "runs", array(0, sections * 1024)));
    }

    private static ChunkSnapshot capture(int x, String instance, String version, String block) {
        JsonObject snapshot = chunk(x, instance, version, 0, 1, block);
        snapshot.addProperty("sizeY", 16);
        return new Gson().fromJson(snapshot, ChunkSnapshot.class);
    }

    private static long write(JournalTables db, JsonObject lease, JsonObject chunk, long expected) { return commit(db, lease, stage(db, lease, chunk), expected); }
    private static String stage(JournalTables db, JsonObject lease, JsonObject chunk) { return call(db, "stage", join(lease, object("chunk", chunk))).getAsString(); }
    private static long commit(JournalTables db, JsonObject lease, String stage, long expected) {
        return call(db, "commit", join(lease, object("writes", array(object("stage", stage, "expected", expected))))).getAsLong();
    }

    private static JsonObject step(String crossing, String step, long epoch, Object... tail) {
        return join(host("playerUuid", PLAYER, "crossingId", crossing, "step", step, "playerEpoch", epoch), object(tail));
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private static JsonObject host(Object... args) { return join(lease("A", "main", 2), object(args)); }
    private static JsonObject lease(String owner, String scope, long epoch) { return protocol("owner", owner, "epoch", 1, "scopeId", scope, "scopeEpoch", epoch); }
    private static JsonObject protocol(Object... args) { return join(object("zoneProtocol", 7), object(args)); }

    private static JsonObject join(JsonObject first, JsonObject second) {
        JsonObject out = first.deepCopy();
        second.entrySet().forEach(entry -> out.add(entry.getKey(), entry.getValue()));
        return out;
    }

    private static JsonElement call(JournalTables db, String op, JsonObject args) { return call(db, op, args, id()); }
    private static JsonElement call(JournalTables db, String op, JsonObject args, String id) { return WorldStore.operate(db, op, args, id, null); }

    private static void conflict(Runnable operation, String label) {
        try { operation.run(); throw new AssertionError(label); }
        catch (IllegalArgumentException expected) { check(expected.getMessage() != null, label); }
    }

    private static void check(boolean success, String label) { if (!success) throw new AssertionError(label); }
}
