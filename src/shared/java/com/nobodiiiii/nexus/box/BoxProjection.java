package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.util.*;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

/** One ordered stream per native world. Both Forge generations use the same admission, ownership and receipt checks. */
public final class BoxProjection implements AutoCloseable {
    public interface Host extends BoxLifecycle.Mount, WorldResources.Host {
        @Override BlockBoxManifest manifest();
        ProxySections sections();
        ProxySections.Access access();
        BiomeGrid.Access biomes();
        void rebuild();
        void relayout(BoxExchange exchange);
        boolean resident(boolean allowNew);
        boolean waitingForReceipt();
        void tickCells();
        default boolean dispatchNeighbors(List<NeighborUpdates.Update> updates) {
            throw new IllegalStateException("Native neighbour callbacks are not bound");
        }
        default ZoneBoxLink projectionLink() { return null; }
        default boolean checkpointIdle() { return true; }
        default void drainForSave() {}
        default boolean spatialHost() { return false; }
        default Map<ChunkKey,UUID> spaceColumns() { return Map.of(); }
        // The first native load can precede placement. On a cold mount the
        // saved bindings are available before the spatial host reconnects.
        default boolean storageColumn(LiveMount memory,int cx,int cz) {
            return !spatialHost() && (memory!=null && memory.terrain.remoteStorage(cx,cz)
                || SpaceColumns.at(spaceColumns(),cx<<4,cz<<4)!=null
                || manifest().bounds().storageSpace(cx,cz)!=null);
        }
        @Override default ResourceScope portScope() {
            return SpaceColumns.ports(manifest(),spaceColumns(),special()==spatialHost());
        }
        void dormant(boolean value);
    }

    private final Host host;
    public final NeighborUpdates neighbors;
    // Only a reconnect of the same guest to the same live coordinator can
    // resume this sequence. Retain wire values, never a native world or player.
    private record Parked(String session, UUID zone, long epoch, long geometry, NeighborUpdates updates) {}
    private static final java.util.concurrent.atomic.AtomicReference<Parked> parked =
        new java.util.concurrent.atomic.AtomicReference<>();
    private final String guestSession;
    private boolean awaitingResume;

    @FunctionalInterface public interface NativeWrite<E extends Exception> { void run() throws E; }
    private Thread writer;
    private long position;
    private Object placement;

    /** Only the native server thread may replace this particular proxy. Nested updates restore the outer guard. */
    public <E extends Exception> void write(long at, NativeWrite<E> update) throws E {
        write(at,null,update);
    }

    /** An imported palette entry already existed in the world. Only its own chunk
     * placement callback would replay placement against a partly installed region. */
    public <E extends Exception> void write(long at, Object importedReceiver, NativeWrite<E> update) throws E {
        host.requireThread();
        Thread previousWriter = writer;
        long previous = position;
        Object previousPlacement = placement;
        writer = Thread.currentThread();
        position = at;
        placement = importedReceiver;
        try { update.run(); }
        finally {
            placement = previousPlacement;
            position = previous;
            writer = previousWriter;
        }
    }

    public boolean consumeImport(Object receiver, int x, int y, int z) {
        if (placement == null || placement != receiver || !writing(x,y,z)) return false;
        placement = null;
        return true;
    }

    public boolean writing() { return writer == Thread.currentThread(); }
    public boolean writing(int x, int y, int z) {
        return writing() && ZoneCells.x(position) == x && ZoneCells.y(position) == y && ZoneCells.z(position) == z;
    }

    private volatile ZoneBoxLink stream;
    private volatile BoxExchange exchange;
    private volatile boolean ready, admitted;
    private WorldResources resources;
    private final Set<ChunkKey> sampled = new HashSet<>();
    private final Set<ChunkKey> pending = new LinkedHashSet<>();
    private final Map<ChunkKey,BiomeGrid> incoming = new HashMap<>();

    private NativeSaveBarrier barrier;
    private boolean saveAfterMigration;
    private String saveIssue;
    private boolean migrationPrepared;
    private String migrationIssue, migrationWait;

