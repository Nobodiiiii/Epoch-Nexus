package com.nobodiiiii.nexus.box;

import static com.nobodiiiii.nexus.box.BlockBoxMounts.*;

import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.ModernGeneration;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.ZoneTicketManager;
import com.nobodiiiii.nexus.ZoneWorld;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.GeneratedColumns;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.chunk.LevelChunk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Mounts two native Anvil roots. Only durable migration and recovery records live beside the peer root. */
public final class BlockBoxWorldStore {
    public static boolean hasChunkReceipts(net.minecraft.nbt.CompoundTag tag) {
        return BlockBoxChunkReceipts.present(tag);
    }
    private static final TicketType<ChunkPos> PROJECTION = TicketType.create("nexus_box_projection", Comparator.comparingLong(ChunkPos::toLong));
    public static boolean projectionTicket(TicketType<?> type) { return type==PROJECTION; }

    private static final ConcurrentHashMap<ServerLevel, Session> SESSIONS = new ConcurrentHashMap<>();
    // The local integrated overworld publishes immutable geometry before client mesh prewarm.
    // Worker threads never need a live server, a loaded chunk, or a frame lease.
    static volatile ZoneBounds meshBounds;

    private BlockBoxWorldStore() {}

    /** A borrowed inventory needs crash recovery, but does not own any terrain in the main save. */
    public static void attachInventory(ServerLevel level, Path main, BlockBoxManifest manifest) throws IOException {
        if (!manifest.bounds().empty() || manifest.needsCellMount() || nativeSave(level.getServer())
            || session(level) != null || Files.exists(main.resolve(MARKER))) throw new IOException("无法挂载临时背包");
        var pending = main.resolve(INVENTORY);
        if (!AtomicFiles.inside(pending, main)) throw new IOException("临时背包目录无效");
        var prior = registered(main);
        if (prior != null && !prior.zoneId().equals(manifest.zoneId())) throw new IOException("已有未归还的背包");
        AtomicFiles.atomicJson(pending, AtomicFiles.objectOf("zone", manifest.zoneId(), "peer", false));
        var session = new Session(new Mount(main, main, manifest, false), level);
        session.inventoryOnly = true;
        SESSIONS.put(level, session);
    }

    /** Native cells, regional edits and remote player ownership require a permanent Anvil mount. */
    public static void commitInventory(Session box) throws IOException {
        box.requireThread();
        if (!box.inventoryOnly) return;
        ModernGeneration.validate(box.level,box.mount);
        var committed = prepare(box.mainWorld(), box.manifest.zoneId(), false);
        box.mount = committed;
        box.inventoryOnly = false;
        BlockBoxChunkReceipts.listen();
        Files.deleteIfExists(box.mainWorld().resolve(INVENTORY));
    }

    /** Explicit release after archival. An ordinary shutdown keeps the player store registered. */
    public static void releaseInventory(Session box) throws IOException {
        if (!box.inventoryOnly) return;
        var current = registered(box.mainWorld());
        if (current == null || !current.zoneId().equals(box.manifest.zoneId())
            || !current.bounds().empty() || current.needsCellMount()) throw new IOException("临时背包仍有时区写权");
        Files.deleteIfExists(box.mainWorld().resolve(INVENTORY));
        if (SESSIONS.remove(box.level, box)) box.stop();
    }

    /** Must be called before opening the selected Anvil root with the respective native game version. */
    private static Mount mount(MinecraftServer server) {
        return MOUNTS.isEmpty() ? null : MOUNTS.get(server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize());
    }

    public static boolean nativeSave(MinecraftServer server) { return mount(server) != null; }

    /** Spatial storage can deserialize before LevelEvent.Load. Read the same
     * ledger as openNative without taking a mount or publishing a session. */
    public static java.util.List<BlockPos> remoteCells(ServerLevel level, UUID space) throws IOException {
        if (level.dimension() != Level.OVERWORLD) return java.util.List.of();
        var current = session(level);
        BlockBoxManifest manifest;
        boolean special;
        if (current != null) {
            manifest = current.manifest();
            special = current.special();
        } else {
            var selected = mount(level.getServer());
            if (selected == null) {
                var root = level.getServer().getWorldPath(LevelResource.ROOT);
                if (Files.notExists(root.resolve(MARKER))) return java.util.List.of();
                selected = readMount(root.toRealPath());
            }
            manifest = selected.manifest();
            special = selected.special();
        }
        if (manifest.state() == BlockBoxManifest.State.ARCHIVED) return java.util.List.of();
        var result=new ArrayList<BlockPos>();
        for (var entry : manifest.spaces().entrySet())
            if (space.equals(entry.getValue()) && !BlockBoxGuards.owns(manifest.bounds(), special, BlockPos.of(entry.getKey())))
                result.add(BlockPos.of(entry.getKey()));
        return result;
    }

