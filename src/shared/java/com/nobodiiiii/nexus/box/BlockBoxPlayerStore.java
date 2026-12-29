package com.nobodiiiii.nexus.box;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.runtime.ZonePlayerHandoff;
import com.nobodiiiii.nexus.runtime.ZonePreparedHandoff;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Player authority and recovery. Every native lease in a save uses the same writer lock. */
public final class BlockBoxPlayerStore implements ZonePlayerHandoff.Journal {
    private final Path state, stateLock, nativeLock;
    private final long scopeEpoch;
    private final String special, coordinator;
    private final UUID player, session, zone;
    private final Path main;
    private final OwnerAtlas group;

    public BlockBoxPlayerStore(Path main, BlockBoxManifest manifest, UUID player) {
        this(main, manifest, player, null);
    }

    public BlockBoxPlayerStore(Path main, BlockBoxManifest manifest, UUID player, UUID session) {
        this(main,manifest,player,session,null);
    }

    /** Multi-party handoffs use the durable fence/prepare/commit path. The
     * two-party fast ticket does not carry the required set of revisions. */
    public static BlockBoxPlayerStore forOwners(Path main,OwnerAtlas atlas,UUID player) throws IOException {
        if (Integer.bitCount(atlas.members()) < 3 || !"minecraft:overworld".equals(atlas.revision().dimension()))
            throw new IOException("多方交接需要同一主世界中至少三个原生端点");
        var dir = main.resolve("nexus/owners");
        if (!AtomicFiles.inside(dir,main) || !Files.isDirectory(dir)) throw new IOException("原生玩家目录无效");
        atlas.ifCurrent(main,() -> {});
        return new BlockBoxPlayerStore(main,null,player,null,atlas);
    }

    private BlockBoxPlayerStore(Path main,BlockBoxManifest manifest,UUID player,UUID session,OwnerAtlas group) {
        this.main = main;
        this.session = session;
        this.group = group;
        this.zone = group == null ? manifest.zoneId() : null;
        var dir = group == null ? manifest.directory(main) : main.resolve("nexus/owners");
        state = dir.resolve("player-state.json");
        stateLock = dir.resolve("player-state.lock");
        nativeLock = main.resolve("nexus/native-player.lock");
        scopeEpoch = group == null ? manifest.scopeEpoch() : group.epoch(ZoneProtocol.MAIN);
        special = group == null ? ZoneProtocol.scope(manifest.zoneId()) : null;
        coordinator = group == null ? manifest.mainInstanceId() : group.owner(0).instance();
        this.player = player;
    }

    public JsonObject read() throws IOException {
        return read(zone==null ? null : LiveMount.find(main,zone));
    }

    public JsonObject readForCommand() throws IOException {
        var live=zone==null ? null : LiveMount.find(main,zone);
        if (live!=null) live.records.syncForCommand();
        return read(live);
    }

    /** Vanilla may have saved the local owner in a different dimension after
     * the last overworld checkpoint. Only a completed local lease can resume
     * that actual login without replaying an older player snapshot. */
    public boolean resumeNative(UUID outsideLogin,BlockBoxManifest manifest,JsonObject saved) {
        return player.equals(outsideLogin) && manifest.zoneId().equals(zone) && saved!=null
            && (manifest.state()==BlockBoxManifest.State.ACTIVE || manifest.state()==BlockBoxManifest.State.DEGRADED)
            && ZoneProtocol.MAIN.equals(str(saved,"ownerScope")) && ZoneProtocol.Phase.READY.name().equals(str(saved,"phase"))
            && !saved.has("pendingState") && !saved.getAsJsonObject("state").has("inventoryLoan");
    }

    /** Vanilla may still point at the owner's last save in another dimension
     * while the peer holds the committed player. Only move the observer back
     * to its recorded anchor. Recovery still owns the lease and landing checks. */
    public ZoneMotionSignal.Point observerHome() throws IOException {
        var saved=read();
        if (saved==null || !ZoneProtocol.Phase.READY.name().equals(str(saved,"phase"))
                || !str(saved,"ownerScope").equals(special)) return null;
        var snapshot=saved.getAsJsonObject("state");
        requireSnapshot(snapshot);
        var home=saved.getAsJsonObject("lastSafeMainPosition");
        if (saved.has("pendingState") || snapshot.has("inventoryLoan") || home==null
                || !"minecraft:overworld".equals(str(home,"dimension")))
            throw new IOException("无法确认客端持有玩家的原生主世界观察位置");
        return ZoneMotionSignal.Point.read(home);
    }

