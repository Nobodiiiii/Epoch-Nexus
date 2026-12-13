package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.FlatLevelSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** Mounts two native Anvil roots. Session metadata and reconstructible projection messages live beside the peer root. */
public final class BlockBoxWorldStore {
    private static final int DELTA_BUDGET = 4096, DORMANCY_BUDGET = 1024;
    private static final long OFFLINE_MS = 5_000;
    private static final TicketType<ChunkPos> PROJECTION = TicketType.create("nexus_box_projection", Comparator.comparingLong(ChunkPos::toLong));
    private static final ConcurrentHashMap<Path, Mount> MOUNTS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ServerLevel, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final String MARKER = "nexus/box-native.json";

    private BlockBoxWorldStore() {}

    public static BlockBoxManifest registered(Path main) throws IOException {
        Path marker = main.resolve(MARKER);
        if (!Files.isRegularFile(marker)) return null;
        var identity = AtomicFiles.readObject(marker);
        return identity.get("peer").getAsBoolean() ? null : BlockBoxManifest.load(main, BoxJson.uuid(identity.get("zone")));
    }

    /** Must be called before opening the selected Anvil root with the respective native game version. */
    public static Mount prepare(Path mainWorld, UUID zoneId, boolean special) throws IOException {
        Path main = mainWorld.toRealPath();
        var manifest = BlockBoxManifest.load(main, zoneId);
        if (manifest.state() == BlockBoxManifest.State.ARCHIVED) throw new IOException("方块盒已归档");
        Path root = special ? manifest.peerWorld(main).toRealPath() : main;
        if (special && (!root.startsWith(main) || root.equals(main))) throw new IOException("时区须使用独立原生存档");
        Path marker = root.resolve(MARKER);
        if (Files.isRegularFile(marker)) {
            var identity = AtomicFiles.readObject(marker);
            UUID previous = BoxJson.uuid(identity.get("zone"));
            if (!previous.equals(zoneId) && (special || BlockBoxManifest.load(main, previous).state() != BlockBoxManifest.State.ARCHIVED))
                throw new IOException("原生存档已登记另一处未归档方块盒");
        }
        var mount = new Mount(main, root, manifest, special);
        var previousMount = MOUNTS.putIfAbsent(root, mount);
        if (previousMount != null) {
            var previous = registered(main);
            if (special || previous == null || previous.state() != BlockBoxManifest.State.ARCHIVED
                || !MOUNTS.replace(root, previousMount, mount)) throw new IOException("方块盒原生目录正在挂载");
        }
        try {
            AtomicFiles.atomicJson(marker, AtomicFiles.objectOf("zone", zoneId, "peer", special));
        } catch (IOException failed) {
            mount.close();
            throw failed;
        }
        return mount;
    }

    public record Mount(Path mainWorld, Path world, BlockBoxManifest manifest, boolean special) implements AutoCloseable {
        @Override public void close() {
            if (MOUNTS.remove(world, this) && MOUNTS.isEmpty()) BlockBoxChunkReceipts.stop();
        }
    }

    private static Mount mount(MinecraftServer server) {
        return MOUNTS.isEmpty() ? null : MOUNTS.get(server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize());
    }

    public static boolean nativeSave(MinecraftServer server) { return mount(server) != null; }