    /** Both native adapters poll at their existing mount boundary. Only an explicit
     * pending condition is progress. An unknown outcome must never become a refusal. */
    public void advanceMigration() {
        migrationIssue=migrationWait=null;
        if (!BoxMigration.changing(host) || LiveMount.find(host.mainWorld(),host.manifest().zoneId())==null) return;
        try {
            migrationPrepared=BoxMigration.advance(host,migrationPrepared);
        } catch (BoxMigration.Pending pending) {
            migrationWait=pending.getMessage();
        } catch (IOException | RuntimeException failed) {
            String detail=failed.getMessage();
            migrationIssue=detail==null || detail.isEmpty() ? failed.toString() : detail;
            if (!BoxMigration.changing(host))
                NexusLog.ERROR.log("时区归属已变更，迁移收尾失败 "+host.manifest().zoneId(),failed);
        }
    }

    public String failure() {
        if (migrationIssue!=null) return migrationIssue;
        return neighbors.failure();
    }
    public String progress() { return migrationWait!=null ? migrationWait : saveIssue(); }
    public String saveIssue() {
        if (!neighbors.idle()) return "邻居更新"+(stream==null || !stream.open() ? "通道离线 " : " ")+neighbors.issue();
        var waiting=barrier==null ? null : barrier.issue();
        var operation=resources==null ? null : resources.pendingOperation();
        if (waiting==null) return saving() ? saveIssue : null;
        return waiting+(operation==null ? "" : " 操作 "+operation)+(saveIssue==null ? "" : " "+saveIssue);
    }
    public boolean saving() { return barrier != null && barrier.saving(); }

    private boolean attachedForSave() {
        var link = stream;
        return admitted && link != null && link.open() && host.manifest().state() == BlockBoxManifest.State.ACTIVE;
    }

    private LiveMount control() {
        return memory!=null ? memory : LiveMount.find(host.mainWorld(),host.manifest().zoneId());
    }

    // The control link exists before the projection handshake. A regional edit
    // also resets the projection while retaining the same native save owners.
    private void bindBarrier() throws IOException {
        if (barrier!=null) return;
        int peer=WorldOwners.peerSlot(host.mainWorld(),host.manifest());
        memory=control();
        if (memory!=null && !host.special()) memory.plotOwner(!host.spatialHost());
        if (memory!=null && resources!=null) resources.watch(memory);
        barrier=new NativeSaveBarrier(host,host.special() ? peer : 0,1 | (1 << peer));
    }

    public void worldSaved() throws IOException {
        host.requireThread();
        var mount=control();
        if (mount!=null && BoxMigration.changing(host)) {
            if (BoxMigration.installing(host)) saveAfterMigration=true;
            return;
        }
        if (host.manifest().state()!=BlockBoxManifest.State.ACTIVE) {
            if (mount!=null) mount.nativeSave();
        } else if (!saving()) {
            if (mount!=null && mount.online() && mount.matches(host.manifest())) {
                bindBarrier();
                barrier.request(false);
            } else if (barrier!=null && attachedForSave()) barrier.request(false);
            else return;
        }
        saveAfterMigration=false;
    }

    /** Service the other server's closing cut even when vanilla skips world ticks.
     * An ordinary pause must neither cancel a loan nor start a second save. */
    public void checkpoint() throws IOException {
        host.requireThread();
        var mount=control();
        if (mount!=null && mount.closingSavePending() && !mount.save.writing()) {
            advanceClosing(host::drainForSave);
            return;
        }
        var link=stream;
        if (mount!=null && mount.save.preparing() && saving() && link!=null && link.open() && exchange!=null) {
            try { pausedReceipts(link); }
            catch (IOException | RuntimeException failed) {
                disconnectProjection(link);
                throw failed;
            }
        }
        advanceSave();
    }

    // Normal pause skips projection ticks. Drain ordered acknowledgements and
    // layout markers, without applying pages, dispatching callbacks or opening
    // resource transfers. A message requiring a native operation stays first.
    private void pausedReceipts(ZoneBoxLink link) throws IOException {
        if (neighbors.idle() && exchange.layoutCurrent()) return;
        for (int i=0;i<12;i++) {
            var packet=link.peek();
            if (packet==null) break;
            var message=BoxWire.decode(host.manifest(),packet);
            if (message!=null && !(message instanceof BoxWire.CellDelta || message instanceof BoxWire.State
                    || message instanceof BoxWire.Delta || message instanceof NeighborUpdates.Packet)) break;
            if (link.poll()==null) return;
            if (message!=null) exchange.receive(message,System.nanoTime(),this::receive);
        }
        if (exchange.advertiseLayout() && exchange.layoutCurrent()) neighbors.acknowledge(this::send);
    }