    private JsonObject read(LiveMount live) throws IOException {
        if (live!=null) {
            var data=live.records.value(MountRecords.Slot.PLAYER).data();
            return data==null ? null : verify(LiveMount.json(data));
        }
        if (!Files.isRegularFile(state)) return null;
        return verify(AtomicFiles.readObject(state));
    }

    private JsonObject verify(JsonObject envelope) throws IOException {
        if (!player.toString().equals(str(envelope, "player"))
                || group != null && !group.revision().world().toString().equals(str(envelope,"world")))
            throw new IOException("方块盒玩家文件身份或代次不符");
        var body = envelope.getAsJsonObject("body");
        long saved = num(envelope,"scopeEpoch");
        if (saved != scopeEpoch) {
            // Admitting another version may advance the directory while the
            // player is safely back at home. Never adopt a pending crossing.
            if (group == null || saved < 1 || saved > scopeEpoch || !ZoneProtocol.MAIN.equals(str(body,"ownerScope"))
                    || !ZoneProtocol.Phase.READY.name().equals(str(body,"phase"))
                    || body.has("pendingState") || body.getAsJsonObject("state").has("inventoryLoan"))
                throw new IOException("原生玩家写权与参与方代次不符");
            body.addProperty("targetScopeEpoch",scopeEpoch);
        }
        return body;
    }

    /** The compare-and-set covers exactly the player version read by this operation. */
    private final class Edit implements AutoCloseable {
        private final LiveMount live=zone==null ? null : LiveMount.find(main,zone);
        private final FileChannel file=live==null ? lock(stateLock) : null;
        private final long version,layout;
        Edit() throws IOException { this(false); }
        Edit(boolean transfer) throws IOException {
            if (live==null) { version=layout=0; return; }
            synchronized (live.records) {
                if (transfer && "player".equals(live.terrainMode())) live.terrain.turn.seal();
                version=live.records.version(MountRecords.Slot.PLAYER);
                layout=live.records.version(MountRecords.Slot.LAYOUT);
            }
        }
        JsonObject read() throws IOException { return BlockBoxPlayerStore.this.read(live); }
        void save(JsonObject next) throws IOException {
            var envelope=AtomicFiles.objectOf("player",player.toString(),"scopeEpoch",scopeEpoch,"body",next);
            if (group!=null) envelope.addProperty("world",group.revision().world().toString());
            if (live!=null) live.records.replace(MountRecords.Slot.PLAYER,version,layout,
                envelope.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            else AtomicFiles.atomicJson(state,envelope);
        }
        void saveCurrent(JsonObject next) throws IOException {
            if (group==null) save(next);
            else group.ifCurrent(main,() -> save(next));
        }
        @Override public void close() throws IOException { if (file!=null) file.close(); }
    }

    /** Kept open by the native simulation owner, and released before permitting the other JVM to promote. */
    public FileChannel claimNative() throws IOException {
        if (!AtomicFiles.inside(nativeLock,main)) throw new IOException("原生玩家锁路径无效");
        return lock(nativeLock);
    }

    @Override public boolean exclusiveNativeLease() { return true; }

