package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Slice;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * One native server thread owns this cache. Installed projections and authoritative
 * flags survive reconnects. Only an authenticated peer's digest can skip initial data.
 */
public final class ProxySections {
    public interface Access {
        boolean loaded(Section section);
        int read(boolean authoritative, int x, int y, int z);
        boolean canInstall(int x, int y, int z, int packed);
        void install(int x, int y, int z, int packed);

        /** Match the new physical shape while keeping the occupied block entity. Return the actual stored flags. */
        default int retain(int x, int y, int z, int packed) {
            throw new IllegalStateException("Cannot retain an occupied proxy");
        }
    }

    private static final class Data {
        Slice slice;
        final boolean source;
        final BitSet dirty, pending = new BitSet(), present = new BitSet(), forced = new BitSet();
        // One server writer. A client read samples one cell and never traverses
        // the writer's dirty lists or revision state.
        volatile short[] flags;
        long revision, generation;
        BoxWire.Digest digest;
        boolean reconcile;

        Data(Slice slice, boolean source, boolean special) {
            this.slice = slice;
            this.source = source;
            dirty = slice.mask(special);
        }

        int value(int cell) {
            var values = flags;
            return values == null ? 0 : values[cell];
        }

        boolean set(int cell, int packed) {
            if (packed == value(cell)) return false;
            ProxyBlockFlags.validatePacked(packed);
            var values = flags;
            if (values == null) values = new short[ZoneSpatialIndex.CELLS];
            values[cell] = (short) packed;
            flags = values;
            if (!source) present.set(cell, packed != 0);
            digest = null;
            return true;
        }
    }

    private final boolean special;
    private volatile ZoneSpatialIndex index;
    private long generation;
    private final Map<Section, Data> source = new LinkedHashMap<>();
    private final Map<Section, Data> installed = new java.util.concurrent.ConcurrentHashMap<>();
    private final LinkedHashSet<Data> scans = new LinkedHashSet<>(), outputs = new LinkedHashSet<>();
    private final LinkedHashMap<Long, Integer> retained = new LinkedHashMap<>();
    private ZoneCells retainedSingles;
    private final MessageDigest sha;
    private final ByteBuffer scratch = ByteBuffer.allocate(ZoneSpatialIndex.CELLS * 2);
    private Map<Section, BoxWire.Digest> peer;
    private int projectedScans;
    private BoxWire.Delta applying;
    private int piece, nextCell, ordinal;
    private boolean writing, recheck;

    public ProxySections(ZoneSpatialIndex index, boolean special, ProxySections previous) {
        this.index = index;
        this.special = special;
        if (previous != null && special != previous.special) throw new IllegalArgumentException("Projection role changed");
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        for (var slice : index.sections()) {
            var key = slice.section;
            boolean retain = previous != null && index.unchanged(previous.index, key);
            if (slice.count(!special) > 0) {
                var page = retain ? previous.installed.get(key) : new Data(slice, false, !special);
                installed.put(key, page);
                if (!page.dirty.isEmpty()) {
                    scans.add(page);
                    projectedScans++;
                }
            }
            if (slice.count(special) > 0) {
                var page = retain ? previous.source.get(key) : new Data(slice, true, special);
                source.put(key, page);
            }
        }
        for (var page : source.values()) if (!page.dirty.isEmpty()) scans.add(page);
        reset();
    }

    /** Retain the live projection and re-read the changed cells and their six face neighbours.
     * Native mesh/light propagation remains the responsibility of the two levels. */
    void relayout(ZoneSpatialIndex next, List<ZoneCells.Change> edits) {
        var affected = new LinkedHashMap<Section, BitSet>();
        for (var edit : edits) {
            long p = edit.position();
            int x = ZoneCells.x(p), y = ZoneCells.y(p), z = ZoneCells.z(p);
            mark(affected, x, y, z);
            for (int d : new int[]{-1, 1}) {
                mark(affected, x + d, y, z);
                mark(affected, x, y + d, z);
                mark(affected, x, y, z + d);
            }
        }
        applying = null;
        generation++;
        index = next;
        retainedSingles = null;
        for (var entry : affected.entrySet()) {
            var key = entry.getKey();
            var slice = next.slice(key);
            revise(key, slice, entry.getValue(), true);
            revise(key, slice, entry.getValue(), false);
        }
    }

    private static void mark(Map<Section, BitSet> affected, int x, int y, int z) {
        var key = new Section(x >> 4, y >> 4, z >> 4);
        affected.computeIfAbsent(key, unused -> new BitSet()).set(ZoneSpatialIndex.local(x, y, z));
    }