    private void advanceSave() throws IOException {
        if (BoxMigration.changing(host)) BoxMigration.finishGranted(host,false);
        if (saveAfterMigration && !BoxMigration.changing(host)) worldSaved();
        if (barrier==null) {
            var mount=control();
            if (mount==null || !mount.save.pending()) return;
            bindBarrier();
        }
        if (memory!=null) memory.settleUnstartedLoan();
        if (!barrier.pollDue(System.nanoTime()) || host.manifest().state() != BlockBoxManifest.State.ACTIVE)
            return;
        awaitingResume=true;
        // Outstanding operation confirmations use the mount, independently
        // of the projection. A closed projection cannot carry new transfers.
        if (stream==null && resources!=null) resources.settle();
        boolean current=memory!=null && memory.matches(host.manifest());
        if (current && !live() && memory.dropsPending(!host.special()))
            host.receiveDrops(host.manifest().bounds(),host.manifest().layoutRevision());
        String wait=null;
        if (host.waitingForReceipt()) wait="CELL_RECEIPT";
        else if (!idle()) wait=neighbors.idle() ? "RESOURCES" : "NEIGHBORS";
        else if (!host.checkpointIdle()) wait="LOCAL_CHECKPOINT";
        else if (!(exchange!=null ? exchange.layoutCurrent() : current)) wait="LAYOUT";
        if (wait!=null && memory!=null && memory.save.preparing()) Count.WORLD_SAVE_WAIT.event(wait,wait);
        barrier.step(wait==null);
        saveIssue = null;
    }

    public void stopping(Runnable settle) throws IOException {
        host.requireThread();
        long start=System.nanoTime();
        long until = start + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        var mount=control();
        if (mount!=null && !host.waitingForReceipt()) {
            if (!mount.matches(host.manifest())) BoxMigration.refresh(host);
            while (BoxMigration.finishGranted(host,true)) {
                if (!mount.online() || System.nanoTime()>=until)
                    throw new IOException("退出时已许可的原生迁移尚未完成 "+host.manifest().zoneId());
                pauseSave();
            }
        }
        boolean online=mount!=null && mount.online() && host.manifest().state()==BlockBoxManifest.State.ACTIVE;
        if (online) bindBarrier();
        if (barrier == null || !online && !attachedForSave() && !barrier.pending()) {
            worldSaved();
            return;
        }
        barrier.request(true);
        boolean reported=false;
        while (barrier.pending()) {
            if ((memory==null ? stream==null || !stream.open() : !memory.online()) || System.nanoTime() >= until) {
                // A peer may close the transport immediately after publishing the final receipt.
                barrier.step(false);
                if (barrier.pending()) throw new IOException("原生世界未收到完整的退出保存回执 "+saveIssue());
                return;
            }
            advanceClosing(settle);
            if (!reported && barrier.pending() && System.nanoTime()-start>=1_000_000_000L) {
                reported=true;
                NexusLog.WARNING.log("退出保存仍在等待 "+host.instance()+" "+saveIssue());
            }
            if (barrier.pending()) pauseSave();
        }
        TerrainMetrics.finish("saveClose",start);
    }

    // One pass on the owning server thread. Only the server actually stopping
    // waits in a loop. Its peer keeps processing native control and pause ticks.
    private void advanceClosing(Runnable settle) throws IOException {
        settle.run();
        var link=stream;
        if (!neighbors.idle() && (link==null || !link.open())) link=host.projectionLink();
        if (link!=null) tickProjection(link);
        advanceSave();
    }

    private static void pauseSave() throws IOException {
        java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        if (Thread.interrupted()) {
            Thread.currentThread().interrupt();
            throw new IOException("原生退出保存被中断");
        }
    }

    public BoxProjection(Host host) {
        this.host = host;
        var lease=AutoRuntime.remote();
        guestSession=lease!=null && host.special() ? lease.session() : null;
        var previous=guestSession==null ? null : parked.get();
        if (previous!=null && previous.session.equals(guestSession)) {
            var manifest=host.manifest();
            if (previous.zone.equals(manifest.zoneId()) && previous.epoch==manifest.scopeEpoch()
                    && previous.geometry==manifest.geometryRevision()) {
                neighbors=previous.updates;
                return;
            }
        }
        neighbors=new NeighborUpdates();
    }