    /** Invoked at the Overworld load boundary, before the column streaming context opens. */
    public static boolean openNative(ServerLevel level) {
        var selected = mount(level.getServer());
        if (selected == null && level.dimension().equals(Level.OVERWORLD)) {
            Path root = level.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            Path marker = root.resolve(MARKER);
            if (!Files.exists(marker)) return false;
            try {
                var identity = AtomicFiles.readObject(marker);
                UUID zone = BoxJson.uuid(identity.get("zone"));
                boolean peer = identity.get("peer").getAsBoolean();
                Path main = peer ? root.getParent().getParent().getParent().getParent().toRealPath() : root.toRealPath();
                var manifest = BlockBoxManifest.load(main, zone);
                if (peer && !manifest.peerWorld(main).equals(root)) throw new IOException("时区原生目录标识不符");
                selected = new Mount(main, root, manifest, peer);
                MOUNTS.put(root, selected);
            } catch (IOException | RuntimeException invalid) {
                throw new IllegalStateException("无法恢复方块盒原生挂载", invalid);
            }
        }
        if (selected == null) return false;
        var current = SESSIONS.get(level);
        if (current != null && current.manifest.state() == BlockBoxManifest.State.ARCHIVED
            && !current.manifest.zoneId().equals(selected.manifest.zoneId())) {
            SESSIONS.remove(level, current);
            current.stop();
        }
        final Mount mount = selected;
        if (level.dimension().equals(Level.OVERWORLD) && mount.manifest.state() != BlockBoxManifest.State.ARCHIVED) {
            if (mount.special && !Nexus.VERSION.equals(mount.manifest.targetVersion()))
                throw new IllegalStateException("时区原生存档必须由清单指定的版本打开");
            if (mount.special && (!(level.getChunkSource().getGenerator() instanceof FlatLevelSource flat)
                || flat.settings().getLayers().stream().anyMatch(state -> state != null && !state.isAir())))
                throw new IllegalStateException("时区原生目录须使用空白超平坦基底，避免非权威地形参与合成");
            var bounds = mount.manifest.bounds();
            if (bounds.minY < level.getMinBuildHeight() || bounds.maxY > level.getMaxBuildHeight())
                throw new IllegalStateException("方块盒高度超出原生维度范围");
            BlockBoxChunkReceipts.listen();
            SESSIONS.computeIfAbsent(level, key -> new Session(mount, key));
        }
        return true;
    }

    public static Session session(ServerLevel level) { return SESSIONS.isEmpty() ? null : SESSIONS.get(level); }
    public static boolean hasSessions() { return !SESSIONS.isEmpty(); }

    static boolean receiptColumn(ServerLevel level, ChunkPos column) {
        if (!level.dimension().equals(Level.OVERWORLD)) return false;
        var mount = mount(level.getServer());
        if (mount == null) return false;
        var session = session(level);
        return projectionColumn(session == null ? mount.manifest : session.manifest, column);
    }

    private static boolean projectionColumn(BlockBoxManifest manifest, ChunkPos column) {
        for (var box : manifest.bounds().parts())
            if (column.getMaxBlockX() >= box.minX - 1 && column.getMinBlockX() <= box.maxX
                && column.getMaxBlockZ() >= box.minZ - 1 && column.getMinBlockZ() <= box.maxZ) return true;
        return false;
    }

    public static void tickNative(ServerLevel level) {
        var session = session(level);
        if (session != null) session.tick();
    }

    public static void chunkLoaded(ServerLevel level, LevelChunk chunk) {
        var session = session(level);
        // Forge fires Load before the FULL future completes. MinecraftServer.execute can run inline,
        // so even a single dormant-state change here can wait on the chunk posting this event.
        if (session != null && !session.archived()) session.loadedColumns.mark(chunk.getPos());
    }

    static final class LoadedColumns {
        private final BlockBoxManifest manifest;
        private final Set<ChunkPos> pending = ConcurrentHashMap.newKeySet();

        LoadedColumns(BlockBoxManifest manifest) { this.manifest = manifest; }

        void mark(ChunkPos column) {
            if (projectionColumn(manifest, column)) pending.add(column);
        }

        void drain(java.util.function.Predicate<ChunkPos> reconcile) {
            for (var column : pending) if (reconcile.test(column)) pending.remove(column);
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
    }

