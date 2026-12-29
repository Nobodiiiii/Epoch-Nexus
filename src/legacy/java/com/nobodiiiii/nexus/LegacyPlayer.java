package com.nobodiiiii.nexus;

import com.google.gson.*;
import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;
import net.minecraft.entity.player.EntityPlayerMP;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.HandoffAuthorization.*;
import com.nobodiiiii.nexus.ZonePlayerSwitch.Result;
import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/** Server-side resident, with a single OS-backed native player lease across all zones in the save. */
final class LegacyPlayer implements AutoCloseable {
    private final LegacyWorld world;
    private BlockBoxPlayerStore store;
    private FileChannel writer;
    private UUID id, promoted, fenced, ready, stagedId;
    private volatile UUID awaiting;
    private LegacyAvatar staged;
    private String offhand;
    private WorldExtras.Carry carried;
    private JsonObject lastSafe, sealed;
    private Point previous, deferredFrom, continuation;
    private volatile ZoneMotionSignal motion;
    private ZonePlayerSwitch pendingSwitch;
    private long pendingOpenInventoryEpoch = -1;
    private ZonePlayerMotion velocity;
    private long sequence, marker, retryAt, rollbackAt, landing;
    private ZonePreparedHandoff.Ticket warm;
    private ZonePreparedHandoff.TargetPrepared prepared;
    private volatile long epoch = 1;
    private volatile boolean active, cut;
    private CompletableFuture<?> fallback;

    LegacyPlayer(LegacyWorld world) { this.world = world; }
    long epoch() { return epoch; }
    boolean owns() { return active && !cut; }
    boolean frozen() { return !active || cut || awaiting != null || motion != null; }
    private EntityPlayerMP player() { return Objects.requireNonNull(world.resident(), "Missing resident player"); }
    private ZoneBounds bounds() { return world.box.manifest().bounds().playerSpace(); }
    private String scope() { return world.box.scope(); }
    private Point foot() { return LegacyAvatar.foot(player()); }
    UUID identity() { return id; }
    String offhand() { return offhand; }
    void offhand(String value) { offhand = value; }

    void join() throws Exception {
        if (store != null) return;
        LegacyBox box = world.box;
        id = world.guest ? UUID.fromString(AutoRuntime.remote().settings().get("player").getAsString()) : player().getUniqueID();
        BlockBoxPlayerStore opened = new BlockBoxPlayerStore(box.mainWorld(), box.manifest(), id);
        JsonObject saved = opened.read();
        boolean owns = !box.special() && (saved == null || "main".equals(text(saved,"ownerScope")) && "READY".equals(text(saved,"phase")));
        store = opened;
        try {
            epoch = saved == null ? 1 : saved.get("playerEpoch").getAsLong();
            if (saved != null && saved.has("lastSafeMainPosition")) lastSafe = saved.getAsJsonObject("lastSafeMainPosition");
            if (owns) {
                claim();
                if (store.resumeNative(box.outsideLogin,box.manifest(),saved))
                    activate(null, epoch, saved.get("lastInputSeq").getAsLong(), false);
                else if (saved != null && box.manifest().state() != BlockBoxManifest.State.CREATING) restore(saved);
                else activate(null, epoch, -1, false);
            } else {
                observer();
                if (world.guest) {
                    ZoneBounds b = box.manifest().bounds().observerAnchor();
                    EntityPlayerMP p = player();
                    follow((b.minX + (double)b.maxX) / 2, Math.max(1, b.minY), (b.minZ + (double)b.maxZ) / 2,
                        p.rotationYaw, p.rotationPitch);
                }
            }
            if (box.outsideLogin!=null) ZoneEntry.open(world.server,box.manifest());
            box.outsideLogin = null;
        } catch (Exception failure) { close(); throw failure; }
    }