    public void enable(Function<Endpoint, BlockBoxCapabilityBridge.Port> factory, Executor io, boolean automatic) {
        host.requireThread();
        if (resources != null) throw new IllegalStateException("方块盒转运端点已绑定");
        resources = new WorldResources(host,this::resourceDenial,this::canSettle,
            factory,io,host.manifest().ledgerPath(host.mainWorld()),automatic);
        if (stream != null) resources.connect(this::send);
    }

    public boolean enabled() { return resources != null; }
    private Count resourceDenial() {
        if (!live()) return Count.BLOCK_SESSION_OFFLINE;
        if (saving()) return Count.BLOCK_SESSION_SAVING;
        return exchange.layoutCurrent() ? null : Count.BLOCK_SESSION_LAYOUT;
    }
    public WorldResources resources() { return resources; }
    public boolean ready() {
        var channel = stream;
        return ready && channel != null && channel.open();
    }

    public void admit(boolean allowed) {
        host.requireThread();
        admitted = allowed;
        WorldAccess.zoneBoundaryBlocked(!live());
    }

    public boolean live() {
        var peer = exchange;
        return admitted && ready() && host.manifest().state() == BlockBoxManifest.State.ACTIVE
            && (memory==null || memory.online()) && peer != null && peer.peerActive();
    }

    public boolean canSettle() {
        var state = host.manifest().state();
        var channel = stream;
        var peer = exchange;
        return (state == BlockBoxManifest.State.ACTIVE || state == BlockBoxManifest.State.DEGRADED)
            && channel != null && channel.open() && peer != null && peer.negotiated(System.nanoTime());
    }

    public boolean peerRetains(long position) {
        var peer = exchange;
        return peer != null && peer.peerRetains(position);
    }

    boolean canClaim(long pos) {
        var current=host.manifest();
        return live() && !saving() && memory!=null && !memory.saving() && exchange.canEditCell()
            && current.change()==null && !current.claimed(pos) && !peerRetains(pos);
    }

    void requireRelayout(BlockBoxManifest next) throws IOException {
        if (exchange==null || !exchange.canRelayout(next)) throw new IOException("Missing block handoff baseline");
    }

    /** The main mount publishes once. Both server threads remain in the same direction window
     * until the peer has installed that exact manifest and acknowledged its projection mask. */
    void publishCell(BlockBoxManifest before,long pos) throws IOException {
        publishCell(before,pos,before.single(pos,true));
    }

    void publishCell(BlockBoxManifest before,long pos,BlockBoxManifest next) throws IOException {
        if (host.special() || host.manifest()!=before || !canClaim(pos))
            throw new IOException("Stale block handoff");
        requireRelayout(next);
        memory.replace(before,next,()->{
            if (host.manifest()!=before || saving()) throw new IOException("Block handoff interrupted");
        });
        applyCell(next);
    }

    private void applyCell(BlockBoxManifest next) throws IOException {
        host.refresh(next);
        announceCells(next);
    }

    void announceCells(BlockBoxManifest next) throws IOException {
        if (exchange==null || host.manifest()!=next || !exchange.advertiseLayout())
            throw new IOException("Cannot announce block ownership");
    }

    void adoptCell(BlockBoxManifest before,long pos) throws IOException {
        adoptCell(before,before.single(pos,true));
    }

    void adoptCell(BlockBoxManifest before,BlockBoxManifest expected) throws IOException {
        if (!host.special()) throw new IOException("Unexpected cell recipient");
        acceptLayout(before,expected);
    }

    void acceptLayout(BlockBoxManifest before,BlockBoxManifest expected) throws IOException {
        receiveLayout(before,expected);
        awaitLayout();
    }

    // A moving batch can retire its sources after the destination handoff.
    // Both ordered markers are confirmed at the final barrier.
    void receiveLayout(BlockBoxManifest before,BlockBoxManifest expected) throws IOException {
        if (memory==null || host.manifest()!=before) throw new IOException("Stale cell receipt");
        long start=System.nanoTime();
        try { installLayout(before,expected,start+1_500_000_000L); }
        finally { TerrainMetrics.finish("cellLayout",start); }
    }

