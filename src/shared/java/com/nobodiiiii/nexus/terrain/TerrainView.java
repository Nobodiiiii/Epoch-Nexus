package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.terrain.TerrainSection.Detail;
import com.nobodiiiii.nexus.zone.GeneratedColumns;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static com.nobodiiiii.nexus.terrain.TerrainWire.Request;
import static com.nobodiiiii.nexus.zone.ZoneSpatialIndex.CELLS;

/**
 * One integrated server's environment for a single authenticated overworld lease.
 * All methods except the immutable presence snapshot run on that server thread.
 * Looking up a coordinate never calls the network, generates chunks or takes chunk tickets.
 */
public final class TerrainView implements TerrainWire.Receiver {
    public interface Source {
        default boolean online() { return true; }
        default boolean bound(ZoneBounds bounds,int cx,int cz) { return true; }
        /** Private native storage has no corresponding terrain page on the other side. */
        default boolean localColumn(ZoneBounds bounds, int cx, int cz) { return false; }
        /** A shared storage column can contain aligned claims omitted by the terrain mask. */
        default UUID storageColumn(int cx,int cz) { return null; }
        default boolean ownsStorage(int x,int y,int z) { return false; }
        /** Check residency without loading. Must cover exactly the instance's own build height. */
        boolean loaded(Section section);
        /** Raw, non-loading access to a resident native palette. No collision or capability discovery. */
        default TerrainPage.Reader base(Section section) { return null; }
        /** Public optical properties for cross-instance native light propagation and AO. */
        default boolean hasOptics() { return false; }
        default OpticalPage.Reader optics(Section section) { return null; }
        /** Delivered on the owner thread after an atomic OpticalSnapshot revision is published. */
        default void opticsChanged(Section section, BitSet cells, OpticalPage previous, OpticalPage current) {}
        /** Called only for native cells, outside any virtual read context. */
        TerrainCell sample(int x, int y, int z);
        /** Revoke cached interfaces when a remote provider disappears or changes identity. */
        default void providerChanged(int x, int y, int z) {}
        default void providerRevoked(long position,long through) {}
        /** Delivered after a complete batch, never while the directory is partly updated. */
        default void invalidated(Section section) {}
    }

    /** Packed native light for engines reporting dirty sections instead of cells. */
    public interface LightSource { int light(int x,int y,int z); }

    private static final int LIMIT = 4096, WARM_LIMIT = LIMIT - 512, EXPIRE = 300, RENEW = 80, RETRY = 20;
    private static final long CACHE_BYTES = 128L << 20;
    private static final AtomicLong SERIAL = new AtomicLong();
    private static final int MAX_BATCH = 8, CAPTURE_CELLS = 32768;
    private static final long READ_NS = 1_000_000L, CAPTURE_NS = 2_000_000L;
    private final Source source;
    private final boolean special;
    private final GameVersion.Height peerHeight;
    private final TerrainAtlas atlas;
    private final OpticalAtlas optics;
    private final TerrainRetention retention=new TerrainRetention();
    private ZoneBounds bounds;
    private long layout, tick, memory;
    private long appendBase; // Last revision not reached solely by adding unowned columns.
    private int classifiedX=Integer.MIN_VALUE, classifiedY, classifiedZ;
    private boolean localSection;

    private static final class Entry {
        final UUID space;
        Request request;
        Detail cells;
        TerrainSection collision;
        long colliderBase;
        BitSet colliderEdits;
        void edited(BitSet bits) {
            if (bits==null) {
                colliderBase=0;
                colliderEdits=null;
            } else if (colliderBase!=0) {
                if (colliderEdits==null) colliderEdits=new BitSet();
                colliderEdits.or(bits);
            }
        }
        long requestedLayout, used, renew, bytes, patchBytes, applied, revision, confirmed, confirmedMillis, retryCollision;
        boolean urgent, renewing, expired, awaitingPatch;
        Entry(Section section,UUID space) {
            this.space=space;
            request = new Request(section, SERIAL.incrementAndGet());
        }
    }

    private final LinkedHashMap<Section,Entry> cache = new LinkedHashMap<>(128,.75f,true);
    private final Map<Section,BitSet> readbacks = new HashMap<>();
    private final Set<Section> centers = new HashSet<>();
    private final Set<Section> invalidated = new LinkedHashSet<>();
    private final Set<Long> retiredPorts = new LinkedHashSet<>();
    private final Map<Long,Long> portChanges = new LinkedHashMap<>();
    public void portChanged(long position,long through) { portChanges.put(position,through); }
    @Override public void revoked(long position,long through) { source.providerRevoked(position,through); }
    private final Set<Request> requests = new LinkedHashSet<>(), urgent = new LinkedHashSet<>(), retire = new LinkedHashSet<>();
    private Entry recent;
    private Section lookupKey;

    private Section address(int x,int y,int z) {
        var key=lookupKey;
        if (key==null || key.x()!=x || key.y()!=y || key.z()!=z) lookupKey=key=new Section(x,y,z);
        return key;
    }

    // Producer metadata never holds native state objects. One capture spans ticks.
    private static final class Subscription {
        final UUID space;
        Request request;
        long acceptedLayout, renewed, refreshed, delivered, baselineAt;
        // Dirty positions since last exact receipt, and native edits due a delayed recheck.
        final BitSet unconfirmed=new BitSet(), verify=new BitSet(), unresolved=new BitSet();
        byte[] light;
        boolean baseline, foreground, refreshOnRenew;
        BitSet changes, layoutEdits;
        Subscription(Request request,UUID space) { this.request = request; this.space=space; }
    }
    private final Map<Section,Subscription> subscribers = new LinkedHashMap<>();
    // Aligned storage claims can change without a terrain mask edit.
    private final Set<Section> storagePages = new HashSet<>(), storageSubscriptions = new HashSet<>();
    private final Map<Subscription,BitSet> tileChanges = new LinkedHashMap<>();
    private final Set<Subscription> waiting = new LinkedHashSet<>(), changes = new LinkedHashSet<>(),
        demand = new LinkedHashSet<>(), refresh = new LinkedHashSet<>(), confirmations = new LinkedHashSet<>(),
        urgentConfirmations = new LinkedHashSet<>();
    private final Set<Subscription> suspended = new LinkedHashSet<>();
    private int turn;
    private long lastRefresh;
    private Subscription current;
    private BitSet sampling;
    private BitSet remainingEdits;
    private boolean scanningLight;
    private long pageCost;
    private int next;
    private final TerrainCell[] scratch = new TerrainCell[CELLS];
    private final BitSet deferred = new BitSet();
    private byte[] output;
    private List<Presence> peerBodies = List.of(), sentBodies = List.of();
    private long lastBody, lastSent;
    private final Map<ChunkKey,ColumnDemand> collisionColumns=new HashMap<>();
    // The main level leases explicitly assigned columns to their generated owner.
    // In the opposite direction only the active player's native watches qualify.
    // A guest carrier, pyramid neighbour or incoming region ticket is not a watch.
    private final Map<ChunkKey,ColumnDemand> generatedResidents=new HashMap<>();
    private boolean residentsChanged,sentWithRequests;
    private Map<ChunkKey,ColumnDemand> sentColumns=Map.of(), peerColumns=Map.of();
    private long sentColumnsAt, sentColumnsLayout, peerColumnsAt;
    private long hits, misses, captured, received, sent, evictions;
    private int failedSamples;
    private String lastSampleError = "";

    public TerrainView(Source source, boolean special, ZoneBounds bounds, long layout) {
        this(source, special, bounds, layout, new GameVersion.Height(ZoneBounds.MIN_BOX_Y, ZoneBounds.MAX_BOX_Y));
    }

    public TerrainView(Source source, boolean special, ZoneBounds bounds, long layout, GameVersion.Height peerHeight) {
        this.source = Objects.requireNonNull(source);
        this.special = special;
        this.peerHeight = Objects.requireNonNull(peerHeight);
        this.bounds = Objects.requireNonNull(bounds);
        this.layout = layout;
        this.appendBase = layout;
        this.atlas = new TerrainAtlas(this,source,peerHeight);
        this.optics = new OpticalAtlas(this,source,peerHeight);
    }