    private void revise(Section key, Slice slice, BitSet affected, boolean local) {
        var table = local ? source : installed;
        var page = table.get(key);
        boolean inside = special == local;
        if (page != null) {
            if (scans.remove(page) && !local) projectedScans--;
            outputs.remove(page);
        }
        if (slice == null || slice.count(inside) == 0) {
            table.remove(key);
            return;
        }
        if (page == null) {
            page = new Data(slice, local, inside);
            table.put(key, page);
        }
        page.slice = slice;
        page.digest = null;
        page.reconcile = false;
        for (int cell = affected.nextSetBit(0); cell >= 0; cell = affected.nextSetBit(cell + 1)) {
            if (slice.includes(inside, cell)) {
                page.dirty.set(cell);
                if (local) page.forced.set(cell); // Even air may replace a temporary support.
            } else {
                page.set(cell, 0);
                page.dirty.clear(cell);
                page.pending.clear(cell);
                page.forced.clear(cell);
            }
        }
        if (!page.dirty.isEmpty() && scans.add(page) && !local) projectedScans++;
        if (!page.pending.isEmpty()) outputs.add(page);
    }

    /** Re-sample only unacknowledged writes, never replay values belonging to a previous owner. */
    void retry(BoxWire.Delta delta) {
        for (var patch : delta.pages()) {
            var page = source.get(patch.section());
            if (page == null) continue;
            var mask = patch.cells();
            mask.and(page.slice.mask(special));
            if (mask.isEmpty()) continue;
            page.forced.or(mask);
            page.dirty.or(mask);
            scans.add(page);
        }
    }

    public void reset() {
        // Page digests include the physical capabilities of retained proxies, so reconnects
        // renegotiate them even if the desired state on the owner is already air.
        retained.clear();
        retainedSingles = null;
        peer = null;
        applying = null;
        outputs.clear();
        for (var page : source.values()) {
            page.reconcile = false;
            page.pending.clear();
            page.forced.clear();
            if (page.digest == null) scans.add(page);
        }
        // Revisions are monotonic within one TCP connection and geometry.
        for (var page : installed.values()) {
            page.revision = 0;
            if (page.digest == null && scans.add(page)) projectedScans++;
        }
    }

    public void changed(int x, int y, int z) {
        var slice = index.slice(x >> 4, y >> 4, z >> 4);
        int cell = ZoneSpatialIndex.local(x, y, z);
        if (slice == null || !slice.includes(special, cell)) return;
        var page = source.get(slice.section);
        page.dirty.set(cell);
        scans.add(page);
    }

    /** Read-only shape/port hints. Zero means there is no overlay. It cannot prove
     * the owner has air or authorize a write. */
    public int cached(int x, int y, int z) {
        var slice = index.slice(x >> 4, y >> 4, z >> 4);
        if (slice == null) return 0;
        int cell = ZoneSpatialIndex.local(x,y,z);
        if (!slice.includes(!special,cell)) return 0;
        var page = installed.get(slice.section);
        return page == null ? 0 : page.value(cell);
    }

    /** The migration has already installed the exact flags. Avoid reading the same blocks again. */
    public void seeded(int x, int y, int z, int flags) {
        receipt(null,x,y,z,flags);
    }

    /** A native call may reach a private grid cell outside the projection.
     * Only the receiver mask admits a shape or a change to local ports. */
    void receipt(Access access,int x,int y,int z,int flags) {
        var slice = index.slice(x >> 4, y >> 4, z >> 4);
        int cell = ZoneSpatialIndex.local(x, y, z);
        if (slice == null || !slice.includes(!special, cell)) return;
        if (access!=null) {
            if (!access.canInstall(x,y,z,flags))
                throw new IllegalStateException("Pending projection resources at "+x+","+y+","+z);
            access.install(x,y,z,flags);
        }
        var page = installed.get(slice.section);
        page.set(cell, flags);
        page.dirty.clear(cell);
        if (page.dirty.isEmpty() && scans.remove(page)) {
            hash(page);
            projectedScans--;
        }
    }

    /** Include unknown cells after a native reload, but never visit known air just to toggle visibility. */
    public int nextProjection(Section key, int start) {
        var page = installed.get(key);
        if (page == null) return -1;
        int present = page.present.nextSetBit(start);
        int unknown = page.dirty.nextSetBit(start);
        return present < 0 ? unknown : unknown < 0 ? present : Math.min(present, unknown);
    }

