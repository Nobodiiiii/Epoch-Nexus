package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Phase;
import com.nobodiiiii.nexus.runtime.MountChannel;
import com.nobodiiiii.nexus.runtime.MountChannel.Op;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.bridge.ChunkKey;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.nobodiiiii.nexus.box.MountRecords.Slot.*;

/**
 * The native pair shares a revision directory, never a mutable Minecraft object. Lifetime is
 * the world session, not a socket. No disk fallback is permitted while the owner is offline.
 */
public final class LiveMount implements AutoCloseable {
    private record Key(Path root,UUID zone) {}
    private static final Map<Key,LiveMount> OPEN=new ConcurrentHashMap<>();
    private static Key key(Path root,UUID zone) { return new Key(root.toAbsolutePath().normalize(),zone); }
    public static LiveMount find(Path root,UUID zone) { return OPEN.get(key(root,zone)); }
    static LiveMount world(Path root) {
        var local=root.toAbsolutePath().normalize();
        for (var entry : OPEN.entrySet()) if (entry.getKey().root.equals(local)) return entry.getValue();
        return null;
    }
    public static LiveMount forAuthority(Path authority) {
        for (var entry : OPEN.entrySet())
            if (authority.startsWith(entry.getKey().root.resolve("nexus/authority"))) return entry.getValue();
        return null;
    }
    private final Key key;
    private Key alias;
    private final boolean peer;
    final MountRecords records;
    final LiveSave save;
    private volatile BlockBoxManifest layout;
    public final TerrainClaims terrain;
    private volatile String terrainMode="main";
    public String terrainMode() { return terrainMode; }
    public void terrainMode(String mode) throws IOException {
        synchronized (records) {
            if (peer || !Set.of("main","peer","player").contains(mode)
                    || !"main".equals(mode) && (!records.connected() || layout.state()!=BlockBoxManifest.State.ACTIVE))
                throw new IOException("新地形需要已连接的原生时区");
            if (mode.equals(terrainMode)) return;
            terrain.turn.seal();
            if (!"main".equals(mode)) terrain.enable(records.channel());
            terrainMode=mode;
            terrain.turn.service();
        }
    }

    private long terrainPlayer=-1;
    private boolean peerPlayer;
    boolean choosePeer() throws IOException {
        if ("main".equals(terrainMode)) return false;
        if ("peer".equals(terrainMode)) return true;
        long revision=records.version(PLAYER);
        if (terrainPlayer!=revision) {
            var player=records.value(PLAYER);
            if (player.data()==null) throw new IOException("尚未确认地形生成所需的玩家归属");
            String owner=json(player.data()).getAsJsonObject("body").get("ownerScope").getAsString();
            peerPlayer=ZoneProtocol.scope(zone()).equals(owner);
            if (!peerPlayer && !ZoneProtocol.MAIN.equals(owner)) throw new IOException("玩家归属与本次挂载不符");
            terrainPlayer=revision;
        }
        return peerPlayer;
    }

    boolean generationReserved() { return records.has(EDIT) || placement!=null; }
    boolean layoutCurrent() { return loaded==records.version(LAYOUT); }

    /** Serialize a batch of previously absent columns with reservations, edits and normal saves. */
    boolean generate(List<ChunkKey> columns,boolean synchronous) throws IOException {
        if (peer || !records.connected() || layout.state()!=BlockBoxManifest.State.ACTIVE)
            throw new IOException("原生生成授权已失效");
        if (save.closingPending() || save.saving() && !save.pending())
            throw new IOException("关闭存档时不再发放地形生成权");
        // A synchronous provider may be inside the very placement or edit
        // being drained. Never wait for that stack to return. The new revision
        // retires stale reservations through the ordinary commit/rollback path.
        if (save.pending() || !synchronous && generationReserved()) return false;
        acceptGenerated(columns);
        return true;
    }

    /** Materialize an irrevocable shared-memory prefix even on disconnect.
     * No new grant is possible after the gate has closed. */
    void acceptGenerated(List<ChunkKey> columns) throws IOException {
        if (peer || save.saving() || layout.state()!=BlockBoxManifest.State.ACTIVE)
            throw new IOException("不能在已关闭的生成批次中提交新列");
        var next=layout.generate(columns);
        var patch=ByteBuffer.allocate(9+8*columns.size()).putLong(loaded).put((byte)3);
        for (var column:columns) patch.putInt(column.x).putInt(column.z);
        commit(layout,next,patch.array());
    }
    private long loaded;
    private BlockBoxManifest persisted;
    private long savedPlayer,savedPlots;
    // The mount serializes metadata writes, independent of which runtime owns the transforms.
    private Boolean guestPlots;