    public static final class Session {
        private final Mount mount;
        private final ServerLevel level;
        private BlockBoxProxySync proxySync;
        private final ExecutorService io;
        private final UUID boot = UUID.randomUUID();
        private final Path outgoingPath, incomingPath;
        private final List<ChunkPos> projectionTickets = new ArrayList<>();
        private volatile LoadedColumns loadedColumns;
        private volatile BlockBoxManifest manifest;
        private BlockPos allowedWrite;
        private CompletableFuture<Exchange> pending;
        private ProxyDeltaBatch outgoing;
        private UUID remoteBoot;
        private long sent, received;
        private boolean initialized, projected, projectionReady, migrationPrepared;
        private String migrationIssue;
        private BlockBoxCapabilityLink capabilityLink;
        private CompletableFuture<BlockBoxCapabilityBridge> capabilityBridge;
        private BlockBoxAutomation automation;

        private Session(Mount mount, ServerLevel level) {
            this.mount = mount;
            this.level = level;
            manifest = mount.manifest;
            installGeometry();
            outgoingPath = mailbox(mount.special);
            incomingPath = mailbox(!mount.special);
            io = Executors.newSingleThreadExecutor(task -> {
                var thread = new Thread(task, "Epoch Nexus box projection");
                thread.setDaemon(true);
                return thread;
            });
            pending = CompletableFuture.supplyAsync(() -> new Exchange(read(outgoingPath, mount.manifest),
                read(incomingPath, mount.manifest), readPhase(mount)), io);
        }

        private void installGeometry() {
            loadedColumns = new LoadedColumns(manifest);
            proxySync = new BlockBoxProxySync(this);
            var wanted = new java.util.LinkedHashSet<ChunkPos>();
            for (var b : manifest.bounds().parts())
                for (int z = (b.minZ - 1) >> 4; z <= b.maxZ >> 4; z++)
                    for (int x = (b.minX - 1) >> 4; x <= b.maxX >> 4; x++) wanted.add(new ChunkPos(x, z));
            for (var column : projectionTickets)
                if (!wanted.contains(column)) level.getChunkSource().removeRegionTicket(PROJECTION, column, 0, column);
            for (var column : wanted) {
                if (!projectionTickets.contains(column)) level.getChunkSource().addRegionTicket(PROJECTION, column, 0, column);
                loadedColumns.mark(column);
            }
            projectionTickets.clear();
            projectionTickets.addAll(wanted);
        }

        public BlockBoxManifest manifest() { return manifest; }
        public ServerLevel level() { return level; }
        public boolean special() { return mount.special; }
        public Path mainWorld() { return mount.mainWorld; }
        public String instance() { return special() ? manifest.targetInstanceId() : manifest.mainInstanceId(); }
        public BlockBoxProxySync proxySync() { return proxySync; }
        public boolean projectionReady() { return projectionReady; }
        public boolean nativeReady() {
            for (var chunk : projectionTickets) if (level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null) return false;
            return true;
        }
        public String migrationIssue() { return migrationIssue; }
        public boolean archived() { return manifest.state() == BlockBoxManifest.State.ARCHIVED; }

        private void stop() {
            if (capabilityBridge != null) capabilityBridge.thenAccept(BlockBoxCapabilityBridge::close);
            if (capabilityLink != null) capabilityLink.close();
            io.shutdownNow();
            releaseProjectionTickets();
            mount.close();
        }

        public void transition(BlockBoxManifest.State next) throws IOException {
            requireThread();
            if (special() || !(next == BlockBoxManifest.State.ACTIVE && manifest.state() == BlockBoxManifest.State.DEGRADED
                || next == BlockBoxManifest.State.DEGRADED && manifest.state() == BlockBoxManifest.State.ACTIVE))
                throw new IOException("无效的方块盒联机状态转换");
            BlockBoxMigrator.phase(this, next);
        }

        private void releaseProjectionTickets() {
            for (var column : projectionTickets) level.getChunkSource().removeRegionTicket(PROJECTION, column, 0, column);
            projectionTickets.clear();
        }