    /** Invoked at the Overworld load boundary, before the column streaming context opens. */
    public static boolean openNative(ServerLevel level) {
        var selected = mount(level.getServer());
        if (selected == null && level.dimension().equals(Level.OVERWORLD)) {
            Path root = level.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path marker = root.resolve(MARKER);
            try {
                if (!Files.exists(marker)) {
                    var pending = registered(root);
                    if (pending == null) return false;
                    if (pending.state() == BlockBoxManifest.State.ARCHIVED) {
                        Files.deleteIfExists(root.resolve(INVENTORY));
                        return false;
                    }
                    ZoneTicketManager.requireWorldFences();
                    if (pending.bounds().empty() && !pending.needsCellMount()) {
                        attachInventory(level, root.toRealPath(), pending);
                        return false;
                    }
                    // Crash between the first placement in the peer and receipt on the main server.
                    AtomicFiles.atomicJson(marker, AtomicFiles.objectOf("zone", pending.zoneId(), "peer", false));
                    Files.deleteIfExists(root.resolve(INVENTORY));
                }
                selected = BlockBoxMounts.open(root);
            } catch (IOException | RuntimeException invalid) {
                throw new IllegalStateException("无法恢复方块盒原生挂载", invalid);
            }
        }
        if (selected == null) return false;
        var current = SESSIONS.get(level);
        if (current != null && current.manifest.state() == BlockBoxManifest.State.ARCHIVED
            && !current.manifest.zoneId().equals(selected.manifest().zoneId())) {
            SESSIONS.remove(level, current);
            current.stop();
        }
        final Mount mount = selected;
        if (level.dimension().equals(Level.OVERWORLD) && mount.manifest().state() != BlockBoxManifest.State.ARCHIVED) {
            ZoneTicketManager.requireWorldFences();
            if (mount.special() && !Nexus.VERSION.equals(mount.manifest().targetVersion()))
                throw new IllegalStateException("时区原生存档必须由清单指定的版本打开");
            ModernGeneration.validate(level, mount);
            var bounds = mount.manifest().bounds();
            if (!bounds.fitsHeight(level.getMinBuildHeight(), level.getMaxBuildHeight(), mount.special()))
                throw new IllegalStateException("方块盒高度超出原生维度范围");
            BlockBoxChunkReceipts.listen();
            SESSIONS.computeIfAbsent(level, key -> new Session(mount, key));
        }
        return true;
    }

    public static Session session(ServerLevel level) { return level == null || SESSIONS.isEmpty() ? null : SESSIONS.get(level); }
    public static boolean hasSessions() { return !SESSIONS.isEmpty(); }

    static boolean receiptColumn(ServerLevel level, ChunkPos column) {
        if (!level.dimension().equals(Level.OVERWORLD)) return false;
        var mount = mount(level.getServer());
        if (mount == null) return false;
        var session = session(level);
        // A machine can reach a remote port in any loaded column, including the interior.
        return session == null || !session.archived();
    }

    private static boolean projectionColumn(BlockBoxManifest manifest, ChunkPos column) {
        return manifest.bounds().spatial().projects(column.x, column.z);
    }

    public static void tickNative(ServerLevel level, ZoneBoxLink link) {
        var session = session(level);
        if (session != null) session.tick(link);
    }

    public static void chunkLoaded(ServerLevel level, LevelChunk chunk) {
        var session = session(level);
        // Forge fires Load before the FULL future completes. MinecraftServer.execute can run inline,
        // so even a single dormant-state change here can wait on the chunk posting this event.
        if (session != null && !session.archived()) session.loadedColumns.mark(chunk.getPos());
    }

    static final class LoadedColumns {
        private volatile BlockBoxManifest manifest;
        private final Set<ChunkPos> pending = ConcurrentHashMap.newKeySet();

        LoadedColumns(BlockBoxManifest manifest) { this.manifest = manifest; }

        void relayout(BlockBoxManifest next) {
            manifest = next;
            pending.removeIf(column -> !projectionColumn(next, column));
        }

        void mark(ChunkPos column) {
            if (projectionColumn(manifest, column)) pending.add(column);
        }