    /** A real chunk reload can invalidate both sides of an already admitted section. */
    public void reload(int cx, int cz) {
        for (var page : installed.values()) if (column(page, cx, cz)) {
            if (scans.add(page)) projectedScans++;
            page.dirty.or(page.slice.mask(!special));
        }
        for (var page : source.values()) if (column(page, cx, cz)) {
            page.dirty.or(page.slice.mask(special));
            scans.add(page);
        }
    }

    private static boolean column(Data page, int x, int z) {
        return page.slice.section.x() == x && page.slice.section.z() == z;
    }

    /** Scan only owned cells (guest) or the union's exterior face neighbours (host). */
    public int sample(Access access, int budget, long deadline) {
        int sampled = 0;
        for (var it = scans.iterator(); it.hasNext() && sampled < budget;) {
            var page = it.next();
            var key = page.slice.section;
            if (!access.loaded(key)) continue;
            boolean changed = false;
            for (int i = page.dirty.nextSetBit(0); i >= 0 && sampled < budget; i = page.dirty.nextSetBit(i + 1)) {
                int flags = access.read(page.source, key.blockX(i), key.blockY(i), key.blockZ(i));
                if ((page.set(i, flags) || page.forced.get(i)) && page.source) {
                    page.forced.clear(i);
                    changed = true;
                    if (peer != null && !page.reconcile) page.pending.set(i);
                }
                page.dirty.clear(i);
                if ((++sampled & 255) == 0 && System.nanoTime() >= deadline) break;
            }
            if (changed) page.revision = Math.incrementExact(page.revision);
            if (page.dirty.isEmpty()) {
                it.remove();
                if (!page.source) {
                    // Only a baseline negotiation needs an installed-page digest.
                    if (peer == null) hash(page);
                    projectedScans--;
                } else if (page.reconcile) compare(page);
                else if (peer == null) hash(page);
            }
            if (!page.pending.isEmpty()) outputs.add(page);
            if (System.nanoTime() >= deadline) break;
        }
        return sampled;
    }

    private BoxWire.Digest hash(Data page) {
        if (page.digest == null) {
            scratch.clear();
            boolean interior = page.source == special;
            for (int i = page.slice.next(interior, 0); i >= 0; i = page.slice.next(interior, i + 1))
                scratch.putShort((short) page.value(i));
            sha.update(scratch.array(), 0, scratch.position());
            var bytes = ByteBuffer.wrap(sha.digest());
            page.digest = new BoxWire.Digest(bytes.getLong(), bytes.getLong());
        }
        return page.digest;
    }

    public BoxWire.Hello hello() {
        if (projectedScans != 0) return null;
        var hashes = new LinkedHashMap<Section, BoxWire.Digest>();
        installed.forEach((key, page) -> hashes.put(key, hash(page)));
        return new BoxWire.Hello(hashes);
    }

    public void accept(BoxWire.Hello hello) {
        if (peer != null) return;
        if (!source.keySet().equals(hello.installed().keySet())) throw new IllegalArgumentException("Projection masks disagree");
        peer = hello.installed();
        for (var page : source.values()) {
            page.reconcile = true;
            if (!scans.contains(page)) compare(page);
        }
    }

    private void compare(Data page) {
        page.reconcile = false;
        if (!hash(page).equals(peer.get(page.slice.section))) {
            page.pending.or(page.slice.mask(special));
            outputs.add(page);
        }
    }

    public boolean hasPeer() { return peer != null; }
    public boolean complete() { return hasPeer() && scans.isEmpty() && outputs.isEmpty(); }
    public boolean readyToAnnounce() { return projectedScans == 0; }

    /** The caller must retain this packet under backpressure or reset the stream. */
    public BoxWire.Delta collect(long sequence, int budget) {
        if (peer == null || outputs.isEmpty()) return null;
        if (budget < ZoneSpatialIndex.CELLS || budget > BoxWire.MAX_CELLS)
            throw new IllegalArgumentException("Projection budget must fit one whole section");
        var pages = new ArrayList<BoxWire.Page>();
        for (var it = outputs.iterator(); it.hasNext() && pages.size() < BoxWire.MAX_PAGES;) {
            var page = it.next();
            if (page.pending.intersects(page.dirty)) continue;
            int count = page.pending.cardinality();
            if (count > budget) break;
            var values = new short[count];
            int at = 0;
            for (int i = page.pending.nextSetBit(0); i >= 0; i = page.pending.nextSetBit(i + 1))
                values[at++] = (short) page.value(i);
            page.revision = Math.max(1, page.revision);
            pages.add(new BoxWire.Page(page.slice.section, page.revision, page.pending, values));
            budget -= count;
            page.pending.clear();
            it.remove();
        }
        return pages.isEmpty() ? null : new BoxWire.Delta(sequence, pages);
    }