        /** register a stable, server-bound port per exposed proxy or eligible real capability */
        public void enableCapabilities(Function<BoundaryTransferLedger.Endpoint, BlockBoxCapabilityBridge.Port> ports) {
            requireThread();
            if (capabilityLink != null) throw new IllegalStateException("方块盒转运端点已绑定");
            var basis = manifest;
            var stable = new ConcurrentHashMap<BoundaryTransferLedger.Endpoint, BlockBoxCapabilityBridge.Port>();
            var link = new BlockBoxCapabilityLink(mount.mainWorld, basis, special(), endpoint -> stable.computeIfAbsent(endpoint, ports));
            capabilityLink = link;
            if (!special()) capabilityBridge = CompletableFuture.supplyAsync(() -> {
                try { return new BlockBoxCapabilityBridge(basis.ledgerPath(mount.mainWorld), basis, link::port); }
                catch (IOException failed) { throw new java.util.concurrent.CompletionException(failed); }
            }, io);
        }

        public void enableAutomaticCapabilities() {
            if (capabilityLink != null) return;
            enableCapabilities(endpoint -> new BlockBoxNativePort(level, new BlockPos(endpoint.x(), endpoint.y(), endpoint.z()), null, false, true));
            automation = new BlockBoxAutomation(this);
        }

        void capabilityChanged(BlockPos at) { if (automation != null) automation.changed(at); }
        void capabilityDemand(BlockPos at, BoundaryTransferLedger.Kind kind) { if (automation != null) automation.demand(at, kind); }

        public CompletableFuture<BoundaryTransferLedger.Entry> submit(BoundaryTransferLedger.Transfer transfer) {
            requireThread();
            if (capabilityBridge == null || manifest.state() != BlockBoxManifest.State.ACTIVE)
                return CompletableFuture.failedFuture(new IllegalStateException("主端转运账本未就绪"));
            return capabilityBridge.thenCompose(bridge -> bridge.submit(transfer));
        }

        boolean transfersIdle() {
            if (capabilityBridge == null) return !Files.exists(manifest.ledgerPath(mount.mainWorld));
            return capabilityBridge.isDone() && !capabilityBridge.isCompletedExceptionally() && capabilityBridge.join().idle();
        }

        /** The save and player lease survive edits. Projection sequences belong to a single geometry revision. */
        void refresh(BlockBoxManifest next) {
            requireThread();
            if (!manifest.zoneId().equals(next.zoneId()) || manifest.scopeEpoch() != next.scopeEpoch()
                || !manifest.mainInstanceId().equals(next.mainInstanceId()) || !manifest.targetInstanceId().equals(next.targetInstanceId())
                || !manifest.targetVersion().equals(next.targetVersion())) throw new IllegalArgumentException("方块盒挂载代次已变化");
            if (next.geometryRevision() < manifest.geometryRevision()) return;
            boolean changed = next.geometryRevision() != manifest.geometryRevision();
            if (!changed && !manifest.bounds().writeGeometry().equals(next.bounds().writeGeometry()))
                throw new IllegalArgumentException("同一代次的时区范围不符");
            if (changed || manifest.state() != next.state()) {
                migrationPrepared = false;
                migrationIssue = null;
            }
            manifest = next;
            if (changed) {
                projectionReady = projected = false;
                initialized = true;
                remoteBoot = null;
                outgoing = null;
                pending = null;
                sent = received = 0;
                installGeometry();
                if (capabilityLink != null) capabilityLink.geometry(next);
                if (capabilityBridge != null) capabilityBridge.thenAccept(bridge -> bridge.geometry(next));
                if (automation != null) automation = new BlockBoxAutomation(this);
            }
            if (next.state() != BlockBoxManifest.State.ACTIVE) {
                projectionReady = false;
                proxySync.setDormant(true);
            }
            if (next.state() == BlockBoxManifest.State.ARCHIVED) releaseProjectionTickets();
        }

        public boolean owns(BlockPos pos) { return BlockBoxGuards.owns(manifest.bounds(), special(), pos); }

