package com.nobodiiiii.nexus;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.Snapshot;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.world.level.Level;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.box.BlockBoxPlayerStore;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZonePreparedHandoff;
import net.minecraft.client.server.IntegratedPlayerList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/** Promotes or demotes the same resident player on its native server thread. */
public final class ZoneObserverSession implements AutoCloseable {
    static UUID relayPlayerId(ServerPlayer player) {
        var lease = com.nobodiiiii.nexus.bridge.AutoRuntime.remote();
        return lease == null ? player.getUUID() : UUID.fromString(lease.settings().get("player").getAsString());
    }

    private enum Mode { PLAYER, FENCED, OBSERVER }
    private record Prepared(UUID crossing, CompoundTag player, ListTag inventory, CompoundTag extension,
                            double x, double y, double z, float yaw, float pitch, int selected, ZonePlayerMotion movement,
                            ZoneMotionSignal.Point remainder) {}
    private record Warm(ZonePreparedHandoff.Ticket ticket, Prepared decoded, CompoundTag portable, JsonObject snapshot, long until) {}
    private static final java.util.Set<String> CROSSING_FIELDS = java.util.Set.of("Motion", "OnGround", "FallDistance", "Air", "Fire",
        "foodLevel", "foodTickTimer", "foodExhaustionLevel", "foodSaturationLevel", "HurtTime", "PortalCooldown");

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeObserverTickFence {}

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface NativeObserverSaveFence {}

    private static final ConcurrentHashMap<ServerPlayer, ZoneObserverSession> SESSIONS = new ConcurrentHashMap<>();
    private final ServerLevel level;
    private final ServerPlayer player;
    private volatile Mode mode;
    private volatile long playerEpoch;
    private UUID fencedCrossing, promotedCrossing;
    private Prepared staged, frozen;
    private JsonObject frozenSnapshot;
    private JsonObject frozenRollback;
    private Warm warm, previousWarm;
    private ZonePreparedHandoff.TargetPrepared fastPrepared;
    private ZonePreparedHandoff.SourceSealed fastSeal;
    private ZonePlayerMotion fastArrival;
    private UUID nextCrossing;
    private long warmUntil, nextWarmTick, landingVersion;
    private volatile boolean unordered;
    private boolean orderedCrossing;
    private ZoneMotionSignal.Point previous;
    private volatile ZoneMotionSignal motion;
    private CompletableFuture<Boolean> motionSend;
    private volatile UUID awaitingNativeInput;
    private long unfencedUntil;
    private long fenceCheckAt;
    private UUID acknowledgedNativeInput;
    private UUID failedNativeInput;
    private Vec3 continuation;
    private long latestMarker = -1;
    private ZonePlayerMotion latestMotion, crossingMotion;
    private long nextBlockedNotice;
    private BlockBoxPlayerStore boxPlayers;
    private java.nio.channels.FileChannel boxNativeLease;
    private JsonObject lastSafeMain;

    ZoneObserverSession(ServerLevel level, ServerPlayer player, long epoch, boolean observer) {
        this.level = Objects.requireNonNull(level);
        this.player = Objects.requireNonNull(player);
        requireThread();
        if (level.getServer() != player.getServer() || epoch < 1) throw new IllegalArgumentException("Invalid native zone player");
        if (!ZoneTicketManager.hasFence(ServerPlayer.class, NativeObserverTickFence.class)
            || !ZoneTicketManager.hasFence(IntegratedPlayerList.class, NativeObserverSaveFence.class))
            throw new IllegalStateException("Zone observers require the native player tick and storage fences");
        playerEpoch = epoch;
        mode = observer ? Mode.OBSERVER : Mode.PLAYER;
        if (SESSIONS.putIfAbsent(player, this) != null) throw new IllegalStateException("Native player already belongs to a zone session");
        if (observer) {
            try { player.setGameMode(GameType.SPECTATOR); }
            catch (RuntimeException | Error failure) { SESSIONS.remove(player, this); throw failure; }
        }
    }

    public static boolean permitsSimulation(Entity entity) {
        if (SESSIONS.isEmpty() || !(entity instanceof ServerPlayer player)) return true;
        ZoneObserverSession session = SESSIONS.get(player);
        return session == null || session.mode == Mode.PLAYER && session.awaitingNativeInput == null
            && !ZoneCrossInteraction.lends(player) && !session.crossingPending()
            && !ZoneNativeInput.waitingForArrival(session.playerEpoch);
    }

    static long packetEpoch(ServerPlayer player) {
        var session = SESSIONS.get(player);
        if (session == null) return 0;
        long epoch = session.playerEpoch;
        return session.mode == Mode.PLAYER && session.awaitingNativeInput == null
            && !ZoneCrossInteraction.lends(player) && !session.crossingPending() && !ZoneNativeInput.waitingForArrival(epoch)
            ? epoch : -1;
    }

    static boolean observes(ServerPlayer player) {
        var session = SESSIONS.get(player);
        return session != null && session.mode == Mode.OBSERVER;
    }

    static void unorderedPacket(ServerPlayer player) {
        var session = SESSIONS.get(player);
        if (session != null && session.mode == Mode.PLAYER) session.unordered = true;
    }

    private static final class OrderedPackets {
        static final boolean AVAILABLE = ZoneTicketManager.hasFence(net.minecraft.network.Connection.class, ZoneServerWake.PacketFence.class)
            && ZoneTicketManager.hasFence(net.minecraft.network.protocol.PacketUtils.class, ZoneServerWake.PacketFence.class)
            && net.minecraftforge.fml.ModList.get().getMods().stream()
                .allMatch(mod -> java.util.Set.of("minecraft", "forge", ModIdentity.ID).contains(mod.getModId()));
    }

    static ListTag projectInventory(ServerLevel level, String portable) throws Exception {
        Tag encoded = new TagParser(new StringReader(portable)).readValue();
        if (!(encoded instanceof ListTag list)) throw new IOException("玩家物品栏格式无效");
        ListTag items = ItemTransfer.decodeList(list, ItemTransfer.destination(level));
        Nexus.validateInventory(items);
        return items;
    }

    static void stopped(MinecraftServer server) {
        for (var entry : SESSIONS.entrySet()) if (entry.getKey().getServer() == server) {
            entry.getValue().releaseBoxLease();
            SESSIONS.remove(entry.getKey(), entry.getValue());
        }
    }

    static void watchCrossing(MinecraftServer server) {
        var sync = ZoneLocalSession.frames();
        var config = sync == null ? null : sync.config();
        for (var player : server.getPlayerList().getPlayers()) {
            var session = SESSIONS.get(player);
            if (session == null) continue;
            if (session.fencedCrossing != null && session.fenceCheckAt != 0 && System.nanoTime() >= session.fenceCheckAt) {
                session.recheckFence();
                continue;
            }
            if (session.mode != Mode.PLAYER) continue;
            if (session.awaitingNativeInput != null && config != null && config.epoch() > session.playerEpoch
                && !sync.ownsAuthority(config)) {
                // A committed landing may still be revoked while admission is closed.
                session.awaitingNativeInput = null;
                session.continuation = null;
                session.motion = null;
                session.motionSend = null;
                session.mode = Mode.OBSERVER;
                session.releaseBoxLease();
                player.setGameMode(GameType.SPECTATOR);
                WorldAccess.zonePlayerOwner(false);
                ZoneNativeInput.stop();
            } else if (session.crossingPending() && System.nanoTime() >= session.unfencedUntil) {
                // Without a native fence the coordinator cannot commit this movement.
                session.rejectCrossing();
            }
        }
    }