    public long layout() { return layout; }
    public boolean special() { return special; }
    public ZoneBounds bounds() { return bounds; }
    public OpticalSnapshot opticalSnapshot() { return optics.snapshot(); }
    public void clearOptics() { optics.clearConsumer(); }
    public int pages() { return cache.size(); }
    public int subscriptions() { return subscribers.size(); }
    public long memory() { return detailMemory() + atlas.memory() + optics.memory() + retention.memory(); }
    private long detailMemory() {
        return memory + cache.size()*320L + subscribers.size()*(source instanceof LightSource ? 7168L : 3072L)
            + (requests.size()+urgent.size()+retire.size()+centers.size())*96L + readbacks.size()*624L
            + (output==null ? 0 : output.length);
    }
    void release(TerrainPage page) { if (page!=null) retention.release(page,page.bytes()); }
    long heldBytes() { return retention.memory(); }
    private boolean release(Entry entry) {
        entry.collision = null;
        entry.retryCollision = 0;
        return retention.release(entry.cells,entry.bytes);
    }
    public int publishedPages() { return atlas.size(); }
    void residentColumn(int cx,int cz) {
        if (!special && bounds.generated().contains(cx,cz)
                && generatedResidents.put(new ChunkKey(cx,cz),ColumnDemand.FULL)==null) residentsChanged=true;
    }
    public void playerColumns(Set<ChunkKey> watched) {
        if (!special) throw new IllegalStateException("Player watches require a native guest");
        residentsChanged |= generatedResidents.keySet().retainAll(watched);
        for (var key:watched) {
            if (bounds.classifyColumn(key.x,key.z)!=ZoneBounds.RegionRelation.OUTSIDE
                    || !source.bound(bounds,key.x,key.z) || source.storageColumn(key.x,key.z)!=null
                    || source.localColumn(bounds,key.x,key.z)) {
                residentsChanged |= generatedResidents.remove(key)!=null;
            } else if (generatedResidents.put(key,ColumnDemand.FULL)==null) residentsChanged=true;
        }
    }
    public void loaded(int cx,int cz,int firstSection,int endSection) {
        residentColumn(cx,cz);
        atlas.load(cx,cz,firstSection,endSection);
        optics.load(cx,cz,firstSection,endSection);
    }
    public long sampled() { return captured; }
    /** Called once before tick() to avoid sampling unsendable moving bounds. */
    public boolean presenceDue() { return tick+1-lastSent>=2; }
    public List<Presence> peerBodies() { return peerBodies; }
    public Map<ChunkKey,ColumnDemand> peerCollisionTickets() { return peerColumns; }

    public String stats() {
        return "pages=" + pages() + ",bytes=" + memory() + ",heldBytes="+heldBytes()+",subscriptions=" + subscriptions()
            + ",hits=" + hits + ",misses=" + misses + ",sampled=" + captured + ",errors=" + failedSamples + lastSampleError
            + ",evictions=" + evictions + ",rx=" + received + ",tx=" + sent + "," + atlas.stats()
            + (source.hasOptics() ? "," + optics.stats() : "")
            + ",confirmPending=" + (confirmations.size()+urgentConfirmations.size())
            + ",capturePending=" + (waiting.size()+changes.size()+demand.size()+refresh.size()+(current==null ? 0 : 1))
            + ",captureSuspended=" + suspended.size()
            + ",deferredCells=" + deferredCells + ",collisionColumns=" + sentColumns.size()
            + ",peerCollisionColumns=" + peerColumns.size();
    }

