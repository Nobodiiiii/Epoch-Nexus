package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxMigrator;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Native lifecycle commands for sessions whose terrain is owned by their Anvil roots. */
final class ZoneBoxRuntime {
    private static String peerBorderMode = "auto";
    private static UUID peerBorderZone;
    private ZoneBoxRuntime() {}

    static ServerPlayer resident(MinecraftServer server) throws IOException {
        var players = server.getPlayerList().getPlayers();
        if (players.size() != 1) throw new IOException("方块盒需要一个本地原生玩家");
        return players.get(0);
    }

    static boolean command(MinecraftServer server, ServerPlayer player, BridgeFiles.Command cmd) throws Exception {
        if (!cmd.action.startsWith("zoneBox")) return false;
        var level = server.overworld();
        if (cmd.action.equals("zoneBoxMountMain")) {
            if (WorldAccess.zoneProjection() != null || player == null || player.getCommandSenderWorld() != level)
                throw new IOException("时区创建须由主世界玩家发起");
            UUID id = UUID.fromString(ZoneProtocol.requireScope(cmd.zoneScope).substring(5));
            Path root = server.getWorldPath(LevelResource.ROOT).toRealPath();
            var box = BlockBoxManifest.load(root, id);
            if (!box.mainInstanceId().equals(System.getProperty("nexus.instanceId")) || box.scopeEpoch() != cmd.scopeEpoch)
                throw new IOException("主世界方块盒身份不匹配");
            if (BlockBoxWorldStore.session(level) == null || BlockBoxWorldStore.session(level).archived()) {
                prepareArea(level, player, box.bounds(), box.bounds());
                StreamingWorld.flush(level);
                server.saveEverything(false, true, true);
                BlockBoxWorldStore.prepare(root, id, false);
                StreamingWorld.detachStreamingForBox(server);
                // A previously unlocked column can still have a player session without a box store.
                ZoneObserverSession.stopped(server);
                BlockBoxWorldStore.openNative(level);
            }
            WorldAccess.zoneBoundaryBlocked(true);
        }
        var box = BlockBoxWorldStore.session(level);
        if (box == null || !ZoneProtocol.scope(box.manifest().zoneId()).equals(cmd.zoneScope) || box.manifest().scopeEpoch() != cmd.scopeEpoch)
            throw new IOException("本机没有匹配的方块盒原生挂载");
        JsonObject result = status(box);
        switch (cmd.action) {
            case "zoneBoxMountMain", "zoneBoxStatus" -> { }
            case "zoneBoxEdit" -> {
                if (box.special() || player == null || WorldAccess.zoneObserver() || player.getCommandSenderWorld() != level
                    || cmd.zoneRevision != box.manifest().geometryRevision()) throw new IOException("时区范围或玩家写权已变化");
                var part = ZoneBounds.readGeometry(cmd.zonePart);
                var next = box.manifest().edit(part, cmd.zoneActivation);
                ZoneCrossInteraction.closeForBox(level);
                if (cmd.zoneActivation) prepareArea(level, player, part, next.bounds());
                BlockBoxMigrator.beginEdit(box, next);
                WorldAccess.zoneBoundaryBlocked(true);
            }
            case "zoneBoxActivatePeer" -> {
                if (!box.special() || !box.nativeReady()) throw new IOException("方块盒客端尚未加载");
                WorldAccess.activateZone();
                WorldAccess.zoneBoundaryBlocked(false);
                peerBorder(box.manifest(), cmd.zoneBorderMode);
            }
            case "zoneBoxBorder" -> {
                if (!box.special()) throw new IOException("原生客端边框命令的目标不符");
                peerBorder(box.manifest(), cmd.zoneBorderMode);
            }
            case "zoneBoxOnline" -> {
                if (box.special()) throw new IOException("主端负责激活方块盒");
                if (box.manifest().state() == BlockBoxManifest.State.DEGRADED) box.transition(BlockBoxManifest.State.ACTIVE);
                if (box.manifest().state() != BlockBoxManifest.State.ACTIVE || !box.projectionReady())
                    throw new IOException("方块盒占位投影尚未同步");
                WorldAccess.zoneBoundaryBlocked(false);
            }
            case "zoneBoxDegrade" -> {
                if (box.manifest().state() == BlockBoxManifest.State.ACTIVE) box.transition(BlockBoxManifest.State.DEGRADED);
                WorldAccess.zoneBoundaryBlocked(true);
            }
            case "zoneBoxSafe", "zoneBoxRecover" -> {
                if (player == null || box.special()) throw new IOException("需要原生主端玩家");
                result = cmd.action.equals("zoneBoxSafe")
                    ? ZoneObserverSession.safeBoxMain(box, player) : ZoneObserverSession.recoverBoxMain(box, player);
            }
            case "zoneBoxCloseInteractions" -> ZoneCrossInteraction.closeForBox(level);
            case "zoneBoxCancelCreate" -> BlockBoxMigrator.cancelCreating(box);
            case "zoneBoxReleaseMain" -> {
                if (box.special() || !box.archived()) throw new IOException("仅归档完成后释放主端控制");
                if (player != null) ZoneObserverSession.releaseBoxMain(player);
                WorldAccess.zoneBoundaryBlocked(false);
            }
            case "zoneBoxUnlock" -> {
                if (player == null || WorldAccess.zoneObserver()) throw new IOException("先将玩家迁回原生主世界");
                ZoneCrossInteraction.closeForBox(level);
                BlockBoxMigrator.beginUnlock(box);
                WorldAccess.zoneBoundaryBlocked(true);
            }
            default -> throw new IOException("未知方块盒操作 " + cmd.action);
        }
        Nexus.bridge().status(cmd.id, "ZONE_BOX_ACK", "方块盒原生操作已确认", result);
        return true;
    }