    void plotOwner(boolean guest) {
        synchronized (records) {
            if (guestPlots!=null && guestPlots!=guest) throw new IllegalStateException("移动空间索引写权冲突");
            guestPlots=guest;
        }
    }
    private final Map<Path,byte[]> local=new LinkedHashMap<>();
    private OperationBook operations;
    // Only the cell owner can attest an empty, editable cell. A successful
    // claim, a new inventory version or a replaced channel consumes that grant.
    private record Placement(UUID id,long layout,long loan,MountChannel channel,UUID space,Set<Long> cells) {}
    private Placement placement;

    private LiveMount(Key key,boolean peer) {
        this.key=key;
        this.peer=peer;
        records=new MountRecords(this,peer);
        terrain=new TerrainClaims(this,peer);
        save=new LiveSave(this,records,peer);
    }

    public static LiveMount host(Path root,BlockBoxManifest manifest) throws IOException {
        var key=key(root.toRealPath(),manifest.zoneId());
        var mount=new LiveMount(key,false);
        mount.layout=mount.persisted=manifest;
        mount.records.change(LAYOUT,null);
        mount.loaded=mount.records.version(LAYOUT);
        var state=manifest.directory(root).resolve("player-state.json");
        if (Files.exists(state,LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(state,LinkOption.NOFOLLOW_LINKS) || !AtomicFiles.inside(state,root)
                || Files.size(state)>PLAYER.limit) throw new IOException("无效的原生玩家记录");
            mount.records.change(PLAYER,Files.readAllBytes(state));
            mount.savedPlayer=mount.records.version(PLAYER);
        }
        var plots=manifest.directory(root).resolve("plots.json");
        if (Files.exists(plots,LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(plots,LinkOption.NOFOLLOW_LINKS) || !AtomicFiles.inside(plots,root)
                || Files.size(plots)>PLOTS.limit) throw new IOException("无效的移动空间记录");
            mount.records.change(PLOTS,Files.readAllBytes(plots));
            mount.savedPlots=mount.records.version(PLOTS);
        }
        var rules=key.root.resolve("nexus/terrain-rules.json");
        if (Files.exists(rules,LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(rules,LinkOption.NOFOLLOW_LINKS) || !AtomicFiles.inside(rules,key.root)
                || Files.size(rules)>RULES.limit) throw new IOException("无效的地形规则绑定");
            mount.records.change(RULES,Files.readAllBytes(rules));
        }
        mount.register(root);
        return mount;
    }

    public static LiveMount peer(Path root,UUID zone,MountChannel channel) throws IOException {
        var key=key(root.toRealPath(),zone);
        var mount=OPEN.get(key);
        boolean opening=mount==null;
        if (opening) mount=new LiveMount(key,true);
        if (!mount.peer) throw new IOException("原生挂载角色错误");
        mount.attach(channel);
        mount.records.subscribe();
        mount.read(null);
        mount.terrain.turn.connect(channel);
        if (opening) mount.register(root);
        return mount;
    }

    /** The JVM's temp path on Windows can use an 8.3 alias for a long user name. */
    private void register(Path supplied) throws IOException {
        alias=key(supplied,zone());
        if (OPEN.putIfAbsent(key,this)!=null) throw new IOException("原生挂载已打开");
        if (!alias.equals(key) && OPEN.putIfAbsent(alias,this)!=null) {
            OPEN.remove(key,this);
            throw new IOException("原生挂载路径冲突");
        }
    }

    public void attach(MountChannel channel) throws IOException {
        attach(channel,null);
    }

    public void attach(MountChannel channel,com.nobodiiiii.nexus.runtime.LoopbackHub.Peer identity) throws IOException {
        synchronized (records) {
            if (channel==null || records.connected()) throw new IOException("原生控制通道重复");
            terrain.turn.retire();
            records.attach(channel);
            terrain.attach(channel);
            terrain.turn.attach(channel,identity);
            if (!peer) terrainMode="main";
            if (!peer && records.has(EDIT)) records.change(EDIT,null);
            placement=null;
            save.connected();
            if (operations!=null) operations.connect(channel);
        }
    }

    void bind(OperationBook book) throws IOException {
        synchronized (records) {
            if (operations!=null && operations!=book) operations.connect(null);
            operations=book;
            if (book!=null && records.connected()) book.connect(records.channel());
        }
    }
    @Override public void close() {
        terrain.close();
        OPEN.remove(key,this);
        OPEN.remove(alias,this);
        synchronized (records) {
            records.detach();
            if (operations!=null) operations.connect(null);
            operations=null;
        }
    }