    private static String text(JsonObject value, String field) {
        return value == null || !value.has(field) || value.get(field).isJsonNull() ? "" : value.get(field).getAsString();
    }
    private void claim() throws IOException {
        if (writer == null) writer = store.claimNative();
    }
    private void unlock() throws IOException {
        if (writer != null) { writer.close(); writer = null; }
    }
    private void activate(UUID crossing, long next, long input, boolean needsInput) {
        if (writer == null || !writer.isOpen()) throw new IllegalStateException("原生玩家缺少独占写权");
        epoch = next;
        promoted = crossing;
        awaiting = needsInput ? crossing : null;
        sequence = Math.max(sequence, input);
        marker = world.runtime.input.sequence;
        previous = foot();
        deferredFrom = null;
        motion = null;
        fenced = null;
        ready = null;
        staged = null;
        sealed = null;
        cut = false;
        active = true;
        player().noClip = false;
        WorldAccess.zonePlayerOwner(true);
    }
    private void observer() throws IOException {
        active = cut = false;
        awaiting = null;
        pendingOpenInventoryEpoch = -1;
        motion = null;
        WorldAccess.zonePlayerOwner(false);
        player().noClip = true;
        LegacyPlatform.stopMotion(player());
        unlock();
    }

    private void teleport(Point at) {
        EntityPlayerMP p = player();
        LegacyPlayers.teleport(p, at.x, at.y, at.z, p.rotationYaw, p.rotationPitch);
    }

    private void follow(double x, double y, double z, float yaw, float pitch) {
        EntityPlayerMP p = player();
        LegacyPlayers.teleport(p, x, y, z, yaw, pitch);
        // A frozen observer sends no movement packet to move its native chunk subscriptions.
        LegacyPlayers.track(world.level, p);
    }

    private boolean clear(Point p) {
        // Collision and authority govern a landing, even when the player is above the world.
        return LegacyPlayers.clear(world.level, player(), p.x, p.y, p.z);
    }
    private JsonObject safe(ZoneBounds region) throws IOException {
        Point at = foot();
        if (!region.contains(at.x, at.y, at.z) && clear(at)) return safeJson(at);
        if (lastSafe != null) {
            Point previous = Point.read(lastSafe);
            if (!region.contains(previous.x, previous.y, previous.z) && clear(previous)) return lastSafe;
        }
        ZoneBounds part = region.partAt(at.x, at.y, at.z);
        if (part == null) part = region;
        Point[] edges = {new Point(part.minX - .5, at.y, at.z), new Point(part.maxX + .5, at.y, at.z),
            new Point(at.x, at.y, part.minZ - .5), new Point(at.x, at.y, part.maxZ + .5)};
        Arrays.sort(edges, Comparator.comparingDouble(e -> Math.abs(at.x - e.x) + Math.abs(at.z - e.z)));
        for (int rise = 0; rise < 16; rise++) for (Point edge : edges) {
            Point candidate = new Point(edge.x, edge.y + rise, edge.z);
            if (!region.contains(candidate.x, candidate.y, candidate.z) && clear(candidate)) return safeJson(candidate);
        }
        throw new IOException("找不到可用的主区落点，请先移动到选区外");
    }

    private static JsonObject safeJson(Point p) {
        JsonObject result = p.json();
        result.addProperty("dimension", "minecraft:overworld");
        return result;
    }
    JsonObject safe() throws IOException { return lastSafe = safe(bounds()); }
    void prepareArea(ZoneBounds after) throws IOException {
        lastSafe = safe(after);
        Point at = foot();
        if (after.contains(at.x, at.y, at.z)) {
            if (player().openContainer != player().inventoryContainer) player().closeScreen();
            teleport(Point.read(lastSafe));
            LegacyPlatform.stopMotion(player());
            player().fallDistance = 0;
        }
        previous = foot();
        deferredFrom = null;
    }

    private LegacyAvatar decode(JsonObject state, UUID crossing) throws IOException {
        LegacyAvatar avatar = new LegacyAvatar(player(), id, arrival(state, scope(), bounds(), crossing), crossing);
        // Death is a valid saved state, but cannot start a new transfer.
        if (avatar.fields.getFloat("Health") <= 0) throw new IOException("死亡玩家不能交接");
        if (!LegacyPlayers.clear(world.level,player(),avatar))
            throw new ZonePlayerSwitch.Blocked("目标时区的落点已被占用或越界 " + avatar.at.json());
        return avatar;
    }