    private void installLayout(BlockBoxManifest before,BlockBoxManifest expected,long until) throws IOException {
        for (;;) {
            var next=memory.read(before);
            if (next.layoutRevision()>before.layoutRevision()) {
                // The mounting channel may have delivered a later generation-only append.
                // Its exact revision distance and the original cell receipt must both match.
                var start=expected.bounds().generated();
                var end=next.bounds().generated();
                int added=end.size()-start.size();
                if (added<0 || next.layoutRevision()-expected.layoutRevision()!=2L*added
                        || start!=end && start.xor(end).size()!=added || next.geometryRevision()!=before.geometryRevision()
                        || next.state()!=before.state() || !next.bounds().cells().equals(expected.bounds().cells())
                        || !next.aligned().equals(expected.aligned()) || !next.spaces().equals(expected.spaces()))
                    throw new IOException("Unexpected cell revision");
                applyCell(next);
                return;
            }
            if (!memory.online() || System.nanoTime()>=until) throw new IOException("Missing cell receipt");
            memory.awaitLayout(before.layoutRevision(),until);
        }
    }

    private boolean receiveNext(long now) throws IOException {
        return receiveNext(now,stream.poll());
    }

    private boolean receiveNext(long now,byte[] packet) throws IOException {
        if (packet==null) return false;
        var message=BoxWire.decode(host.manifest(),packet);
        if (message!=null) exchange.receive(message,now,this::receive);
        return true;
    }

    void awaitLayout() throws IOException {
        long start=System.nanoTime();
        try {
            while (!exchange.layoutCurrent()) {
                long now=System.nanoTime();
                if (!stream.open() || now-start>=150_000_000L) throw new IOException("Unconfirmed block projection");
                var packet=stream.poll(150_000_000L-(now-start));
                receiveNext(System.nanoTime(),packet);
            }
        } finally { TerrainMetrics.finish("cellProjection",start); }
    }

    public boolean idle() {
        return neighbors.idle() && (resources == null ? host.special() || !Files.exists(host.manifest().ledgerPath(host.mainWorld())) : resources.idle());
    }

    public CompletableFuture<Entry> submit(Transfer transfer) {
        host.requireThread();
        if (resources == null) return CompletableFuture.failedFuture(new IllegalStateException("主端转运账本未就绪"));
        return resources.submit(transfer);
    }

    public void changed(long at) { if (resources != null) resources.changed(at); }
    public BoxWire.Stock stock(long pos, Kind kind, int face) {
        return resources == null ? null : resources.stock(pos,kind,face);
    }
    public void pull(long pos, int face, Resource sample) {
        if (resources != null) resources.pull(pos,face,sample);
    }

    public static boolean accepts(BlockBoxManifest old, BlockBoxManifest next) {
        if (old == next) return false;
        if (!old.zoneId().equals(next.zoneId()) || old.scopeEpoch() != next.scopeEpoch()
            || !old.mainInstanceId().equals(next.mainInstanceId()) || !old.targetInstanceId().equals(next.targetInstanceId())
            || !old.targetVersion().equals(next.targetVersion())) throw new IllegalArgumentException("方块盒挂载代次已变化");
        if (next.layoutRevision() < old.layoutRevision()) return false;
        if (next.layoutRevision() == old.layoutRevision() && (!old.bounds().writeGeometry().equals(next.bounds().writeGeometry())
                || !old.spaces().equals(next.spaces())))
            throw new IllegalArgumentException("同一代次的时区范围不符");
        return next.layoutRevision() != old.layoutRevision() || next.state() != old.state();
    }

    /** Called after the native store has published its immutable new manifest. */
    public void geometry(BlockBoxManifest previous) {
        migrationPrepared=false;
        migrationIssue=migrationWait=null;
        var next = host.manifest();
        if (previous.layoutRevision() != next.layoutRevision()) {
            boolean regional = next.geometryRevision() != previous.geometryRevision();
            if (regional) neighbors.newGeometry();
            boolean patch = !regional && previous.state() == BlockBoxManifest.State.ACTIVE && live()
                && exchange.canRelayout(next) && (previous.bounds().manual() == next.bounds().manual()
                || previous.bounds().manual().writeGeometry().equals(next.bounds().manual().writeGeometry()));
            if (patch) {
                host.relayout(exchange);
                // tickCells can commit after this tick's projection pass. Advertise
                // the committed mask now. A full queue leaves the marker pending
                // for exchange.tick; only the matching peer marker opens the gate.
                exchange.advertiseLayout();
                // A new Y at an existing X/Z can change the best sample for a 2D guest.
                if (!sampled.isEmpty()) for (var edit : previous.bounds().cells().changesTo(next.bounds().cells())) {
                    long p = edit.position();
                    sampled.remove(new ChunkKey(ZoneCells.x(p) >> 4, ZoneCells.z(p) >> 4));
                    if (sampled.isEmpty()) break;
                }
                planBiomes();
            }
            else {
                if (!regional) invalidate();
                reset();
                host.rebuild();
            }
            if (resources != null) resources.geometry(regional);
        }
        if (next.state() != BlockBoxManifest.State.ACTIVE) {
            ready = false;
            if (!host.special()) admitted = false;
            if (next.change() == null) host.dormant(true);
        }
    }