    public boolean saving() { return save.saving(); }
    public boolean savePending() { return save.pending(); }
    public boolean closingSavePending() { return save.closingPending(); }
    public boolean peerCloseComplete() { return save.peerCloseComplete(); }
    public String saveIssue() { return save.issue(); }
    public boolean online() { return records.connected(); }

    /** A save began between the player's native snapshot and the host CAS.
     * No player record was changed; the coordinator can take a fresh snapshot. */
    public static final class PlayerSavePending extends IOException {
        private PlayerSavePending() { super("原生保存尚未确认，等待登记玩家"); }
    }

    /** The remaining local authority also participates in vanilla saves while the peer is parked. */
    void nativeSave() throws IOException {
        if (save.pending() || !settled() || operations!=null && !operations.idle()) return;
        if (layout.state()==BlockBoxManifest.State.DEGRADED || layout.state()==BlockBoxManifest.State.ARCHIVED) {
            flushLocal();
            if (!peer) persist();
        }
    }

    /** A released or offline host has no remote writer. Closing an unresolved cut cannot certify it. */
    public void endSession() throws IOException {
        try {
            if (save.pending()) throw new IOException(save.issue());
            if (operations!=null && !operations.idle()) throw new IOException("原生操作尚未结清 "+operations.issue());
            if (!peer && (layout.state()==BlockBoxManifest.State.ARCHIVED || layout.state()==BlockBoxManifest.State.DEGRADED)) {
                if (!settled()) throw new IOException("玩家或掉落物尚未结清 "+zone());
                flushLocal();
                persist();
            }
        } finally { close(); }
    }