    // An edited cell can change its own section and a neighbour's exterior.
    // unchanged() also tests the six faces of each of those sections.
    private static Set<Section> affectedSections(ZoneBounds previous,ZoneBounds next,Map<Section,BitSet> corrections) {
        if (previous.terrain()!=next.terrain()) return null;
        var delta=previous.cells().xor(next.cells());
        var edited=delta.sections();
        if (edited.size()>32 || delta.size()>128) return null;
        var affected=new LinkedHashSet<Section>();
        for (var key:edited) {
            var bits=delta.mask(key);
            for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1)) {
                int x=key.blockX(i), y=key.blockY(i), z=key.blockZ(i);
                correction(corrections,x,y,z);
                correction(corrections,x-1,y,z); correction(corrections,x+1,y,z);
                correction(corrections,x,y-1,z); correction(corrections,x,y+1,z);
                correction(corrections,x,y,z-1); correction(corrections,x,y,z+1);
            }
            for (int x=-2;x<=2;x++) for (int y=-2;y<=2;y++) for (int z=-2;z<=2;z++)
                if (Math.abs(x)+Math.abs(y)+Math.abs(z)<=2) affected.add(key.offset(x,y,z));
        }
        var before=previous.spatial();
        var after=next.spatial();
        affected.removeIf(key -> after.unchanged(before,key));
        return affected;
    }

    private static GeneratedColumns generatedDelta(ZoneBounds before,ZoneBounds after) {
        if (before.manual()!=after.manual() || before.generated()==after.generated()
                || !before.cells().equals(after.cells())) return null;
        return before.generated().xor(after.generated());
    }

    /** Coalesce the run and adjoining faces before expanding the vertical dimension. */
    private static Set<Section> generatedSections(GeneratedColumns delta) {
        var runs=new LinkedHashSet<ChunkKey>();
        int end=ChunkKey.LIMIT;
        delta.forEach(-end,-end,end,end,(x,z)->{
            runs.add(new ChunkKey(x,z));
            if (x>-end) runs.add(new ChunkKey(x-1,z));
            if (x+1<end) runs.add(new ChunkKey(x+1,z));
            if (z>-end) runs.add(new ChunkKey(x,z-1));
            if (z+1<end) runs.add(new ChunkKey(x,z+1));
        });
        var sections=new LinkedHashSet<Section>(runs.size()*32);
        for (var key:runs) for (int y=ZoneBounds.MIN_BOX_Y>>4;y<ZoneBounds.MAX_BOX_Y>>4;y++)
            sections.add(new Section(key.x,y,key.z));
        return sections;
    }

    private static void correction(Map<Section,BitSet> edits,int x,int y,int z) {
        edits.computeIfAbsent(new Section(x>>4,y>>4,z>>4),k -> new BitSet()).set(ZoneSpatialIndex.local(x,y,z));
    }

    /** A sparse edit affects only modified masks and their touching faces. On the same ordered
     * connection, refresh retained interests so a delayed peer can catch up after adopting the edit. */
    public void relayout(ZoneBounds shape, long revision) {
        if (layout == revision && bounds == shape) return;
        var previous = bounds;
        long prior = layout;
        bounds = shape;
        classifiedX=Integer.MIN_VALUE;
        layout = revision;
        var corrections=new HashMap<Section,BitSet>();
        var affected=affectedSections(previous,shape,corrections);
        boolean sparse=affected!=null;
        var delta=sparse ? null : generatedDelta(previous,shape);
        // A removal, an intervening cell edit (including a silent pin), or a changed
        // manual mask cannot use the append path. Check the actual bitmap difference.
        boolean append=delta!=null && !delta.isEmpty() && shape.generated().size()-previous.generated().size()==delta.size()
            && revision-prior==2L*delta.size() && previous.retained().equals(shape.retained());
        if (delta!=null) affected=generatedSections(delta);
        // Either peer may adopt several revisions in one turn. Keep the same face
        // invalidations as a combined edit so removed baselines are republished.
        atlas.relayout(previous,affected);
        optics.relayout(previous,affected,append ? delta : null);
        if (append) suspendCaptures();
        else {
            appendBase=revision;
            var discard=new LinkedHashSet<>(waiting);
            discard.addAll(demand);
            discard.addAll(changes);
            discard.addAll(refresh);
            discard.addAll(tileChanges.keySet());
            discard.addAll(suspended);
            if (current!=null) discard.add(current);
            for (var sub:discard) cancel(sub);
        }
        if (affected==null) {
            var before = previous.spatial();
            var after = shape.spatial();
            affected=new LinkedHashSet<>(subscribers.keySet());
            affected.addAll(cache.keySet());
            affected.removeIf(key -> after.unchanged(before,key) && !rebound(previous,key));
        }
        affected.addAll(storageSubscriptions);
        affected.addAll(storagePages);
        for (var key:affected) {
            var sub=subscribers.get(key);
            if (sparse && !storageSubscriptions.contains(key) && !storagePages.contains(key) && !rebound(previous,key)) {
                // A retained page is still subject to its original expiry and
                // receipt. Never promote its age merely because ownership moved.
                var edits=corrections.get(key);
                invalidated.add(key);
                if (sub!=null && edits!=null) {
                    if (sub.layoutEdits==null) sub.layoutEdits=new BitSet();
                    sub.layoutEdits.or(edits);
                }
                var retained=cache.get(key);
                if (retained!=null && foreignSection(key.x(),key.y(),key.z())) {
                    if (edits!=null) {
                        if (retained.cells!=null) {
                            if (release(retained)) retained.cells=new Detail(retained.cells);
                            retained.edited(null);
                            for (int i=edits.nextSetBit(0);i>=0;i=edits.nextSetBit(i+1)) {
                                if (retained.cells.get(i).ports()!=0)
                                    retiredPorts.add(ZoneCells.pack(key.blockX(i),key.blockY(i),key.blockZ(i)));
                                retained.cells.set(i,TerrainCell.UNKNOWN);
                            }
                            retained.revision=SERIAL.incrementAndGet();
                        }
                        retained.awaitingPatch=true;
                    }
                    renewLayout(retained);
                    continue;
                }
                if (retained==null) continue;
                // The section is now entirely local. Its producer direction
                // can still have a live subscription on the other endpoint.
                sub=null;
            }
            if (sub!=null) cancel(sub);
            var e=cache.remove(key);
            if (e!=null) {
                invalidate(key,e);
                storagePages.remove(key);
                requests.remove(e.request);
                urgent.remove(e.request);
                readbacks.remove(key);
                release(e);
                memory-=e.bytes;
            }
        }
        confirmations.clear();
        urgentConfirmations.clear();
        retire.clear();
        centers.clear();
        recent = null;
        peerBodies = sentBodies = List.of();
        collisionColumns.clear();
        if (!special && !generatedResidents.isEmpty() && previous.generated()!=shape.generated()
                && (previous.manual()!=shape.manual() || previous.generated().size()>=shape.generated().size()))
            residentsChanged |= generatedResidents.keySet().removeIf(k->!shape.generated().contains(k.x,k.z));
        if (!peerColumns.isEmpty()) retainCollisionTickets(new LinkedHashMap<>(peerColumns));
    }

    public boolean remote(int x, int y, int z) {
        return TerrainWire.valid(x >> 4, y >> 4, z >> 4) && bounds.ownsBlock(x,y,z) != special
            && !(special && source.localColumn(bounds, x >> 4, z >> 4));
    }

    /** Only the immutable terrain mask is cached. Adapters must still exclude
     * borrowed supports and independently bound storage columns on each read. */
    public boolean localSection(int cx,int sy,int cz) {
        if (classifiedX!=cx || classifiedY!=sy || classifiedZ!=cz) {
            localSection=bounds.classifySection(cx,sy,cz)==(special
                ? ZoneBounds.RegionRelation.INSIDE : ZoneBounds.RegionRelation.OUTSIDE);
            classifiedX=cx;
            classifiedY=sy;
            classifiedZ=cz;
        }
        return localSection;
    }

    private boolean foreignSection(int x, int y, int z) {
        if (!TerrainWire.valid(x,y,z) || !peerHeight.includes(y)) return false;
        return !localSection(x,y,z) && !(special && source.localColumn(bounds, x, z));
    }

    boolean rebound(ZoneBounds previous,Section key) {
        return !Objects.equals(previous.storageSpace(key.x(),key.z()),bounds.storageSpace(key.x(),key.z()));
    }

    public enum Status { LOCAL, READY, MISSING, UNLOADED, EXPIRED, OUT_OF_HEIGHT, OFFLINE, UNBOUND }

    /** Pin a stable base/detail pair on the owner thread. Looking at a section never subscribes. */
    public TerrainSection section(Section key) {
        if (!TerrainWire.valid(key.x(),key.y(),key.z()) || (special && source.localColumn(bounds,key.x(),key.z()))
            || bounds.classifySection(key.x(),key.y(),key.z())==(special ? ZoneBounds.RegionRelation.INSIDE
                : ZoneBounds.RegionRelation.OUTSIDE)) return null;
        if (!source.online() || !source.bound(bounds,key.x(),key.z())) return new TerrainSection(bounds,key,special,null,null,0,0,retention);
        return pin(key,cache.get(key));
    }

    private TerrainSection pin(Section key,Entry detail) {
        return pin(key,detail,null);
    }

    private TerrainSection pin(Section key,Entry detail,BitSet pendingBase) {
        var base = atlas.entry(key.x(),key.y(),key.z());
        return new TerrainSection(bounds,key,special,atlas.fresh(base) ? base.page() : null,
            fresh(detail) ? detail.cells : null,base==null ? 0 : base.sequence(),base==null ? 0 : base.generation(),
            retention,0,null,pendingBase);
    }

    /** Refresh a client snapshot after a receipt without touching network interest.
     * A base palette can predate the RPC. Never let its old air override a write. */
    public TerrainSection movementSnapshot(Section key) {
        if (!foreignSection(key.x(),key.y(),key.z()) || !source.online() || !source.bound(bounds,key.x(),key.z())) return null;
        return pinMovement(key,cache.get(key));
    }

    private TerrainSection pinMovement(Section key,Entry detail) {
        return pin(key,detail,readbacks.isEmpty() ? null : readbacks.get(key));
    }

    /** Movement consumes individual cells, even if an unrelated cell in the same
     * section cannot be sampled. Only the server thread renews the interest. */
    public TerrainSection movementSection(Section key, boolean foreground) {
        int x=key.x(), y=key.y(), z=key.z();
        if (!foreignSection(x,y,z) || !source.online() || !source.bound(bounds,x,z)) return null;
        var detail=touch(x,y,z,foreground);
        if (foreground && detail!=null) {
            if (detail.awaitingPatch || !fresh(detail)) demandCollision(detail,2);
            else if (tick-detail.confirmed>=RENEW/2 || System.currentTimeMillis()-detail.confirmedMillis>=2_000L)
                demandCollision(detail,RETRY);
        }
        return pinMovement(key,detail);
    }

    /** Renew a persistent collider's interest. Null delegates to the native section, revision
     * zero means wait. A base page alone cannot certify the shape of a non-air block. */
    public TerrainSection collisionSection(Section key,boolean ticking) {
        if (!foreignSection(key.x(),key.y(),key.z())) return null;
        if (source.online() && source.bound(bounds,key.x(),key.z())) {
            // Only actual native physics tickets reach this path. Detail reads, movement
            // queries and prefetch share the page cache but cannot request a chunk load.
            if (source.storageColumn(key.x(),key.z())==null)
                collisionColumns.merge(new ChunkKey(key.x(),key.z()),ticking ? ColumnDemand.TICKING : ColumnDemand.FULL,ColumnDemand::merge);
            var entry = touch(key.x(),key.y(),key.z(),true);
            if (fresh(entry)) {
                if (entry.collision == null) {
                    var page = new TerrainSection(bounds,key,special,null,entry.cells,entry.revision,0,retention,
                        entry.colliderBase,entry.colliderEdits);
                    if (page.completeCollider()) {
                        entry.collision=page;
                        entry.colliderBase=entry.revision;
                        entry.colliderEdits=null; // ownership of the mask moved to the immutable page
                    } else entry.collision=pendingCollision(key);
                }
                // Renew a live collider early on either clock. Only an ordered
                // receipt or actual samples can extend its validity.
                if (entry.collision.revision()==0 || tick-entry.confirmed>=RENEW/2
                        || System.currentTimeMillis()-entry.confirmedMillis>=2_000L)
                    demandCollision(entry,entry.collision.revision()==0 ? 2 : RETRY);
                return entry.collision;
            }
            if (entry!=null) demandCollision(entry,2);
        }
        return pendingCollision(key);
    }

    private void demandCollision(Entry entry,int interval) {
        if (entry.retryCollision>tick && entry.retryCollision<=tick+interval) return;
        requests.remove(entry.request);
        urgent.add(entry.request);
        entry.retryCollision=tick+interval;
    }

    private TerrainSection pendingCollision(Section key) {
        return new TerrainSection(bounds,key,special,null,null,0,0,retention);
    }

    /** Only native ticket centers, never the chunks loaded by their propagation.
     * A partial hand-edited column continues to use its projection tickets. */
    public void regionTickets(Map<ChunkKey,ColumnDemand> columns) {
        for (var entry:columns.entrySet()) {
            var key=entry.getKey();
            boolean remote=special ? bounds.classifyColumn(key.x,key.z)==ZoneBounds.RegionRelation.OUTSIDE
                : bounds.generated().contains(key.x,key.z);
            if (remote && source.bound(bounds,key.x,key.z) && source.storageColumn(key.x,key.z)==null
                    && !source.localColumn(bounds,key.x,key.z))
                collisionColumns.merge(key,entry.getValue(),ColumnDemand::merge);
        }
    }

    @Override public void collisionTickets(Map<ChunkKey,ColumnDemand> columns) {
        retainCollisionTickets(columns);
        peerColumnsAt=tick;
    }

    private void retainCollisionTickets(Map<ChunkKey,ColumnDemand> columns) {
        var foreign=special ? ZoneBounds.RegionRelation.OUTSIDE : ZoneBounds.RegionRelation.INSIDE;
        columns.keySet().removeIf(c -> bounds.classifyColumn(c.x,c.z)==foreign
            || !source.bound(bounds,c.x,c.z) || source.storageColumn(c.x,c.z)!=null
            || source.localColumn(bounds,c.x,c.z));
        if (!columns.equals(peerColumns)) peerColumns=Map.copyOf(columns);
    }

    private void publishCollisionTickets(Predicate<byte[]> outbound) {
        // The last release may have reached a peer already on the next layout.
        // Replay even an empty snapshot once its layout fence has opened.
        Map<ChunkKey,ColumnDemand> wanted=collisionColumns;
        if (!generatedResidents.isEmpty()) {
            if (collisionColumns.isEmpty()) {
                if (!residentsChanged && sentColumns.size()==generatedResidents.size()
                        && sentColumnsLayout==layout && tick-sentColumnsAt<RENEW && !sentWithRequests) return;
                wanted=generatedResidents;
            } else generatedResidents.forEach((key,demand)->collisionColumns.merge(key,demand,ColumnDemand::merge));
        }
        if (atlas.peerReady() && (residentsChanged || !wanted.equals(sentColumns)
                || sentColumnsAt!=0 && sentColumnsLayout!=layout
                || !wanted.isEmpty() && tick-sentColumnsAt>=RENEW)
                && send(outbound,TerrainWire.collisionTickets(layout,wanted))) {
            sentColumns=Map.copyOf(wanted);
            sentWithRequests=wanted!=generatedResidents && !wanted.isEmpty();
            residentsChanged=false;
            sentColumnsAt=tick;
            sentColumnsLayout=layout;
        }
        collisionColumns.clear();
    }

    /** No requests or native loads. A public identity does not imply availability of dynamic fields. */
    public Status status(int x,int y,int z) {
        if (!remote(x,y,z)) return Status.LOCAL;
        if (!source.online()) return Status.OFFLINE;
        if (!source.bound(bounds,x>>4,z>>4)) return Status.UNBOUND;
        if (!peerHeight.includes(y>>4)) return Status.OUT_OF_HEIGHT;
        var key = new Section(x>>4,y>>4,z>>4);
        var base = atlas.entry(key.x(),key.y(),key.z());
        var detail = cache.get(key);
        int index = ZoneSpatialIndex.local(x,y,z);
        if (fresh(detail) && detail.cells.get(index)!=TerrainCell.UNKNOWN) return Status.READY;
        if (base==null) return detail!=null && detail.cells!=null ? Status.EXPIRED : Status.MISSING;
        if (base.page()==null) return Status.UNLOADED;
        if (!atlas.fresh(base)) return Status.EXPIRED;
        return base.page().get(index)==TerrainCell.UNKNOWN ? Status.MISSING : Status.READY;
    }

    private static boolean currentTime(long timestamp) {
        long age=System.currentTimeMillis()-timestamp;
        return age>=0 && age<8_000L;
    }

    private boolean fresh(Entry entry) {
        return entry!=null && entry.cells!=null && tick-entry.confirmed<160 && currentTime(entry.confirmedMillis);
    }

    /** Null delegates to native storage. A first read of a published state has no network side effect. */
    public TerrainCell read(int x, int y, int z) {
        return read(x,y,z,false,true);
    }

    /** Explicitly request optional shape, light and provider data on demand. */
    public TerrainCell detail(int x,int y,int z) {
        return read(x,y,z,true,true);
    }

    /** Keep a capability interest even if the first lookup was a synchronous call.
     * A private storage column must use its space owner, never the ordinary grid. */
    public TerrainCell portDetail(long position) {
        int x=ZoneCells.x(position), y=ZoneCells.y(position), z=ZoneCells.z(position);
        return read(x,y,z,true,source.storageColumn(x>>4,z>>4)==null);
    }

    /** Ordinary native observations share a background subscription. The caller
     * has already excluded native storage, including captured writes. Private
     * storage must never borrow a base page at the same numeric address. */
    public TerrainCell observe(int x,int y,int z,boolean dynamic) {
        return read(x,y,z,dynamic,false);
    }

    private TerrainCell read(int x, int y, int z,boolean dynamic,boolean foreground) {
        boolean storage=!foreground && source.storageColumn(x>>4,z>>4)!=null;
        if (!storage && !remote(x,y,z)) return null;
        if (storage && (!TerrainWire.valid(x>>4,y>>4,z>>4) || source.ownsStorage(x,y,z))) return null;
        if (!source.online() || !peerHeight.includes(y >> 4) || !source.bound(bounds,x>>4,z>>4)) {
            Count.WORLD_UNBOUND.hit();
            return TerrainCell.UNKNOWN;
        }
        int index = ZoneSpatialIndex.local(x,y,z);
        if (!dynamic && !storage && !awaitingWrite(x,y,z)) {
            var base = atlas.entry(x>>4,y>>4,z>>4);
            if (atlas.fresh(base)) {
                Entry detail = recent;
                if (detail==null || detail.request.section().x()!=x>>4 || detail.request.section().y()!=y>>4
                    || detail.request.section().z()!=z>>4)
                    detail = cache.isEmpty() ? null : cache.get(address(x>>4,y>>4,z>>4));
                if (!fresh(detail) || detail.cells.get(index)==TerrainCell.UNKNOWN) {
                    var cell=base.page().get(index);
                    if (foreground || cell!=TerrainCell.UNKNOWN) {
                        hits++;
                        return cell;
                    }
                }
            }
        }
        var entry = touch(x >> 4, y >> 4, z >> 4, foreground);
        if (!fresh(entry)) {
            misses++;
            if (entry == null || entry.cells == null) Count.WORLD_PAGE_MISS.hit();
            else Count.WORLD_STALE.hit();
            return TerrainCell.UNKNOWN;
        }
        hits++;
        return entry.cells.get(index);
    }

    /** Renew a display interest without sharing live cache arrays with the render thread.
     * A replacement baseline after eviction must differ even if its wire count starts over. */
    public long displayRevision(Section section) {
        if (!source.online() || !source.bound(bounds,section.x(),section.z())) return 0;
        if (!foreignSection(section.x(), section.y(), section.z())) return 0;
        var entry = touch(section.x(), section.y(), section.z(), false);
        return !fresh(entry) ? 0 : entry.revision;
    }

    /** Coalesce all loaded creatures by occupied 16³ section. This is a warm set, never a read radius. */
    public void prefetch(int x, int y, int z) {
        int cx = x >> 4, cy = y >> 4, cz = z >> 4;
        if (!centers.add(new Section(cx,cy,cz))) return;
        for (int layer = 0; layer < 3; layer++) {
            int sy = layer == 0 ? cy : layer == 1 ? cy-1 : cy+1;
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                if (foreignSection(cx+dx,sy,cz+dz)) touch(cx+dx,sy,cz+dz,false);
        }
    }

    /** Test the swept body and its support before stepping. Never query or wait for an unbounded teleport. */
    public boolean ready(double x0, double y0, double z0, double x1, double y1, double z1) {
        if (!(x1 >= x0 && y1 >= y0 && z1 >= z0 && x1-x0 <= 128 && y1-y0 <= 128 && z1-z0 <= 128
            && x0 >= -30000000 && x1 <= 30000000 && z0 >= -30000000 && z1 <= 30000000)) return false;
        int lx = (int)Math.floor(x0), ly = Math.max(ZoneBounds.MIN_BOX_Y, (int)Math.floor(y0)), lz = (int)Math.floor(z0);
        int hx = (int)Math.floor(x1), hy = Math.min(ZoneBounds.MAX_BOX_Y - 1, (int)Math.floor(y1)), hz = (int)Math.floor(z1);
        boolean ok = true;
        for (int cx = lx >> 4; cx <= hx >> 4; cx++) for (int cz = lz >> 4; cz <= hz >> 4; cz++)
            for (int cy = ly >> 4; cy <= hy >> 4; cy++) {
                // A build-height limit is permanent. No page can arrive for it, so the
                // readiness gate cannot defer a mover waiting for such a section.
                if (!foreignSection(cx,cy,cz)) continue;
                // A distant single block in the same section must never stall a local mob.
                if (bounds.classifySection(cx,cy,cz) == ZoneBounds.RegionRelation.MIXED
                    && !overlaps(lx,ly,lz,hx,hy,hz,cx,cy,cz,null)) continue;
                if (!source.online() || !source.bound(bounds,cx,cz)) return false;
                var e = touch(cx,cy,cz,true);
                if (!fresh(e) || overlaps(lx,ly,lz,hx,hy,hz,cx,cy,cz,e.cells)) ok = false;
            }
        return ok;
    }

    private boolean overlaps(int lx,int ly,int lz,int hx,int hy,int hz,int cx,int cy,int cz,Detail cells) {
        int mx = Math.min(hx,cx*16+15), my = Math.min(hy,cy*16+15), mz = Math.min(hz,cz*16+15);
        for (int y = Math.max(ly,cy*16); y <= my; y++)
            for (int z = Math.max(lz,cz*16); z <= mz; z++)
                for (int x = Math.max(lx,cx*16); x <= mx; x++)
                    if ((cells==null || cells.get(ZoneSpatialIndex.local(x,y,z))==TerrainCell.UNKNOWN)
                        && bounds.ownsBlock(x,y,z) != special) return true;
        return false;
    }

    private Entry touch(int x, int y, int z, boolean foreground) {
        Entry e = recent;
        UUID space=source.storageColumn(x,z);
        if (e == null || e.request.section().x() != x || e.request.section().y() != y || e.request.section().z() != z
                || !Objects.equals(space,e.space)) {
            var section = address(x,y,z);
            e = cache.get(section);
            if (e!=null && !Objects.equals(space,e.space)) {
                invalidate(section,e);
                evict(e);
                e=null;
            }
            if (e == null) {
                if (cache.size() >= (foreground ? LIMIT : WARM_LIMIT)) {
                    var old = cache.values().iterator().next();
                    if (old.used == tick || !foreground && tick - old.used < 2) return null;
                    evict(old);
                }
                e = new Entry(section,space);
                cache.put(section,e);
                if (space!=null) storagePages.add(section);
            }
            recent = e;
        }
        renewLayout(e);
        e.used = tick;
        if (foreground && e.cells == null && !e.urgent) {
            e.urgent = true;
            requests.remove(e.request);
            urgent.add(e.request); // Promote a warm request even if it has already reached the producer.
            e.renew = tick + RETRY;
        }
        // A slow save can exhaust the wall-clock lease without consuming
        // simulation ticks. Retain the immutable baseline but never serve it stale.
        if (e.cells!=null && !e.renewing && System.currentTimeMillis()-e.confirmedMillis>=4_000L) {
            e.renewing=true;
            e.renew=tick;
        }
        if (tick >= e.renew) {
            if (e.urgent) urgent.add(e.request);
            else if (!urgent.contains(e.request)) requests.add(e.request);
            e.renew = tick + (e.cells == null ? RETRY : RENEW);
        }
        return e;
    }

    // Renew hot pages on first touch. The periodic cache pass covers every
    // remaining lease without walking the entire LRU on each single-cell edit.
    private void renewLayout(Entry e) {
        if (e.requestedLayout==layout) return;
        e.requestedLayout=layout;
        if (e.urgent) urgent.add(e.request);
        else if (!urgent.contains(e.request)) requests.add(e.request);
        e.renew=tick+RETRY;
    }

    private void evict(Entry e) {
        release(e);
        if (recent == e) recent = null;
        cache.remove(e.request.section());
        if (e.space!=null) storagePages.remove(e.request.section());
        readbacks.remove(e.request.section());
        requests.remove(e.request);
        urgent.remove(e.request);
        if (retire.size() < LIMIT) retire.add(e.request);
        memory -= e.bytes;
        evictions++;
    }

    private void invalidate(Section key,Entry entry) {
        invalidated.add(key);
        if (entry!=null && entry.cells!=null) for (int i=0; i<CELLS; i++) if (entry.cells.get(i).ports()!=0)
            retiredPorts.add(ZoneCells.pack(key.blockX(i),key.blockY(i),key.blockZ(i)));
    }

    /** Only the actual written cell needs a synchronous read after its grant
     * closes. An older base or a patch for another position cannot clear it. */
    public boolean awaitingWrite(int x,int y,int z) {
        if (readbacks.isEmpty()) return false;
        var mask=readbacks.get(address(x>>4,y>>4,z>>4));
        return mask!=null && mask.get(ZoneSpatialIndex.local(x,y,z));
    }

    /** The synchronous writer and the terrain stream use different connections.
     * A page queued before the receipt must not reintroduce the old collider. */
    public void remoteChanged(int x,int y,int z) {
        var space=source.storageColumn(x>>4,z>>4);
        if (space==null ? !remote(x,y,z) : source.ownsStorage(x,y,z)) return;
        var key=new Section(x>>4,y>>4,z>>4);
        int index=ZoneSpatialIndex.local(x,y,z);
        if (touch(key.x(),key.y(),key.z(),true)!=null)
            readbacks.computeIfAbsent(key,ignored -> new BitSet()).set(index);
        amended(key,new int[]{index});
        // The RPC can overtake packets on the terrain socket. Fence even a
        // pending first page, carrying forward only a known applied cursor.
        for (var entry:forgotten.keySet()) reissue(entry);
        finishAmendments();
    }

    private void reissue(Entry entry) {
        requests.remove(entry.request);
        urgent.remove(entry.request);
        entry.request=new Request(entry.request.section(),SERIAL.incrementAndGet());
        entry.awaitingPatch=true;
        if (entry.cells==null) entry.applied=0;
        urgent.add(entry.request);
        entry.renew=tick+RETRY;
    }

    void baseChanged(Section key,boolean unloaded) {
        var entry = cache.get(key);
        invalidate(key,entry);
        if (entry==null) return;
        evict(entry);
        if (!unloaded) touch(key.x(),key.y(),key.z(),true);
    }

    /** Preserve unaffected device leases, light samples and subscription sequence. A dirty
     * cell cannot lend its old dynamic data to a newer base while the detail patch is in flight. */
    void amended(Section key,int[] changed) {
        invalidated.add(key);
        if (cache.isEmpty()) return;
        var previous=cache.get(key);
        if (previous!=null && previous.cells!=null) {
            for (int i : changed) if (previous.cells.get(i).ports()!=0)
                retiredPorts.add(ZoneCells.pack(key.blockX(i),key.blockY(i),key.blockZ(i)));
        }
        for (int i : changed) {
            int x=key.blockX(i),y=key.blockY(i),z=key.blockZ(i);
            forget(x,y,z);
            forget(x-1,y,z); forget(x+1,y,z);
            forget(x,y-1,z); forget(x,y+1,z);
            forget(x,y,z-1); forget(x,y,z+1);
        }
    }
    private final Map<Entry,BitSet> forgotten=new IdentityHashMap<>();
    private void forget(int x,int y,int z) {
        var key=new Section(x>>4,y>>4,z>>4);
        var entry=cache.get(key);
        if (entry==null || owns(entry.space,x,y,z)) return;
        // Pending baselines and already missing cells also need the serial fence.
        var bits=forgotten.computeIfAbsent(entry,ignored -> new BitSet());
        int i=ZoneSpatialIndex.local(x,y,z);
        if (entry.cells!=null && entry.cells.get(i)!=TerrainCell.UNKNOWN) bits.set(i);
    }
    void finishAmendments() {
        forgotten.forEach((entry,bits) -> {
            if (bits.isEmpty()) return;
            boolean shared=release(entry);
            entry.edited(bits);
            if (shared) entry.cells=new Detail(entry.cells);
            for (int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1)) entry.cells.set(i,TerrainCell.UNKNOWN);
            entry.revision=SERIAL.incrementAndGet();
        });
        forgotten.clear();
    }

    /** Retain work, never a packet or a partially sampled page, across a pure append.
     * The receiver still has to renew this exact serial and delivery cursor on the new
     * layout. A missed in-flight page instead takes the normal fresh-baseline path. */
    private void suspendCaptures() {
        if (current!=null) {
            suspended.add(current);
            if (current.baseline) {
                if (sampling==null || scanningLight) current.refreshOnRenew=true;
                if (sampling!=null) merge(current,sampling);
            }
            current=null;
            output=null;
        }
        tileChanges.forEach(this::merge);
        tileChanges.clear();
        for (var sub:refresh) sub.refreshOnRenew=true;
        suspended.addAll(refresh);
        suspended.addAll(waiting);
        suspended.addAll(demand);
        suspended.addAll(changes);
        refresh.clear();
        waiting.clear();
        demand.clear();
        changes.clear();
    }

    private void cancel(Subscription sub) {
        suspended.remove(sub);
        confirmations.remove(sub);
        urgentConfirmations.remove(sub);
        subscribers.remove(sub.request.section());
        if (sub.space!=null) storageSubscriptions.remove(sub.request.section());
        tileChanges.remove(sub);
        waiting.remove(sub);
        demand.remove(sub);
        refresh.remove(sub);
        changes.remove(sub);
        if (sub == current) { current = null; output = null; }
    }

    @Override public void interest(int kind, Request request, long applied) {
        var key = request.section();
        var old = subscribers.get(key);
        if (kind == TerrainWire.RELEASE) {
            if (old != null && old.request.equals(request)) cancel(old);
            return;
        }
        var space=source.storageColumn(key.x(),key.z());
        if (old!=null && !Objects.equals(space,old.space)) {
            cancel(old);
            old=null;
        }
        // A new serial with a retained cursor fences a synchronous write.
        // Re-sample every edit the reader could have missed on the old serial.
        // An evicted baseline, unload or layout gap still requires a full page.
        if (old!=null && !old.request.equals(request) && old.baseline && old.acceptedLayout==layout
                && applied>=old.baselineAt && applied<=old.delivered && old.baselineAt>0) {
            old.request=request;
            old.delivered=applied;
            merge(old,old.unconfirmed);
            if (old==current) output=null;
        }
        if (old != null && old.request.equals(request) && (old.acceptedLayout==layout || old.delivered == applied)) {
            old.acceptedLayout = layout;
            if (old.layoutEdits!=null) {
                merge(old,old.layoutEdits);
                old.layoutEdits=null;
            }
            old.renewed = tick;
            if (kind==TerrainWire.DEMAND) old.foreground=true;
            if (suspended.remove(old)) {
                if (!old.baseline) (old.foreground ? demand : waiting).add(old);
                else {
                    if (old.changes!=null) changes.add(old);
                    if (old.refreshOnRenew) refresh.add(old);
                }
                old.refreshOnRenew=false;
            }
            if (old.baseline && !source.loaded(key)) changes.add(old);
            else if (kind == TerrainWire.DEMAND && waiting.remove(old)) demand.add(old);
            else if (old.baseline) {
                if (old.delivered==applied) {
                    old.unconfirmed.clear();
                    old.baselineAt=applied;
                    if (kind==TerrainWire.DEMAND) merge(old,old.unresolved);
                    if (old!=current) {
                        if (old.foreground) {
                            confirmations.remove(old);
                            urgentConfirmations.add(old);
                        } else confirmations.add(old);
                    }
                }
                if (tick-old.refreshed>=600) {
                    // Revisit delayed shape/light effects of actual edits only.
                    merge(old,old.verify);
                    old.verify.clear();
                    old.refreshed=tick;
                }
                if (old.foreground && old!=current && (old.changes!=null || refresh.contains(old))) demand.add(old);
            }
            return;
        }
        if (old != null) cancel(old);
        // Do not let work still awaiting a new-layout receipt crowd out live interest.
        if (subscribers.size() >= LIMIT && !suspended.isEmpty()) cancel(suspended.iterator().next());
        if (subscribers.size() >= LIMIT) return;
        var sub = new Subscription(request,space);
        sub.foreground=kind==TerrainWire.DEMAND;
        sub.renewed = tick;
        sub.delivered = applied;
        subscribers.put(key, sub);
        sub.acceptedLayout=layout;
        if (space!=null) storageSubscriptions.add(key);
        (kind == TerrainWire.DEMAND ? demand : waiting).add(sub);
    }

    private void merge(Subscription sub,BitSet bits) {
        if (bits.isEmpty()) return;
        if (sub.changes==null) sub.changes=new BitSet();
        sub.changes.or(bits);
        changes.add(sub);
    }

    @Override public void confirm(Request request,long sequence,long time) {
        Entry entry = cache.get(request.section());
        if (entry==null || !entry.request.equals(request) || sequence<=entry.applied) return;
        // A confirmation has no content. It can never fill a missing patch or
        // certify an earlier clock epoch, even if the previous page is still hot.
        if (entry.cells==null || sequence!=entry.applied+1 || time<entry.confirmedMillis || !currentTime(time)) {
            baseChanged(request.section(),false);
            return;
        }
        entry.applied = sequence;
        entry.confirmed = tick;
        entry.confirmedMillis = time;
        entry.expired=entry.renewing=entry.awaitingPatch=false;
        entry.retryCollision=0;
        entry.renew=tick+RENEW;
    }

    @Override public void page(Request request, long sequence, long time, BitSet indices, TerrainCell[] cells) throws IOException {
        Entry e = cache.get(request.section());
        if (e == null || !e.request.equals(request) || sequence<=e.applied) return;
        if (!currentTime(time) || time<e.confirmedMillis || indices!=null && (e.cells==null || e.applied+1!=sequence)) {
            baseChanged(request.section(),false);
            return;
        }
        if (e.cells != null) {
            var section = request.section();
            int n = 0;
            for (int i=indices==null ? 0 : indices.nextSetBit(0); i>=0 && i<CELLS;
                    i=indices==null ? i+1 : indices.nextSetBit(i+1)) {
                var before = e.cells.get(i);
                var after = cells == null ? TerrainCell.UNKNOWN : cells[n++];
                if (!before.state().equals(after.state()) || before.flags()!=after.flags()
                    || !before.collision().equals(after.collision()) || before.fluid()!=after.fluid()) invalidated.add(section);
                if (before.ports()!=0 && (before.provider()!=after.provider() || before.ports()!=after.ports()
                    || !before.state().equals(after.state())))
                    retiredPorts.add(ZoneCells.pack(section.blockX(i),section.blockY(i),section.blockZ(i)));
            }
        }
        boolean shared=release(e);
        e.awaitingPatch=false;
        e.edited(indices);
        var mask=readbacks.get(request.section());
        if (mask!=null && cells!=null) {
            if (indices!=null) mask.andNot(indices);
            if (indices==null || mask.isEmpty()) readbacks.remove(request.section());
        }
        if (cells == null) {
            memory -= e.bytes;
            e.bytes = 0;
            e.cells = null;
            e.applied = sequence;
            e.renew = tick + RETRY;
            return;
        }
        if (indices == null) {
            memory -= e.bytes;
            e.cells = new Detail(cells);
            e.patchBytes = 0;
            e.bytes = Detail.BYTES + estimate(cells);
            memory += e.bytes;
        } else {
            // A bulk consumer may still hold the previous immutable version.
            if (shared) e.cells = new Detail(e.cells);
            int n = 0;
            for (int i = indices.nextSetBit(0); i >= 0; i = indices.nextSetBit(i+1)) e.cells.set(i,cells[n++]);
            // Recount periodically to account for geometry shared by many positions.
            long bytes = estimate(cells);
            e.bytes += bytes;
            memory += bytes;
            e.patchBytes += bytes;
            if (e.patchBytes > 65536) {
                memory -= e.bytes;
                e.bytes = Detail.BYTES;
                var seen=new IdentityHashMap<TerrainCell,Boolean>();
                for (var layer:e.cells.layers) e.bytes+=estimate(layer,seen);
                e.patchBytes = 0;
                memory += e.bytes;
            }
        }
        e.applied = sequence;
        e.confirmed = tick;
        e.confirmedMillis = time;
        e.revision = SERIAL.incrementAndGet();
        e.urgent = false;
        e.expired=e.renewing=false;
        e.renew = tick + RENEW;
        trimDetails(0);
    }

    void trimDetails(long candidate) {
        while (!cache.isEmpty() && (detailMemory()>CACHE_BYTES || memory()+candidate>320L<<20))
            evict(cache.values().iterator().next());
    }

    private static long estimate(TerrainCell[] cells) {
        return estimate(cells,new IdentityHashMap<>());
    }
    private static long estimate(TerrainCell[] cells,IdentityHashMap<TerrainCell,Boolean> seen) {
        long size = 0;
        for (var cell : cells) if (seen.put(cell,Boolean.TRUE) == null)
            size += 192 + cell.state().name().length() * 2L + 256L * cell.state().properties().size()
                + 64L * cell.collision().size();
        return size;
    }

    @Override public void bodies(List<Presence> bodies) {
        if (!peerBodies.equals(bodies)) peerBodies = bodies;
        lastBody = tick;
    }

    /** Called from native state mutations, including neighbours whose connected shape can change. */
    public void changed(int x, int y, int z) {
        atlas.changed(x,y,z);
        optics.changed(x,y,z);
        detailChanged(x,y,z);
    }

    /** Called for dynamic optical invalidations (e.g. auxiliary light, checkBlock, block entity edits). */
    public void opticsDirty(int x, int y, int z) {
        optics.changed(x,y,z);
    }

    /** Also called on an owner's native write receipt, including a no-op.
     * The other direction cannot infer which neighbours stayed unchanged. */
    public void detailChanged(int x,int y,int z) {
        if (subscribers.isEmpty()) return;
        dirty(x,y,z);
        dirty(x-1,y,z); dirty(x+1,y,z);
        dirty(x,y-1,z); dirty(x,y+1,z);
        dirty(x,y,z-1); dirty(x,y,z+1);
    }

    /** A machine can change the sides it exposes without changing block state. Recheck
     * only subscribed positions, coalescing frequent dirty notifications such as fuel use. */
    public void tileChanged(int x,int y,int z) {
        if (subscribers.isEmpty()) return;
        var sub = subscribers.get(new Section(x>>4,y>>4,z>>4));
        if (sub == null || !sub.baseline && sub != current || !owns(sub.space,x,y,z)) return;
        if (sub.acceptedLayout!=layout) { dirty(sub,x,y,z); return; }
        tileChanges.computeIfAbsent(sub,ignored -> new BitSet()).set(ZoneSpatialIndex.local(x,y,z));
    }

    private boolean owns(UUID space,int x,int y,int z) {
        return space==null ? bounds.ownsBlock(x,y,z)==special : source.ownsStorage(x,y,z);
    }

    private void dirty(int x, int y, int z) {
        var sub = subscribers.get(new Section(x >> 4,y >> 4,z >> 4));
        if (sub == null || (!sub.baseline && sub != current) || !owns(sub.space,x,y,z)) return;
        dirty(sub,x,y,z);
    }

    private void dirty(Subscription sub,int x,int y,int z) {
        if (sub.acceptedLayout<appendBase) { cancel(sub); return; }
        if (sub.changes == null) sub.changes = new BitSet(CELLS);
        int index=ZoneSpatialIndex.local(x,y,z);
        sub.changes.set(index);
        sub.verify.set(index);
        (sub.acceptedLayout==layout ? changes : suspended).add(sub);
    }

    /** A native light write with a known address needs just that cell. */
    public void lighting(int x,int y,int z) {
        if (!subscribers.isEmpty()) dirty(x,y,z);
    }

    /** Light engines propagate past the immediate neighbours, often on a later tick.
     * Coalesce their section notifications without competing with movement or sparse edits. */
    public void lighting(Section key) {
        var sub = subscribers.get(key);
        if (sub==null) return;
        if (sub.acceptedLayout<appendBase) cancel(sub);
        else if (sub.baseline || sub==current) {
            if (sub.acceptedLayout==layout) refresh.add(sub);
            else {
                sub.refreshOnRenew=true;
                suspended.add(sub);
            }
        }
    }

    public void unload(int cx, int cz) {
        if (!generatedResidents.isEmpty() && generatedResidents.remove(new ChunkKey(cx,cz))!=null) residentsChanged=true;
        atlas.unload(cx,cz);
        optics.unload(cx,cz);
        for (int y = ZoneBounds.MIN_BOX_Y >> 4; y < ZoneBounds.MAX_BOX_Y >> 4; y++) {
            var sub = subscribers.get(new Section(cx,y,cz));
            if (sub != null) {
                if (sub.acceptedLayout!=layout) { cancel(sub); continue; }
                sub.baseline = false;
                tileChanges.remove(sub);
                sub.changes = null;
                changes.remove(sub);
                waiting.remove(sub);
                demand.remove(sub);
                refresh.remove(sub);
                if (sub == current) { current = null; output = null; }
                changes.add(sub);
            }
        }
    }

    public void tick(Supplier<byte[]> inbound, Predicate<byte[]> outbound, List<Presence> bodies) throws IOException {
        tick(inbound,outbound,bodies,null);
    }

    public void tick(Supplier<byte[]> inbound, Predicate<byte[]> outbound, List<Presence> bodies,
                     com.nobodiiiii.nexus.actor.ActorDirectory actors) throws IOException {
        tick++;
        atlas.advance(tick);
        centers.clear();
        recent = null;
        if (tick - lastBody > 40) peerBodies = List.of();
        if (tick-peerColumnsAt>EXPIRE) peerColumns=Map.of();
        long start = System.nanoTime();
        for (int n = 0; n < MAX_BATCH && System.nanoTime() - start < READ_NS; n++) {
            byte[] packet = inbound.get();
            if (packet == null) break;
            received += packet.length;
            if (packet.length==0) throw new IOException("Empty environment packet");
            switch (packet[0] & 255) {
                case TerrainWire.WANT, TerrainWire.RELEASE, TerrainWire.FULL, TerrainWire.PATCH,
                     TerrainWire.UNAVAILABLE, TerrainWire.BODIES, TerrainWire.DEMAND, TerrainWire.CONFIRM,
                     TerrainWire.REVOKE, TerrainWire.COLLISION_TICKETS -> TerrainWire.receive(packet,layout,this);
                case TerrainWire.BASE_PAGES, TerrainWire.BASE_SYNC, TerrainWire.BASE_REPAIR -> atlas.receive(packet);
                case TerrainWire.OPTICAL_PAGES, TerrainWire.OPTICAL_SYNC, TerrainWire.OPTICAL_REPAIR -> optics.receive(packet);
                case TerrainWire.ACTORS -> {
                    if (actors==null) throw new IOException("Missing environment actor directory");
                    actors.receive(packet);
                }
                default -> throw new IOException("Unknown environment packet type " + (packet[0] & 255));
            }
        }
        if (tick % 20 == 0) trim();
        for (long pos : retiredPorts) source.providerChanged(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
        retiredPorts.clear();
        if (!portChanges.isEmpty()) {
            var batch=new ArrayList<Long>(TerrainWire.MAX_REQUESTS);
            for (long pos:portChanges.keySet()) {
                batch.add(pos);
                if (batch.size()==TerrainWire.MAX_REQUESTS) break;
            }
            if (send(outbound,TerrainWire.revoke(layout,batch,portChanges))) portChanges.keySet().removeAll(batch);
        }
        for (var key : invalidated) source.invalidated(key);
        invalidated.clear();
        publishCollisionTickets(outbound);
        sendInterest(outbound, urgent, TerrainWire.DEMAND);
        boolean newDirectory=actors!=null && actors.layoutPending();
        if (newDirectory) actors.publish(data -> send(outbound,data));
        if ((tick - lastSent >= 2 && !sentBodies.equals(bodies) || !bodies.isEmpty() && tick - lastSent >= 10)
            && send(outbound,TerrainWire.bodies(layout,bodies))) {
            sentBodies = List.copyOf(bodies);
            lastSent = tick;
        }
        sendInterest(outbound, retire, TerrainWire.RELEASE);
        if ((tick & 7) == 0 && !tileChanges.isEmpty()) {
            tileChanges.forEach((sub,bits) -> {
                if (sub.changes == null) sub.changes = bits;
                else sub.changes.or(bits);
                changes.add(sub);
            });
            tileChanges.clear();
        }
        boolean cold=atlas.publishUpdates(data -> send(outbound,data));
        boolean opticsCold=optics.publishUpdates(data -> send(outbound,data));
        // A detail patch must follow the base amendment that invalidates its
        // neighbours, including when the base batch ran into backpressure.
        if (!atlas.editsPending()) {
            confirm(outbound,urgentConfirmations);
            publish(outbound);
            confirm(outbound,confirmations);
        }
        sendInterest(outbound, requests, TerrainWire.WANT);
        if (actors!=null && !newDirectory) actors.publish(data -> send(outbound,data));
        if (urgent.isEmpty() && urgentConfirmations.isEmpty() && demand.isEmpty()
                && (current==null || !current.foreground)) {
            if ((tick & 1) == 0) {
                if (cold) atlas.publishInitial(data -> send(outbound,data));
                if (opticsCold) optics.publishInitial(data -> send(outbound,data));
            } else {
                if (opticsCold) optics.publishInitial(data -> send(outbound,data));
                if (cold) atlas.publishInitial(data -> send(outbound,data));
            }
        }
    }

    private long deferredCells;
    private void confirm(Predicate<byte[]> outbound,Set<Subscription> queue) {
        if (queue.isEmpty()) return;
        var batch=new ArrayList<TerrainWire.Confirmation>(Math.min(TerrainWire.MAX_REQUESTS,queue.size()));
        var it=queue.iterator();
        for (int n=0; n<TerrainWire.MAX_REQUESTS && it.hasNext(); n++) {
            var sub=it.next();
            var key=sub.request.section();
            if (sub.baseline && sub!=current && sub.acceptedLayout==layout && !changes.contains(sub) && !refresh.contains(sub)
                    && !tileChanges.containsKey(sub) && Objects.equals(sub.space,source.storageColumn(key.x(),key.z()))
                    && source.bound(bounds,key.x(),key.z()) && source.loaded(key)) {
                batch.add(new TerrainWire.Confirmation(sub.request,sub.delivered+1));
            } else it.remove();
        }
        // Backpressure leaves both the FIFO and the individual cursors intact.
        if (batch.isEmpty() || !send(outbound,TerrainWire.confirmations(layout,batch))) return;
        for (var item:batch) {
            var sub=subscribers.get(item.request().section());
            queue.remove(sub);
            sub.delivered=item.sequence();
            sub.foreground=false;
        }
    }

    private void trim() {
        // Late replies can reorder the LRU without renewing application interest.
        var unused = new ArrayList<Entry>();
        for (var entry : cache.values()) {
            if (!entry.expired && entry.cells!=null && !fresh(entry)) {
                invalidate(entry.request.section(),entry);
                entry.expired=true;
            }
            if (tick-entry.used>=EXPIRE) unused.add(entry);
            else renewLayout(entry);
        }
        for (var entry : unused) evict(entry);
        var expired = new ArrayList<Subscription>();
        for (var sub : subscribers.values()) if (tick - sub.renewed > EXPIRE) expired.add(sub);
        for (var sub : expired) cancel(sub);
    }

    private void sendInterest(Predicate<byte[]> outbound, Set<Request> entries, int kind) {
        if (entries.isEmpty() || !atlas.peerReady()) return;
        var batch = new ArrayList<Request>(TerrainWire.MAX_REQUESTS);
        for (var entry : entries) {
            batch.add(entry);
            if (batch.size() == TerrainWire.MAX_REQUESTS) break;
        }
        if (send(outbound,TerrainWire.interest(layout,kind,batch,request -> cache.get(request.section()).applied)))
            entries.removeAll(batch);
    }

    private boolean send(Predicate<byte[]> outbound, byte[] data) {
        if (!outbound.test(data)) return false;
        sent += data.length;
        return true;
    }

    private static Subscription take(Set<Subscription> queue) {
        var sub = queue.iterator().next();
        queue.remove(sub);
        return sub;
    }

    private Subscription select() {
        // A flood of new requests must still leave room for live edits.
        int slot = turn++ & 7;
        if (!demand.isEmpty() && (changes.isEmpty() || (slot & 3)!=3)) return take(demand);
        if (!changes.isEmpty() && !demand.isEmpty()) return take(changes);
        if (!waiting.isEmpty() && slot == 7) return take(waiting);
        if (!changes.isEmpty()) return take(changes);
        if (!waiting.isEmpty()) return take(waiting);
        // Catch changes without block notifications (e.g. delayed lighting) only for renewed pages.
        if (refresh.isEmpty() || lastRefresh == tick) return null;
        lastRefresh = tick;
        return take(refresh);
    }

    private void publish(Predicate<byte[]> outbound) {
        long start = System.nanoTime();
        int remaining = CAPTURE_CELLS;
        for (int n = 0; n < MAX_BATCH && remaining > 0; n++) {
            if (System.nanoTime() - start >= CAPTURE_NS) return;
            if (current == null) {
                current = select();
                if (current == null) return;
                // Foreground corrections can be in both queues.
                changes.remove(current);
                demand.remove(current);
                sampling = current.baseline ? current.changes : null;
                if (sampling==null) refresh.remove(current);
                remainingEdits = sampling;
                scanningLight=current.baseline && sampling==null && current.light!=null;
                if (scanningLight) sampling=new BitSet();
                current.changes = null;
                next = remainingEdits == null ? 0 : remainingEdits.nextSetBit(0);
            }
            Section key = current.request.section();
            if (!Objects.equals(current.space,source.storageColumn(key.x(),key.z()))
                    || !source.bound(bounds,key.x(),key.z()) || !source.loaded(key)) {
                if (!send(outbound,TerrainWire.unavailable(layout,current.request,current.delivered+1))) return;
                cancel(current);
                continue;
            }
            // The packet can spend several ticks waiting for a capture budget or socket space.
            // Fold changes to cells already visited into this candidate before publishing it.
            if (current.changes!=null && (next<0 || next>=CELLS)) {
                remainingEdits = current.changes;
                current.changes = null;
                changes.remove(current);
                if (sampling!=null) sampling.or(remainingEdits);
                next = remainingEdits.nextSetBit(0);
                output = null;
            }
            if (output == null) {
                while (next >= 0 && next < CELLS) {
                    int x = key.blockX(next), y = key.blockY(next), z = key.blockZ(next);
                    TerrainCell cell = TerrainCell.UNKNOWN;
                    if (owns(current.space,x,y,z)) {
                        try {
                            // A section notification carries no coordinates. Compare only
                            // native light first, then sample the changed cells in full.
                            if (!scanningLight || remainingEdits!=null || current.unresolved.get(next)
                                    || ((LightSource)source).light(x,y,z)!=(current.light[next]&255)) {
                                if (scanningLight) sampling.set(next);
                                captured++;
                                cell=Objects.requireNonNull(source.sample(x,y,z));
                            }
                        } catch (RuntimeException | LinkageError unsupported) {
                            if (scanningLight) sampling.set(next);
                            failedSamples++;
                            lastSampleError = ",lastSampleError=" + x + "/" + y + "/" + z + " " + unsupported.getClass().getName();
                        }
                        if (!scanningLight || sampling.get(next)) current.unresolved.set(next,cell==TerrainCell.UNKNOWN);
                    }
                    scratch[next] = cell;
                    next = remainingEdits==null ? next+1 : remainingEdits.nextSetBit(next+1);
                    if ((--remaining & 7) == 0 && (remaining == 0 || System.nanoTime() - start >= CAPTURE_NS)) return;
                }
                if (current.changes!=null) continue;
                if (sampling!=null && sampling.isEmpty()) {
                    (current.foreground ? urgentConfirmations : confirmations).add(current);
                    current=null;
                    continue;
                }
                // Encoding is indivisible. Reserve its recent cost for a full page
                // and allow a completed capture to encode first on the next tick.
                long encode=System.nanoTime();
                if ((n!=0 || remaining<CAPTURE_CELLS)
                        && encode-start+(sampling==null ? pageCost : 0)>=CAPTURE_NS) return;
                deferred.clear();
                output = TerrainWire.page(layout,current.request,current.delivered+1,sampling,scratch,deferred);
                long done=System.nanoTime();
                if (sampling==null) pageCost=Math.min(CAPTURE_NS,done-encode);
                if (done-start>=CAPTURE_NS) return;
            }
            if (!send(outbound,output)) return;
            current.delivered++;
            current.foreground=false;
            confirmations.remove(current);
            urgentConfirmations.remove(current);
            if (sampling==null) {
                current.refreshed=tick;
                current.baselineAt=current.delivered;
                current.unconfirmed.clear();
                if (source instanceof LightSource && current.light==null) current.light=new byte[CELLS];
            } else current.unconfirmed.or(sampling);
            if (current.light!=null) {
                for (int i=sampling==null ? 0 : sampling.nextSetBit(0); i>=0 && i<CELLS;
                        i=sampling==null ? i+1 : sampling.nextSetBit(i+1))
                    current.light[i]=(byte)scratch[i].light();
            }
            current.baseline = true;
            // Only a successfully queued packet establishes the cursor for
            // the next patch. Resample deferred positions under a fresh budget.
            if (!deferred.isEmpty()) {
                deferredCells+=deferred.cardinality();
                current.unresolved.or(deferred);
                merge(current,deferred);
            }
            current = null;
            output = null;
        }
    }
}