    @Override public JsonElement call(String operation, JsonObject args, UUID request) throws IOException {
        if (!player.toString().equals(str(args, "playerUuid"))) throw new IOException("方块盒玩家身份不符");
        if (operation.equals("zonePlayerStatus")) {
            var current = read();
            return current == null ? JsonNull.INSTANCE : current;
        }
        if (!coordinator.equals(str(args, "owner")) || num(args, "epoch") != scopeEpoch)
            throw new IOException("方块盒玩家协调写权已变化");
        try (var edit = new Edit(true)) {
            var old = edit.read();
            if (operation.equals(ZonePreparedHandoff.COMMIT)) {
                if (group != null) throw new IOException("双端票据不能提交多方玩家交接");
                return commitPrepared(edit,old, args, request);
            }
            if (old != null && request.toString().equals(str(old, "lastRequest"))) return old;
            JsonObject next;
            if (operation.equals("zonePlayerStart")) {
                if (old != null) return old;
                requireSnapshot(args.getAsJsonObject("state"));
                next = AtomicFiles.objectOf("state", args.get("state"), "lastSafeMainPosition", args.get("safePosition"));
                writeAuthority(next, ZoneProtocol.PlayerAuthority.ready(ZoneProtocol.MAIN, 1, -1));
            } else if (operation.equals("zonePlayerStep")) {
                if (old == null) throw new IOException("方块盒玩家尚未登记");
                next = step(old, args);
            } else throw new IOException("未知方块盒玩家操作 " + operation);
            next.addProperty("lastRequest", request.toString());
            // A lost promotion reply can require another DEMOTE during RECOVERING.
            if (ZoneProtocol.Phase.READY.name().equals(str(next, "phase"))) next.remove("preparedReceipt");
            // A revision that invalidates a fence must not prevent its rollback.
            if (operation.equals("zonePlayerStep") && "abort".equals(str(args,"step"))) edit.save(next);
            else edit.saveCurrent(next);
            return next;
        }
    }

    private JsonObject commitPrepared(Edit edit,JsonObject old, JsonObject args, UUID request) throws IOException {
        var seal = ZonePreparedHandoff.SourceSealed.read(args.getAsJsonObject("seal"));
        var prepared = ZonePreparedHandoff.TargetPrepared.read(args.getAsJsonObject("prepared"));
        var ticket = seal.ticket();
        var box = BlockBoxManifest.load(main, zone);
        if (old == null || session == null || !session.equals(ticket.session()) || !prepared.matches(seal)
            || !args.has("preparedHandoff") || ZoneProtocol.PREPARED_HANDOFF != num(args, "preparedHandoff")
            || !request.equals(ticket.crossing()) || !player.equals(ticket.player())
            || box.state() != BlockBoxManifest.State.ACTIVE || box.layoutRevision() != ticket.borderRevision()
            || box.scopeEpoch() != scopeEpoch || !box.mainInstanceId().equals(coordinator)
            || !matches(ticket.source(), box) || !matches(ticket.target(), box))
            throw new IOException("方块盒准备票据与当前会话、区域或端点不匹配");
        if (request.toString().equals(str(old, "lastRequest")) && old.has("preparedReceipt")) {
            var receipt = ZonePreparedHandoff.Receipt.read(old.getAsJsonObject("preparedReceipt"));
            if (!receipt.matches(prepared)) throw new IOException("方块盒重复提交凭据不匹配");
            return receipt.json();
        }
        var current = authority(old);
        var snapshot = seal.snapshot();
        requireSnapshot(snapshot);
        if (current.phase != ZoneProtocol.Phase.READY || current.playerEpoch != ticket.playerEpoch()
            || !current.scope.equals(ticket.source().scope()) || current.lastInputSeq > seal.finalInputSeq()
            || old.getAsJsonObject("state").has("inventoryLoan") || snapshot.has("inventoryLoan"))
            throw new IOException("方块盒源玩家写权或输入截点已变化");
        var grant = current.commitPrepared(request, ticket.target().scope(), seal.finalInputSeq());
        var receipt = new ZonePreparedHandoff.Receipt(request, grant.playerEpoch, grant.lastInputSeq, seal.snapshotHash());
        rememberLanding(current, old, args, snapshot);
        old.add("state", snapshot);
        old.add("preparedReceipt", receipt.json());
        old.addProperty("lastRequest", request.toString());
        writeAuthority(old, grant);
        edit.save(old);
        return receipt.json();
    }

    private boolean matches(ZonePreparedHandoff.Side side, BlockBoxManifest manifest) {
        return side.scopeEpoch() == scopeEpoch && isScope(side.scope()) && side.instance().equals(
            side.scope().equals(ZoneProtocol.MAIN) ? coordinator : manifest.targetInstanceId());
    }