        boolean pending(ChunkPos column) { return pending.contains(column); }

        void drain(java.util.function.Predicate<ChunkPos> reconcile) {
            for (var column : pending) if (!projectionColumn(manifest, column) || reconcile.test(column)) pending.remove(column);
        }
    }

    public static void stopNative(MinecraftServer server) {
        Mount stopping = mount(server);
        for (var level : SESSIONS.keySet()) {
            if (level.getServer() != server) continue;
            var session = SESSIONS.remove(level);
            if (session != null) session.stop();
        }
        if (stopping != null) stopping.close();
        if (MOUNTS.isEmpty()) BlockBoxChunkReceipts.stop();
    }

    public static final class Session implements BoxProjection.Host, ModernPorts.Host {
        private Mount mount;
        private boolean inventoryOnly;
        private UUID outsideLogin;
        public void outsideLogin(UUID player) { requireThread(); outsideLogin=player; }
        public UUID outsideLogin() { return outsideLogin; }
        private final ServerLevel level;
        private volatile BlockBoxProxySync proxySync;
        private final ExecutorService io;
        private BiomeGrid.Access biomes;
        @Override public BiomeGrid.Access biomes() {
            if (biomes == null) biomes = new com.nobodiiiii.nexus.NativeBoxBiomes(level);
            return biomes;
        }
        final BoxProjection projection;
        private final NativeBlockAccess blocks;

        public NativeBlockAccess blocks() {
            return singleBlocks.placing() ? null : readableBlocks();
        }
        public NativeBlockAccess readableBlocks() {
            return projection.writing() || level.restoringBlockSnapshots ? null : blocks;
        }
        private final ModernPorts ports = new ModernPorts(this);
        private final Set<ChunkPos> projectionTickets = new LinkedHashSet<>();
        private final Set<ChunkPos> tickingTickets = new HashSet<>();
        private ChunkPos pendingPlot;
        private final PlotResidency plots;
        private volatile LoadedColumns loadedColumns;
        private final Set<ChunkPos> loading = new HashSet<>();
        private volatile BlockBoxManifest manifest;
        private volatile GeneratedColumns pendingGeneration;
        private final Set<Long> publishedGeneration=ConcurrentHashMap.newKeySet();
        private final SingleBlockZones singleBlocks;
        private com.nobodiiiii.nexus.ModernDrops drops;
        public com.nobodiiiii.nexus.ModernDrops drops() {
            if (drops == null) drops = new com.nobodiiiii.nexus.ModernDrops(this);
            return drops;
        }
        private BlockBoxManifest phaseBasis;
        private record Phase(BlockBoxManifest manifest, Map<ChunkPos,UUID> plots) {}
        private CompletableFuture<Phase> phaseRead;
        private Map<ChunkPos,UUID> guestPlots = Map.of();
        private volatile SpaceColumns materialColumns = SpaceColumns.EMPTY;
        @Override public Map<ChunkKey,UUID> spaceColumns() { return materialColumns; }
        public UUID materialColumn(int cx,int cz) { return materialColumns.column(cx,cz); }