    private void restore(JsonObject grant) throws Exception {
        require(grant, "ownerScope", scope());
        require(grant, "phase", "READY");
        JsonObject snapshot = grant.getAsJsonObject("state");
        LegacyAvatar avatar = new LegacyAvatar(player(), id, snapshot, null);
        claim();
        install(avatar);
        pendingOpenInventoryEpoch = -1;
        activate(null, grant.get("playerEpoch").getAsLong(), grant.get("lastInputSeq").getAsLong(), false);
        if (snapshot.has("inventoryLoan"))
            world.interactions.recover(UUID.fromString(snapshot.get("inventoryLoan").getAsString()),
                snapshot.get("inventoryLoanEpoch").getAsLong());
    }

    JsonObject recover() throws Exception {
        join();
        JsonObject saved = store.read();
        if (saved == null) return null;
        if (active && "main".equals(text(saved, "ownerScope")) && "READY".equals(text(saved, "phase"))) {
            Point at = foot();
            if (!bounds().contains(at.x, at.y, at.z)) return saved;
            JsonObject home = safe();
            if (player().openContainer != player().inventoryContainer) player().closeScreen();
            teleport(Point.read(home));
            LegacyPlatform.stopMotion(player());
            player().fallDistance = 0;
            previous = foot();
            return saved;
        }
        if (world.interactions.busy()) throw new IOException("远端背包仍在结算");
        JsonObject home = safe();
        claim();
        try {
            JsonObject recovered = store.recoverMain(home);
            restore(recovered);
            return recovered;
        } catch (Exception failed) { unlock(); throw failed; }
    }

    JsonObject capture() throws IOException {
        if (!active || writer == null) throw new IOException("玩家无原生写权");
        JsonObject snapshot = LegacyAvatar.capture(player(), id, offhand);
        if (carried != null) snapshot.addProperty("player",PlayerCompatibility.restorePlayer(
            snapshot.get("player").getAsString(),carried,world.level.getTotalWorldTime(),false));
        return snapshot;
    }

    ZoneInventoryLoan.Inventory inventory(EntityPlayerMP player) throws IOException {
        return new ZoneInventoryLoan.Inventory(LegacyItems.inventory(player.inventory, offhand()),
            player.inventory.currentItem, LegacyItems.inventory(player.getInventoryEnderChest(),null));
    }

    void offered(ZoneInventoryLoan loan) throws Exception {
        if (!loan.liveAction()) checkpoint(loan.id(), false);
    }

    void returned(ZoneLoanSource<EntityPlayerMP> source) throws Exception {
        if (source.loan.liveAction()) return;
        if (LegacyBindings.world(source.player) == world.level) checkpoint(source.id, true);
        else returnInventory(source.player, source.loan, source.epoch, inventory(source.player));
    }

    void checkpoint() throws Exception { checkpoint(null, false); }
    private void checkpoint(UUID loan, boolean returning) throws Exception {
        if (store == null || !active || cut || awaiting != null || world.resident() == null ||
                (loan == null && (motion != null || world.interactions.busy()))) return;
        JsonObject snapshot = capture();
        if (loan != null && !returning) {
            snapshot.addProperty("inventoryLoan", loan.toString());
            snapshot.addProperty("inventoryLoanEpoch", epoch);
        }
        if (!world.guest) {
            Point at = foot();
            if (!bounds().contains(at.x, at.y, at.z) && clear(at)) lastSafe = safeJson(at);
        }
        store.checkpoint(scope(), epoch, snapshot, lastSafe);
    }

    private void returnInventory(EntityPlayerMP player, ZoneInventoryLoan loan, long expected, ZoneInventoryLoan.Inventory items) throws IOException {
        if (store == null || !active || cut || awaiting != null || epoch != expected || writer == null
                || !writer.isOpen() || !world.guest && !id.equals(player.getUniqueID()))
            throw new IOException("跨维度归还背包缺少原生玩家写权");
        store.returnInventory(scope(),epoch,loan,items);
    }