    private static void prepareArea(ServerLevel level, ServerPlayer player, ZoneBounds part, ZoneBounds bounds) throws IOException {
        if (part.minY < level.getMinBuildHeight() || part.maxY > level.getMaxBuildHeight()
            || part.isChunkPart() && (part.minY != level.getMinBuildHeight() || part.maxY != level.getMaxBuildHeight())
            || !level.getWorldBorder().isWithinBounds(new net.minecraft.world.phys.AABB(part.minX, part.minY, part.minZ,
                part.maxX, part.maxY, part.maxZ))) throw new IOException("时区超出主世界的建造高度或世界边界");
        var safe = ZoneColumnTransition.safeMainPosition(level, player, bounds);
        var feet = ZoneObserverSession.boxFoot(player);
        if (bounds.contains(feet.x, feet.y, feet.z)) {
            player.closeContainer();
            player.connection.teleport(safe.get("x").getAsDouble(), safe.get("y").getAsDouble(), safe.get("z").getAsDouble(),
                player.getYRot(), player.getXRot());
            player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
            player.fallDistance = 0;
        }
        ZoneObserverSession.boxResized(player, safe);
    }

    static void tick(ServerLevel level, ServerPlayer player) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        if (box == null) return;
        if (box.special()) {
            var manifest = box.manifest();
            ZoneBorder.setBox(manifest.zoneId().equals(peerBorderZone) ? peerBorderMode : "auto", manifest);
        }
        if (box.archived()) {
            if (!box.special()) WorldAccess.zoneBoundaryBlocked(false);
            return;
        }
        syncEnvironment(level, box);
        box.enableAutomaticCapabilities();
        if (player != null) {
            ZoneObserverSession.joinBox(box, player);
            if (box.special() && WorldAccess.zoneOpening() && box.nativeReady()) WorldAccess.zoneReady(Nexus.bridge());
            if (level.getGameTime() % 40 == 0) try {
                ZoneObserverSession.checkpointBox(box, player, null, false);
            } catch (IOException busy) {
                Nexus.bridge().diagnostics.put("zoneBoxCheckpoint", busy.toString());
            }
        }
        ZoneCrossInteraction.tick(level);
        ZoneObserverSession.followSharedView(level);
        if (box.special() && box.manifest().state() != BlockBoxManifest.State.ACTIVE) WorldAccess.zoneBoundaryBlocked(true);
        else if (box.special() && box.projectionReady() && box.manifest().state() == BlockBoxManifest.State.ACTIVE)
            WorldAccess.zoneBoundaryBlocked(false);
        try { BlockBoxWorldStore.tickNative(level); }
        catch (RuntimeException failed) {
            WorldAccess.zoneBoundaryBlocked(true);
            com.nobodiiiii.nexus.box.BlockBoxProxySync.setDormant(level, box.manifest().bounds(), true);
            Nexus.bridge().diagnostics.put("zoneBoxProjection", failed.toString());
        }
    }

    private static void syncEnvironment(ServerLevel level, BlockBoxWorldStore.Session box) {
        var sync = ZoneLocalSession.frames();
        var config = sync == null ? null : sync.config();
        if (config == null || !config.bounds().isBlockBox() || !sync.interactionPeer()
            || box.manifest().state() != BlockBoxManifest.State.ACTIVE
            || config.layout().borderRevision != box.manifest().geometryRevision()) return;
        if (!box.special()) sync.publishEnvironment(config, ZoneBoxEnvironment.capture(level));
        else {
            var environment = sync.takeEnvironment(config);
            if (environment != null) environment.apply(level);
        }
    }

    private static void peerBorder(BlockBoxManifest manifest, String mode) {
        peerBorderZone = manifest.zoneId();
        peerBorderMode = mode == null ? "auto" : mode;
        ZoneBorder.setBox(peerBorderMode, manifest);
    }

    static JsonObject status(BlockBoxWorldStore.Session box) {
        return AtomicFiles.objectOf("state", box.manifest().state().name(), "ready", box.projectionReady(),
            "problem", box.migrationIssue() == null ? "" : box.migrationIssue());
    }

    static void observe(BlockBoxWorldStore.Session box, ServerPlayer player, ZoneNativeInput.Marker marker, boolean ordered) {
        if (box.archived()) return;
        var service = WorldService.open(Path.of(System.getProperty("nexus.ipcAuthority")), System.getProperty("nexus.worldId"));
        String scope = box.special() ? ZoneProtocol.scope(box.manifest().zoneId()) : ZoneProtocol.MAIN;
        ZoneObserverSession.observe(player, service, box.manifest().bounds(), scope, marker, ordered);
    }
}