        private Session(Mount mount, ServerLevel level) {
            this.mount = mount;
            this.level = level;
            manifest = mount.manifest();
            try {
                WorldOwners.verifyNative(mount.mainWorld(),manifest,mount.special(),
                    com.nobodiiiii.nexus.NativeTerrainRegistry::environment);
            } catch (IOException mismatch) {
                throw new IllegalStateException("原生实例环境不匹配",mismatch);
            }
            projection = new BoxProjection(this);
            blocks = new NativeBlockAccess(this);
            singleBlocks = new SingleBlockZones(this);
            plots = MovingPlots.enabled() ? new PlotResidency(level, manifest, mainWorld()) : null;
            rebuild();
            io = Executors.newSingleThreadExecutor(task -> {
                var thread = new Thread(task, "Epoch Nexus box projection");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Override public void rebuild() {
            loadedColumns = new LoadedColumns(manifest);
            proxySync = new BlockBoxProxySync(this, proxySync);
            loading.clear();
            updateTickets(false);
        }

        private com.nobodiiiii.nexus.zone.ZoneSpatialIndex ticketIndex;
        private void updateTickets(boolean sparse) {
            meshBounds = manifest.bounds();
            var index=manifest.bounds().spatial();
            if (sparse && index.sameProjectionColumns(ticketIndex) && manifest.spaces().isEmpty()
                    && materialColumns.isEmpty() && tickingTickets.isEmpty() && guestPlots.isEmpty()
                    && (plots==null || !plots.tracking())) return;
            ticketIndex=index;
            var wanted = new LinkedHashSet<ChunkPos>();
            for (var key : index.projectionColumns()) wanted.add(new ChunkPos(key.x, key.z));
            // An unloaded generated column and its native transfer boundary are resident
            // only for this one edit. The next rebuild drops the temporary tickets.
            var change=manifest.change();
            if (change!=null && change.isGeneratedPart())
                for (var key:sharedIndex(change).projectionColumns()) wanted.add(new ChunkPos(key.x,key.z));
            if (plots != null) {
                materialColumns=SpaceColumns.cells(manifest,c -> MovingPlots.id(level,new ChunkPos(c.x,c.z)));
                for (var column:materialColumns.keySet()) wanted.add(new ChunkPos(column.x,column.z));
                plots.update(manifest, wanted);
                wanted.removeIf(plots::manages);
            }
            updatePlotTickets();
            if (pendingPlot!=null) wanted.removeIf(c -> storageColumn(null,c.x,c.z) || guestPlots.containsKey(c));
            if (sparse && wanted.equals(projectionTickets)) return;
            for (var column : projectionTickets)
                if (!wanted.contains(column)) level.getChunkSource().removeRegionTicket(PROJECTION, column, 0, column);
            loading.retainAll(wanted);
            for (var column : wanted) {
                if (projectionTickets.contains(column)) continue;
                if (sparse && level.getChunkSource().getChunkNow(column.x, column.z) == null) loading.add(column);
                level.getChunkSource().addRegionTicket(PROJECTION, column, 0, column);
            }
            projectionTickets.clear();
            projectionTickets.addAll(wanted);
        }

        // The observer follows the physical camera. Only the distant plot columns
        // need extra ticking tickets. Ordinary terrain keeps its existing residency.
        private void updatePlotTickets() {
            var ticking = plots==null ? PlotResidency.ticking(manifest,guestPlots.keySet(),special()) : new HashSet<ChunkPos>();
            if (plots==null) materialColumns=SpaceColumns.cells(manifest,c -> guestPlots.get(new ChunkPos(c.x,c.z)));
            for (long key:manifest.spaces().keySet()) {
                var at=BlockPos.of(key);
                if (manifest.bounds().ownsBlock(at.getX(),at.getY(),at.getZ())==special())
                    ticking.add(new ChunkPos(at));
            }
            // On reopen the cell ledger precedes the live grid. A radius-two
            // ticket would start neighbouring generators before their identity
            // was known, even if the material column itself was already saved.
            pendingPlot=null;
            if (plots==null && !special() && !ticking.isEmpty()) {
                var memory=LiveMount.find(mainWorld(),manifest.zoneId());
                for (var c:ticking) if (memory==null || !memory.terrain.remoteStorage(c.x,c.z)) {
                    pendingPlot=c;
                    return;
                }
            }
            for (var c : tickingTickets) if (!ticking.contains(c))
                level.getChunkSource().removeRegionTicket(PROJECTION, c, 2, c, true);
            for (var c : ticking) if (!tickingTickets.contains(c))
                level.getChunkSource().addRegionTicket(PROJECTION, c, 2, c, true);
            tickingTickets.clear();
            tickingTickets.addAll(ticking);
        }

        public BlockBoxManifest manifest() { return manifest; }
        public ServerLevel level() { return level; }
        public boolean special() { return mount.special(); }
        @Override public boolean spatialHost() { return plots!=null; }
        private ChunkPos lastColumn;
        public boolean bound(int cx,int cz) {
            if (plots==null) return true;
            var column=lastColumn;
            if (column==null || column.x!=cx || column.z!=cz) lastColumn=column=new ChunkPos(cx,cz);
            return plots.bound(column);
        }
        UUID storageSpace(ChunkPos column) {
            var id=plots==null ? materialColumn(column.x,column.z) : plots.binding(column);
            return id==null ? manifest.bounds().storageSpace(column.x,column.z) : id;
        }
        @Override public long gameTime() { return level.getGameTime(); }
        @Override public boolean owns(long pos) { return owns(BlockPos.of(pos)); }
        @Override public ModernPorts ports() { return ports; }
        @Override public ModernPorts editPorts() { return ports; }
        @Override public WorldResources resources() { return projection.resources(); }
        String peerVersion() {
            var peer = com.nobodiiiii.nexus.bridge.AutoRuntime.remote();
            return special() && peer != null && peer.settings().has("hostVersion")
                ? peer.settings().get("hostVersion").getAsString() : manifest.targetVersion();
        }
        com.nobodiiiii.nexus.zone.ZoneSpatialIndex sharedIndex(ZoneBounds bounds) {
            var height = com.nobodiiiii.nexus.bridge.GameVersion.height(peerVersion());
            return bounds.spatial(Math.max(height.minY(), level.getMinBuildHeight()), Math.min(height.maxY(), level.getMaxBuildHeight()));
        }
        public boolean inventoryOnly() { return inventoryOnly; }
        public Path mainWorld() { return mount.mainWorld(); }
        public String instance() { return special() ? manifest.targetInstanceId() : manifest.mainInstanceId(); }
        public SingleBlockZones singleBlocks() { return singleBlocks; }
        boolean peerRetains(BlockPos pos) { return projection.peerRetains(pos.asLong()); }
        public BlockBoxProxySync proxySync() { return proxySync; }
        @Override public ProxySections sections() { return proxySync.sections(); }
        @Override public ProxySections.Access access() { return proxySync; }
        @Override public boolean waitingForReceipt() { return singleBlocks.waitingForReceipt(); }
        @Override public void tickCells() { singleBlocks.tick(); }
        public boolean projecting() { return projection.writing(); }
        public UUID neighborSpace(BlockPos pos) { return storageSpace(new ChunkPos(pos)); }
        public void neighbor(NeighborUpdates.Update call) { singleBlocks.neighbor(projection.neighbors,call); }
        @Override public ZoneBoxLink projectionLink() { return ZoneWorld.projectionLink(); }
        @Override public boolean dispatchNeighbors(List<NeighborUpdates.Update> calls) {
            return ZoneWorld.neighborCallbacks(level,saving(),() -> {
                for (var call:calls) com.nobodiiiii.nexus.ModernTerrain.dispatchNeighbor(level,call);
            });
        }
        @Override public void dormant(boolean value) { proxySync.setDormant(value); }
        @Override public void relayout(BoxExchange exchange) {
            proxySync.relayout(manifest, exchange);
            loadedColumns.relayout(manifest);
            updateTickets(true);
        }
        @Override public boolean projectionReady() { return projection.ready(); }
        public boolean live() { return projection.live(); }
        boolean canSettleTransfers() { return projection.canSettle(); }
        @Override public void admit(boolean allowed) { projection.admit(allowed); }
        public boolean nativeReady() { return resident(false); }
        @Override public boolean migrationReady() {
            if (manifest.change()!=null && manifest.change().isGeneratedPart()) return nativeReady();
            return plots==null || plots.ready();
        }

        @Override public boolean resident(boolean allowNew) {
            if (pendingPlot!=null) {
                var memory=LiveMount.find(mainWorld(),manifest.zoneId());
                if (memory==null || !memory.terrain.remoteStorage(pendingPlot.x,pendingPlot.z)) return false;
                updateTickets(false);
                if (pendingPlot!=null) return false;
            }
            if (plots != null && !plots.ready()) return false;
            for (var chunk : projectionTickets) {
                if (level.getChunkSource().getChunkNow(chunk.x, chunk.z) != null) {
                    // A FULL future may complete between drain() and this check. Let its queued
                    // first-load callback consume the exemption on the next tick.
                    if (allowNew && !loading.isEmpty() && !loadedColumns.pending(chunk)) loading.remove(chunk);
                } else if (!allowNew || !loading.contains(chunk)) return false;
            }
            return true;
        }
        public String migrationIssue() { return projection.failure(); }
        @Override public String progress() {
            if (pendingPlot!=null) return "等待空间宿主确认存储列 "+pendingPlot;
            return plots!=null && !plots.ready() ? "等待原子世界加载或恢复原有坐标" : projection.progress();
        }
        @Override public boolean saving() { return projection.saving(); }
        @Override public boolean checkpointIdle() {
            return drops().idle() && !com.nobodiiiii.nexus.NativeSaveHooks.loaned(level);
        }
        public void worldSaved() throws IOException { projection.worldSaved(); }
        public void checkpoint() throws IOException { projection.checkpoint(); }
        @Override public void finishSaving() throws IOException { projection.stopping(this::drainForSave); }
        @Override public void drainForSave() {
            com.nobodiiiii.nexus.NativeSaveHooks.drain(level);
            drops().tick(manifest.bounds(),manifest.layoutRevision(),true,false);
            ports.tick();
        }

        private void stop() {
            try {
                ports.close();
                projection.close();
            } finally {
                io.shutdownNow();
                releaseProjectionTickets();
                mount.close();
                if (MOUNTS.isEmpty()) BlockBoxChunkReceipts.stop();
            }
        }

        private void releaseProjectionTickets() {
            ticketIndex=null;
            meshBounds = null;
            // Active plot tickets persist with the native world across a normal save.
            if (plots != null && archived()) plots.update(manifest, Set.of());
            for (var c : tickingTickets) level.getChunkSource().removeRegionTicket(PROJECTION, c, 2, c, true);
            tickingTickets.clear();
            for (var column : projectionTickets) level.getChunkSource().removeRegionTicket(PROJECTION, column, 0, column);
            projectionTickets.clear();
            loading.clear();
        }

        public void enableCapabilities(Function<BoundaryTransferLedger.Endpoint, BlockBoxCapabilityBridge.Port> ports) {
            projection.enable(ports, io, false);
        }

        public void enableAutomaticCapabilities() {
            if (!projection.enabled()) projection.enable(endpoint -> new BlockBoxNativePort(level,
                new BlockPos(endpoint.x(), endpoint.y(), endpoint.z())), io, true);
        }

        void capabilityChanged(BlockPos at) { projection.changed(at.asLong()); }
        BoxWire.Stock stock(BlockPos pos, BoundaryTransferLedger.Kind kind, int face) {
            return projection.stock(pos.asLong(), kind, face);
        }
        void pull(BlockPos pos, int face, BoundaryTransferLedger.Resource sample) {
            projection.pull(pos.asLong(), face, sample);
        }
        public CompletableFuture<BoundaryTransferLedger.Entry> submit(BoundaryTransferLedger.Transfer transfer) {
            return projection.submit(transfer);
        }
        @Override public boolean transfersIdle() { return projection.idle() && !ports.hasCustody() && drops().idle(); }
        @Override public String drainForEdit() throws IOException {
            ZoneWorld.safePoint();
            if (!drops().idle()) drops().receive(manifest.bounds(),manifest.layoutRevision());
            return projection.drainForEdit();
        }

        // A single-cell receipt still names its original manifest. Enforce
        // newly committed column leases without advancing that receipt's basis.
        public void generationLayout(BlockBoxManifest next) {
            requireThread();
            if (waitingForReceipt()) pendingGeneration=next.bounds().generated();
            else refresh(next);
        }

        // Before the directory delta both sides enforce the same published
        // column. Never modify the revision used for cell receipts.
        public void generationPublished(ChunkPos pos) {
            requireThread();
            publishedGeneration.add(pos.toLong());
        }

        private boolean newlyGenerated(int cx,int cz) {
            var pending=pendingGeneration;
            return (pending!=null && pending.contains(cx,cz)
                    || !publishedGeneration.isEmpty() && publishedGeneration.contains(ChunkPos.asLong(cx,cz)))
                && !manifest.bounds().generated().contains(cx,cz);
        }

        @Override public void refresh(BlockBoxManifest next) {
            requireThread();
            var previous = manifest;
            if (!BoxProjection.accepts(previous, next)) return;
            manifest = next;
            if (previous.geometryRevision()!=next.geometryRevision() || pendingGeneration!=null
                    && next.bounds().generated().size()>=pendingGeneration.size()) pendingGeneration=null;
            if (!publishedGeneration.isEmpty()) {
                // A regional edit drains the old generation batch. The adopted
                // image may already have removed a just-published column.
                if (previous.geometryRevision()!=next.geometryRevision()) publishedGeneration.clear();
                else publishedGeneration.removeIf(
                    key -> next.bounds().generated().contains(ChunkPos.getX(key),ChunkPos.getZ(key)));
            }
            singleBlocks.layoutChanged(previous);
            if (plots==null) for (var entry:next.spaces().entrySet()) {
                if (!entry.getValue().equals(previous.spaces().get(entry.getKey()))) dirtyViews.add(entry.getKey());
            }
            ZoneWorld.layoutChanged(level, special(), next);
            projection.geometry(previous);
            if (archived()) releaseProjectionTickets();
        }

        public boolean owns(BlockPos pos) {
            return owns(level,pos);
        }

        public boolean owns(Level access,BlockPos pos) {
            if (newlyGenerated(pos.getX()>>4,pos.getZ()>>4)) return special();
            // A main save hosting foreign materials does not acquire the rest of the
            // plot merely because its storage coordinates are outside the guest zone.
            var space=materialColumn(pos.getX()>>4,pos.getZ()>>4);
            if (space!=null) {
                if (plots==null) return owns(pos,space);
                if (manifest.spaces().containsKey(pos.asLong())) return BlockBoxGuards.owns(manifest.bounds(), special(), pos);
            }
            return BlockBoxGuards.owns(access,manifest.bounds(),special(),pos);
        }

        public boolean owns(BlockPos pos,UUID space) {
            if (newlyGenerated(pos.getX()>>4,pos.getZ()>>4)) return special();
            return manifest.ownsCell(pos.asLong(),special(),spatialHost(),space);
        }

        private boolean writing(BlockPos pos) {
            return projection.writing(pos.getX(),pos.getY(),pos.getZ()) || singleBlocks.acquired(pos);
        }

        public java.util.function.LongPredicate pendingWrites() {
            if ((pendingGeneration!=null || !publishedGeneration.isEmpty()) && special())
                return key -> newlyGenerated(ZoneCells.x(key)>>4,ZoneCells.z(key)>>4) || writing(BlockPos.of(key));
            return projection.writing() || singleBlocks.placing() ? key -> writing(BlockPos.of(key)) : null;
        }

        // A lease can freeze edits without changing which palette is authoritative.
        public boolean nativeSection(com.nobodiiiii.nexus.terrain.TerrainView view,int cx,int sy,int cz) {
            return !singleBlocks.hasSupport() && view.bounds()==manifest.bounds() && view.special()==special()
                && !newlyGenerated(cx,cz) && view.localSection(cx,sy,cz) && materialColumn(cx,cz)==null;
        }

        public boolean nativeStorage(BlockPos pos) {
            return writing(pos) || singleBlocks.support(pos)==0 && owns(pos);
        }

        /** Sufficient proof for raw section/chunk reads. Provisional support and
         * material columns still need the full nativeStorage check. */
        public boolean nativeTerrain(int x,int y,int z) {
            return !singleBlocks.hasSupport() && materialColumn(x>>4,z>>4)==null
                && (newlyGenerated(x>>4,z>>4) || manifest.bounds().ownsBlock(x,y,z))==special();
        }

        public boolean permitsWrite(BlockPos pos) {
            if (writing(pos)) return true;
            var current = manifest;
            boolean guest = special();
            return current.permitsWrite(guest, owns(pos),
                singleBlocks.reserved(pos), pos.getX(), pos.getY(), pos.getZ());
        }

        void writeProjection(BlockPos pos, BoxProjection.NativeWrite<RuntimeException> write) {
            projection.write(pos.asLong(), write);
        }

        public void requireThread() {
            if (!level.getServer().isSameThread()) throw new IllegalStateException("方块盒原生修改必须在服务器线程执行");
        }

        private final Set<Long> dirtyViews=new LinkedHashSet<>();

        private void dirtyView(BlockPos pos) {
            if (manifest.spaces().containsKey(pos.asLong())) dirtyViews.add(pos.asLong());
        }

        private void publishViews() {
            if (!live() || dirtyViews.isEmpty() && (plots!=null || manifest.spaces().isEmpty())) return;
            var channel=ZoneWorld.spaceViews(level);
            if (channel==null) return;
            if (plots==null) channel.drain(manifest.layoutRevision(),change -> {
                if (change.invalidated() && change.space().equals(manifest.spaces().get(change.position()))
                        && owns(change.position())) dirtyViews.add(change.position());
            });
            if (dirtyViews.isEmpty()) return;
            try {
                channel.publishDirty(dirtyViews,this::manifest,key -> level.hasChunkAt(BlockPos.of(key)),(key,space) -> {
                    var pos=BlockPos.of(key);
                    if (owns(pos)) return new SpaceCellViews.Update(manifest.layoutRevision(),key,space,
                        com.nobodiiiii.nexus.ModernTerrain.sampleSpace(level,pos));
                    return plots!=null && space.equals(MovingPlots.id(level,new ChunkPos(pos)))
                        ? new SpaceCellViews.Update(manifest.layoutRevision(),key,space,null) : null;
                });
            } catch (IOException failed) {
                throw new java.io.UncheckedIOException("Space view publication failed",failed);
            }
        }

        public void changed(BlockPos pos) {
            if (!projection.writing() && !archived()) {
                if (!manifest.spaces().isEmpty()) {
                    dirtyView(pos);
                    for (var side:net.minecraft.core.Direction.values()) dirtyView(pos.relative(side));
                }
                proxySync.changed(pos);
                singleBlocks.changed(pos);
            }
        }

        @Override public byte[] captureRegion() throws IOException { return BlockBoxMigrator.capture(this); }
        @Override public BoxMigration.Exclusions verifyRegion(byte[] data) throws IOException { return BlockBoxMigrator.verify(this, data); }
        @Override public void installRegion(byte[] data,BoxMigration.Installation installation) throws IOException {
            BlockBoxMigrator.installBoxRegion(this,BlockBoxMigrator.unpack(data),installation);
        }
        @Override public com.nobodiiiii.nexus.bridge.GameVersion.Height mainHeight() {
            return special() ? com.nobodiiiii.nexus.bridge.GameVersion.height(peerVersion())
                : new com.nobodiiiii.nexus.bridge.GameVersion.Height(level.getMinBuildHeight(),level.getMaxBuildHeight());
        }
        @Override public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) throws IOException {
            BlockBoxMigrator.retire(this,excluded,after);
        }
        @Override public void seedRegion(byte[] data, BoxMigration.Exclusions retained) throws IOException {
            BlockBoxMigrator.seed(this, data, retained);
        }
        @Override public void saveRegion() { level.save(null, false, false); }
        @Override public void saveCheckpoint() throws IOException { com.nobodiiiii.nexus.NativeSaveHooks.save(this); }
        @Override public BoxMigration.DropCheck checkDrops(ZoneBounds area) throws IOException {
            return drops().checkArea(area);
        }
        @Override public void departDrops(ZoneBounds area, ZoneBounds after, long revision) throws IOException {
            drops().evacuateArea(area, after, revision);
        }
        @Override public void receiveDrops(ZoneBounds after, long revision) throws IOException {
            drops().receive(after, revision);
            if (!drops().idle()) throw new IOException("仍有掉落物等待交接");
        }

        private void tick(ZoneBoxLink link) {
            loadedColumns.drain(column -> {
                if (level.getChunkSource().getChunkNow(column.x, column.z) == null) return false;
                // The new masks already scheduled every cell in a newly added projection column.
                if (loading.remove(column)) return true;
                proxySync.sections().reload(column.x, column.z);
                // A replacement native chunk invalidates even an acknowledged digest.
                projection.invalidate();
                return true;
            });
            // Mount polling also runs while world time is held for admission.
            long tick = level.getServer().getTickCount();
            if (phaseRead != null && phaseRead.isDone()) {
                var phase = phaseRead.join();
                var next = phase == null ? null : phase.manifest();
                phaseRead = null;
                if (plots==null && phase != null && phaseBasis == manifest && !guestPlots.equals(phase.plots())) {
                    guestPlots = phase.plots();
                    var previous=materialColumns;
                    if (pendingPlot!=null) updateTickets(false);
                    else updatePlotTickets();
                    if (!materialColumns.equals(previous)) {
                        if (resources()!=null) resources().bindingsChanged();
                        dirtyViews.addAll(manifest.spaces().keySet());
                    }
                }
                if (!singleBlocks.waitingForReceipt() && phaseBasis == manifest && next != null && (next.state() != manifest.state()
                    || next.layoutRevision() != manifest.layoutRevision())) refresh(next);
                phaseBasis = null;
            }
            // Only the receipt commits a provisional first placement on the main server.
            if (!inventoryOnly && phaseRead == null && tick % (projection.ready() ? 20 : 4) == 0) {
                var basis = phaseBasis = manifest;
                phaseRead = CompletableFuture.supplyAsync(() -> readPhase(mount, basis), io);
            }
            if (tick % 20 == 0 && (!special() || WorldAccess.mayPublish())) projection.advanceMigration();
            if (archived()) return;
            projection.tick(link);
            publishViews();
            ports.tick();
        }
    }

    private static Session.Phase readPhase(Mount mount, BlockBoxManifest basis) {
        try {
            var next = basis.reload(mount.mainWorld());
            var plots = !MovingPlots.enabled() && (!next.bounds().cells().isEmpty() || !next.spaces().isEmpty())
                ? Map.copyOf(PlotResidency.read(next,mount.mainWorld())) : Map.<ChunkPos,UUID>of();
            return new Session.Phase(next, plots);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }
}