    private boolean canChange(ZoneSessionState.State expected) {
        ZoneSessionState session = ZoneLocalSession.state();
        return session != null && session.ownsAuthority(expected) && session.current() == expected
            && expected.epoch() == epoch && !frozen() && writer != null && writer.isOpen()
            && world.resident() != null && !world.interactions.busy() && world.box != null && world.box.live()
            && !world.box.saving() && world.box.manifest().layoutRevision() == expected.layoutRevision()
            && !WorldAccess.zoneBoundaryBlocked() && ZoneLocalSession.canStartCrossing();
    }

    void switchPlayer(ZonePlayerSwitch request) {
        world.requireThread();
        if (pendingSwitch == null) pendingSwitch = request;
    }

    private Result startSwitch(ZoneSessionState.State expected, boolean openInventory) {
        if (!canChange(expected)) return Result.BUSY;
        return switchAtFoot(expected, foot(), openInventory);
    }

    private Result switchAtFoot(ZoneSessionState.State expected, Point at, boolean openInventory) {
        if (ZoneLocalSession.activeBoxOwner() != expected) return Result.CHANGED;
        if (player().isRiding()) return Result.RIDING;
        if (!LegacyStacks.empty(player().inventory.getItemStack()) || !LegacyActions.craftingEmpty(player())) return Result.ITEMS;
        velocity = LegacyAvatar.motion(player());
        rollbackAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        publish(ZoneMotionSignal.manual(UUID.randomUUID(), id, scope(), epoch, ++sequence, at, openInventory).atQpc(System.nanoTime()));
        return Result.STARTED;
    }

    void tick() throws Exception {
        if (pendingSwitch != null) {
            ZonePlayerSwitch request = pendingSwitch;
            pendingSwitch = null;
            Result result = request.poll(expected -> startSwitch(expected, request.openInventory()));
            if (result == Result.WAIT) pendingSwitch = request;
            if (result.message != null) world.runtime.execute(() -> world.runtime.input.tip("inventory." + result.message));
        }
        if (store == null) return;
        boolean lending = world.interactions.lending();
        if (world.interactions.busy() && (!lending || !world.interactions.permitsMovement())) return;
        ZoneSessionState session = ZoneLocalSession.state();
        ZoneSessionState.State current = session == null ? null : session.current();
        if (!active) {
            if (current == null) return;
            ZoneSessionState.PlayerPose pose = session.peerPose(current);
            if (pose != null) {
                Point p = foot();
                if (Math.abs(pose.x() - p.x) > 8 || Math.abs(pose.z() - p.z) > 8 || Math.abs(pose.y() - p.y) > 16)
                    follow(pose.x(), pose.y(), pose.z(), pose.yaw(), pose.pitch());
            }
            return;
        }
        if (current != null && session.ownsAuthority(current)) {
            EntityPlayerMP resident = world.resident();
            if (resident != null) {
                double speed = Math.hypot(Math.hypot(resident.motionX, resident.motionZ), resident.motionY) * 20;
                session.publishPose(current, resident.posX, LegacyPlayers.feet(resident) + resident.getEyeHeight(),
                    resident.posZ, resident.rotationYaw, resident.rotationPitch, speed);
            }
        }
        long now = System.nanoTime();
        if (cut) {
            if (now >= rollbackAt) {
                rollbackAt = now + TimeUnit.SECONDS.toNanos(1);
                JsonObject grant = store.read();
                if ("READY".equals(text(grant, "phase")) && scope().equals(text(grant, "ownerScope"))
                        && grant.get("playerEpoch").getAsLong() == epoch) resume(grant, null);
            }
            return;
        }
        if (motion != null) {
            if (motion.kind != ZoneMotionSignal.Kind.INPUT_ACK && now >= rollbackAt) {
                if (motion.inPlace()) world.runtime.execute(() -> world.runtime.input.tip("inventory.player_timeout"));
                teleport(motion.from);
                previous = motion.from;
                motion = null;
            } else if (now >= retryAt) publish(motion);
            return;
        }
        if (!ZoneEntry.waiting(world.server) && world.level.getTotalWorldTime() % 40 == 0) checkpoint();
        long input = world.runtime.input.sequence;
        if (input <= marker) return;
        marker = input;
        if (awaiting != null) {
            if (current == null || current.epoch() != epoch || !session.ownsAuthority(current)
                || !ZoneLocalSession.presentation().localForeground()) return;
            publish(ZoneMotionSignal.acknowledge(awaiting, id, scope(), epoch, ++sequence));
            return;
        }
        Point accepted = foot();
        ZoneBounds region = bounds();
        if (previous == null) { previous = accepted; return; }
        Point from = deferredFrom == null ? previous : deferredFrom;
        deferredFrom = null;
        if (world.box.live() && ZoneLocalSession.autoSwitchPlayer() && current != null
                && session.ownsAuthority(current) && ZoneLocalSession.canStartCrossing()) {
            ZoneMotionSignal sweep = ZoneMotionSignal.sweep(UUID.randomUUID(), id, scope(), epoch, ++sequence, region, from, accepted);
            if (sweep != null) {
                // Keep the source-side anchor, but measure only one native step
                // for velocity. No packet fence or rollback timer before return.
                if (lending) {
                    deferredFrom = sweep.from;
                    previous = accepted;
                    if (Features.HANDOFF_PREWARM) session.prewarmLanding(sweep.landing);
                    return;
                }
                velocity = LegacyAvatar.motion(player()).withVelocity(accepted.x - previous.x, accepted.y - previous.y, accepted.z - previous.z);
                rollbackAt = now + TimeUnit.SECONDS.toNanos(3);
                publish(sweep.atQpc(now));
                return;
            }
        }
        if (!world.box.live() && region.contains(accepted.x, accepted.y, accepted.z) != world.guest) {
            teleport(from);
            previous = from;
            return;
        }
        previous = accepted;
    }