    private void recheckFence() {
        fenceCheckAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        try {
            String scope = WorldAccess.zoneProjection() == null ? ZoneProtocol.MAIN : WorldAccess.zoneProjection().scope;
            var service = WorldService.open(Path.of(System.getProperty("nexus.ipcAuthority")), System.getProperty("nexus.worldId"));
            var query = com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf("playerUuid", relayPlayerId(player).toString());
            var saved = boxPlayers == null ? service.callZone("zonePlayerStatus", query, UUID.randomUUID()) : boxPlayers.read();
            if (saved == null) return;
            if (!saved.isJsonObject()) return;
            var grant = saved.getAsJsonObject();
            if (grant.get("playerEpoch").getAsLong() != playerEpoch || !scope.equals(grant.get("ownerScope").getAsString())) {
                fenceCheckAt = 0;
                return;
            }
            String phase = grant.get("phase").getAsString();
            if (boxPlayers != null) {
                // A published box fence is recovered by the coordinator. A native-only fence has no target proof.
                if (phase.equals("READY")) resumeSource(fencedCrossing, scope, grant);
                return;
            }
            if (ZoneProtocol.MAIN.equals(scope) && (phase.equals("FENCED") || phase.equals("PREPARED"))
                && fencedCrossing.toString().equals(grant.get("crossingId").getAsString())) {
                query.addProperty("step", "abort");
                query.addProperty("crossingId", fencedCrossing.toString());
                query.addProperty("playerEpoch", playerEpoch);
                grant = service.callZoneAsWriter(System.getProperty("nexus.instanceId"), "zonePlayerStep", query, UUID.randomUUID()).getAsJsonObject();
                resumeSource(fencedCrossing, scope, grant);
            }
        } catch (Exception failed) {
            Nexus.bridge().diagnostics.put("zoneFenceRecovery", failed.toString());
        }
    }

    static void joined(ServerLevel level, ServerPlayer player) throws Exception {
        var box = BlockBoxWorldStore.session(level);
        if (box != null && !box.archived()) joinBox(box, player);
        else if (WorldAccess.zoneProjection() != null && !SESSIONS.containsKey(player))
            new ZoneObserverSession(level, player, 1, true);
    }

    static void joinBox(BlockBoxWorldStore.Session box, ServerPlayer player) throws Exception {
        if (player == null || player.getCommandSenderWorld() != box.level() || SESSIONS.containsKey(player)) return;
        var store = new BlockBoxPlayerStore(box.mainWorld(), box.manifest(), relayPlayerId(player));
        var saved = store.read();
        boolean mainOwner = !box.special() && (saved == null || ZoneProtocol.MAIN.equals(saved.get("ownerScope").getAsString())
            && saved.get("phase").getAsString().equals("READY"));
        long epoch = saved == null ? 1 : saved.get("playerEpoch").getAsLong();
        var session = new ZoneObserverSession(box.level(), player, epoch, !mainOwner);
        session.boxPlayers = store;
        try {
            if (mainOwner) {
                session.claimBoxLease();
                if (saved != null && box.manifest().state() != com.nobodiiiii.nexus.box.BlockBoxManifest.State.CREATING)
                    session.restore(saved, ZoneProtocol.MAIN);
                else session.armMotion(ZoneProtocol.MAIN, -1, null);
            } else if (saved != null && saved.has("lastSafeMainPosition")) session.lastSafeMain = saved.getAsJsonObject("lastSafeMainPosition");
            if (box.special()) {
                var bounds = box.manifest().bounds().parts().get(0);
                player.connection.teleport((bounds.minX + (double) bounds.maxX) / 2, bounds.minY,
                    (bounds.minZ + (double) bounds.maxZ) / 2, player.getYRot(), player.getXRot());
            }
            WorldAccess.zonePlayerOwner(mainOwner);
        } catch (Exception failed) {
            session.close();
            throw failed;
        }
    }

    static void boxResized(ServerPlayer player, JsonObject safe) {
        var session = SESSIONS.get(player);
        if (session != null && session.boxPlayers != null) {
            session.lastSafeMain = safe;
            session.previous = boxFoot(player);
            session.nextCrossing = null;
        }
    }

    static JsonObject recoverBoxMain(BlockBoxWorldStore.Session box, ServerPlayer player) throws Exception {
        if (box.special()) throw new IOException("只有主世界可以恢复方块盒玩家");
        joinBox(box, player);
        var session = SESSIONS.get(player);
        if (session == null) throw new IOException("主世界原生玩家尚未就绪");
        if (ZoneCrossInteraction.lends(player)) throw new IOException("远程容器仍在结算玩家背包");
        var saved = session.boxPlayers.read();
        if (saved == null || session.mode == Mode.PLAYER && saved.get("phase").getAsString().equals("READY")
            && ZoneProtocol.MAIN.equals(saved.get("ownerScope").getAsString())) return saved;
        var safe = ZoneColumnTransition.safeBoxPosition(box.level(), player, box.manifest().bounds(),
            saved.getAsJsonObject("lastSafeMainPosition"));
        session.claimBoxLease();
        try {
            var ready = session.boxPlayers.recoverMain(safe);
            session.restore(ready, ZoneProtocol.MAIN);
            session.lastSafeMain = safe;
            return ready;
        } catch (Exception failed) {
            session.releaseBoxLease();
            throw failed;
        }
    }

    static JsonObject safeBoxMain(BlockBoxWorldStore.Session box, ServerPlayer player) throws IOException {
        var session = SESSIONS.get(player);
        var candidate = session == null ? null : session.lastSafeMain;
        return ZoneColumnTransition.safeBoxPosition(box.level(), player, box.manifest().bounds(), candidate);
    }

    static void releaseBoxMain(ServerPlayer player) throws IOException {
        var session = SESSIONS.get(player);
        if (session != null && session.boxPlayers != null) {
            if (session.mode != Mode.PLAYER || ZoneCrossInteraction.lends(player))
                throw new IOException("主端玩家写权尚未恢复");
            session.close();
        }
        WorldAccess.clearZonePlayerOwner();
        ZoneNativeInput.stop();
    }

    static void checkpointBox(BlockBoxWorldStore.Session box, ServerPlayer player, UUID loan, boolean returning) throws Exception {
        var session = SESSIONS.get(player);
        if (session == null || session.boxPlayers == null || session.mode != Mode.PLAYER) return;
        if (loan == null && !permitsSimulation(player)) return;
        var snapshot = session.capture();
        if (loan != null && !returning) {
            snapshot.addProperty("inventoryLoan", loan.toString());
            snapshot.addProperty("inventoryLoanEpoch", session.playerEpoch);
        }
        var bounds = box.manifest().bounds();
        String scope = box.special() ? ZoneProtocol.scope(box.manifest().zoneId()) : ZoneProtocol.MAIN;
        if (!box.special() && ZoneColumnTransition.safeBoxLanding(box.level(), player, bounds, player.getX(), player.getY(), player.getZ())) {
            session.lastSafeMain = position(player).json();
            session.lastSafeMain.addProperty("dimension", box.level().dimension().location().toString());
        }
        session.boxPlayers.checkpoint(scope, session.playerEpoch, snapshot, session.lastSafeMain);
    }

    private void claimBoxLease() throws IOException {
        if (boxPlayers != null && boxNativeLease == null) boxNativeLease = boxPlayers.claimNative();
    }

    private void releaseBoxLease() {
        var lease = boxNativeLease;
        boxNativeLease = null;
        if (lease != null) try { lease.close(); }
        catch (IOException failed) { Nexus.bridge().diagnostics.put("zoneBoxPlayerLockError", failed.toString()); }
    }

