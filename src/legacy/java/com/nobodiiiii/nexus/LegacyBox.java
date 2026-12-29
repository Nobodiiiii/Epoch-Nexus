package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.zone.*;
import net.minecraft.block.Block;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** A single native Anvil level serves all regions and single placements of this version. */
final class LegacyBox implements BoxProjection.Host, BoxLifecycle.NativeSide, ProxySections.Access,
                                 SingleCellLedger.World, AutoCloseable {
    final LegacyWorld owner;
    final WorldServer world;
    private final BlockBoxMounts.Mount mount;
    private volatile BlockBoxManifest manifest;
    private volatile GeneratedColumns pendingGeneration;
    // A committed guest grant can precede the ordered directory. It authorizes
    // native storage only. The projection continues to use the real manifest.
    private final Set<Long> localGrants;
    private ZoneSpatialIndex index;
    volatile ProxySections pages;
    final LegacyBlockAccess blocks;
    final LegacySpaces spaces;
    final TargetItem.Decoder<net.minecraft.item.ItemStack> pickedItems=new TargetItem.Decoder<>();
    final LegacyLightUpdates lighting=new LegacyLightUpdates();
    private long support;
    private int supportFlags;
    private BiomeGrid.Access biomes;
    @Override public BiomeGrid.Access biomes() {
        if (biomes == null) biomes = new NativeBoxBiomes(world);
        return biomes;
    }
    final BoxProjection projection;
    UUID outsideLogin;
    final VirtualPorts<LegacyProxyTile> ports = new VirtualPorts<LegacyProxyTile>(this) {
        @Override protected PortStorage storage(long pos) {
            return loaded(pos) ? LegacyReceipts.of(world,ZoneCells.x(pos),ZoneCells.z(pos)).ports : null;
        }
        @Override protected void dirty(long pos) {
            LegacyBlocks.dirty(LegacyBlocks.chunk(world,ZoneCells.x(pos)>>4,ZoneCells.z(pos)>>4));
        }
        @Override protected int discover(long pos) { return ZoneWorld.ports(world,pos); }
        @Override protected boolean machineTick() { return ZoneWorld.machineTick(world); }
        @Override protected boolean query(long pos,long device,Kind kind,int face,boolean presence) {
            PortCall.Reply result=ZoneWorld.lookup(world,pos,device,kind,face,presence);
            return result!=null && result.result().value()!=0;
        }
        @Override protected PortCall.Result invoke(long pos,long device,PortCall.Query query) {
            return ZoneWorld.invoke(world,pos,device,query);
        }
        @Override protected WorldResources resources() { return projection.resources(); }
        @Override protected LegacyProxyTile create(Lease lease, PortStorage.Balance saved) {
            LegacyProxyTile tile = new LegacyProxyTile();
            long pos = lease.position();
            LegacyTerrainAccess.attach(tile,world,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
            tile.virtual(lease,saved);
            return tile;
        }
        @Override protected void invalidate(LegacyProxyTile tile) { LegacyTerrainAccess.invalidate(tile); }
        @Override public Custody editCustody(EditArea area) {
            Custody virtual=super.editCustody(area);
            if (virtual==Custody.BLOCKED || proxies.isEmpty()) return virtual;
            Custody physical=physicalCustody(area);
            return physical==Custody.NONE ? virtual : physical;
        }
    };
    WorldResources resources() { return projection.resources(); }
    private long lastPoll;
    private final Set<Long> proxies = new HashSet<>();
    final LegacyTickets tickets;
    private String ticketShortage;
    private Set<ChunkKey> collisionColumns=Collections.emptySet();
    final SingleCellLedger cells;
    final LegacyDrops drops;
    private volatile String borderMode = "auto";

    LegacyBox(LegacyWorld owner, BlockBoxMounts.Mount mount) throws IOException {
        this.owner = owner;
        this.world = owner.level;
        this.mount = mount;
        this.manifest = mount.manifest();
        localGrants=java.util.concurrent.ConcurrentHashMap.newKeySet();
        if (!instance().equals(System.getProperty("nexus.instanceId")) || special() != AutoRuntime.managed() ||
                special() && !LegacyBindings.VERSION.equals(manifest.targetVersion())) throw new IOException("原生挂载身份不符");
        com.nobodiiiii.nexus.box.WorldOwners.verifyNative(mount.mainWorld(),manifest,special(),
            () -> LegacyStates.environment(owner.runtime.loader()));
        projection = new BoxProjection(this);
        this.tickets = new LegacyTickets(world);
        blocks=new LegacyBlockAccess(this);
        spaces=new LegacySpaces(this);
        rebuild();
        drops = new LegacyDrops(this);
        cells = new SingleCellLedger(this, this);
        projection.enable(endpoint -> new LegacyPort(this, endpoint), Runnable::run, true);
        WorldAccess.zoneBoundaryBlocked(!archived());
    }

    @Override public void rebuild() {
        ZoneBounds bounds = manifest.bounds();
        if (!bounds.fitsHeight(0, 256, special())) throw new IllegalArgumentException("旧版时区必须位于 Y = 0 至 255");
        index = bounds.spatial(0, 256);
        try { updateTickets(); }
        catch (LegacyTickets.Shortage failed) {
            // A live edit can be declined on the original mount. It must not
            // enter native storage with only the previous layout's tickets.
            if (pages==null || manifest.change()==null || failed.getSuppressed().length!=0) throw failed;
            ticketShortage=failed.getMessage();
        }
        pages = new ProxySections(index, special(), pages);
    }

    @Override public Map<ChunkKey,UUID> spaceColumns() { return spaces.columns(); }
    boolean peerTicket(ChunkKey column) { return collisionColumns.contains(column); }
    void collisionColumns(Set<ChunkKey> columns) {
        Set<ChunkKey> previous=collisionColumns;
        collisionColumns=columns;
        try { updateTickets(); }
        catch (RuntimeException failed) {
            collisionColumns=previous;
            try { updateTickets(); }
            catch (RuntimeException cleanup) { failed.addSuppressed(cleanup); }
            throw failed;
        }
    }
    void updateTickets() {
        // Forge 1.12 has a single forced-column mode. Keep one ticket per column
        // even when projection, plot storage and collision overlap.
        Set<ChunkKey> required=spaces.ticking();
        required.addAll(collisionColumns);
        // Generated columns otherwise follow native loading. Hold only the current
        // transfer and its neighbours until the edit finishes or is declined.
        ZoneBounds change=manifest.change();
        if (change!=null && change.isGeneratedPart())
            required.addAll(change.spatial(0,256).projectionColumns());
        tickets.update(index.projectionColumns(),required);
        ticketShortage=null;
    }

    @Override public void requireThread() { owner.requireThread(); }
    @Override public BlockBoxManifest manifest() { return manifest; }
    @Override public Path mainWorld() { return mount.mainWorld(); }
    @Override public boolean special() { return mount.special(); }
    @Override public String instance() { return special() ? manifest.targetInstanceId() : manifest.mainInstanceId(); }
    @Override public String migrationIssue() { return projection.failure(); }
    @Override public String progress() { return projection.progress(); }
    @Override public boolean saving() { return projection.saving(); }
    @Override public boolean checkpointIdle() { return drops.idle() && !owner.interactions.busy(); }
    void worldSaved() throws IOException { projection.worldSaved(); }
    void checkpoint() throws IOException { projection.checkpoint(); }
    @Override public void finishSaving() throws IOException { projection.stopping(this::drainForSave); }
    @Override public void drainForSave() {
        ZoneWorld.retireClosedCapabilities(world);
        owner.interactions.drainForSave();
        drops.tick(manifest.bounds(),manifest.layoutRevision(),true,false);
        ports.tick();
    }
    @Override public long gameTime() { return world.getTotalWorldTime(); }
    @Override public boolean nativeReady() { return tickets.loaded(); }
    @Override public boolean migrationReady() throws BoxMigration.Declined {
        if (ticketShortage!=null) throw new BoxMigration.Declined(ticketShortage);
        return nativeReady();
    }
    @Override public boolean resident(boolean allowNew) { return nativeReady(); }
    @Override public boolean projectionReady() { return projection.ready(); }
    @Override public VirtualPorts<LegacyProxyTile> editPorts() { return ports; }
    @Override public boolean transfersIdle() { return projection.idle() && !ports.hasCustody() && drops.idle(); }
    @Override public String drainForEdit() throws IOException {
        ZoneWorld.safePoint();
        if (!drops.idle()) drops.receive(manifest.bounds(),manifest.layoutRevision());
        return projection.drainForEdit();
    }
    @Override public void evacuateDrops(long at, BlockBoxManifest next) throws IOException { drops.evacuateCell(at, next); }
    @Override public void admit(boolean allowed) { projection.admit(allowed); }
    @Override public boolean live() { return projection.live(); }
    @Override public boolean waitingForReceipt() { return cells.waitingForReceipt(); }
    @Override public com.nobodiiiii.nexus.runtime.ZoneBoxLink projectionLink() { return ZoneWorld.projectionLink(); }
    @Override public boolean dispatchNeighbors(List<NeighborUpdates.Update> calls) {
        return ZoneWorld.neighborCallbacks(world,saving(),()->{
            for (NeighborUpdates.Update call:calls) LegacyTerrainAccess.dispatchNeighbor(this,call);
        });
    }
    @Override public void tickCells() { cells.tick(); }
    @Override public void dormant(boolean value) { owner.runtime.input.dormant(value); }
    @Override public ProxySections sections() { return pages; }
    @Override public ProxySections.Access access() { return this; }
    @Override public void relayout(BoxExchange exchange) {
        ZoneSpatialIndex previous = index;
        index = manifest.bounds().spatial(0, 256);
        if (!index.sameProjectionColumns(previous) || !manifest.spaces().isEmpty() || !spaces.columns().isEmpty())
            updateTickets();
        exchange.relayout(manifest, index);
    }
    /** Only a real, owner-side lookup may resolve a pending tile or create one.
     * Publication and custody checks keep using the resident map. */
    TileEntity provider(int x,int y,int z) {
        if (Thread.currentThread()!=owner.thread || y<0 || y>=256 || !owns(x,y,z)
            || !LegacyBlocks.loaded(world,x>>4,z>>4)) return null;
        return permits(x,y,z) ? LegacyBlocks.tile(world,x,y,z) : LegacyTerrainAccess.existing(world,x,y,z);
    }

    @Override public BoxWire.Stock inspect(BoxWire.Stock request) {
        long at = request.position();
        int x = ZoneCells.x(at), y = ZoneCells.y(at), z = ZoneCells.z(at);
        return LegacyResources.inspect(provider(x,y,z),request);
    }
    String scope() { return special() ? ZoneProtocol.scope(manifest.zoneId()) : ZoneProtocol.MAIN; }

    @Override public boolean hasPlayer() { return owner.resident() != null; }
    @Override public boolean peerControls(long epoch, long revision) { return ZoneLocalSession.peerControls(epoch, revision); }
    @Override public void closeInteractions() throws Exception { owner.interactions.closeForMigration(); }
    @Override public void prepare(ZoneBounds part, ZoneBounds next) throws Exception { owner.player.prepareArea(next); }
    @Override public void promote() { /* Legacy hosts use their native world for inventory-only and spatial sessions. */ }
    @Override public void border(String mode) {
        borderMode = mode == null ? "auto" : mode;
        ZoneBorderState.setBox(borderMode, manifest);
    }
    @Override public JsonObject player(boolean recover) throws Exception {
        return recover ? owner.player.recover() : owner.player.safe();
    }
    @Override public void release() throws Exception { owner.release(this); }

    // A cell receipt must retain its exact baseline. For a concurrent append
    // enforce only the newly leased columns until the ordered layout can be adopted.
    void generationLayout(BlockBoxManifest next) {
        if (waitingForReceipt()) pendingGeneration=next.bounds().generated();
        else refresh(next);
    }
    private static long column(int x,int z) { return ((long)x<<32) | (z&0xffffffffL); }
    void localGrant(int x,int z) {
        requireThread();
        localGrants.add(column(x,z));
    }
    boolean generated(int x,int z) {
        GeneratedColumns pending=pendingGeneration;
        return manifest.bounds().generated().contains(x,z) || pending!=null && pending.contains(x,z)
            || !localGrants.isEmpty() && localGrants.contains(column(x,z));
    }
    private boolean newlyGenerated(int cx,int cz) {
        GeneratedColumns pending=pendingGeneration;
        return (pending!=null && pending.contains(cx,cz)
            || !localGrants.isEmpty() && localGrants.contains(column(cx,cz)))
            && !manifest.bounds().generated().contains(cx,cz);
    }

    @Override public void refresh(BlockBoxManifest next) {
        requireThread();
        BlockBoxManifest old = manifest;
        if (!BoxProjection.accepts(old, next)) return;
        manifest = next;
        if (old.geometryRevision()!=next.geometryRevision() || pendingGeneration!=null
                && next.bounds().generated().size()>=pendingGeneration.size()) pendingGeneration=null;
        if (!localGrants.isEmpty()) {
            if (old.geometryRevision()!=next.geometryRevision()) localGrants.clear();
            else localGrants.removeIf(key->next.bounds().generated().contains((int)(key>>32),key.intValue()));
        }
        cells.layoutChanged(old);
        spaces.layout(old);
        ZoneWorld.layoutChanged(world, special(), next);
        projection.geometry(old);
        if (special()) ZoneBorderState.setBox(borderMode, archived() ? null : next);
    }

    @Override public byte[] captureRegion() throws IOException { return new LegacyTerrain(this).capture(); }
    @Override public BoxMigration.Exclusions verifyRegion(byte[] data) throws IOException { return new LegacyTerrain(this).verify(data); }
    @Override public void installRegion(byte[] data,BoxMigration.Installation installation) throws IOException {
        new LegacyTerrain(this).apply(data,null,installation);
    }
    String otherVersion() {
        return special() && AutoRuntime.remote() != null && AutoRuntime.remote().settings().has("hostVersion")
            ? AutoRuntime.remote().settings().get("hostVersion").getAsString() : manifest.targetVersion();
    }
    @Override public GameVersion.Height mainHeight() {
        return GameVersion.height(special() ? otherVersion() : LegacyBindings.VERSION);
    }
    @Override public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) throws IOException {
        new LegacyTerrain(this).retire(excluded,after);
    }
    @Override public void seedRegion(byte[] data, BoxMigration.Exclusions retained) throws IOException {
        new LegacyTerrain(this).apply(data,retained,null);
    }
    @Override public void saveRegion() throws IOException { owner.save(); }
    @Override public void saveCheckpoint() throws IOException {
        try {
            if (owner.resident() != null) owner.player.checkpoint();
        } catch (Exception failure) { throw new IOException("原生玩家检查点写入失败",failure); }
        owner.save();
    }
    @Override public BoxMigration.DropCheck checkDrops(ZoneBounds area) {
        return drops.checkArea(area);
    }
    @Override public void departDrops(ZoneBounds area, ZoneBounds after, long revision) throws IOException {
        drops.evacuateArea(area, after, revision);
    }
    @Override public void receiveDrops(ZoneBounds after, long revision) throws IOException {
        drops.receive(after, revision);
        if (!drops.idle()) throw new IOException("仍有掉落物等待交接");
    }

    @Override public boolean owns(long position) {
        return owns(ZoneCells.x(position), ZoneCells.y(position), ZoneCells.z(position));
    }
    boolean owns(int x, int y, int z) {
        if (newlyGenerated(x>>4,z>>4)) return special();
        UUID space=spaces.column(x,z);
        if (space!=null && y>=0 && y<256) return manifest.ownsCell(ZoneCells.pack(x,y,z),special(),false,space);
        return manifest.bounds().ownsBlock(x, y, z) == special();
    }

    boolean placing() {
        return cells.active() && (world.captureBlockSnapshots || world.restoringBlockSnapshots || cells.hasWrites());
    }
    boolean canCall() { return !projection.writing() && !placing() && !world.restoringBlockSnapshots; }
    boolean writing(long at) {
        return projection.writing(ZoneCells.x(at),ZoneCells.y(at),ZoneCells.z(at)) || cells.acquired(at);
    }
    java.util.function.LongPredicate pendingWrites() {
        if ((pendingGeneration!=null || !localGrants.isEmpty()) && special())
            return at -> newlyGenerated(ZoneCells.x(at)>>4,ZoneCells.z(at)>>4) || writing(at);
        return projection.writing() || cells.active() ? this::writing : null;
    }
    int support(long at) { return at==support ? supportFlags : 0; }
    boolean nativeSection(com.nobodiiiii.nexus.terrain.TerrainView view,int cx,int sy,int cz) {
        return supportFlags==0 && view.bounds()==manifest.bounds() && view.special()==special()
            && !newlyGenerated(cx,cz) && view.localSection(cx,sy,cz) && spaces.column(cx<<4,cz<<4)==null;
    }
    boolean nativeStorage(long at) { return writing(at) || support(at)==0 && owns(at); }

    /** Guards run only for this integrated level. Internal migrations are limited to the server thread. */
    boolean permits(int x, int y, int z) {
        return writeDenial(x,y,z)==null;
    }

    String writeDenial(int x,int y,int z) {
        if (projection.writing(x,y,z)) return null;
        if (archived()) return special() ? "ARCHIVED" : null;
        if (y < 0 || y >= 256) return "HEIGHT";
        if (Thread.currentThread() == owner.thread && cells.active() && cells.acquired(ZoneCells.pack(x,y,z))) return null;
        BlockBoxManifest current = manifest;
        boolean guest = special();
        boolean reserved = cells.waitingForReceipt() && cells.reserved(ZoneCells.pack(x,y,z));
        if (LegacyHooks.generating(world)) {
            if (storageColumn(LegacyHooks.generation.mount,x>>4,z>>4)) return "SPACE_STORAGE";
        } else if (guest && !WorldAccess.mayPublish()) return "PUBLISH_BLOCKED";
        return current.writeDenial(guest, owns(x,y,z), reserved, x,y,z);
    }

    void place(int x, int y, int z, Block block, int meta) throws IOException {
        requireThread();
        projection.write(ZoneCells.pack(x,y,z), () -> {
            if (LegacyBlocks.block(world,x,y,z)!=block || LegacyBlocks.meta(world,x,y,z)!=meta)
                LegacyBlocks.replace(world,x,y,z,block,meta);
        });
    }

    @Override public boolean available(long at) { return ZoneCells.y(at) >= 0 && ZoneCells.y(at) < 256; }
    @Override public boolean loaded(long at) { return LegacyBlocks.loaded(world, ZoneCells.x(at) >> 4, ZoneCells.z(at) >> 4); }
    @Override public void load(long at) { LegacyBlocks.chunk(world, ZoneCells.x(at) >> 4, ZoneCells.z(at) >> 4); }
    @Override public boolean air(long at) { return block(at) == LegacyBlocks.AIR; }
    @Override public Runnable replacement(long at,com.nobodiiiii.nexus.terrain.TerrainCell.State expected) {
        return canCall() ? blocks.replacement(LegacyBlockAccess.position(at),expected) : null;
    }
    @Override public boolean proxy(long at) {
        return !nativeStorage(at) && (support(at)!=0 || pages.cached(ZoneCells.x(at),ZoneCells.y(at),ZoneCells.z(at))!=0)
            || block(at)==LegacyContent.PROXY;
    }
    @Override public boolean holdsResources(long at) {
        LegacyProxyTile tile = physicalAt(at);
        return ports.holds(at) || tile != null && tile.hasCustody();
    }
    @Override public boolean peerRetains(long at) { return projection.peerRetains(at); }
    @Override public Runnable snapshot(long at) {
        return LegacyBlocks.restorePoint(world,at);
    }
    @Override public void project(long at, int flags) {
        if (flags!=0) { support=at; supportFlags=flags; }
        else if (at==support) supportFlags=0;
    }
    void clearSupport() { supportFlags=0; }
    Block block(long at) { return LegacyBlocks.block(world, ZoneCells.x(at), ZoneCells.y(at), ZoneCells.z(at)); }

    void retire(int x,int y,int z,int flags) throws IOException {
        place(x,y,z,LegacyBlocks.AIR,0);
        install(x,y,z,flags);
        pages.seeded(x,y,z,flags);
    }

    @Override public boolean loaded(ZoneSpatialIndex.Section at) { return LegacyBlocks.loaded(world, at.x(), at.z()); }

    @Override public int read(boolean source, int x, int y, int z) {
        if (source) return LegacyBlocks.flags(world, x, y, z, manifest.bounds().isBoundaryBlock(x, y, z)).pack();
        Block block = LegacyBlocks.block(world, x, y, z);
        if (block == LegacyBlocks.AIR) return pages.cached(x,y,z);
        if (block != LegacyContent.PROXY) throw new IllegalStateException("异侧已有原生方块，须先完成搬迁");
        long pos = ZoneCells.pack(x, y, z);
        int flags = LegacyReceipts.of(world, x, z).flags(pos, LegacyBlocks.meta(world, x, y, z));
        if ((flags >>> 9) != 0) {
            // Loading an already matching projection does not call install() again.
            LegacyProxyTile proxy = physicalAt(pos);
            if (proxy == null) throw new IllegalStateException("已保存的资源代理缺少方块实体");
            proxy.bind(this, pos, flags >>> 9);
            proxies.add(pos);
            projection.changed(pos);
        }
        // Never discard a saved custody balance. Unoccupied legacy placeholders can
        // leave the palette now that the in-memory page owns their read view.
        if (!holdsResources(pos)) {
            clearProxy(x,y,z,pos);
            return 0;
        }
        return flags;
    }

    private void clearProxy(int x,int y,int z,long pos) {
        try { place(x,y,z,LegacyBlocks.AIR,0); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
        LegacyReceipts.of(world,x,z).flags(pos,0,world,x,z);
        proxies.remove(pos);
    }

    @Override public LegacyProxyTile proxyAt(long pos) {
        if (!available(pos) || owns(pos)) return null;
        LegacyProxyTile proxy = physicalAt(pos);
        return proxy!=null && (proxy.hasCustody() || !ZoneWorld.calling(world)) ? proxy : ports.lookup(pos);
    }

    private LegacyProxyTile physicalAt(long pos) {
        int x = ZoneCells.x(pos), z = ZoneCells.z(pos);
        TileEntity tile = LegacyTerrainAccess.existing(world,x,ZoneCells.y(pos),z);
        return tile instanceof LegacyProxyTile ? (LegacyProxyTile) tile : null;
    }

    private LegacyProxyTile buffer(long pos) {
        LegacyProxyTile tile=physicalAt(pos);
        return tile!=null ? tile : ports.holds(pos) ? ports.lookup(pos) : null;
    }

    @Override public boolean canInstall(int x, int y, int z, int packed) {
        if (owns(x, y, z) || packed >>> 9 != 0 && !manifest.bounds().isBoundaryBlock(x, y, z))
            throw new IllegalArgumentException("占位更新不属于当前边界");
        Block current = LegacyBlocks.block(world, x, y, z);
        if (current != LegacyBlocks.AIR && current != LegacyContent.PROXY)
            throw new IllegalStateException("异侧已有原生方块，须先完成搬迁");
        LegacyProxyTile proxy = buffer(ZoneCells.pack(x, y, z));
        return proxy == null || !proxy.wouldDiscard(packed >>> 9);
    }

    @Override public int retain(int x, int y, int z, int packed) {
        LegacyProxyTile proxy = Objects.requireNonNull(buffer(ZoneCells.pack(x, y, z)));
        ProxyBlockFlags want = ProxyBlockFlags.unpack(packed);
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, want.collisionShape(), want.opaque(),
            want.lightLevel(), proxy.mask()).pack();
    }

    @Override public void install(int x, int y, int z, int packed) {
        requireThread();
        int previous=pages.cached(x,y,z);
        long pos=ZoneCells.pack(x,y,z);
        if (!proxies.isEmpty() && proxies.contains(pos) && !holdsResources(pos)) clearProxy(x,y,z,pos);
        if ((previous>>>9)==(packed>>>9)) return;
        if ((previous>>>9)!=0) ports.retire(pos);
        projection.changed(pos);
    }

    private VirtualPorts.Custody physicalCustody(VirtualPorts.EditArea area) {
        VirtualPorts.Custody result=VirtualPorts.Custody.NONE;
        ResourceScope scope=portScope();
        for (long position : proxies) {
            LegacyProxyTile proxy = physicalAt(position);
            if (proxy==null || !proxy.hasCustody()) continue;
            if (area==null || !proxy.stable(this,position) || owns(position) || scope.ownsPort(position,special()))
                return VirtualPorts.Custody.BLOCKED;
            VirtualPorts.Custody hit=area.held(position,scope);
            if (hit==VirtualPorts.Custody.BLOCKED) return hit;
            if (hit==VirtualPorts.Custody.AFFECTED) result=hit;
        }
        return result;
    }

    void requireEmptyProxies() throws IOException {
        if (!proxies.isEmpty() && physicalCustody(VirtualPorts.EditArea.of(manifest.change()))!=VirtualPorts.Custody.NONE)
            throw new BoxMigration.Declined("迁移前请先取回代理资源");
    }

    void changed(int x, int y, int z) {
        if (projection.writing() || pages == null || archived()) return;
        spaces.dirty(x,y,z);
        if ((!manifest.bounds().cells().isEmpty() || !manifest.aligned().isEmpty()) && y>=0 && y<256)
            cells.changed(ZoneCells.pack(x,y,z));
        ZoneBounds b = manifest.bounds();
        // The finite selection's envelope does not include mixed generated columns.
        if (index.sections().isEmpty()) return;
        if ((b.generated().isEmpty() || b.cells().isEmpty())
                && (x < b.minX - 2 || x > b.maxX + 1 || z < b.minZ - 2 || z > b.maxZ + 1)) return;
        pages.changed(x, y, z);
        pages.changed(x + 1, y, z);
        pages.changed(x - 1, y, z);
        pages.changed(x, y + 1, z);
        pages.changed(x, y - 1, z);
        pages.changed(x, y, z + 1);
        pages.changed(x, y, z - 1);
    }

    void capabilityChanged(long pos) { projection.changed(pos); }
    BoxWire.Stock stock(long pos, Kind kind, int face) {
        return projection.stock(pos, kind, face);
    }
    void pull(long pos, int face, Resource sample) { projection.pull(pos, face, sample); }

    void tick() throws Exception {
        requireThread();
        if (archived()) return;
        lighting.flush(this);
        drops.tick(manifest.bounds(),manifest.layoutRevision(),live() && manifest.state() == BlockBoxManifest.State.ACTIVE,!saving());
        long now = System.nanoTime();
        if (!cells.waitingForReceipt() && now - lastPoll >= (projection.ready() ? 750_000_000L : 150_000_000L)) {
            lastPoll = now;
            BoxMigration.refresh(this);
            spaces.refresh();
            if (archived()) return;
            if (!special() || WorldAccess.mayPublish()) projection.advanceMigration();
        }
        try {
            projection.tick(ZoneLocalSession.boxLink());
            spaces.publish();
            ports.tick();
            owner.runtime.bridge().diagnostics.remove("zoneBoxProjection");
        } catch (RuntimeException invalid) {
            owner.runtime.bridge().diagnostics.put("zoneBoxProjection", invalid.toString());
        }
    }

    @Override public void close() {
        ports.close();
        projection.close();
        tickets.close();
        mount.close();
    }
}