    private void publish(ZoneMotionSignal value) {
        motion = value;
        retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
        if (ZoneLocalSession.publishHandoff(ZoneHandoffControl.Type.MOTION, value.crossing, value.json())) return;
        if (fallback != null && !fallback.isDone()) return;
        JsonObject data = objectOf("instance", System.getProperty("nexus.instanceId"), "session", AutoRuntime.activeSessionId(), "motion", value.json());
        if (!world.guest) {
            ZoneCoordinator coordinator = ZoneLocalSession.main();
            String channel = coordinator == null ? null : coordinator.motionChannel();
            if (channel == null) return;
            data.addProperty("peerChannel", channel);
        }
        WorldService service = WorldService.open(Paths.get(System.getProperty("nexus.ipcAuthority")), System.getProperty("nexus.worldId"));
        fallback = CompletableFuture.runAsync(() -> {
            try { service.callZone("zonePostMotion", data, value.crossing); }
            catch (IOException failed) { world.runtime.error("zoneMotion", failed); }
        });
    }

    private JsonObject seal(UUID crossing, long input, Point administrative) throws Exception {
        if (crossing.equals(fenced) && sealed != null) return sealed;
        if (!active || cut || world.interactions.busy() || player().isRiding()) throw new IOException("当前原生玩家不可交接");
        if (administrative == null && (motion == null || motion.kind == ZoneMotionSignal.Kind.INPUT_ACK ||
            !crossing.equals(motion.crossing) || input != motion.input)) throw new IOException("没有匹配的移动截点");
        Point next = administrative != null ? administrative : motion.landing;
        boolean manual = administrative == null && motion.inPlace();
        if (manual) {
            ZoneSessionState.State activeState = ZoneLocalSession.activeBoxOwner();
            if (activeState == null || activeState.epoch() != epoch) throw new IOException("手动玩家交接已失效");
        } else if (bounds().contains(next.x, next.y, next.z) == world.guest) throw new IOException("交接落点与方向不符");
        if (administrative == null) player().setPosition(motion.from.x, motion.from.y, motion.from.z);
        if (player().openContainer != player().inventoryContainer) player().closeScreen();
        JsonObject snapshot = capture();
        if (!world.guest) snapshot.add("zoneSafeMainPosition", safe());
        if (manual) markInPlace(snapshot, motion);
        if (administrative == null && velocity != null) velocity.write(snapshot);
        else new ZonePlayerMotion(0, 0, 0, 0, "STANDING", ZonePlayerMotion.ON_GROUND).write(snapshot);
        next.json().entrySet().forEach(e -> snapshot.add(e.getKey(), e.getValue()));
        if (administrative == null && motion.remainder != null) snapshot.add("zoneRemainder", motion.remainder.json());
        cut = true;
        rollbackAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        fenced = crossing;
        sealed = snapshot;
        return snapshot;
    }
    private void demote(UUID crossing) throws IOException {
        if (!crossing.equals(fenced)) throw new IOException("缺少同一次交接的原生封存");
        if (writer != null && writer.isOpen()) LegacyPlayers.retireDetachedEntities(world.server,player());
        observer();
        ZoneWorld.demoted(world.level,player(),epoch);
    }
    private void stage(UUID crossing, JsonObject snapshot) throws IOException {
        if (active && !crossing.equals(promoted)) throw new IOException("目标仍持有其他原生玩家");
        staged = decode(snapshot, crossing);
        stagedId = crossing;
    }
    private void install(LegacyAvatar avatar) throws IOException {
        EntityPlayerMP p = player();
        avatar.apply(p);
        offhand = avatar.inventory.offhand;
        // A landing can be outside the observer's last view. Movement stays fenced until presentation.
        LegacyPlayers.track(world.level, p);
        // Preserve fields absent on this native version without freezing ordinary inventory or effect changes.
        WorldExtras.Carry witness = new WorldExtras.Carry();
        witness.playerOriginal = avatar.witness();
        witness.playerApplied = LegacyAvatar.capture(p,id,offhand).get("player").getAsString();
        witness.playerAppliedAt = world.level.getTotalWorldTime();
        witness.playerEffectWitness = id.toString();
        carried = witness;
    }