    static void followSharedView(ServerLevel level) {
        var frame = ZoneCameraClient.audioFrame();
        if (frame == null || frame.ownsAuthority || frame.camera == null || level.dimension() != Level.OVERWORLD) return;
        var point = frame.camera.position;
        int x = ZoneBounds.chunk(point.x), z = ZoneBounds.chunk(point.z);
        for (ServerPlayer player : level.players()) {
            var observer = SESSIONS.get(player);
            if (observer == null || observer.mode != Mode.OBSERVER || ZoneCrossInteraction.proxy(player) || player.isPassenger()
                || player.chunkPosition().x == x && player.chunkPosition().z == z
                    && (!frame.bounds.isBlockBox() || Math.abs(player.getY() - point.y) < 16)) continue;
            // Move only the read-only spectator's native tracking center so remote resident chunks reach its client.
            player.connection.teleport(point.x, point.y, point.z, frame.camera.yaw, frame.camera.pitch);
            level.getChunkSource().move(player);
        }
    }

    static void restoreMain(ServerLevel level, ServerPlayer player, WorldService service) throws Exception {
        if (SESSIONS.containsKey(player)) return;
        JsonObject query = new JsonObject();
        query.addProperty("playerUuid", relayPlayerId(player).toString());
        JsonElement value = service.callZone("zonePlayerStatus", query, UUID.randomUUID());
        if (!value.isJsonObject()) return;
        var saved = value.getAsJsonObject();
        if (!ZoneProtocol.MAIN.equals(saved.get("ownerScope").getAsString()) || !saved.get("phase").getAsString().equals("READY")) {
            query.add("playerEpoch", saved.get("playerEpoch"));
            saved = service.callZoneAsWriter(System.getProperty("nexus.instanceId"), "zoneRestoreMainPlayer", query,
                UUID.randomUUID()).getAsJsonObject();
        }
        long epoch = saved.get("playerEpoch").getAsLong();
        var session = new ZoneObserverSession(level, player, epoch, false);
        session.restore(saved, ZoneProtocol.MAIN);
    }

    private void restore(JsonObject saved, String scope) throws Exception {
        claimBoxLease();
        var state = saved.getAsJsonObject("state");
        if (level.dimension().location().toString().equals(state.get("dimension").getAsString()))
            apply(decode(UUID.randomUUID(), state));
        long epoch = saved.get("playerEpoch").getAsLong();
        if (state.has("inventoryLoan")) ZoneCrossInteraction.recover(player, epoch, UUID.fromString(state.get("inventoryLoan").getAsString()),
            state.has("inventoryLoanEpoch") ? state.get("inventoryLoanEpoch").getAsLong() : epoch);
        playerEpoch = epoch;
        mode = Mode.PLAYER;
        staged = frozen = null;
        frozenSnapshot = frozenRollback = null;
        fastSeal = null;
        fencedCrossing = null;
        fenceCheckAt = 0;
        continuation = null;
        ZoneNativeInput.cancelArrival();
        armMotion(scope, saved.get("lastInputSeq").getAsLong(), null);
        WorldAccess.zonePlayerOwner(true);
    }