    private JsonObject step(JsonObject old, JsonObject args) throws IOException {
        var current = authority(old);
        if (num(args, "playerEpoch") != current.playerEpoch) throw new IOException("方块盒玩家代次已变化");
        var id = UUID.fromString(str(args, "crossingId"));
        var next = old.deepCopy();
        var progress = str(args, "step");
        if (!progress.equals("fence") && !id.equals(current.crossingId)) throw new IOException("方块盒越界请求已过期");
        var changed = switch (progress) {
            case "fence" -> {
                String target = str(args, "targetScope");
                if (!isScope(target) || !isScope(current.scope) || num(args, "sourceScopeEpoch") != epoch(current.scope)
                        || num(args, "targetScopeEpoch") != epoch(target))
                    throw new IOException("方块盒源端或目标写权无效");
                requireSnapshot(args.getAsJsonObject("state"));
                if (group != null) requireLanding(target,args.getAsJsonObject("state"));
                next.add("pendingState", args.get("state").deepCopy());
                rememberLanding(current, next, args, args.getAsJsonObject("state"));
                yield current.fence(id, target, num(args, "inputSeq"));
            }
            case "prepare" -> current.prepare(id);
            case "commit" -> {
                next.add("state", next.remove("pendingState"));
                yield current.commit(id);
            }
            case "abort" -> {
                next.remove("pendingState");
                yield current.abort(id);
            }
            case "recover" -> current.recover(id);
            case "resume" -> {
                if (!isScope(current.scope) || num(args, "targetScopeEpoch") != epoch(current.scope))
                    throw new IOException("方块盒到达回执已过期");
                yield current.resume(id, num(args, "inputSeq"));
            }
            case "finishArrival" -> {
                current.resume(id, Math.addExact(current.lastInputSeq, 1)); // Validate before opening admission without a new input.
                yield ZoneProtocol.PlayerAuthority.ready(current.scope, current.playerEpoch, current.lastInputSeq);
            }
            case "returnUnfocused" -> {
                current.resume(id, Math.addExact(current.lastInputSeq, 1));
                String source = str(args, "sourceScope");
                if (!isScope(source) || source.equals(current.scope)) throw new IOException("方块盒前台回退目标无效");
                move(next.getAsJsonObject("state"), args.getAsJsonObject("safePosition"));
                yield ZoneProtocol.PlayerAuthority.ready(source, Math.addExact(current.playerEpoch, 1), current.lastInputSeq);
            }
            default -> throw new IOException("未知方块盒交接阶段 " + progress);
        };
        writeAuthority(next, changed);
        return next;
    }

    /** The main server validates its recovery landing in the same tick as the source fence. */
    private static void rememberLanding(ZoneProtocol.PlayerAuthority current, JsonObject next, JsonObject args, JsonObject snapshot) {
        if (!ZoneProtocol.MAIN.equals(current.scope)) return;
        var safe = args.has("safePosition") ? args.getAsJsonObject("safePosition") : snapshot.getAsJsonObject("zoneSafeMainPosition");
        if (safe != null) next.add("lastSafeMainPosition", safe.deepCopy());
    }

    public void returnInventory(String scope, long epoch, ZoneInventoryLoan loan, ZoneInventoryLoan.Inventory items) throws IOException {
        try (var edit = new Edit()) {
            var current = edit.read();
            if (current==null) throw new IOException("归还背包时玩家未登记");
            var grant = authority(current);
            if (!grant.scope.equals(scope) || grant.playerEpoch!=epoch || grant.phase!=ZoneProtocol.Phase.READY
                    || current.has("pendingState")) throw new IOException("归还背包时原生玩家写权已改变");
            var state=current.getAsJsonObject("state");
            requireSnapshot(state);
            if (loan.returnTo(state,player,items)) edit.saveCurrent(current);
        }
    }

    public void checkpoint(String scope, long epoch, JsonObject snapshot, JsonObject safe) throws IOException {
        requireSnapshot(snapshot);
        try (var edit = new Edit()) {
            var current = edit.read();
            if (current == null) return;
            var grant = authority(current);
            if (!grant.scope.equals(scope) || grant.playerEpoch != epoch || grant.phase != ZoneProtocol.Phase.READY) return;
            current.add("state", snapshot);
            if (scope.equals(ZoneProtocol.MAIN) && safe != null) current.add("lastSafeMainPosition", safe);
            edit.saveCurrent(current);
        }
    }