    private void promote(UUID crossing, long next, long input, boolean needsInput) throws IOException {
        if (active && epoch == next && crossing.equals(promoted)) return;
        if (staged == null || !crossing.equals(stagedId) || !LegacyPlayers.clear(world.level,player(),staged))
            throw new IOException("目标未准备好");
        claim();
        try {
            install(staged);
            continuation = staged.remainder;
            activate(crossing, next, input, needsInput);
        } catch (IOException | RuntimeException failed) { unlock(); throw failed; }
    }
    private void resume(JsonObject grant, String failure) throws IOException {
        claim();
        boolean manual = motion != null && motion.inPlace();
        if (motion != null && motion.kind != ZoneMotionSignal.Kind.INPUT_ACK) teleport(motion.from);
        pendingOpenInventoryEpoch = -1;
        activate(null, epoch, grant.get("lastInputSeq").getAsLong(), false);
        if (manual) world.runtime.execute(() -> world.runtime.input.tip("inventory." + ZonePlayerSwitch.rollback(failure)));
    }
    private void confirm(UUID crossing, long value, long input) throws IOException {
        if (!active || value != epoch || !crossing.equals(promoted)) throw new IOException("玩家到达回执失效");
        if (crossing.equals(ready)) return;
        if (!crossing.equals(awaiting) || motion == null || motion.kind != ZoneMotionSignal.Kind.INPUT_ACK || motion.input != input)
            throw new IOException("玩家首条输入序号不符");
        ready = crossing;
        awaiting = null;
        motion = null;
        Point remaining = continuation;
        continuation = null;
        if (remaining != null) LegacyPlayers.continueMovement(player(), remaining.x, remaining.y, remaining.z);
        notifyInventoryIfPending();
    }