    public boolean retaining(long position) { return !retained.isEmpty() && retained.containsKey(position); }

    ZoneCells retainedSingles(ZoneCells cells) {
        if (retained.isEmpty() || cells == null || cells.isEmpty()) return ZoneCells.EMPTY;
        if (retainedSingles == null) {
            var positions = new ZoneCells.Builder();
            for (long p : retained.keySet()) if (cells.contains(p)) positions.set(p,true);
            retainedSingles = positions.build();
        }
        return retainedSingles;
    }

    /** Retry only unresolved capability changes. A permanent hold must not starve another cell or a new packet. */
    void retryRetained(Access access, long deadline) {
        for (int n = Math.min(64, retained.size()); n > 0 && System.nanoTime() < deadline; n--) {
            var entry = retained.entrySet().iterator().next();
            long pos = entry.getKey();
            int value = entry.getValue();
            int x = ZoneCells.x(pos), y = ZoneCells.y(pos), z = ZoneCells.z(pos);
            var slice = index.slice(x >> 4, y >> 4, z >> 4);
            int cell = ZoneSpatialIndex.local(x, y, z);
            if (slice != null && slice.includes(!special, cell)) {
                var page = installed.get(slice.section);
                if (page.dirty.get(cell) || !access.loaded(slice.section) || !access.canInstall(x, y, z, value)) {
                    retained.remove(pos);
                    retained.put(pos, value);
                    continue;
                }
                access.install(x, y, z, value);
                page.set(cell, value);
            }
            retained.remove(pos);
            retainedSingles = null;
        }
    }

    public boolean apply(Access access, BoxWire.Delta delta) {
        return apply(access, delta, Long.MAX_VALUE);
    }

    /** Resume a bounded preflight or install. A partially installed packet never earns an ACK. */
    public boolean apply(Access access, BoxWire.Delta delta, long deadline) {
        if (applying == null) {
            for (var patch : delta.pages()) {
                var page = installed.get(patch.section());
                if (page == null || page.generation == generation && patch.revision() <= page.revision)
                    throw new IllegalArgumentException("Unexpected projection section or revision");
                for (int i = patch.next(0); i >= 0; i = patch.next(i + 1))
                    if (!page.slice.includes(!special, i)) throw new IllegalArgumentException("Projection outside receiver mask");
            }
            applying = delta;
            piece = nextCell = ordinal = 0;
            writing = recheck = false;
        } else if (delta != applying) {
            throw new IllegalStateException("Projection acknowledgement still pending");
        } else recheck = true;

        int work = 0;
        for (;;) {
            var patch = delta.pages().get(piece);
            var key = patch.section();
            var page = installed.get(key);
            if (!access.loaded(key) || !page.dirty.isEmpty()) return false;
            for (int i = patch.next(nextCell); i >= 0; i = patch.next(i + 1)) {
                int value = patch.value(ordinal), previous = page.value(i);
                boolean storage = (previous >>> 9) != 0;
                if (previous != value || storage && !retained.isEmpty()) {
                    int x = key.blockX(i), y = key.blockY(i), z = key.blockZ(i);
                    // Only capability loss has a safe intermediate representation. An unloaded
                    // chunk or a failed ordinary write must still hold the acknowledgement.
                    boolean losesStorage = ((previous & ~value) >>> 9) != 0;
                    boolean blocked = previous != value && (!writing || recheck || losesStorage)
                        && !access.canInstall(x, y, z, value);
                    if (blocked && !losesStorage) return false;
                    if (writing && blocked) {
                        int actual = access.retain(x, y, z, value);
                        if ((actual >>> 9) != (previous >>> 9)) throw new IllegalStateException("Lost proxy storage");
                        page.set(i, actual);
                        retained.put(ZoneCells.pack(x, y, z), value);
                        retainedSingles = null;
                    } else if (writing) {
                        if (previous != value) {
                            access.install(x, y, z, value);
                            page.set(i, value);
                        }
                        if (storage && !retained.isEmpty() && retained.remove(ZoneCells.pack(x, y, z)) != null)
                            retainedSingles = null;
                    }
                }
                nextCell = i + 1;
                ordinal++;
                if ((++work & 63) == 0 && System.nanoTime() >= deadline) return false;
            }
            if (writing) {
                page.revision = patch.revision();
                page.generation = generation;
                if (patch.size() >= 256) hash(page);
            }
            nextCell = ordinal = 0;
            if (++piece == delta.pages().size()) {
                if (writing) break;
                writing = true;
                piece = 0;
            }
        }
        applying = null;
        return true;
    }
}