    /** A replacement native chunk invalidates even an acknowledged digest. */
    public void invalidate() {
        var channel = stream;
        if (channel != null) channel.close();
    }

    private void disconnectProjection(ZoneBoxLink link) {
        link.close();
        reset();
        host.dormant(true);
    }

    private void reset() {
        ready = false;
        neighbors.disconnected();
        sampled.clear();
        pending.clear();
        incoming.clear();
        exchange = null;
        stream = null;
        if (resources != null) resources.connect(null);
    }

    private boolean send(BoxWire.Message message) {
        var link = stream;
        return link != null && link.send(BoxWire.encode(host.manifest(), message));
    }

    private LiveMount memory;
    private void connect(ZoneBoxLink link) throws IOException {
        var manifest = host.manifest();
        if (!ZoneProtocol.scope(manifest.zoneId()).equals(link.scope())) throw new IOException("方块盒投影通道与当前存档不符");
        bindBarrier();
        barrier.connected();
        stream = link;
        exchange = new BoxExchange(host.sections(), host.access(), this::send, manifest);
        planBiomes();
        if (resources != null) resources.connect(this::send);
        // Construction or native loading may fail before registration. Keep
        // the parked sequence available until the replacement actually binds.
        if (guestSession!=null) parked.set(null);
    }

    private void planBiomes() {
        var columns = host.manifest().bounds().spatial().projectionColumns();
        sampled.retainAll(columns);
        pending.clear();
        pending.addAll(columns);
        var generated=host.manifest().bounds().generated();
        if (!generated.isEmpty()) pending.removeIf(k->generated.contains(k.x,k.z));
        pending.removeAll(sampled);
        incoming.keySet().retainAll(pending);
    }

    // The login baseline also repairs pre-inheritance saves. A sparse edit only adds new columns.
    private void tickBiomes() throws IOException {
        if (pending.isEmpty() || !exchange.layoutCurrent() || !host.nativeReady()) return;
        long deadline = System.nanoTime() + 2_000_000L;
        for (int n = 0; n < 4 && !pending.isEmpty(); n++) {
            ChunkKey key;
            if (host.special()) {
                if (incoming.isEmpty()) break;
                key = incoming.keySet().iterator().next();
                BoxBiomes.inherit(host, incoming.remove(key), null);
            } else {
                key = pending.iterator().next();
                if (!send(host.biomes().read(key))) break;
            }
            sampled.add(key);
            pending.remove(key);
            if (System.nanoTime() >= deadline) break;
        }
    }

    private void receive(BoxWire.Message message) {
        if (message instanceof NeighborUpdates.Packet packet) {
            neighbors.receive(packet);
            return;
        }
        if (message instanceof BiomeGrid grid) {
            if (!host.special()) throw new IllegalArgumentException("Unexpected guest biome projection");
            if (pending.contains(grid.key())) incoming.put(grid.key(), grid);
            return;
        }
        if (resources != null) resources.receive(message);
    }

    public void tick(ZoneBoxLink link) {
        host.requireThread();
        if (memory!=null) memory.terrain.service();
        if (memory!=null && memory.closingSavePending() && (!idle() || !host.checkpointIdle())) host.drainForSave();
        if (host.special() && memory!=null && memory.records.has(MountRecords.Slot.EDIT)
                && link==stream && live() && !saving()) {
            try { RegionEdit.join(memory,host); }
            catch (IOException failure) { throw new IllegalStateException("客端未能确认时区变更",failure); }
        }
        tickProjection(link);
    }

    private void tickProjection(ZoneBoxLink link) {
        tickProjection(link,false);
    }