    /** The caller holds the native player lock and has rechecked the physical main landing. */
    public JsonObject recoverMain(JsonObject safe) throws IOException {
        try (var edit = new Edit(true)) {
            var old = edit.read();
            if (old == null) return null;
            var grant = authority(old);
            JsonObject snapshot = old.getAsJsonObject("state");
            move(snapshot, safe);
            old.add("lastSafeMainPosition", safe);
            old.remove("pendingState");
            old.remove("lastRequest");
            old.remove("preparedReceipt");
            writeAuthority(old, ZoneProtocol.PlayerAuthority.ready(ZoneProtocol.MAIN, Math.addExact(grant.playerEpoch, 1), grant.lastInputSeq));
            edit.saveCurrent(old);
            return old;
        }
    }

    private void writeAuthority(JsonObject data, ZoneProtocol.PlayerAuthority grant) {
        data.addProperty("ownerScope", grant.scope);
        data.addProperty("playerEpoch", grant.playerEpoch);
        data.addProperty("lastInputSeq", grant.lastInputSeq);
        data.addProperty("phase", grant.phase.name());
        data.addProperty("crossingId", grant.crossingId == null ? "" : grant.crossingId.toString());
        data.addProperty("targetScope", grant.target == null ? "" : grant.target);
        data.addProperty("targetScopeEpoch", epoch(grant.target == null ? grant.scope : grant.target));
    }

    private static ZoneProtocol.PlayerAuthority authority(JsonObject data) {
        String id = str(data, "crossingId"), target = str(data, "targetScope");
        return new ZoneProtocol.PlayerAuthority(str(data, "ownerScope"), num(data, "playerEpoch"), num(data, "lastInputSeq"),
            id.isEmpty() ? null : UUID.fromString(id), target.isEmpty() ? null : target, ZoneProtocol.Phase.valueOf(str(data, "phase")));
    }

    private static void move(JsonObject snapshot, JsonObject position) throws IOException {
        if (position == null) throw new IOException("未确认撤离落脚点");
        for (String key : new String[]{"dimension", "x", "y", "z"}) snapshot.add(key, position.get(key));
        snapshot.remove("zoneRemainder");
        snapshot.remove("riding");
        snapshot.remove("ridingTransfer");
        for (String axis : new String[]{"vx", "vy", "vz", "fall"}) snapshot.addProperty(axis, 0);
        snapshot.addProperty("pose", "STANDING");
        snapshot.addProperty("movementFlags", com.nobodiiiii.nexus.zone.ZonePlayerMotion.ON_GROUND);
    }

    private void requireSnapshot(JsonObject snapshot) throws IOException {
        if (snapshot == null || !player.toString().equals(str(snapshot, "playerUuid"))) throw new IOException("方块盒快照玩家不符");
    }

    private void requireLanding(String target,JsonObject snapshot) throws IOException {
        if (!group.revision().dimension().equals(str(snapshot,"dimension"))) throw new IOException("交接维度不符");
        int slot = group.route(OwnerAtlas.Use.PLAYER,coordinate(snapshot,"x"),coordinate(snapshot,"y"),
            coordinate(snapshot,"z"),group.available(),group.revision());
        if (slot == OwnerAtlas.UNAVAILABLE || !group.scope(slot).equals(target))
            throw new IOException("交接落点不属于目标端");
    }

    private static int coordinate(JsonObject snapshot,String key) throws IOException {
        var value = snapshot.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IOException("交接落点缺少坐标");
        double coordinate = value.getAsDouble();
        if (!Double.isFinite(coordinate) || coordinate < Integer.MIN_VALUE || coordinate > Integer.MAX_VALUE)
            throw new IOException("无效交接坐标");
        return (int)Math.floor(coordinate);
    }

    private long epoch(String scope) {
        if (group != null) return group.epoch(scope);
        return ZoneProtocol.MAIN.equals(scope) || special.equals(scope) ? scopeEpoch : -1;
    }

    private boolean isScope(String scope) { return epoch(scope) > 0; }
    private static FileChannel lock(Path path) throws IOException {
        var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,java.nio.file.LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock() != null) return channel;
        } catch (OverlappingFileLockException busy) {
            // The other native player or writer has not released its authority.
        } catch (IOException | RuntimeException failed) {
            channel.close();
            throw failed;
        }
        channel.close();
        throw new IOException("方块盒玩家写权仍被占用");
    }

    private static String str(JsonObject data, String name) { return data.has(name) ? data.get(name).getAsString() : ""; }
    private static long num(JsonObject data, String name) { return data.get(name).getAsLong(); }
}