        boolean permitsWrite(BlockPos pos) {
            if (pos.equals(allowedWrite)) return true;
            if (!owns(pos)) return manifest.state() == BlockBoxManifest.State.ARCHIVED && !special();
            // During an edit only the transferring cells are frozen. The other parts keep ticking.
            if (manifest.change() != null) return !manifest.change().ownsBlock(pos.getX(), pos.getY(), pos.getZ());
            return switch (manifest.state()) {
                case ACTIVE -> true;
                case CREATING, UNLOCKING, DEGRADED, ARCHIVED ->
                    !special() && (!manifest.bounds().ownsBlock(pos.getX(), pos.getY(), pos.getZ()));
            };
        }

        void writeProjection(BlockPos pos, Runnable write) {
            requireThread();
            BlockPos previous = allowedWrite;
            allowedWrite = pos;
            try { write.run(); }
            finally { allowedWrite = previous; }
        }

        void requireThread() {
            if (!level.getServer().isSameThread()) throw new IllegalStateException("方块盒原生修改必须在服务器线程执行");
        }

        public void changed(BlockPos pos) {
            if (allowedWrite == null && manifest.state() == BlockBoxManifest.State.ACTIVE) proxySync.changed(pos);
        }

        private Path mailbox(boolean special) {
            return manifest.directory(mount.mainWorld).resolve(special ? "proxy-peer.json" : "proxy-main.json");
        }

        private void advanceMigration() {
            var phase = manifest.state();
            if (phase != BlockBoxManifest.State.CREATING && phase != BlockBoxManifest.State.UNLOCKING) return;
            boolean source = special() == (phase == BlockBoxManifest.State.UNLOCKING);
            try {
                if (!migrationPrepared) {
                    if (source) BlockBoxMigrator.seal(this);
                    else {
                        if (BlockBoxMigrator.waitingForSource(this)) return;
                        BlockBoxMigrator.receive(this);
                    }
                    migrationPrepared = true;
                }
                if (BlockBoxMigrator.destinationSaved(this)) {
                    if (!special()) BlockBoxMigrator.finish(this);
                    else if (source && manifest.change() != null) BlockBoxMigrator.clearReturned(this);
                }
                migrationIssue = null;
            } catch (IOException | RuntimeException failed) {
                migrationIssue = failed.getMessage();
            }
        }

        private void tick() {
            loadedColumns.drain(column -> {
                var chunk = level.getChunkSource().getChunkNow(column.x, column.z);
                if (chunk == null) return false;
                proxySync.chunkLoaded(chunk);
                return true;
            });
            if (level.getGameTime() % 20 == 0 && (!special() || WorldAccess.mayPublish())) advanceMigration();
            if (manifest.state() == BlockBoxManifest.State.ACTIVE) {
                if (capabilityLink != null) capabilityLink.tick(level.getGameTime());
                if (capabilityBridge != null && capabilityBridge.isDone() && !capabilityBridge.isCompletedExceptionally())
                    capabilityBridge.join().tick(level.getGameTime());
            }
            proxySync.tickDormancy(DORMANCY_BUDGET);
            if ((level.getGameTime() & 3) != 0 || pending != null && !pending.isDone()) return;
            var exchange = pending == null ? null : pending.join();
            pending = null;
            if (exchange != null && exchange.phase != null && (exchange.phase.state() != manifest.state()
                || exchange.phase.geometryRevision() != manifest.geometryRevision())) {
                boolean changed = exchange.phase.geometryRevision() != manifest.geometryRevision();
                refresh(exchange.phase);
                if (changed) exchange = null;
            }
            if (!initialized) {
                initialized = true;
                if (exchange != null && exchange.local != null) {
                    outgoing = exchange.local.batch;
                    sent = exchange.local.sent;
                    received = exchange.local.received;
                }
            }
            var other = exchange == null ? null : exchange.remote;
            boolean active = manifest.state() == BlockBoxManifest.State.ACTIVE;
            boolean exchangeProjections = active || manifest.state() == BlockBoxManifest.State.DEGRADED;
            boolean connected = exchangeProjections && other != null && other.exchange && System.currentTimeMillis() - other.at <= OFFLINE_MS;
            if (connected) {
                if (!other.boot.equals(remoteBoot)) {
                    remoteBoot = other.boot;
                    projected = false;
                    proxySync.rescan();
                }
                if (outgoing != null && other.received >= outgoing.sequence()) outgoing = null;
                if (other.batch != null && other.batch.sequence() == received + 1 && proxySync.apply(other.batch)) received++;
                if (outgoing == null) {
                    outgoing = proxySync.collect(sent + 1, DELTA_BUDGET);
                    if (outgoing != null) sent++;
                }
            }
            if (!projected && connected) projected = proxySync.snapshotComplete() && outgoing == null;
            projectionReady = connected && projected && other.projected;
            proxySync.setDormant(!projectionReady || !active || !other.active);
            var traffic = BlockBoxAutomation.Traffic.EMPTY;
            if (active && projectionReady && other.active && automation != null) {
                var ledger = capabilityBridge != null && capabilityBridge.isDone() && !capabilityBridge.isCompletedExceptionally()
                    ? capabilityBridge.join() : null;
                traffic = automation.tick(other.traffic, ledger);
            }
            var offer = new Offer(boot, sent, received, active, exchangeProjections, projected, System.currentTimeMillis(), outgoing, traffic);
            var basis = manifest;
            pending = CompletableFuture.supplyAsync(() -> {
                try {
                    write(outgoingPath, basis, offer);
                    return new Exchange(null, read(incomingPath, basis), readPhase(mount));
                } catch (IOException | RuntimeException unavailable) {
                    return null;
                }
            }, io);
        }
    }