    UUID zone() { return key.zone; }
    BlockBoxManifest snapshot() { return layout; }
    boolean matches(BlockBoxManifest m) {
        synchronized (records) {
            return loaded==records.version(LAYOUT) && layout!=null && OwnershipJournal.equivalent(m,layout)==m;
        }
    }
    static JsonObject json(byte[] data) throws IOException {
        try { return JsonParser.parseString(new String(data,StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException invalid) { throw new IOException("无效原生挂载记录",invalid); }
    }
    byte[] image() { return layout.json().toString().getBytes(StandardCharsets.UTF_8); }

    /** Check and wait under the same directory monitor used by local changes
     * and remote index publication. Re-read the authoritative image outside it. */
    void awaitLayout(long revision,long until) throws IOException {
        boolean interrupted=false;
        try {
            synchronized (records) {
                while (loaded==records.version(LAYOUT) && layout!=null && layout.layoutRevision()<=revision) {
                    long left=until-System.nanoTime();
                    if (!records.connected() || left<=0) throw new IOException("Missing cell receipt");
                    try { java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(records,Math.min(left,5_000_000L)); }
                    catch (InterruptedException wake) { interrupted=true; }
                }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    BlockBoxManifest read(BlockBoxManifest previous) throws IOException {
        synchronized (records) {
            if (loaded==records.version(LAYOUT) && layout!=null) return canonical(previous);
        }
        var value=records.value(LAYOUT);
        var next=BlockBoxManifest.read(json(value.data()));
        synchronized (records) {
            if (!zone().equals(next.zoneId()) || value.version()!=records.version(LAYOUT))
                throw new IOException("时区清单与挂载身份或修订不符");
            if (layout!=null) BoxProjection.accepts(layout,next);
            layout=next;
            loaded=value.version();
            terrain.turn.reconcile(next);
            return canonical(previous);
        }
    }

    private BlockBoxManifest canonical(BlockBoxManifest previous) {
        var value=OwnershipJournal.equivalent(previous,layout);
        // A local placement and its ordered notification may build two equal snapshots.
        // Keep the server's instance so reloads need no repeated full JSON comparison.
        if (peer) layout=value;
        return value;
    }

    boolean reserve(UUID id,BlockBoxManifest basis,long at,UUID space) {
        synchronized (records) {
            terrain.pause();
            if (peer || !matches(basis) || !records.connected() || !records.has(LOAN)) return false;
            long loan=records.version(LOAN);
            if (placement==null || placement.loan!=loan || placement.layout!=loaded) {
                try {
                    var entry=json(records.value(LOAN).data());
                    if (!id.equals(BoxJson.uuid(entry.get("id")))) return false;
                    var phase=BoxJson.string(entry.get("phase"));
                    // A returned inventory normally ends all write authority. The
                    // one exception is an unfinished native item invocation. Its
                    // grant has this receipt's version, never the borrower's.
                    if (!Phase.CLAIMED.name().equals(phase) && !(Phase.RETURNED.name().equals(phase)
                            && entry.has("session") && entry.has("edge")
                            && entry.has("resumeItem") && entry.get("resumeItem").getAsBoolean())) return false;
                    placement=new Placement(id,loaded,loan,records.channel(),space,new HashSet<>());
                } catch (IOException invalid) { return false; }
            }
            if (!id.equals(placement.id) || !Objects.equals(space,placement.space)
                    || placement.cells.size()>=ZoneCells.LIMIT) return false;
            placement.cells.add(at);
            return true;
        }
    }

    void release(UUID id) {
        synchronized (records) {
            if (placement!=null && id.equals(placement.id)) placement=null;
        }
    }

    /** A sparse operation can only add actual placements or retire previous claims. */
    private byte[] delta(long version,BlockBoxManifest before,BlockBoxManifest after) {
        // A guest placement carries the UUID already checked on the reserving server.
        // The coordinator can also publish multi-space moves, using the full manifest.
        boolean spatial=after.spaces().size()>before.spaces().size();
        if (spatial && !peer) return null;
        if (before.state()!=BlockBoxManifest.State.ACTIVE || after.state()!=before.state()
                || before.geometryRevision()!=after.geometryRevision() || after.layoutRevision()<=before.layoutRevision())
            return null;
        var edits=before.bounds().cells().xor(after.bounds().cells()).union(before.aligned().xor(after.aligned()));
        boolean adding=after.bounds().cells().size()>before.bounds().cells().size();
        if (edits.isEmpty() || edits.size()>(spatial || adding ? ZoneCells.LIMIT : BoxWire.MAX_CELL_CHANGES)) return null;
        var data=edits.encode().getBytes(StandardCharsets.US_ASCII);
        if (spatial) {
            if (after.spaces().size()-before.spaces().size()!=edits.size()) return null;
            UUID space=null;
            for (long pos:edits.positions()) {
                var id=after.spaces().get(pos);
                if (id==null || before.claimed(pos) || space!=null && !space.equals(id)) return null;
                space=id;
            }
            return ByteBuffer.allocate(25+data.length).putLong(version).put((byte)2)
                .putLong(space.getMostSignificantBits()).putLong(space.getLeastSignificantBits()).put(data).array();
        }
        return ByteBuffer.allocate(9+data.length).putLong(version).put((byte)(adding ? 1 : 0)).put(data).array();
    }

    private BlockBoxManifest apply(ByteBuffer packet,long loan) throws IOException {
        int action=packet.get()&255;
        UUID space=action==2 ? new UUID(packet.getLong(),packet.getLong()) : null;
        byte[] encoded=new byte[packet.remaining()];
        packet.get(encoded);
        var cells=ZoneCells.decode(new String(encoded,StandardCharsets.US_ASCII));
        if (action>2 || cells.isEmpty() || cells.size()>(action==0 ? BoxWire.MAX_CELL_CHANGES : ZoneCells.LIMIT)
                || layout.state()!=BlockBoxManifest.State.ACTIVE)
            throw new IOException("无效的单格归属更改");
        if (!peer) {
            if (action!=0 && (placement==null || placement.layout!=loaded || placement.channel!=records.channel()
                    || !Objects.equals(space,placement.space)
                    || placement.loan!=loan || loan!=records.version(LOAN)))
                throw new IOException("单格放置授权已失效");
            for (long pos : cells.positions()) {
                boolean owns=layout.bounds().ownsBlock(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
                if (action!=0 ? owns || layout.claimed(pos) || !placement.cells.contains(pos) : !owns)
                    throw new IOException("单格写权与当前放置或释放操作不符");
            }
        }
        if (space!=null) {
            var targets=new LinkedHashMap<Long,UUID>();
            for (long pos:cells.positions()) targets.put(pos,space);
            return layout.placeInSpace(targets,true);
        }
        return action==1 ? layout.placed(cells) : layout.released(cells);
    }

    void patch(long previous,ByteBuffer packet) throws IOException {
        if (loaded!=previous || layout==null || packet.getLong()!=previous) return;
        if (peer && packet.get(packet.position())==3) {
            packet.get();
            if (packet.remaining()==0 || (packet.remaining()&7)!=0 || packet.remaining()>TerrainTurn.MAX*8)
                throw new IOException("无效生成列增量");
            var columns=new ArrayList<ChunkKey>(packet.remaining()/8);
            while (packet.hasRemaining()) columns.add(new ChunkKey(packet.getInt(),packet.getInt()));
            layout=layout.generate(columns);
            loaded=records.version(LAYOUT);
            terrain.granted(columns);
            return;
        }
        layout=apply(packet,0);
        loaded=records.version(LAYOUT);
    }

    byte[] edit(byte[] data) throws IOException {
        terrain.turn.seal();
        var packet=ByteBuffer.wrap(data);
        long loan=packet.getLong();
        if (packet.getLong()!=loaded) throw new IOException("客端单格操作的归属已变化");
        var next=apply(packet,loan);
        commit(layout,next,Arrays.copyOfRange(data,8,data.length));
        return new byte[0];
    }

    void replace(BlockBoxManifest expected,BlockBoxManifest next,BlockBoxManifest.Checked guard) throws IOException {
        byte[] change;
        synchronized (records) {
            terrain.turn.seal();
            if (!matches(expected)) throw new IOException("时区归属已经变化，请重新操作");
            guard.run();
            change=delta(loaded,expected,next);
            if (!peer) { commit(expected,next,change); return; }
            if (change==null) throw new IOException("客端只能提交单格写权变更");
            change=ByteBuffer.allocate(8+change.length).putLong(records.version(LOAN)).put(change).array();
        }
        try { records.ask(Op.LAYOUT,change); }
        catch (IOException missing) {
            // The publication precedes the reply. It is itself proof of the accepted revision.
            if (!matches(next)) throw missing;
        }
        synchronized (records) {
            if (loaded==records.version(LAYOUT)) canonical(next);
        }
    }

    private void commit(BlockBoxManifest before,BlockBoxManifest next,byte[] patch) throws IOException {
        if (save.pending() || save.saving() && next.state()!=BlockBoxManifest.State.DEGRADED)
            throw new IOException("原生保存批次尚未完成");
        if (before.state()==BlockBoxManifest.State.ACTIVE && next.layoutRevision()!=before.layoutRevision()) {
            var reserved = before.dropLayout();
            reserved.check(drops(false), next.bounds());
            reserved.check(drops(true), next.bounds());
        }
        if (before.state()==BlockBoxManifest.State.CREATING || before.state()==BlockBoxManifest.State.UNLOCKING) {
            for (var slot : List.of(TERRAIN,DROP_CHECK,PERMIT,RECEIPT,CLEARED,REFUSAL)) if (records.has(slot)) records.change(slot,null);
        }
        if ((next.state()==BlockBoxManifest.State.CREATING || next.state()==BlockBoxManifest.State.UNLOCKING)
            && records.has(REPORT)) records.change(REPORT,null);
        placement=null;
        layout=next;
        if (next.state()==BlockBoxManifest.State.DEGRADED || next.state()==BlockBoxManifest.State.ARCHIVED)
            terrainMode="main";
        if (records.has(EDIT)) records.change(EDIT,null);
        records.change(LAYOUT,null);
        loaded=records.version(LAYOUT);
        records.publish(patch);
    }

    long require(BlockBoxManifest m) throws IOException {
        synchronized (records) {
            if (!matches(m)) throw new IOException("本次写入的归属修订已失效");
            return loaded;
        }
    }

    /** Migration records are published before the write response. On a lost
     * reply, only the host's current slot on the same layout can confirm it. */
    void migration(BlockBoxManifest basis,MountRecords.Slot slot,long before,byte[] data) throws IOException {
        long revision=require(basis);
        try { records.replace(slot,before,revision,data); }
        catch (IOException missing) {
            if (!peer || Thread.currentThread().isInterrupted()) throw missing;
            MountRecords.Value current;
            try {
                if (records.version(slot)==before) records.subscribe();
                current=records.value(slot);
            } catch (IOException unavailable) {
                missing.addSuppressed(unavailable);
                throw new BoxMigration.Pending("原生搬迁步骤尚未确认 "+slot,missing);
            }
            if (revision!=require(basis) || current.version()<=before) throw missing;
            if (Arrays.equals(data,current.data())) return;
            if (slot==DROP_CHECK && data.length>PERMIT.limit && Arrays.equals(BoxMigration.token(data),current.data())) return;
            throw missing;
        }
    }

    boolean settled() throws IOException {
        if (records.has(HOST_DROPS) || records.has(PEER_DROPS) || records.has(LOAN)) return false;
        if (!records.has(PLAYER)) return true;
        var player=json(records.value(PLAYER).data()).getAsJsonObject("body");
        return ZoneProtocol.Phase.READY.name().equals(BoxJson.string(player.get("phase")))
            && !player.has("pendingState") && !player.getAsJsonObject("state").has("inventoryLoan");
    }

    void validate(MountRecords.Slot slot,byte[] old,byte[] value,boolean guest) throws IOException {
        if (slot==EDIT) {
            if (!guest || !RegionEdit.accepts(old,value)
                    || layout.state()!=BlockBoxManifest.State.ACTIVE || save.saving())
                throw new IOException("时区变更准备回执已失效");
            return;
        }
        if (slot==PLOTS) {
            if (guestPlots!=null && guestPlots!=guest) throw new IOException("移动空间索引写权不符");
            if (value!=null) for (var entry:json(value).entrySet()) {
                com.nobodiiiii.nexus.bridge.ChunkKey.parse(entry.getKey());
                BoxJson.uuid(entry.getValue());
            }
            // Initial binding can precede the first projection connection.
            plotOwner(guest);
            return;
        }
        if (slot==RULES && !guest) return;
        if (slot==REPORT) {
            var info=json(value);
            if (guest!=(layout.state()==BlockBoxManifest.State.CREATING)
                || !guest && layout.state()!=BlockBoxManifest.State.UNLOCKING || !records.has(TERRAIN)
                || !zone().equals(BoxJson.uuid(info.get("zone"))) || layout.scopeEpoch()!=BoxJson.number(info.get("scope"))
                || layout.geometryRevision()!=BoxJson.number(info.get("revision"))) throw new IOException("地形迁移报告与挂载不符");
            return;
        }
        if (slot==LOAN) { validateLoan(guest,old,value); return; }
        if (slot==PLAYER) {
            if (value==null) throw new IOException("不能删除玩家写权");
            var next=json(value);
            var body=next.getAsJsonObject("body");
            var prior=old==null ? null : json(old);
            if (BoxJson.number(next.get("scopeEpoch"))!=layout.scopeEpoch()
                || prior!=null && !next.get("player").equals(prior.get("player"))) throw new IOException("玩家身份不匹配");
            var before=prior==null ? null : prior.getAsJsonObject("body");
            if (guest || save.pending() || records.has(LOAN)) {
                if (!guest && old==null && save.pending() && !records.has(LOAN)) throw new PlayerSavePending();
                if (old==null) throw new IOException("玩家尚未登记");
                boolean checkpoint=body.get("playerEpoch").equals(before.get("playerEpoch"))
                    && body.get("ownerScope").equals(before.get("ownerScope")) && body.get("phase").equals(before.get("phase"));
                if (!checkpoint && records.has(LOAN)) throw new IOException("背包尚未结清，不能变更玩家写权");
                if (guest && (!checkpoint || !ZoneProtocol.scope(zone()).equals(body.get("ownerScope").getAsString())))
                    throw new IOException("客端没有当前玩家写权");
                if (save.pending() && !checkpoint && ZoneProtocol.Phase.READY.name().equals(before.get("phase").getAsString()))
                    throw new PlayerSavePending();
            }
            // A checkpoint does not transfer the generation turn. Closing
            // the gate here would invalidate the checkpoint's own layout.
            if (!guest && "player".equals(terrainMode)
                    && (before==null || !body.get("ownerScope").equals(before.get("ownerScope"))))
                terrain.turn.seal();
            return;
        }
        if (slot==HOST_DROPS || slot==PEER_DROPS) {
            validateDrops(slot==PEER_DROPS,guest,old,value);
            return;
        }
        boolean returning=layout.state()==BlockBoxManifest.State.UNLOCKING;
        boolean source=guest==returning;
        if (!returning && layout.state()!=BlockBoxManifest.State.CREATING || old!=null && slot!=DROP_CHECK || value==null || save.saving())
            throw new IOException("原生搬迁阶段已经变化");
        boolean allowed=switch (slot) {
            case TERRAIN -> source && !records.has(REFUSAL);
            case DROP_CHECK -> !records.has(PERMIT) && !records.has(REFUSAL) &&
                (old==null ? source && !records.has(TERRAIN) && value.length==0
                    : old.length==0 ? !source && records.has(TERRAIN) && value.length>PERMIT.limit
                    : source && old.length>PERMIT.limit && Arrays.equals(value,BoxMigration.token(old)));
            case PERMIT -> !source && online() && records.has(TERRAIN) && !records.has(REFUSAL) && value.length==PERMIT.limit
                && (!records.has(DROP_CHECK) || Arrays.equals(value,records.value(DROP_CHECK).data()));
            case RECEIPT -> !source && records.has(PERMIT);
            case CLEARED -> source && returning && records.has(RECEIPT);
            case REFUSAL -> !records.has(PERMIT);
            default -> false;
        };
        if (!allowed) throw new IOException("原生搬迁请求与角色或顺序不符");
    }

    JsonObject plots() throws IOException {
        var data=records.value(PLOTS).data();
        return data==null ? new JsonObject() : json(data);
    }
    JsonObject metadata(MountRecords.Slot slot) throws IOException {
        var data=records.value(slot).data();
        return data==null ? null : json(data);
    }
    void metadata(MountRecords.Slot slot,JsonObject data) throws IOException {
        records.replace(slot,records.version(slot),records.version(LAYOUT),data.toString().getBytes(StandardCharsets.UTF_8));
    }
    void plots(JsonObject value) throws IOException {
        records.replace(PLOTS,records.version(PLOTS),records.version(LAYOUT),
            value.size()==0 ? null : value.toString().getBytes(StandardCharsets.UTF_8));
    }

    public record Loan(long version,long layout,JsonObject state) {}
    /** The save cut won admission. No loan record was published. */
    public static final class LoanSaving extends IOException {
        LoanSaving() { super("正在保存，未开始背包交接"); }
    }
    private record LoanStart(long version,JsonObject requested,boolean offer) {}
    private LoanStart unconfirmedStart;

    public Loan loan() throws IOException {
        long revision=records.version(LAYOUT);
        var current=records.value(LOAN);
        return new Loan(current.version(),revision,current.data()==null ? null : json(current.data()));
    }
    public void loan(Loan before,JsonObject after) throws IOException {
        boolean starting=peer && after!=null && (before.state()==null
            || Phase.OFFERED.name().equals(BoxJson.string(before.state().get("phase")))
            && !Phase.RETURNED.name().equals(BoxJson.string(after.get("phase"))));
        if (starting && unconfirmedStart!=null) throw new IOException("等待前次背包交接确认");
        try {
            records.replace(LOAN,before.version(),before.layout(),after==null ? null : after.toString().getBytes(StandardCharsets.UTF_8));
        } catch (LoanSaving refused) {
            throw refused;
        } catch (IOException missing) {
            // Neither side touches the inventory until its initial write returns.
            // An inventory checkpoint, return or settlement already has a live caller.
            if (starting) unconfirmedStart=new LoanStart(before.version(),after.deepCopy(),before.state()==null);
            throw missing;
        }
    }

    /** Server thread only. The request and the subsequent directory read share
     * the same ordered channel. After reconnect the subscription is fresh too. */
    void settleUnstartedLoan() throws IOException {
        var start=unconfirmedStart;
        if (start==null) return;
        if (records.version(LOAN)==start.version) records.subscribe();
        var current=loan();
        if (current.version()!=start.version && current.state()!=null
                && start.requested.get("id").equals(current.state().get("id"))) {
            var returned=start.requested.deepCopy();
            returned.addProperty("phase",Phase.RETURNED.name());
            if (start.requested.equals(current.state())) {
                loan(current,returned);
                if (start.offer) current=loan();
            } else if (!Phase.RETURNED.name().equals(BoxJson.string(current.state().get("phase")))) {
                throw new IOException("未开始的背包交接状态不符");
            }
            if (start.offer) {
                if (!returned.equals(current.state())) throw new IOException("未发出的背包已变化");
                loan(current,null);
            }
        }
        unconfirmedStart=null;
    }
    private void validateLoan(boolean guest,byte[] old,byte[] value) throws IOException {
        var before=old==null ? null : json(old);
        var after=value==null ? null : json(value);
        var entry=before==null ? after : before;
        if (entry==null || !records.has(PLAYER)) throw new IOException("背包未绑定原生玩家");
        var player=json(records.value(PLAYER).data());
        var body=player.getAsJsonObject("body");
        boolean source=guest==ZoneProtocol.scope(zone()).equals(body.get("ownerScope").getAsString());
        if (!entry.get("player").equals(player.get("player"))
            || BoxJson.number(entry.get("epoch"))!=BoxJson.number(body.get("playerEpoch"))
            || before!=null && after!=null && (!before.get("id").equals(after.get("id"))
                || !before.get("player").equals(after.get("player")) || !before.get("epoch").equals(after.get("epoch"))))
            throw new IOException("背包交接身份或玩家代次无效");
        String from=before==null ? "" : BoxJson.string(before.get("phase"));
        String to=after==null ? "" : BoxJson.string(after.get("phase"));
        boolean allowed = from.isEmpty()
            ? source && layout.state()==BlockBoxManifest.State.ACTIVE && Phase.OFFERED.name().equals(to)
                && ZoneProtocol.Phase.READY.name().equals(body.get("phase").getAsString())
            : Phase.permits(from, after == null ? null : to, source);
        if (!allowed) throw new IOException("背包交接阶段与原生写权不符 "+from+" -> "+to
            +", source="+source+", saving="+save.saving()+", layout="+layout.state()+", player="+body.get("phase"));
        // Serialized with LiveSave.advance on the records monitor, including remote offers.
        if (from.isEmpty() && save.saving()) throw new LoanSaving();
    }

    public boolean dropsPending(boolean guest) { return records.has(guest ? PEER_DROPS : HOST_DROPS); }
    public long dropVersion(boolean guest) { return records.version(guest ? PEER_DROPS : HOST_DROPS); }
    /** Only the sender that has not touched its native stacks may cancel the
     * initial reservation. A late reply must never clear another transaction. */
    public void cancelDropReservation(boolean guest,BlockBoxManifest basis,long version,UUID tx) throws IOException {
        if (peer && dropVersion(guest)==version) records.subscribe();
        var slot=guest ? PEER_DROPS : HOST_DROPS;
        var current=records.value(slot);
        if (current.data()==null) return;
        var job=json(current.data());
        if (!tx.equals(BoxJson.uuid(job.get("tx"))) || !"DEBIT".equals(BoxJson.string(job.get("state"))))
            throw new IOException("掉落物预留批次或阶段不符");
        records.replace(slot,current.version(),require(basis),null);
    }
    public JsonObject drops(boolean guest) throws IOException {
        var data=records.value(guest ? PEER_DROPS : HOST_DROPS).data();
        return data==null ? null : json(data);
    }
    public void changeDrops(boolean guest,BlockBoxManifest basis,UUID tx,byte[] data) throws IOException {
        var slot=guest ? PEER_DROPS : HOST_DROPS;
        long revision=require(basis);
        var old=records.value(slot);
        if (tx==null ? old.data()!=null : old.data()==null || !tx.equals(BoxJson.uuid(json(old.data()).get("tx"))))
            throw new IOException("掉落物交接批次已变化");
        records.replace(slot,old.version(),revision,data);
    }

    private void validateDrops(boolean sender,boolean guest,byte[] old,byte[] value) throws IOException {
        var prior=old==null ? null : json(old);
        var next=value==null ? null : json(value);
        String from=prior==null ? "" : BoxJson.string(prior.get("state"));
        String to=next==null ? "" : BoxJson.string(next.get("state"));
        boolean owner=sender==guest;
        boolean allowed=switch (from) {
            case "" -> owner && to.equals("DEBIT") && !save.saving();
            case "DEBIT" -> owner && (next==null || to.equals("READY"));
            case "READY" -> !owner && (next==null || to.equals("RETURN"));
            case "RETURN" -> owner && next==null;
            default -> false;
        };
        if (!allowed || next!=null && (!zone().equals(BoxJson.uuid(next.get("zone")))
            || next.get("guest").getAsBoolean()!=sender || BoxJson.number(next.get("epoch"))!=layout.scopeEpoch()
            || prior!=null && !next.get("tx").equals(prior.get("tx")))) throw new IOException("掉落物批次或接收方已失效");
    }

    /** Local durable metadata follows the native world save, including inherited biomes and column homes. */
    synchronized void stage(Path file,byte[] data) throws IOException {
        if (!AtomicFiles.inside(file,key.root)) throw new IOException("挂载数据超出存档目录");
        local.put(file,data);
    }
    synchronized byte[] local(Path file) throws IOException {
        if (local.containsKey(file)) return local.get(file);
        return Files.exists(file) ? Files.readAllBytes(file) : null;
    }
    void flushLocal() throws IOException {
        Map<Path,byte[]> pending;
        synchronized (this) { pending=new LinkedHashMap<>(local); }
        for (var entry : pending.entrySet()) {
            if (entry.getValue()==null) Files.deleteIfExists(entry.getKey());
            else AtomicFiles.atomicBytes(entry.getKey(),entry.getValue());
            synchronized (this) { local.remove(entry.getKey(),entry.getValue()); }
        }
    }
    void persist() throws IOException {
        if (peer) throw new IOException("只有主端可提交原生挂载");
        var next=layout;
        var player=records.value(PLAYER);
        var plots=records.value(PLOTS);
        if (plots.version()!=savedPlots) {
            var file=next.directory(key.root).resolve("plots.json");
            if (plots.data()==null) Files.deleteIfExists(file);
            else AtomicFiles.atomicBytes(file,plots.data());
            savedPlots=plots.version();
        }
        if (player.version()!=savedPlayer) {
            AtomicFiles.atomicBytes(next.directory(key.root).resolve("player-state.json"),player.data());
            savedPlayer=player.version();
        }
        if (next!=persisted) {
            next.write(key.root,persisted);
            persisted=next;
        }
    }
}