    private void notifyInventoryIfPending() {
        if (pendingOpenInventoryEpoch != epoch) return;
        pendingOpenInventoryEpoch = -1;
        world.runtime.input.openAfterSwitch(epoch);
    }

    JsonObject command(BridgeFiles.Command cmd) throws Exception {
        JsonObject grant = store.readForCommand();
        if ("zonePlayerSnapshot".equals(cmd.action)) {
            if (!active || cut || world.guest) throw new IOException("主区原生玩家尚未就绪");
            if (grant != null) {
                require(grant, "ownerScope", scope());
                require(grant, "phase", "READY");
                if (grant.get("playerEpoch").getAsLong() != epoch) throw new IOException("主区写权已变更");
            }
            previous = foot();
            JsonObject out = capture();
            out.add("zoneSafeMainPosition", safe());
            return out;
        }
        if (grant == null) throw new IOException("尚未创建原生玩家会话");
        UUID crossing = UUID.fromString(cmd.zoneCrossing);
        long current = grant.get("playerEpoch").getAsLong();
        long input = grant.get("lastInputSeq").getAsLong();
        switch (cmd.action) {
            case "zonePlayerFence":
                require(grant, "ownerScope", scope());
                require(grant, "phase", "READY");
                if (current != epoch) throw new IOException("主区写权已变更");
                return seal(crossing, cmd.zoneFinalInput, cmd.zoneLanding == null ? null : Point.read(cmd.zoneLanding));
            case "zonePlayerPrepare": {
                require(grant, "crossingId", crossing.toString());
                JsonObject snapshot;
                if ("FENCED".equals(text(grant, "phase"))) {
                    require(grant, "targetScope", scope());
                    snapshot = grant.getAsJsonObject("pendingState");
                } else {
                    require(grant, "phase", "RECOVERING");
                    require(grant, "ownerScope", scope());
                    snapshot = grant.getAsJsonObject("state");
                }
                if (inPlace(snapshot, crossing) && !LegacyPlayers.landingReady(world.level, Point.read(snapshot), ZonePlayerMotion.read(snapshot, false)))
                    return objectOf("terrainPending", true);
                stage(crossing, snapshot);
                break;
            }
            case "zonePlayerDemote":
                require(grant, "ownerScope", scope());
                require(grant, "phase", "PREPARED");
                require(grant, "crossingId", crossing.toString());
                demote(crossing);
                break;
            case "zonePlayerPromote":
            case "zonePlayerEvacuate":
                require(grant, "ownerScope", scope());
                require(grant, "crossingId", crossing.toString());
                if (cmd.zonePlayerEpoch != current || !("COMMITTED".equals(text(grant,"phase")) || "RECOVERING".equals(text(grant,"phase"))))
                    throw new IOException("尚未提交目标玩家写权");
                if (!active || epoch != current || !crossing.equals(promoted)) {
                    JsonObject snapshot = grant.getAsJsonObject("state");
                    stage(crossing, snapshot);
                    promote(crossing, current, input, "zonePlayerPromote".equals(cmd.action));
                    if ("zonePlayerPromote".equals(cmd.action) && wantsInventory(snapshot, crossing))
                        pendingOpenInventoryEpoch = current;
                }
                break;
            case "zonePlayerCheckEvacuation": {
                if (world.guest || cmd.zonePlayerEpoch != current || scope().equals(text(grant,"ownerScope"))) throw new IOException("主区撤离写权不符");
                JsonObject state = new JsonParser().parse(grant.get("state").toString()).getAsJsonObject();
                state.remove("zoneRemainder");
                grant.getAsJsonObject("lastSafeMainPosition").entrySet().forEach(e -> state.add(e.getKey(), e.getValue()));
                stage(crossing, state);
                break;
            }
            case "zonePlayerCancel":
                if (crossing.equals(stagedId)) staged = null;
                warm = null;
                prepared = null;
                break;
            case "zonePlayerRelinquish":
                require(grant, "phase", "READY");
                if (scope().equals(text(grant, "ownerScope")) || current != cmd.zonePlayerEpoch + 1 ||
                        epoch != cmd.zonePlayerEpoch || !crossing.equals(promoted)) throw new IOException("撤销落地代次不符");
                if (active && !crossing.equals(awaiting)) throw new IOException("新端已接纳输入");
                observer();
                break;
            case "zonePlayerRestore":
            case "zonePlayerResume":
            case "zonePlayerSettle":
            case "zonePlayerReady":
                require(grant, "ownerScope", scope());
                require(grant, "phase", "READY");
                if (cmd.zonePlayerEpoch != current) throw new IOException("玩家写权已变化");
                if ("zonePlayerRestore".equals(cmd.action)) {
                    if (!active || epoch != current || cut || awaiting != null) {
                        restore(grant);
                    }
                } else if ("zonePlayerResume".equals(cmd.action)) {
                    if (epoch != current) throw new IOException("源端已过期");
                    resume(grant, cmd.zoneSwitchFailure);
                } else if ("zonePlayerSettle".equals(cmd.action)) {
                    if (!active || epoch != current || !crossing.equals(promoted)) throw new IOException("原生落地身份不符");
                    awaiting = null;
                    continuation = null;
                    motion = null;
                    notifyInventoryIfPending();
                } else {
                    if (cmd.zoneFinalInput != input) throw new IOException("原生首条输入未提交");
                    confirm(crossing, current, input);
                }
                break;
            default: throw new IOException("无效原生玩家命令 " + cmd.action);
        }
        return new JsonObject();
    }