    /** Keep normal receipt and native neighbour dispatch running, without
     * starting another automation pass or a new single-cell retirement. */
    public String drainForEdit() throws IOException {
        host.requireThread();
        if (!live() || saving()) throw new IOException("变更时区需要在线且未在保存的原生挂载");
        tickProjection(stream,true);
        if (!live() || saving()) throw new IOException("结清期间时区投影已变化");
        if (host.waitingForReceipt() || !exchange.layoutCurrent()) return "等待方块归属回执";
        if (!neighbors.idle()) return "等待邻居更新 "+neighbors.issue();
        if (resources!=null && !resources.idle()) {
            String issue=resources.pendingOperation();
            return issue==null ? "等待资源转运或跨端调用结束" : "等待操作回执 "+issue;
        }
        if (!host.checkpointIdle()) return "等待背包或掉落物交接";
        // RegionEdit checks local stock against the proposed area only after
        // both ledgers can reach a quiet boundary. Pending operations stay global.
        return (host.editPorts()==null ? host.transfersIdle() : idle()) ? null : "仍有在途转运";
    }

    private void tickProjection(ZoneBoxLink link,boolean editing) {
        boolean active = host.manifest().state() == BlockBoxManifest.State.ACTIVE;
        if (!active && host.manifest().state() != BlockBoxManifest.State.DEGRADED) return;
        if (link == null || !link.open() || !host.resident(stream == link && ready)) {
            invalidate();
            if (exchange != null) reset();
            host.dormant(true);
            var mount=control();
            if (active && mount!=null && (saveAfterMigration || mount.save.pending())) {
                try { advanceSave(); }
                catch (IOException failure) { saveIssue=failure.toString(); throw new SaveFailed(failure); }
            }
            return;
        }
        boolean resume=awaitingResume && !saving();
        long resumedAt=resume ? TerrainMetrics.start() : 0;
        if (resume) awaitingResume=false;
        try {
            if (stream != link) { reset(); connect(link); }
            long now = System.nanoTime();
            for (int i = 0; i < 12; i++) {
                if (!receiveNext(now)) break;
            }
            if (exchange.peerAhead() && !host.waitingForReceipt()) {
                // A projection can overtake the control publication. Only the native manifest grants ownership.
                BoxMigration.refresh(host);
                if (exchange == null) return;
                if (exchange.peerAhead()) throw new IOException("Single-block revision missing from native save");
            }
            if (!exchange.layoutCurrent() && exchange.stale(now) && !host.waitingForReceipt())
                throw new IOException("Timed out waiting for the native cell revision");
            tickBiomes();
            exchange.tick(active, now, pending.isEmpty());
            ready = exchange.ready(now);
            boolean live = live();
            if (live) host.dormant(false);
            else if (!active || exchange.stale(now)) host.dormant(true);
            // Settlement may be the only thing preventing replacement of a projection.
            if (resources != null) resources.settle();
            // receiveNext can also run inside a synchronous handoff. Only the
            // outer projection tick may enter native neighbour dispatch.
            if (!neighbors.idle() && exchange.layoutCurrent() && !host.waitingForReceipt()
                    && (live || active && saving() && canSettle())) neighbors.tick(this::send,host::dispatchNeighbors);
            if (editing) return;
            if (live && !saving() && exchange.shapesConfirmed()) host.tickCells();
            if (resources != null) resources.tick();
            try { advanceSave(); }
            catch (IOException | RuntimeException failure) {
                saveIssue = failure.toString();
                throw new SaveFailed(failure);
            }
        } catch (SaveFailed failure) {
            throw failure;
        } catch (IOException | RuntimeException failed) {
            disconnectProjection(link);
            throw new IllegalStateException("方块盒同步通道需重新协商", failed);
        } finally {
            if (resume) TerrainMetrics.finish("saveResumeProjection",resumedAt);
        }
    }

    /** An I/O failure is not a broken projection link. Leave the save cut pending for retry. */
    public static final class SaveFailed extends IllegalStateException {
        SaveFailed(Throwable cause) { super("原生保存尚未完成",cause); }
    }

    @Override public void close() {
        invalidate();
        if (guestSession!=null && !host.archived()) {
            var m=host.manifest();
            neighbors.disconnected();
            parked.set(new Parked(guestSession,m.zoneId(),m.scopeEpoch(),m.geometryRevision(),neighbors));
        }
        if (resources != null) resources.close();
    }
}
