package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoxLifecycle;
import com.nobodiiiii.nexus.box.BoxProjection;
import com.nobodiiiii.nexus.box.BlockBoxMounts;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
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
                ZoneTicketManager.requireWorldFences();
                if (!box.bounds().terrain().empty()) prepareArea(level, player, box.bounds().terrain(), box.bounds().playerSpace());
                if (box.bounds().empty() && !BlockBoxWorldStore.nativeSave(server)) {
                    BlockBoxWorldStore.attachInventory(level, root, box);
                    ZoneObserverSession.stopped(server);
                } else {
                    BlockBoxMounts.prepare(root, id, false);
                    StreamingWorld.detachStreamingForBox(server);
                    // A previously unlocked column can still have a player session without a box store.
                    ZoneObserverSession.stopped(server);
                    BlockBoxWorldStore.openNative(level);
                }
            }
        }
        var box = BlockBoxWorldStore.session(level);
        BoxLifecycle.command(Nexus.bridge(), cmd, box, new BoxLifecycle.NativeSide() {
            @Override public boolean hasPlayer() { return player != null && player.getCommandSenderWorld() == level; }
            @Override public boolean peerControls(long epoch, long revision) { return ZoneLocalSession.peerControls(epoch, revision); }
            @Override public void closeInteractions() throws Exception { ZoneCrossInteraction.closeForBox(level); }
            @Override public void prepare(ZoneBounds part, ZoneBounds after) throws IOException { prepareArea(level, player, part, after); }
            @Override public void promote() throws Exception { ZoneBoxRuntime.promote(box); }
            @Override public void border(String mode) { peerBorder(box.manifest(), mode); }
            @Override public JsonObject player(boolean recover) throws Exception {
                return recover ? ZoneObserverSession.recoverBoxMain(box, player) : ZoneObserverSession.safeBoxMain(box, player);
            }
            @Override public void release() throws IOException {
                if (player != null) ZoneObserverSession.releaseBoxMain(player);
                if (box.inventoryOnly()) BlockBoxWorldStore.releaseInventory(box);
            }
        });
        return true;
    }

    private static void promote(BlockBoxWorldStore.Session box) throws Exception {
        if (!box.inventoryOnly()) return;
        var server = box.level().getServer();
        BlockBoxWorldStore.commitInventory(box);
        StreamingWorld.detachStreamingForBox(server);
    }

    private static void prepareArea(ServerLevel level, ServerPlayer player, ZoneBounds part, ZoneBounds bounds) throws IOException {
        for (var area : part.parts()) {
            var checked = MovingPlots.bind(level, area);
            if (!java.util.Objects.equals(checked.plotId(), area.plotId()))
                throw new IOException("子世界区域需要使用区域调谐器选择");
        }
        if (!part.fitsHeight(level.getMinBuildHeight(), level.getMaxBuildHeight(), false)
            || !level.getWorldBorder().isWithinBounds(new net.minecraft.world.phys.AABB(part.minX, part.minY, part.minZ,
                part.maxX, part.maxY, part.maxZ))) throw new IOException("时区超出主世界的建造高度或世界边界");
        var safe = ZoneColumnTransition.safeMainPosition(level, player, bounds);
        var feet = ZoneObserverSession.boxFoot(player);
        if (bounds.contains(feet.x, feet.y, feet.z)) moveToSafeMain(player, safe);
        ZoneObserverSession.boxResized(player, safe);
    }

    static void moveToSafeMain(ServerPlayer player, JsonObject safe) {
        player.closeContainer();
        player.connection.teleport(safe.get("x").getAsDouble(), safe.get("y").getAsDouble(), safe.get("z").getAsDouble(),
            player.getYRot(), player.getXRot());
        player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
        player.fallDistance = 0;
    }

    static void tick(ServerLevel level, ServerPlayer player) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        if (box == null) return;
        if (box.special()) {
            var manifest = box.manifest();
            ZoneBorderState.setBox(manifest.zoneId().equals(peerBorderZone) ? peerBorderMode : "auto", manifest);
        }
        if (box.archived()) {
            ZoneEntry.close(level.getServer());
            if (!box.special()) WorldAccess.zoneBoundaryBlocked(false);
            return;
        }
        TerrainGeneration.tick(box);
        syncEnvironment(level, box);
        box.enableAutomaticCapabilities();
        if (player != null) {
            ZoneObserverSession.joinBox(box, player);
            if (box.special() && WorldAccess.zoneOpening() && box.nativeReady()) WorldAccess.zoneReady(Nexus.bridge());
            if (!ZoneEntry.waiting(level.getServer()) && level.getGameTime() % 40 == 0) try {
                ZoneObserverSession.checkpointBox(box, player);
            } catch (IOException busy) {
                Nexus.bridge().diagnostics.put("zoneBoxCheckpoint", busy.toString());
            }
        }
        box.drops().tick(box.manifest().bounds(), box.manifest().layoutRevision(),
            box.live() && box.manifest().state() == BlockBoxManifest.State.ACTIVE,!box.saving());
        ZoneCrossInteraction.tick(level);
        if (box.inventoryOnly()) {
            // A streaming restart requires a local player snapshot. Once player
            // ownership has moved, only the native mount can save this terrain
            // without replacing the remote owner's state with the observer.
            var session = ZoneLocalSession.state();
            var current = session == null ? null : session.current();
            if (box.manifest().needsCellMount() || current != null && current.bounds().isBlockBox()
                    && current.specialOwns() && current.layoutRevision() == box.manifest().layoutRevision()
                    && player != null && ZoneObserverSession.observes(player)) promote(box);
        }
        ZoneObserverSession.publishPlayerPose(level);
        ZoneObserverSession.followSharedView(level);
        try {
            BlockBoxWorldStore.tickNative(level, ZoneLocalSession.boxLink());
            var coordinator = ZoneLocalSession.main();
            if (!box.special() && coordinator != null) coordinator.nativeLayout(box.manifest());
            boolean mounted = !box.archived();
            WorldAccess.zoneBoundaryBlocked(mounted && !box.live(), mounted && box.saving());
            if (ZoneEntry.waiting(level.getServer())) ZoneEntry.advance(level.getServer(),box.manifest(),box.live());
            Nexus.bridge().diagnostics.remove("zoneBoxProjection");
            String issue = box.singleBlocks().issue();
            if (issue != null) Nexus.bridge().diagnostics.put("zoneSingleBlock", issue);
            else Nexus.bridge().diagnostics.remove("zoneSingleBlock");
        }
        catch (RuntimeException failed) {
            // A pending save still fences writes. Do not retire a verified live
            // projection just because its checkpoint has not completed.
            if (failed instanceof BoxProjection.SaveFailed && box.live() && box.saving()) {
                WorldAccess.zoneBoundaryBlocked(false,true);
                Nexus.bridge().diagnostics.put("zoneBoxSaveError", failed.getCause().toString());
                return;
            }
            WorldAccess.zoneBoundaryBlocked(true);
            com.nobodiiiii.nexus.box.BlockBoxProxySync.setDormant(level, box.manifest().bounds(), true);
            Nexus.bridge().diagnostics.put("zoneBoxProjection", failed.toString());
        }
    }

    private static void syncEnvironment(ServerLevel level, BlockBoxWorldStore.Session box) {
        if (!Features.ENVIRONMENT) return;
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        if (current == null || !current.bounds().isBlockBox() || !session.interactionPeer()
            || !box.live() || box.manifest().state() != BlockBoxManifest.State.ACTIVE
            || current.layoutRevision() != box.manifest().layoutRevision()) return;
        var environment = session.exchangeEnvironment(current,
            session.ownsAuthority(current) ? NativeEnvironment.capture(level) : null);
        if (environment != null) NativeEnvironment.apply(level, environment);
    }

    private static void peerBorder(BlockBoxManifest manifest, String mode) {
        peerBorderZone = manifest.zoneId();
        peerBorderMode = mode == null ? "auto" : mode;
        ZoneBorderState.setBox(peerBorderMode, manifest);
    }

    static JsonObject prepared(ServerLevel level, ZoneHandoffControl.Message message) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        var action = ZoneHandoffControl.Action.valueOf(message.body().get("action").getAsString());
        boolean opening = action == ZoneHandoffControl.Action.WARM || action == ZoneHandoffControl.Action.SEAL
            || action == ZoneHandoffControl.Action.PREPARE;
        if (box == null || !WorldAccess.mayPublish() || box.manifest().state() != BlockBoxManifest.State.ACTIVE
            || opening && (!box.projectionReady() || WorldAccess.zoneBoundaryBlocked()))
            throw new IOException("方块盒边界尚未就绪");
        var manifest = box.manifest();
        if (message.body().getAsJsonObject("ticket").get("borderRevision").getAsLong() != manifest.layoutRevision())
            throw new IOException("方块盒准备票据的几何版本已变化");
        String scope = box.special() ? ZoneProtocol.scope(manifest.zoneId()) : ZoneProtocol.MAIN;
        return ZoneObserverSession.preparedCommand(level, resident(level.getServer()), manifest.bounds().playerSpace(), scope,
            manifest.scopeEpoch(), message);
    }

    static WorldService motionService() {
        return WorldService.open(Path.of(System.getProperty("nexus.ipcAuthority")), System.getProperty("nexus.worldId"));
    }

    static void observe(BlockBoxWorldStore.Session box, ServerPlayer player, ZoneNativeInput.Marker marker, boolean ordered) {
        if (box.archived()) return;
        String scope = box.special() ? ZoneProtocol.scope(box.manifest().zoneId()) : ZoneProtocol.MAIN;
        ZoneObserverSession.observe(player, motionService(), box.manifest().bounds().playerSpace(), scope, marker, ordered);
    }
}