    JsonObject prepared(ZoneHandoffControl.Message message) throws Exception {
        ZonePreparedHandoff.Ticket ticket = HandoffAuthorization.verify(message, id, scope(), world.box.manifest().scopeEpoch(), store);
        JsonObject body = message.body();
        UUID crossing = ticket.crossing();
        switch (ZoneHandoffControl.Action.valueOf(body.get("action").getAsString())) {
            case WARM: {
                JsonObject candidate = body.getAsJsonObject("snapshot");
                if (active || !world.box.live() || !ZonePreparedHandoff.hash(candidate).equals(ticket.warmHash()))
                    throw new IOException("目标预热信息不符");
                decode(candidate, null);
                warm = ticket;
                break;
            }
            case PREPARE: {
                ZonePreparedHandoff.SourceSealed seal = ZonePreparedHandoff.SourceSealed.read(body.getAsJsonObject("seal"));
                if (!ticket.equals(warm) || !ticket.equals(seal.ticket()) || !world.box.live()) throw new IOException("预热已过期");
                stage(crossing, seal.snapshot());
                prepared = new ZonePreparedHandoff.TargetPrepared(ticket, seal.finalInputSeq(), seal.snapshotHash(), ++landing);
                return prepared.json();
            }
            case PROMOTE: {
                ZonePreparedHandoff.Receipt receipt = ZonePreparedHandoff.Receipt.read(body.getAsJsonObject("receipt"));
                if (prepared == null || !prepared.ticket().equals(ticket) || !receipt.matches(prepared))
                    throw new IOException("落地回执已过期");
                promote(crossing, receipt.newEpoch(), receipt.finalInputSeq(), true);
                break;
            }
            case READY:
                if (prepared == null || !ticket.equals(prepared.ticket())) throw new IOException("交接确认已过期");
                confirm(crossing, body.get("epoch").getAsLong(), body.get("inputSeq").getAsLong());
                break;
            default:
                // Old senders sample at the server tick boundary, so they always use the durable input fence.
                throw new IOException("旧版源端需要原生输入围栏");
        }
        return new JsonObject();
    }

    void release() throws IOException {
        close();
        if (world.resident() != null) player().noClip = false;
    }
    @Override public void close() throws IOException {
        unlock();
        store = null;
        carried = null;
        staged = null;
        warm = null;
        prepared = null;
        motion = null;
        awaiting = null;
        pendingOpenInventoryEpoch = -1;
        cut = active = false;
        WorldAccess.clearZonePlayerOwner();
    }
}