    private static BlockBoxManifest readPhase(Mount mount) {
        if (!mount.special) return null;
        try {
            return BlockBoxManifest.load(mount.mainWorld, mount.manifest.zoneId());
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private record Exchange(Offer local, Offer remote, BlockBoxManifest phase) {}
    record Offer(UUID boot, long sent, long received, boolean active, boolean exchange, boolean projected, long at,
                 ProxyDeltaBatch batch, BlockBoxAutomation.Traffic traffic) {}

    static void write(Path path, BlockBoxManifest manifest, Offer offer) throws IOException {
        AtomicFiles.atomicJson(path, AtomicFiles.objectOf("zoneId", manifest.zoneId(), "geometry", manifest.geometryRevision(),
            "epoch", manifest.scopeEpoch(), "boot", offer.boot, "sent", offer.sent, "received", offer.received, "active", offer.active,
            "exchange", offer.exchange, "projected", offer.projected, "at", offer.at, "batch", offer.batch == null ? null : offer.batch.json(),
            "traffic", offer.traffic.json()));
    }

    static Offer read(Path path, BlockBoxManifest manifest) {
        try {
            if (!Files.isRegularFile(path) || Files.size(path) > 512 * 1024) return null;
            var data = AtomicFiles.readObject(path);
            if (!manifest.zoneId().equals(BoxJson.uuid(data.get("zoneId"))) || manifest.geometryRevision() != BoxJson.number(data.get("geometry"))
                || manifest.scopeEpoch() != BoxJson.number(data.get("epoch"))) return null;
            // AtomicFiles omits null fields. An offer without a batch still carries the peer's ack and readiness.
            var payload = data.get("batch");
            var batch = payload == null || payload.isJsonNull() ? null : ProxyDeltaBatch.read(payload.getAsJsonObject());
            if (batch != null) batch.validateFor(manifest);
            long sent = BoxJson.number(data.get("sent")), received = BoxJson.number(data.get("received"));
            if (sent < 0 || received < 0 || batch != null && batch.sequence() != sent) return null;
            boolean active = data.get("active").getAsBoolean();
            return new Offer(BoxJson.uuid(data.get("boot")), sent, received, active, active || data.has("exchange") && data.get("exchange").getAsBoolean(),
                data.has("projected") && data.get("projected").getAsBoolean(), BoxJson.number(data.get("at")), batch,
                BlockBoxAutomation.Traffic.read(data.getAsJsonObject("traffic"), manifest));
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }
}