    static void checkpoint(MinecraftServer server, WorldService service, ChunkStore.Lease lease) throws Exception {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var session = SESSIONS.get(player);
            if (session == null || !permitsSimulation(player)) continue;
            JsonObject command = checkpointBasis(lease);
            command.addProperty("playerUuid", relayPlayerId(player).toString());
            command.addProperty("playerEpoch", session.playerEpoch);
            command.add("state", session.capture());
            service.callZone("zoneCheckpointPlayer", command, UUID.randomUUID());
        }
    }

    static JsonObject checkpointBasis(ChunkStore.Lease lease) {
        JsonObject command = new JsonObject();
        command.addProperty("owner", lease.owner);
        command.addProperty("epoch", lease.epoch);
        command.addProperty("scopeId", lease.scopeId);
        command.addProperty("scopeEpoch", lease.scopeEpoch);
        return command;
    }

    static void checkpointInteraction(ServerPlayer player, WorldService service, ChunkStore.Lease lease, UUID loan, boolean returning) throws Exception {
        var session = SESSIONS.get(player);
        if (session == null) throw new IOException("Inventory custody requires the current native player session");
        var command = checkpointBasis(lease);
        command.addProperty("playerUuid", relayPlayerId(player).toString());
        command.addProperty("playerEpoch", session.playerEpoch);
        var state = session.capture();
        command.addProperty("inventoryLoan", loan.toString());
        if (!returning) state.addProperty("inventoryLoan", loan.toString());
        command.add("state", state);
        service.callZone("zoneCheckpointPlayer", command, UUID.randomUUID());
    }

    static void blockMainBoundary(ServerLevel level, boolean blocked) {
        WorldAccess.zoneBoundaryBlocked(blocked);
        if (!blocked) return;
        for (ServerPlayer player : level.players()) {
            var session = SESSIONS.get(player);
            if (session == null || session.mode != Mode.PLAYER) continue;
            if (session.crossingPending()) session.rejectCrossing();
            if (ZoneNativeInput.playerEpoch() < 0) session.armMotion(ZoneProtocol.MAIN, session.latestMarker, null);
        }
    }

    static void observe(ServerPlayer player, WorldService service, ZoneBounds bounds, String scope, ZoneNativeInput.Marker marker, boolean ordered) {
        ZoneObserverSession session = SESSIONS.get(player);
        if (session != null) session.observe(service, bounds, scope, marker, ordered);
    }

    private boolean crossingPending() {
        ZoneMotionSignal event = motion;
        return event != null && event.kind == ZoneMotionSignal.Kind.CROSS;
    }

    private void observe(WorldService service, ZoneBounds bounds, String scope, ZoneNativeInput.Marker marker, boolean ordered) {
        requireThread();
        if (mode != Mode.PLAYER || ZoneCrossInteraction.lends(player) || marker.epoch() != playerEpoch || marker.sequence() <= latestMarker) return;
        if (crossingPending()) {
            publishMotion(service);
            return;
        }
        latestMarker = marker.sequence();
        if (marker.motion() != null) latestMotion = marker.motion();
        if (motion != null) {
            publishMotion(service);
            return;
        }
        if (awaitingNativeInput != null) {
            if (!marker.physical() && !bounds.isBlockBox()) return;
            motion = ZoneMotionSignal.acknowledge(awaitingNativeInput, relayPlayerId(player), scope, playerEpoch, marker.sequence());
        } else {
            ZoneMotionSignal.Point accepted = bounds.isBlockBox() ? boxFoot(player) : position(player);
            if (accepted == null) return;
            if (player.isPassenger()) {
                previous = position(player.getRootVehicle());
                return;
            }
            if (previous == null) { previous = accepted; return; }
            boolean hasWarm = nextCrossing != null && level.getGameTime() <= warmUntil;
            motion = ZoneMotionSignal.sweep(hasWarm ? nextCrossing : UUID.randomUUID(), relayPlayerId(player), scope, playerEpoch, marker.sequence(),
                bounds, previous, accepted);
            if (motion == null) {
                if (bounds.isBlockBox() && WorldAccess.zoneBoundaryBlocked()
                    && bounds.contains(accepted.x, accepted.y, accepted.z) == ZoneProtocol.MAIN.equals(scope)) {
                    if (lastSafeMain != null && ZoneProtocol.MAIN.equals(scope))
                        teleport(ZoneMotionSignal.Point.read(lastSafeMain));
                    else teleport(previous);
                    return;
                }
                if (bounds.isBlockBox() || ordered && marker.physical() && !unordered) offerWarm(bounds, scope, accepted, marker);
                previous = accepted;
                return;
            }
            orderedCrossing = !bounds.isBlockBox() && ordered && hasWarm && !unordered && OrderedPackets.AVAILABLE;
            nextCrossing = null;
            crossingMotion = marker.motion() != null ? marker.motion() : ZonePlayerKinematics.capture(player).withVelocity(
                accepted.x - previous.x, accepted.y - previous.y, accepted.z - previous.z);
            if (WorldAccess.zoneBoundaryBlocked() || !ZoneLocalSession.canStartCrossing()) {
                rejectCrossing();
                return;
            }
            resetInteraction();
            unfencedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            ZoneNativeInput.pending(true);
        }
        try {
            motion = motion.atQpc(System.nanoTime());
        } catch (RuntimeException | LinkageError failure) {
            Nexus.bridge().diagnostics.put("zoneQpcError", failure.toString());
        }
        publishMotion(service);
    }

    private void offerWarm(ZoneBounds bounds, String scope, ZoneMotionSignal.Point accepted, ZoneNativeInput.Marker marker) {
        long tick = level.getGameTime();
        if (tick < nextWarmTick || !ZoneLocalSession.handoffAvailable() || !bounds.isBlockBox() && !OrderedPackets.AVAILABLE
            || player.containerMenu != player.inventoryMenu || player.isUsingItem()) return;
        double dx = accepted.x - previous.x, dz = accepted.z - previous.z;
        double dy = bounds.isBlockBox() ? accepted.y - previous.y : 0;
        double speed2 = dx * dx + dy * dy + dz * dz;
        if (speed2 < 0.0001 || speed2 > 25 || !bounds.isBlockBox() && speed2 > 4) return;
        UUID crossing = nextCrossing != null && tick <= warmUntil ? nextCrossing : UUID.randomUUID();
        var predicted = new ZoneMotionSignal.Point(accepted.x + dx * 6, accepted.y + dy * 6, accepted.z + dz * 6);
        var sweep = ZoneMotionSignal.sweep(crossing, relayPlayerId(player), scope, playerEpoch, marker.sequence(), bounds, accepted, predicted);
        if (sweep == null) return;
        nextWarmTick = tick + 2;
        if (bounds.isBlockBox()) {
            var sync = ZoneLocalSession.frames();
            if (sync != null) sync.prewarmLanding(sweep.landing);
            return;
        }
        try {
            EnvironmentTransfer.requireTransferable(player);
            JsonObject snapshot = capture();
            copyPosition(snapshot, sweep.landing);
            ZonePreparedHandoff.hash(snapshot);
            var body = new JsonObject();
            body.add("motion", sweep.json());
            body.add("snapshot", snapshot);
            if (ZoneLocalSession.publishHandoff(ZoneHandoffControl.Type.WARM, crossing, body)) {
                nextCrossing = crossing;
                warmUntil = tick + 8;
            }
        } catch (Exception unavailable) {
            Nexus.bridge().diagnostics.put("zonePreparedFallback", unavailable.toString());
        }
    }

    private void rejectCrossing() {
        var safe = motion.from;
        if (boxPlayers != null && WorldAccess.zoneBoundaryBlocked() && ZoneProtocol.MAIN.equals(motion.scope)
            && lastSafeMain != null && ZoneColumnTransition.safeBoxLanding(level, player, BlockBoxWorldStore.session(level).manifest().bounds(),
                lastSafeMain.get("x").getAsDouble(), lastSafeMain.get("y").getAsDouble(), lastSafeMain.get("z").getAsDouble()))
            safe = ZoneMotionSignal.Point.read(lastSafeMain);
        teleport(safe);
        previous = safe;
        motion = null;
        motionSend = null;
        crossingMotion = null;
        ZoneNativeInput.pending(false);
        if (level.getGameTime() >= nextBlockedNotice) {
            nextBlockedNotice = level.getGameTime() + 40;
            Nexus.zoneBoundaryNotice(player);
        }
    }

    private void publishMotion(WorldService service) {
        if (motionSend != null) {
            if (!motionSend.isDone()) return;
            try { if (motionSend.join()) return; }
            catch (CompletionException failure) { Nexus.bridge().diagnostics.put("zoneMotionError", failure.getCause().toString()); }
        }
        JsonObject args = new JsonObject();
        args.addProperty("session", System.getProperty("nexus.sessionId"));
        args.addProperty("instance", System.getProperty("nexus.instanceId"));
        if (!AutoRuntime.managed()) {
            var host = ZoneLocalSession.main();
            String channel = host == null ? null : host.motionChannel();
            if (channel == null) return;
            args.addProperty("peerChannel", channel);
        }
        var event = motion;
        args.add("motion", event.json());
        UUID id = event.crossing;
        boolean fast = ZoneLocalSession.publishHandoff(ZoneHandoffControl.Type.MOTION, id, event.json());
        motionSend = CompletableFuture.supplyAsync(() -> {
            if (motion != event || mode != Mode.PLAYER) return true;
            try { return service.callZone("zonePostMotion", args, id).getAsBoolean(); }
            catch (IOException failure) { throw new CompletionException(failure); }
        }, fast ? CompletableFuture.delayedExecutor(24, java.util.concurrent.TimeUnit.MILLISECONDS) : java.util.concurrent.ForkJoinPool.commonPool());
    }

    private static ZoneMotionSignal.Point position(Entity entity) {
        double x = entity.getX(), y = entity.getY(), z = entity.getZ();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000) return null;
        return new ZoneMotionSignal.Point(x, y, z);
    }

    static ZoneMotionSignal.Point boxFoot(Entity entity) {
        var box = entity.getBoundingBox();
        return new ZoneMotionSignal.Point((box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2);
    }

    private void armMotion(String scope, long lastInput, UUID committed) {
        previous = boxPlayers == null ? position(player) : boxFoot(player);
        latestMarker = lastInput;
        motion = null;
        motionSend = null;
        nextCrossing = null;
        unordered = orderedCrossing = false;
        latestMotion = crossingMotion = null;
        awaitingNativeInput = committed;
        ZoneNativeInput.arm(scope, playerEpoch, lastInput);
    }

    @FunctionalInterface interface InputFence { void hold() throws Exception; }

    static JsonObject command(ServerLevel level, ServerPlayer player, WorldService service, ZoneBounds bounds, BridgeFiles.Command command,
                              InputFence input) throws Exception {
        JsonObject request = new JsonObject();
        request.addProperty("playerUuid", relayPlayerId(player).toString());
        JsonElement live = service.callZone("zonePlayerStatus", request, UUID.randomUUID());
        JsonObject grant = live.isJsonObject() ? live.getAsJsonObject() : null;
        return command(level, player, bounds, grant, command, input);
    }

    static JsonObject boxCommand(BlockBoxWorldStore.Session box, ServerPlayer player, BridgeFiles.Command command,
                                 InputFence input) throws Exception {
        joinBox(box, player);
        String scope = box.special() ? ZoneProtocol.scope(box.manifest().zoneId()) : ZoneProtocol.MAIN;
        if (!scope.equals(command.zoneScope) || SESSIONS.get(player) == null) throw new IOException("方块盒原生玩家作用域不符");
        return command(box.level(), player, box.manifest().bounds(), SESSIONS.get(player).boxPlayers.read(), command, input);
    }

    private static JsonObject command(ServerLevel level, ServerPlayer player, ZoneBounds bounds, JsonObject grant,
                                      BridgeFiles.Command command, InputFence input) throws Exception {
        if (!level.players().contains(player)) throw new IOException("原生玩家当前不在主世界");
        ZoneObserverSession session = SESSIONS.get(player);
        if (command.action.equals("zonePlayerSnapshot")) {
            long epoch = 1;
            if (grant != null) {
                require(grant, "ownerScope", ZoneProtocol.MAIN);
                require(grant, "phase", "READY");
                epoch = grant.get("playerEpoch").getAsLong();
            }
            if (session == null) session = new ZoneObserverSession(level, player, epoch, false);
            if (session.playerEpoch != epoch || session.mode != Mode.PLAYER) throw new IOException("主区玩家尚未恢复原生写权");
            WorldAccess.zonePlayerOwner(true);
            session.armMotion(command.zoneScope, grant == null ? -1 : grant.get("lastInputSeq").getAsLong(), null);
            JsonObject snapshot = session.capture();
            if (bounds.isBlockBox()) {
                session.lastSafeMain = ZoneColumnTransition.safeBoxPosition(level, player, bounds, session.lastSafeMain);
                snapshot.add("zoneSafeMainPosition", session.lastSafeMain);
            } else snapshot.add("zoneSafeMainPosition", ZoneColumnTransition.safeMainPosition(level, player, bounds));
            return snapshot;
        }
        if (session == null) throw new IOException("本机原生玩家尚未绑定时区会话");
        UUID crossing = UUID.fromString(command.zoneCrossing);
        switch (command.action) {
            case "zonePlayerRestore" -> {
                require(grant, "ownerScope", command.zoneScope);
                require(grant, "phase", "READY");
                if (grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch || session.playerEpoch > command.zonePlayerEpoch)
                    throw new IOException("前台回退回执与持久写权不一致");
                if (session.playerEpoch < command.zonePlayerEpoch || session.mode != Mode.PLAYER
                    || session.crossingPending() || session.awaitingNativeInput != null) {
                    arrival(grant.getAsJsonObject("state"), command.zoneScope, bounds);
                    session.restore(grant, command.zoneScope);
                }
            }
            case "zonePlayerSettle" -> {
                require(grant, "ownerScope", command.zoneScope);
                require(grant, "phase", "READY");
                if (session.mode != Mode.PLAYER || session.playerEpoch != command.zonePlayerEpoch
                    || grant.get("playerEpoch").getAsLong() != session.playerEpoch || !crossing.equals(session.promotedCrossing))
                    throw new IOException("前台首帧没有匹配的原生玩家");
                if (crossing.equals(session.awaitingNativeInput)) {
                    session.continuation = null;
                    session.motion = null;
                    session.motionSend = null;
                    session.awaitingNativeInput = null;
                }
            }
            case "zonePlayerCheckEvacuation" -> {
                if (!ZoneProtocol.MAIN.equals(command.zoneScope) || grant == null
                    || ZoneProtocol.MAIN.equals(grant.get("ownerScope").getAsString())
                    || grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch)
                    throw new IOException("当前原生玩家没有匹配的时区撤离写权");
                JsonObject state = grant.getAsJsonObject("state").deepCopy();
                var safe = grant.getAsJsonObject("lastSafeMainPosition");
                state.remove("riding");
                state.remove("ridingTransfer");
                state.remove("zoneRemainder");
                copyPosition(state, ZoneMotionSignal.Point.read(safe));
                state.add("dimension", safe.get("dimension"));
                session.prepare(crossing, arrival(state, command.zoneScope, bounds));
            }
            case "zonePlayerEvacuate" -> {
                require(grant, "ownerScope", ZoneProtocol.MAIN);
                require(grant, "crossingId", crossing.toString());
                require(grant, "phase", "RECOVERING");
                if (grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch || !grant.get("sourceScopeEpoch").isJsonNull())
                    throw new IOException("原生撤离回执与持久写权不一致");
                if (session.mode != Mode.PLAYER || !crossing.equals(session.promotedCrossing)) {
                    session.prepare(crossing, arrival(grant.getAsJsonObject("state"), command.zoneScope, bounds));
                    session.promote(crossing, command.zonePlayerEpoch, false);
                }
                session.motion = null;
                session.motionSend = null;
                session.awaitingNativeInput = null;
                WorldAccess.clearZonePlayerOwner();
                ZoneNativeInput.stop();
            }
            case "zonePlayerReleaseAfterUnlock" -> {
                require(grant, "ownerScope", ZoneProtocol.MAIN);
                require(grant, "phase", "READY");
                if (grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch || session.playerEpoch != command.zonePlayerEpoch
                    || session.mode != Mode.PLAYER) throw new IOException("解锁后的主区玩家写权尚未准备");
                session.motion = null;
                session.motionSend = null;
                session.awaitingNativeInput = null;
                WorldAccess.clearZonePlayerOwner();
                ZoneNativeInput.stop();
                if (session.boxPlayers != null) session.close();
            }
            case "zonePlayerResumeAfterColumn" -> {
                require(grant, "phase", "READY");
                require(grant, "ownerScope", command.zoneScope);
                if (session.mode != Mode.PLAYER || session.playerEpoch != command.zonePlayerEpoch
                    || !crossing.equals(session.promotedCrossing)) throw new IOException("原生玩家尚未完成单列解锁迁回");
                session.armMotion(command.zoneScope, grant.get("lastInputSeq").getAsLong(), null);
            }
            case "zonePlayerFence" -> {
                require(grant, "phase", "READY");
                require(grant, "ownerScope", command.zoneScope);
                ZoneMotionSignal.Point landing = null;
                if (command.zoneLanding != null) {
                    landing = ZoneMotionSignal.Point.read(command.zoneLanding);
                    boolean fromSpecial = !ZoneProtocol.MAIN.equals(command.zoneScope);
                    boolean sourceMatches = bounds.isBlockBox()
                        ? fromSpecial == bounds.contains(player.getX(), player.getBoundingBox().minY, player.getZ())
                        : bounds.owns(player.getX(), player.getZ());
                    boolean targetIsSpecial = bounds.isBlockBox()
                        ? bounds.contains(landing.x, landing.y, landing.z) : bounds.owns(landing.x, landing.z);
                    if (!sourceMatches || targetIsSpecial == fromSpecial)
                        throw new IOException("时区管理交接的脚点与写权方向不一致");
                } else if (!session.crossingPending() || !crossing.equals(session.motion.crossing) || command.zoneFinalInput != session.motion.input) {
                    throw new IOException("源端没有匹配的原生移动样本");
                }
                input.hold();
                return session.fence(crossing, grant.get("playerEpoch").getAsLong(), landing);
            }
            case "zonePlayerPrepare" -> {
                require(grant, "crossingId", crossing.toString());
                String phase = grant.get("phase").getAsString();
                JsonObject snapshot;
                if (phase.equals("FENCED")) {
                    require(grant, "targetScope", command.zoneScope);
                    snapshot = grant.getAsJsonObject("pendingState");
                } else {
                    require(grant, "phase", "RECOVERING");
                    require(grant, "ownerScope", command.zoneScope);
                    snapshot = grant.getAsJsonObject("state");
                }
                session.prepare(crossing, arrival(snapshot, command.zoneScope, bounds));
            }
            case "zonePlayerDemote" -> {
                require(grant, "ownerScope", command.zoneScope);
                require(grant, "crossingId", crossing.toString());
                require(grant, "phase", "PREPARED");
                session.demote(crossing);
                WorldAccess.zonePlayerOwner(false);
                ZoneNativeInput.stop();
            }
            case "zonePlayerPromote" -> {
                require(grant, "ownerScope", command.zoneScope);
                require(grant, "crossingId", crossing.toString());
                String phase = grant.get("phase").getAsString();
                if ((!phase.equals("COMMITTED") && !phase.equals("RECOVERING"))
                        || grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch)
                    throw new IOException("目标玩家写权尚未提交或代次已变化");
                boolean replay = session.playerEpoch == command.zonePlayerEpoch && crossing.equals(session.promotedCrossing);
                session.prepare(crossing, arrival(grant.getAsJsonObject("state"), command.zoneScope, bounds));
                ZonePlayerMotion arrival = session.promote(crossing, command.zonePlayerEpoch, true);
                WorldAccess.zonePlayerOwner(true);
                if (!replay) {
                    session.armMotion(command.zoneScope, grant.get("lastInputSeq").getAsLong(), crossing);
                    HandoffFence.sendArrival(player, command.zonePlayerEpoch, arrival, true);
                }
            }
            case "zonePlayerCancel" -> {
                if (session.staged != null && session.staged.crossing().equals(crossing)) session.staged = null;
                if (session.warm != null && session.warm.ticket().crossing().equals(crossing)) session.warm = null;
                if (session.previousWarm != null && session.previousWarm.ticket().crossing().equals(crossing)) session.previousWarm = null;
                if (session.fastPrepared != null && session.fastPrepared.ticket().crossing().equals(crossing)) session.fastPrepared = null;
            }
            case "zonePlayerResume" -> {
                require(grant, "phase", "READY");
                require(grant, "ownerScope", command.zoneScope);
                if (grant.get("playerEpoch").getAsLong() != command.zonePlayerEpoch) throw new IOException("源玩家代次已变化");
                session.resumeSource(crossing, command.zoneScope, grant);
            }
            case "zonePlayerReady" -> {
                require(grant, "phase", "READY");
                require(grant, "ownerScope", command.zoneScope);
                if (session.playerEpoch != command.zonePlayerEpoch || grant.get("playerEpoch").getAsLong() != session.playerEpoch
                        || grant.get("lastInputSeq").getAsLong() != command.zoneFinalInput)
                    throw new IOException("原生首条输入回执与新写权不一致");
                session.applyReady(crossing, command.zonePlayerEpoch, command.zoneFinalInput);
            }
            default -> throw new IOException("未识别的原生玩家时区操作");
        }
        return null;
    }

    static JsonObject preparedCommand(ServerLevel level, ServerPlayer player, ZoneBounds bounds, String scope, long scopeEpoch,
                                      ZoneHandoffControl.Message message) throws Exception {
        var session = SESSIONS.get(player);
        if (session == null || !level.players().contains(player)) throw new IOException("本机没有匹配的常驻玩家");
        session.requireThread();
        JsonObject body = message.body();
        var action = ZoneHandoffControl.Action.valueOf(body.get("action").getAsString());
        var ticket = ZonePreparedHandoff.Ticket.read(body.getAsJsonObject("ticket"));
        boolean source = action == ZoneHandoffControl.Action.SEAL || action == ZoneHandoffControl.Action.DEMOTE;
        var side = source ? ticket.source() : ticket.target();
        if (!ticket.crossing().equals(message.crossing()) || !ticket.player().equals(relayPlayerId(player))
            || !ticket.session().toString().equals(System.getProperty("nexus.sessionId"))
            || !side.instance().equals(System.getProperty("nexus.instanceId")) || !side.scope().equals(scope) || side.scopeEpoch() != scopeEpoch
            || !side.process().equals(ZoneHandoffControl.PROCESS))
            throw new IOException("快路径命令的会话、进程或作用域不匹配");
        if (action == ZoneHandoffControl.Action.WARM || action == ZoneHandoffControl.Action.PREPARE || action == ZoneHandoffControl.Action.SEAL) {
            var sync = ZoneLocalSession.frames();
            var config = sync == null ? null : sync.config();
            if (config == null || config.epoch() != ticket.playerEpoch() || config.layout().borderRevision != ticket.borderRevision())
                throw new IOException("快路径命令的边界版本已变化");
        }
        return switch (action) {
            case WARM -> {
                if (!OrderedPackets.AVAILABLE || session.mode != Mode.OBSERVER || session.playerEpoch > ticket.playerEpoch())
                    throw new IOException("目标无法安全预热快路径");
                var snapshot = body.getAsJsonObject("snapshot");
                if (!ZonePreparedHandoff.hash(snapshot).equals(ticket.warmHash())) throw new IOException("预热快照摘要不匹配");
                Prepared candidate = session.decode(ticket.crossing(), arrival(snapshot, scope, bounds));
                session.requireLanding(candidate);
                session.previousWarm = session.warm;
                session.warm = new Warm(ticket, candidate, TagParser.parseTag(snapshot.get("player").getAsString()), snapshot,
                    level.getGameTime() + 8);
                yield new JsonObject();
            }
            case SEAL -> {
                long cut = body.get("finalInputSeq").getAsLong();
                if (session.fastSeal != null && session.fastSeal.ticket().equals(ticket)
                    && session.fastSeal.finalInputSeq() == cut) yield session.fastSeal.json();
                if (!session.orderedCrossing || session.unordered || !session.crossingPending() || session.mode != Mode.PLAYER
                    || session.playerEpoch != ticket.playerEpoch() || !session.motion.crossing.equals(ticket.crossing())
                    || session.motion.input != cut || session.latestMarker != cut)
                    throw new IOException("源端无法证明原生输入截点，交给原有输入围栏");
                var state = session.fence(ticket.crossing(), ticket.playerEpoch(), null, true);
                session.fastSeal = new ZonePreparedHandoff.SourceSealed(ticket, cut, ZonePreparedHandoff.hash(state), state);
                yield session.fastSeal.json();
            }
            case PREPARE -> {
                var seal = ZonePreparedHandoff.SourceSealed.read(body.getAsJsonObject("seal"));
                var candidate = session.warm;
                if (candidate == null || !ticket.equals(candidate.ticket())) candidate = session.previousWarm;
                if (candidate == null || !ticket.equals(candidate.ticket()) || !ticket.equals(seal.ticket())
                    || level.getGameTime() > candidate.until() || session.mode != Mode.OBSERVER)
                    throw new IOException("目标预热票据失效");
                var state = arrival(seal.snapshot(), scope, bounds);
                for (String field : java.util.List.of("inventory", Snapshot.extensionOwner(Nexus.VERSION))) {
                    if (!Objects.equals(candidate.snapshot().get(field), state.get(field)))
                        throw new IOException("玩家持久内容变化，需要重新投影");
                }
                var cached = candidate.decoded();
                CompoundTag projected = cached.player();
                if (!candidate.snapshot().get("player").equals(state.get("player")))
                    projected = refreshPreparedMotion(candidate.portable(), projected, TagParser.parseTag(state.get("player").getAsString()));
                var finalPose = session.decodePose(ticket.crossing(), state, projected, cached.inventory(), cached.extension());
                session.requireLanding(finalPose);
                session.staged = finalPose;
                session.fastPrepared = new ZonePreparedHandoff.TargetPrepared(ticket, seal.finalInputSeq(),
                    seal.snapshotHash(), ++session.landingVersion);
                yield session.fastPrepared.json();
            }
            case DEMOTE -> {
                var receipt = ZonePreparedHandoff.Receipt.read(body.getAsJsonObject("receipt"));
                if (!receipt.matches(ticket) || session.fastSeal == null || !session.fastSeal.ticket().equals(ticket)
                    || !receipt.snapshotHash().equals(session.fastSeal.snapshotHash()) || receipt.finalInputSeq() != session.fastSeal.finalInputSeq())
                    throw new IOException("源端持久回执与本机封存不同");
                session.demote(ticket.crossing());
                WorldAccess.zonePlayerOwner(false);
                ZoneNativeInput.stop();
                yield new JsonObject();
            }
            case PROMOTE -> {
                var receipt = ZonePreparedHandoff.Receipt.read(body.getAsJsonObject("receipt"));
                if (session.fastPrepared == null || !session.fastPrepared.ticket().equals(ticket) || !receipt.matches(session.fastPrepared))
                    throw new IOException("目标持久回执与已准备快照不同");
                if (session.mode == Mode.PLAYER && session.playerEpoch == receipt.newEpoch()
                    && ticket.crossing().equals(session.promotedCrossing)) {
                    if (ticket.crossing().equals(session.awaitingNativeInput) && session.fastArrival != null)
                        HandoffFence.sendArrival(player, receipt.newEpoch(), session.fastArrival, true);
                    yield new JsonObject();
                }
                if (session.staged == null) throw new IOException("目标已准备快照不再可用");
                session.requireLanding(session.staged);
                session.fastArrival = session.promote(ticket.crossing(), receipt.newEpoch(), true);
                WorldAccess.zonePlayerOwner(true);
                session.armMotion(scope, receipt.finalInputSeq(), ticket.crossing());
                HandoffFence.sendArrival(player, receipt.newEpoch(), session.fastArrival, true);
                yield new JsonObject();
            }
            case READY -> {
                if (session.fastPrepared == null || !session.fastPrepared.ticket().equals(ticket))
                    throw new IOException("原生恢复缺少匹配的快路径收据");
                session.applyReady(ticket.crossing(), body.get("epoch").getAsLong(), body.get("inputSeq").getAsLong());
                yield new JsonObject();
            }
        };
    }

    static CompoundTag refreshPreparedMotion(CompoundTag warm, CompoundTag projected, CompoundTag sealed) throws IOException {
        var fields = new java.util.HashSet<>(warm.getAllKeys());
        fields.addAll(sealed.getAllKeys());
        for (String field : fields) {
            if (!CROSSING_FIELDS.contains(field) && !Objects.equals(warm.get(field), sealed.get(field)))
                throw new IOException("玩家持久字段变化，需要重新投影 " + field);
        }
        EnvironmentTransfer.validateScalars(sealed);
        if (sealed.contains("OnGround") && !sealed.contains("OnGround", Tag.TAG_BYTE)) throw new IOException("原生接地状态无效");
        var result = projected.copy();
        for (String field : CROSSING_FIELDS) {
            Tag value = sealed.get(field);
            if (value == null) result.remove(field);
            else result.put(field, value.copy());
        }
        return result;
    }

    private void applyReady(UUID crossing, long epoch, long input) throws IOException {
        if (mode != Mode.PLAYER || epoch != playerEpoch || !crossing.equals(promotedCrossing))
            throw new IOException("原生首条输入回执与新写权不一致");
        if (crossing.equals(failedNativeInput)) throw new IOException("无法证明原生剩余位移的执行结果");
        if (crossing.equals(acknowledgedNativeInput)) return;
        if (!crossing.equals(awaitingNativeInput) || motion == null || motion.kind != ZoneMotionSignal.Kind.INPUT_ACK || motion.input != input)
            throw new IOException("原生首条输入回执与新写权不一致");
        motion = null;
        motionSend = null;
        awaitingNativeInput = null;
        var remaining = continuation;
        continuation = null;
        if (remaining != null && !player.isPassenger()) {
            var speed = latestMotion == null ? ZonePlayerKinematics.capture(player) : latestMotion;
            try {
                player.move(net.minecraft.world.entity.MoverType.SELF, remaining);
                ZoneNativeInteraction.relocateContinuation(player);
                ZonePlayerKinematics.restoreVelocity(player, speed);
                HandoffFence.sendArrival(player, playerEpoch, speed, false);
            } catch (RuntimeException uncertain) {
                failedNativeInput = crossing;
                mode = Mode.FENCED;
                WorldAccess.zonePlayerOwner(false);
                ZoneNativeInput.stop();
                throw uncertain;
            }
        }
        acknowledgedNativeInput = crossing;
    }

    private static JsonObject arrival(JsonObject snapshot, String scope, ZoneBounds bounds) throws IOException {
        double x = number(snapshot, "x"), z = number(snapshot, "z");
        boolean inside = bounds.isBlockBox() ? bounds.contains(x, number(snapshot, "y"), z) : bounds.owns(x, z);
        if (inside == ZoneProtocol.MAIN.equals(scope)) throw new IOException("玩家脚点不在目标写权侧");
        return snapshot;
    }

    private static void require(JsonObject grant, String key, String expected) throws IOException {
        if (grant == null || !grant.has(key) || grant.get(key).isJsonNull() || !expected.equals(grant.get(key).getAsString()))
            throw new IOException("原生玩家操作与已提交的时区写权不符 " + key);
    }

    JsonObject fence(UUID id, long epoch, ZoneMotionSignal.Point administrativeLanding) throws Exception {
        return fence(id, epoch, administrativeLanding, false);
    }

    private JsonObject fence(UUID id, long epoch, ZoneMotionSignal.Point administrativeLanding, boolean prepared) throws Exception {
        requireThread();
        if (ZoneCrossInteraction.lends(player)) throw new IOException("远程容器仍持有背包写权");
        if (id.equals(fencedCrossing) && epoch == playerEpoch) return frozenSnapshot.deepCopy();
        if (mode != Mode.PLAYER || epoch != playerEpoch) throw new IOException("玩家原生写权已失效");
        if (player.isPassenger()) player.stopRiding();
        EnvironmentTransfer.requireTransferable(player);
        if (administrativeLanding == null) player.setPos(motion.from.x, motion.from.y, motion.from.z);
        player.closeContainer();
        resetInteraction();
        JsonObject snapshot = capture();
        var movement = administrativeLanding == null ? crossingMotion : latestMotion;
        if (movement != null) movement.write(snapshot);
        if (prepared) frozenRollback = snapshot.deepCopy();
        else frozen = decode(id, snapshot);
        copyPosition(snapshot, administrativeLanding == null ? motion.landing : administrativeLanding);
        if (boxPlayers != null && administrativeLanding != null)
            new ZonePlayerMotion(0, 0, 0, 0, Pose.STANDING.name(), ZonePlayerMotion.ON_GROUND).write(snapshot);
        if (administrativeLanding == null && motion.remainder != null) snapshot.add("zoneRemainder", motion.remainder.json());
        frozenSnapshot = snapshot.deepCopy();
        fencedCrossing = id;
        if (administrativeLanding == null) fenceCheckAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        mode = Mode.FENCED;
        return snapshot;
    }

    private static void copyPosition(JsonObject snapshot, ZoneMotionSignal.Point point) {
        for (var entry : point.json().entrySet()) snapshot.add(entry.getKey(), entry.getValue());
    }

    private JsonObject capture() throws Exception {
        if (mode != Mode.PLAYER) throw new IOException("只有写权玩家可以生成交接快照");
        Snapshot extra = new Snapshot();
        JsonObject snapshot = new JsonObject();
        snapshot.addProperty("playerUuid", relayPlayerId(player).toString());
        snapshot.addProperty("player", EnvironmentTransfer.exportPlayer(player, extra).toString());
        snapshot.addProperty("inventory", player.getInventory().save(new ListTag()).toString());
        snapshot.addProperty("selected", player.getInventory().selected);
        extra.playerExtensions.forEach(snapshot::addProperty);
        snapshot.addProperty("dimension", level.dimension().location().toString());
        snapshot.addProperty("x", player.getX());
        snapshot.addProperty("y", player.getY());
        snapshot.addProperty("z", player.getZ());
        snapshot.addProperty("yaw", player.getYRot());
        snapshot.addProperty("pitch", player.getXRot());
        ZonePlayerKinematics.capture(player).write(snapshot);
        return snapshot;
    }

    void prepare(UUID id, JsonObject snapshot) throws Exception {
        requireThread();
        if (id.equals(promotedCrossing) && mode == Mode.PLAYER) return;
        if (mode != Mode.OBSERVER) throw new IOException("只有原位观察者可以预备晋升");
        Prepared candidate = decode(id, snapshot);
        requireLanding(candidate);
        staged = candidate;
    }

    private void requireLanding(Prepared candidate) throws IOException {
        var box = player.getDimensions(Pose.valueOf(candidate.movement().pose)).makeBoundingBox(candidate.x(), candidate.y(), candidate.z());
        if (!level.getWorldBorder().isWithinBounds(box) || !level.noCollision(player, box))
            throw new IOException("目标原生投影的到达位置有碰撞");
    }

    void demote(UUID id) throws IOException {
        requireThread();
        if (!id.equals(fencedCrossing)) throw new IOException("降级请求与源端封存不匹配");
        if (mode == Mode.OBSERVER) return;
        if (mode != Mode.FENCED) throw new IOException("源玩家尚未封存");
        player.stopUsingItem();
        player.setGameMode(GameType.SPECTATOR);
        mode = Mode.OBSERVER;
        releaseBoxLease();
    }

    ZonePlayerMotion promote(UUID id, long epoch, boolean awaitFocus) throws Exception {
        requireThread();
        if (id.equals(promotedCrossing) && mode == Mode.PLAYER && epoch == playerEpoch) return null;
        if (mode != Mode.OBSERVER || epoch <= playerEpoch || staged == null || !id.equals(staged.crossing()))
            throw new IOException("观察者晋升缺少新代次或匹配快照");
        claimBoxLease();
        if (awaitFocus) ZoneNativeInput.expectArrival(epoch);
        try { apply(staged); }
        catch (Exception failure) {
            if (awaitFocus) ZoneNativeInput.cancelArrival();
            player.setGameMode(GameType.SPECTATOR);
            releaseBoxLease();
            throw failure;
        }
        var movement = staged.movement();
        var remainder = staged.remainder();
        continuation = remainder == null ? null : new Vec3(remainder.x - staged.x(), remainder.y - staged.y(), remainder.z - staged.z());
        playerEpoch = epoch;
        promotedCrossing = id;
        staged = frozen = null;
        frozenSnapshot = frozenRollback = null;
        fastSeal = null;
        fencedCrossing = null;
        fenceCheckAt = 0;
        mode = Mode.PLAYER;
        return movement;
    }

    private void resumeSource(UUID crossing, String scope, JsonObject grant) throws Exception {
        long epoch = grant.get("playerEpoch").getAsLong();
        claimBoxLease();
        var restored = abort(crossing, epoch);
        WorldAccess.zonePlayerOwner(true);
        armMotion(scope, Math.max(latestMarker, grant.get("lastInputSeq").getAsLong()), null);
        if (restored != null) HandoffFence.sendArrival(player, epoch, restored, true);
    }

    ZonePlayerMotion abort(UUID id, long epoch) throws Exception {
        requireThread();
        if (staged != null && id.equals(staged.crossing())) staged = null;
        if (epoch != playerEpoch) throw new IOException("源端恢复请求的玩家代次已变化");
        if (!id.equals(fencedCrossing)) {
            if (!crossingPending() || !id.equals(motion.crossing)) return null;
            ZoneNativeInput.expectArrival(epoch);
            teleport(motion.from);
            var restored = crossingMotion == null ? ZonePlayerKinematics.capture(player) : crossingMotion;
            ZonePlayerKinematics.restore(player, restored);
            return restored;
        }
        ZoneNativeInput.expectArrival(epoch);
        try {
            if (frozen == null) frozen = decode(id, frozenRollback);
            apply(frozen);
        }
        catch (Exception failure) { ZoneNativeInput.cancelArrival(); throw failure; }
        var restored = frozen.movement();
        mode = Mode.PLAYER;
        frozen = null;
        frozenSnapshot = frozenRollback = null;
        fastSeal = null;
        fencedCrossing = null;
        fenceCheckAt = 0;
        return restored;
    }

    private void teleport(ZoneMotionSignal.Point point) {
        if (point != null) player.connection.teleport(point.x, point.y, point.z, player.getYRot(), player.getXRot());
    }

    private Prepared decode(UUID id, JsonObject source) throws Exception {
        if (!relayPlayerId(player).toString().equals(source.get("playerUuid").getAsString())
            || !level.dimension().location().toString().equals(source.get("dimension").getAsString()))
            throw new IOException("玩家快照与观察者身份不匹配");
        ListTag items = projectInventory(level, source.get("inventory").getAsString());
        CompoundTag playerTag = EnvironmentTransfer.preparePlayer(player, source.get("player").getAsString());
        JsonElement extension = source.get(Snapshot.extensionOwner(Nexus.VERSION));
        return decodePose(id, source, playerTag, items, extension == null ? null : TagParser.parseTag(extension.getAsString()));
    }

    private Prepared decodePose(UUID id, JsonObject source, CompoundTag playerTag, ListTag items, CompoundTag extension) throws IOException {
        double x = number(source, "x"), y = number(source, "y"), z = number(source, "z");
        if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight() || Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000)
            throw new IOException("玩家坐标超出本版原生空间");
        int selected = source.get("selected").getAsInt();
        float pitch = (float) number(source, "pitch"), yaw = (float) number(source, "yaw");
        if (selected < 0 || selected > 8 || !Float.isFinite(pitch) || !Float.isFinite(yaw))
            throw new IOException("玩家朝向或手持物品栏槽位无效");
        var movement = ZonePlayerMotion.read(source, playerTag.getCompound("abilities").getBoolean("flying"));
        return new Prepared(id, playerTag, items, extension, x, y, z, yaw, pitch, selected, movement,
            source.has("zoneRemainder") ? ZoneMotionSignal.Point.read(source.getAsJsonObject("zoneRemainder")) : null);
    }

    private void apply(Prepared state) throws Exception {
        player.stopUsingItem();
        if (player.isPassenger()) {
            player.stopRiding();
            if (player.isPassenger()) throw new IOException("原生玩家仍被旧座位持有");
        }
        resetInteraction();
        EnvironmentTransfer.applyPreparedPlayer(player, state.player(), state.extension());
        player.getInventory().load(state.inventory());
        player.getInventory().selected = state.selected();
        player.inventoryMenu.broadcastChanges();
        player.connection.send(new ClientboundSetCarriedItemPacket(state.selected()));
        player.connection.teleport(state.x(), state.y(), state.z(), state.yaw(), state.pitch());
        player.setYHeadRot(state.yaw());
        ZonePlayerKinematics.restore(player, state.movement());
        player.onUpdateAbilities();
        player.connection.send(new ClientboundSetEntityMotionPacket(player));
    }

    private void resetInteraction() {
        player.stopUsingItem();
        ZoneNativeMining.clear(level, player);
        ZoneNativeInput.clearMiningForHandoff();
    }

    private static double number(JsonObject source, String key) throws IOException {
        double value = source.get(key).getAsDouble();
        if (!Double.isFinite(value)) throw new IOException("玩家快照的数值无效：" + key);
        return value;
    }

    private void requireThread() {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("观察者操作需要原生服务端线程");
    }

    @Override public void close() {
        requireThread();
        releaseBoxLease();
        SESSIONS.remove(player, this);
    }
}
