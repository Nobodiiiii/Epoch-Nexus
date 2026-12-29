package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.GeneratedColumns;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Proactive public optical-property layer sharing the ordered environment stream
 * with TerrainAtlas. Publishes atomic OpticalSnapshot revisions without expiring
 * pages while the peer is paused, and suppresses wire traffic for non-optical edits.
 */
final class OpticalAtlas {
    private static final int LIMIT = 65536, LOAD_BATCH = 32, MAX_EDITS = 512, MAX_PATCH = 128;
    private static final int TOMBSTONES = 4096, ATOMIC_CELLS = 512;
    private static final long BUDGET = 96L << 20, CAPTURE_NS = 1_000_000L;
    private static final int RESET = 1;

    private final TerrainView owner;
    private final TerrainView.Source source;
    private final GameVersion.Height height;

    // Producer state (owner server thread only).
    private final Map<Section, Long> loaded = new LinkedHashMap<>();
    private final Set<Section> initial = new LinkedHashSet<>(), edited = new LinkedHashSet<>();
    private record Stamp(long generation, long sequence, OpticalPage page) {}
    private final Map<Section, Stamp> published = new HashMap<>();
    private final Map<Section, BitSet> pending = new HashMap<>();
    private final ArrayDeque<Batch> history = new ArrayDeque<>();
    private record Batch(long sequence, List<Section> sections) {}
    private long generation, sent, captured, patched, suppressed, declined, failures;
    private int historySize;
    private long peerLayout = -1, peerReceipt;
    private boolean requestSync, awaitingSync;

    // Consumer state (written on owner server thread, read lock-free via volatile snapshot).
    private record Entry(long generation, long sequence, UUID space, OpticalPage page) {}
    private final Map<Section, Entry> incoming = new HashMap<>();
    private final Set<Section> withdrawn = new LinkedHashSet<>();
    private final Set<Section> repair = new LinkedHashSet<>();
    private long applied, memory, snapshotRevision, baselineMisses;
    private boolean acceptFence;
    private volatile OpticalSnapshot snapshot;

    OpticalAtlas(TerrainView owner, TerrainView.Source source, GameVersion.Height height) {
        this.owner = owner;
        this.source = source;
        this.height = height;
        this.snapshot = OpticalSnapshot.EMPTY.edit(++snapshotRevision, owner.bounds(), owner.layout(), owner.special()).build();
    }

    OpticalSnapshot snapshot() { return snapshot; }

    long memory() {
        long pub = 0;
        for (var stamp : published.values()) if (stamp.page != null) pub += stamp.page.bytes();
        return memory + pub + (loaded.size() + published.size() + initial.size() + edited.size()) * 112L
            + pending.size() * 624L + historySize * 48L + withdrawn.size() * 64L + repair.size() * 96L;
    }

    int size() { return incoming.size(); }

    String stats() {
        return "optics=" + incoming.size() + ",opticsPending=" + (initial.size() + edited.size())
            + ",opticsBytes=" + memory() + ",opticsCaptured=" + captured + ",opticsPatched=" + patched
            + ",opticsSuppressed=" + suppressed + ",opticsErrors=" + failures + ",opticsDeclined=" + declined
            + ",opticsBaselineMisses=" + baselineMisses;
    }

    private boolean export(Section key) {
        return export(owner.bounds(), key);
    }

    private boolean export(ZoneBounds bounds, Section key) {
        if (owner.special() && source.localColumn(bounds, key.x(), key.z())) return false;
        if (bounds.classifySection(key.x(), key.y(), key.z())
                == (owner.special() ? ZoneBounds.RegionRelation.OUTSIDE : ZoneBounds.RegionRelation.INSIDE))
            return false;
        return bounds.hasForeignLightColumn(owner.special(), key.x(), key.z())
            || bounds.storageSpace(key.x(), key.z()) != null;
    }

    void load(int cx, int cz, int first, int end) {
        if (!source.hasOptics()) return;
        long epoch = ++generation;
        for (int sy = first; sy < end; sy++) {
            if (!TerrainWire.valid(cx, sy, cz)) continue;
            var key = new Section(cx, sy, cz);
            if (loaded.size() >= LIMIT && !loaded.containsKey(key)) { declined++; continue; }
            loaded.put(key, epoch);
            pending.remove(key);
            if (published.containsKey(key)) edited.add(key);
            else if (export(key)) initial.add(key);
        }
    }

    void unload(int cx, int cz) {
        for (int sy = ZoneBounds.MIN_BOX_Y >> 4; sy < ZoneBounds.MAX_BOX_Y >> 4; sy++) {
            var key = new Section(cx, sy, cz);
            loaded.remove(key);
            pending.remove(key);
            initial.remove(key);
            if (published.containsKey(key)) edited.add(key);
        }
    }

    void changed(int x, int y, int z) {
        var key = new Section(x >> 4, y >> 4, z >> 4);
        boolean storage = source.storageColumn(key.x(), key.z()) != null;
        if (storage ? !source.ownsStorage(x, y, z) : owner.bounds().ownsBlock(x, y, z) != owner.special()) return;
        if (!published.containsKey(key)) {
            if (initial.remove(key)) edited.add(key);
            return;
        }
        if (edited.add(key) && pending.size() < MAX_EDITS) pending.put(key, new BitSet());
        var cells = pending.get(key);
        if (cells != null) {
            cells.set(ZoneSpatialIndex.local(x, y, z));
            if (cells.cardinality() > MAX_PATCH) pending.remove(key);
        }
    }

    void clearConsumer() {
        if (incoming.isEmpty()) {
            snapshot = OpticalSnapshot.EMPTY.edit(++snapshotRevision, owner.bounds(), owner.layout(), owner.special()).build();
            return;
        }
        var previous = new LinkedHashMap<Section, OpticalPage>();
        for (var pair : incoming.entrySet()) {
            var page = pair.getValue().page;
            if (page != null && !page.isEmpty()) previous.put(pair.getKey(), page);
        }
        incoming.clear();
        withdrawn.clear();
        repair.clear();
        memory = 0;
        snapshot = OpticalSnapshot.EMPTY.edit(++snapshotRevision, owner.bounds(), owner.layout(), owner.special()).build();
        for (var pair : previous.entrySet()) {
            var old = pair.getValue();
            var diff = OpticalPage.diff(old, OpticalPage.EMPTY);
            if (!diff.isEmpty()) source.opticsChanged(pair.getKey(), diff, old, OpticalPage.EMPTY);
        }
    }

    void relayout(ZoneBounds old, Set<Section> affected, GeneratedColumns appended) {
        var notifications = new LinkedHashMap<Section, Change>();
        var editor = snapshot.edit(++snapshotRevision, owner.bounds(), owner.layout(), owner.special());
        if (affected != null) {
            var neighborColumns = new java.util.HashSet<Long>();
            boolean whole=old.generated()!=owner.bounds().generated();
            for (var key : affected) {
                repair.remove(key);
                if (loaded.containsKey(key)) republish(key);
                // Only the eight neighbors of a changed column can change their
                // optical export eligibility. Face neighbors are already in affected.
                if (!whole || key.y()==(ZoneBounds.MIN_BOX_Y>>4)
                        && (appended==null || appended.contains(key.x(),key.z()))) {
                    for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                        if (appended!=null && (dx==0 || dz==0)) continue;
                        int nx = key.x() + dx, nz = key.z() + dz;
                        neighborColumns.add((((long) nx) << 32) | (nz & 0xFFFFFFFFL));
                    }
                }
                var entry = incoming.get(key);
                if (entry == null || entry.page == null) continue;
                if (whole || owner.rebound(old, key)) {
                    removeIncoming(key, entry, editor, notifications);
                } else {
                    var bounds = owner.bounds();
                    boolean special = owner.special();
                    boolean storage = source.storageColumn(key.x(), key.z()) != null;
                    var masked = entry.page.mask(i -> bounds.ownsBlock(key.blockX(i), key.blockY(i), key.blockZ(i)) != special
                        && (!storage || !source.ownsStorage(key.blockX(i), key.blockY(i), key.blockZ(i))));
                    if (masked != entry.page) {
                        memory -= cost(entry);
                        var replacement = new Entry(entry.generation, entry.sequence, entry.space, masked);
                        incoming.put(key, replacement);
                        memory += cost(replacement);
                        editor.put(key.x(), key.y(), key.z(), entry.space, masked);
                        var diff = OpticalPage.diff(entry.page, masked);
                        if (!diff.isEmpty()) notifications.put(key, new Change(diff, entry.page, masked));
                    }
                }
            }
            var currentBounds = owner.bounds();
            boolean special = owner.special();
            for (long ck : neighborColumns) {
                int nx = (int) (ck >> 32), nz = (int) ck;
                boolean oldCol = old.hasForeignLightColumn(special, nx, nz) || old.storageSpace(nx, nz) != null;
                boolean newCol = currentBounds.hasForeignLightColumn(special, nx, nz) || currentBounds.storageSpace(nx, nz) != null;
                if (oldCol == newCol) continue;
                for (int sy = ZoneBounds.MIN_BOX_Y >> 4; sy < ZoneBounds.MAX_BOX_Y >> 4; sy++) {
                    var sec = new Section(nx, sy, nz);
                    if (!affected.contains(sec) && loaded.containsKey(sec)) republish(sec);
                }
            }
        } else {
            var before = old.spatial();
            var after = owner.bounds().spatial();
            repair.removeIf(key -> !after.unchanged(before, key) || owner.rebound(old, key));
            var currentBounds = owner.bounds();
            for (var key : loaded.keySet()) {
                if (!after.unchanged(before, key) || owner.rebound(old, key)
                        || export(old, key) != export(currentBounds, key)) {
                    republish(key);
                }
            }
            for (var it = incoming.entrySet().iterator(); it.hasNext();) {
                var pair = it.next();
                var key = pair.getKey();
                var entry = pair.getValue();
                if (!after.unchanged(before, key) || owner.rebound(old, key)) {
                    it.remove();
                    withdrawn.remove(key);
                    memory -= cost(entry);
                    editor.remove(key.x(), key.y(), key.z());
                    if (entry.page != null && !entry.page.isEmpty()) {
                        var diff = OpticalPage.diff(entry.page, OpticalPage.EMPTY);
                        if (!diff.isEmpty()) notifications.put(key, new Change(diff, entry.page, OpticalPage.EMPTY));
                    }
                }
            }
        }
        snapshot = editor.build();
        for (var pair : notifications.entrySet()) {
            var change = pair.getValue();
            source.opticsChanged(pair.getKey(), change.diff, change.previous, change.current);
        }
        requestSync = true;
        acceptFence = true;
        awaitingSync = !published.isEmpty() || sent != 0;
        if (peerLayout == owner.layout()) reconcile();
    }

    private record Change(BitSet diff, OpticalPage previous, OpticalPage current) {}

    private void removeIncoming(Section key, Entry entry, OpticalSnapshot.Editor editor, Map<Section, Change> notifications) {
        incoming.remove(key);
        withdrawn.remove(key);
        memory -= cost(entry);
        editor.remove(key.x(), key.y(), key.z());
        if (entry.page != null && !entry.page.isEmpty()) {
            var diff = OpticalPage.diff(entry.page, OpticalPage.EMPTY);
            if (!diff.isEmpty()) notifications.put(key, new Change(diff, entry.page, OpticalPage.EMPTY));
        }
    }

    private void republish(Section key) {
        if (published.containsKey(key)) resend(key);
        else if (export(key)) initial.add(key);
        else initial.remove(key);
    }

    // The peer may have discarded this baseline even if our optical values are unchanged.
    // Keep the key for withdrawals, but disable deltas and deduplication until send succeeds.
    private void resend(Section key) {
        published.computeIfPresent(key, (k, stamp) -> new Stamp(stamp.generation, stamp.sequence, null));
        pending.remove(key);
        edited.add(key);
    }

    private void reconcile() {
        if (peerReceipt > sent) throw new IllegalArgumentException("Invalid optical receipt");
        if (sent > peerReceipt) {
            if (history.isEmpty() || history.peekFirst().sequence > peerReceipt + 1)
                throw new IllegalStateException("Peer missed optical history");
            for (var batch : history) if (batch.sequence > peerReceipt) {
                for (var key : batch.sections) resend(key);
            }
        }
        awaitingSync = false;
    }

    private static long cost(Entry value) {
        return value == null ? 0 : 128L + (value.page == null ? 0 : value.page.bytes());
    }

    private static void address(DataOutputStream out, Section section) throws IOException {
        out.writeInt(section.x());
        out.writeByte(section.y());
        out.writeInt(section.z());
    }

    private byte[] sync() throws IOException {
        var bytes = new ByteArrayOutputStream(20);
        var out = new DataOutputStream(bytes);
        out.writeByte(TerrainWire.OPTICAL_SYNC);
        out.writeLong(owner.layout());
        out.writeLong(applied);
        return bytes.toByteArray();
    }

    private record Update(Section key, long generation, OpticalPage page, boolean patch, boolean noop) {
        boolean unavailable() { return generation == 0; }
    }

    private Update capture(Section key, DataOutputStream patchOut) {
        Long epoch = loaded.get(key);
        if (epoch == null || !export(key)) return new Update(key, 0, null, false, false);
        try {
            if (!source.bound(owner.bounds(), key.x(), key.z()) || !source.loaded(key))
                return new Update(key, 0, null, false, false);
            var reader = source.optics(key);
            if (reader == null) return new Update(key, 0, null, false, false);
            var base = published.get(key);
            var cells = pending.get(key);
            if (patchOut != null && cells != null && base != null && base.generation == epoch && base.page != null) {
                var bounds = owner.bounds();
                boolean storage = source.storageColumn(key.x(), key.z()) != null;
                int max = cells.cardinality();
                int[] pos = new int[max];
                OpticalCell[] vals = new OpticalCell[max];
                int changedCount = 0;
                boolean ownershipMismatch = false;
                for (int i = cells.nextSetBit(0); i >= 0; i = cells.nextSetBit(i + 1)) {
                    int bx = key.blockX(i), by = key.blockY(i), bz = key.blockZ(i);
                    if (bounds.ownsBlock(bx, by, bz) != owner.special() || storage && !source.ownsStorage(bx, by, bz)) {
                        ownershipMismatch = true;
                        break;
                    }
                    var sampled = Objects.requireNonNull(reader.get(i));
                    if (!sampled.equals(base.page.get(i))) {
                        pos[changedCount] = i;
                        vals[changedCount] = sampled;
                        changedCount++;
                    }
                }
                if (!ownershipMismatch) {
                    if (changedCount == 0) {
                        suppressed++;
                        return new Update(key, epoch, base.page, false, true);
                    }
                    int[] trimPos = changedCount == max ? pos : java.util.Arrays.copyOf(pos, changedCount);
                    OpticalCell[] trimVals = changedCount == max ? vals : java.util.Arrays.copyOf(vals, changedCount);
                    var nextPage = base.page.patch(trimPos, trimVals);
                    patchOut.writeLong(base.sequence);
                    patchOut.writeShort(changedCount);
                    for (int n = 0; n < changedCount; n++) {
                        patchOut.writeShort(trimPos[n]);
                        trimVals[n].write(patchOut);
                    }
                    patched += changedCount;
                    return new Update(key, epoch, nextPage, true, false);
                }
            }
            var bounds = owner.bounds();
            boolean mixed = bounds.classifySection(key.x(), key.y(), key.z()) == ZoneBounds.RegionRelation.MIXED;
            boolean storage = source.storageColumn(key.x(), key.z()) != null;
            var page = OpticalPage.capture(reader, mixed || storage ? i ->
                bounds.ownsBlock(key.blockX(i), key.blockY(i), key.blockZ(i)) == owner.special()
                && (!storage || source.ownsStorage(key.blockX(i), key.blockY(i), key.blockZ(i))) : null);
            captured++;
            if (base != null && base.generation == epoch && base.page != null && page.sameContent(base.page)) {
                suppressed++;
                return new Update(key, epoch, base.page, false, true);
            }
            return new Update(key, epoch, page, false, false);
        } catch (IOException | RuntimeException | LinkageError unsupported) {
            failures++;
            return new Update(key, 0, null, false, false);
        }
    }

    boolean publishUpdates(Predicate<byte[]> send) throws IOException {
        if (requestSync) {
            if (!send.test(sync())) return false;
            requestSync = false;
        }
        if (awaitingSync) return false;
        if (!repair.isEmpty() && memory() < BUDGET) {
            int n = Math.min(LOAD_BATCH, repair.size());
            var keys = new ArrayList<Section>(n);
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.writeByte(TerrainWire.OPTICAL_REPAIR);
            out.writeLong(owner.layout());
            out.writeLong(applied);
            out.writeShort(n);
            for (var key : repair) {
                keys.add(key);
                address(out, key);
                if (keys.size() == n) break;
            }
            if (send.test(bytes.toByteArray())) repair.removeAll(keys);
        }
        if (!edited.isEmpty()) publishBatch(send, false);
        return edited.isEmpty();
    }

    void publishInitial(Predicate<byte[]> send) throws IOException {
        if (!initial.isEmpty() && edited.isEmpty() && !awaitingSync && !requestSync) publishBatch(send, true);
    }

    private void publishBatch(Predicate<byte[]> send, boolean cold) throws IOException {
        boolean changes = !edited.isEmpty();
        boolean withdraw = changes && edited.size() > MAX_EDITS;
        boolean reset = changes && edited.size() > 30000;
        boolean bounded = changes && !withdraw && pending.size() == edited.size();
        if (bounded) {
            int work = 0;
            for (var bits : pending.values()) {
                work += bits.cardinality();
                if (work > ATOMIC_CELLS) { bounded = false; break; }
            }
        }
        long start = System.nanoTime();
        var batch = new ArrayList<Update>();
        var noops = new ArrayList<Section>();
        long bytesInMemory = 0;
        var body = new ByteArrayOutputStream();
        var out = new DataOutputStream(body);
        if (!withdraw && (changes || cold)) {
            var record = new ByteArrayOutputStream();
            var data = new DataOutputStream(record);
            var patch = pending.isEmpty() ? null : new ByteArrayOutputStream();
            var delta = patch == null ? null : new DataOutputStream(patch);
            for (Section key : changes ? edited : initial) {
                if (patch != null) patch.reset();
                var update = capture(key, delta);
                if (update.noop) {
                    noops.add(key);
                    continue;
                }
                if (!changes && update.unavailable()) {
                    batch.add(update);
                } else {
                    record.reset();
                    address(data, key);
                    data.writeLong(update.patch ? -update.generation : update.generation);
                    if (!update.unavailable()) {
                        var space = owner.bounds().storageSpace(key.x(), key.z());
                        data.writeBoolean(space != null);
                        if (space != null) {
                            data.writeLong(space.getMostSignificantBits());
                            data.writeLong(space.getLeastSignificantBits());
                        }
                        if (update.patch) patch.writeTo(record);
                        else update.page.write(data);
                    }
                    bytesInMemory += 128 + (update.page == null ? 0 : update.page.bytes());
                    if (body.size() + record.size() > ZoneBoxLink.MAX_PACKET - 48 || bytesInMemory > 4L << 20) {
                        withdraw = changes;
                        break;
                    }
                    record.writeTo(body);
                    batch.add(update);
                }
                if (!bounded && (System.nanoTime() - start >= CAPTURE_NS || !changes && batch.size() >= LOAD_BATCH)) {
                    withdraw = changes && (batch.size() + noops.size()) != edited.size();
                    break;
                }
            }
        }
        for (var key : noops) {
            edited.remove(key);
            pending.remove(key);
        }
        if (withdraw) {
            body.reset();
            batch.clear();
            if (!reset) for (var key : edited) {
                address(out, key);
                out.writeLong(0);
                batch.add(new Update(key, 0, null, false, false));
            }
        }
        int count = batch.size();
        if (!changes) for (var update : batch) if (update.unavailable()) {
            initial.remove(update.key);
            if (loaded.containsKey(update.key) && export(update.key)) initial.add(update.key);
            count--;
        }
        if (count == 0 && !reset) return;
        var bytes = new ByteArrayOutputStream(body.size() + 32);
        var frame = new DataOutputStream(bytes);
        frame.writeByte(TerrainWire.OPTICAL_PAGES);
        frame.writeLong(owner.layout());
        frame.writeLong(sent + 1);
        frame.writeByte(reset ? RESET : 0);
        frame.writeShort(count);
        body.writeTo(bytes);
        if (!send.test(bytes.toByteArray())) return;
        sent++;
        var touched = new ArrayList<Section>(count);
        if (reset) {
            initial.addAll(published.keySet());
            published.clear();
            edited.clear();
            pending.clear();
        }
        for (var update : batch) {
            var key = update.key;
            if (update.unavailable() && !changes) continue;
            touched.add(key);
            edited.remove(key);
            pending.remove(key);
            if (update.unavailable()) {
                published.remove(key);
                if (loaded.containsKey(key) && export(key)) initial.add(key);
            } else {
                initial.remove(key);
                published.put(key, new Stamp(update.generation, sent, update.page));
            }
        }
        history.addLast(new Batch(sent, touched));
        historySize += touched.size();
        while (history.size() > 32 || historySize > LIMIT) historySize -= history.removeFirst().sections.size();
    }

    void receive(byte[] packet) throws IOException {
        if (packet.length > ZoneBoxLink.MAX_PACKET) throw new IOException("Oversize optical packet");
        try (var in = new DataInputStream(new ByteArrayInputStream(packet))) {
            int kind = in.readUnsignedByte();
            long revision = in.readLong(), sequence = in.readLong();
            if (revision < 0 || sequence < 0) throw new IOException("Invalid optical stamp");
            if (kind == TerrainWire.OPTICAL_REPAIR) {
                int count = in.readUnsignedShort();
                if (count == 0 || count > LOAD_BATCH || sequence > sent || in.available() != count * 9)
                    throw new IOException("Invalid optical repair");
                // A repair can cross a layout change. Only resample still-published keys
                // under the current ownership and storage binding in capture().
                if (revision > owner.layout()) return;
                for (int n = 0; n < count; n++) {
                    var key = new Section(in.readInt(), in.readByte(), in.readInt());
                    if (published.containsKey(key)) resend(key);
                }
                return;
            }
            if (kind == TerrainWire.OPTICAL_SYNC) {
                if (in.available() != 0 || sequence > sent) throw new IOException("Invalid optical sync");
                if (revision < owner.layout() || revision <= peerLayout) return;
                peerLayout = revision;
                peerReceipt = sequence;
                if (revision == owner.layout()) reconcile();
                return;
            }
            if (revision != owner.layout() || sequence <= applied) return;
            int flags = in.readUnsignedByte(), count = in.readUnsignedShort();
            if ((flags & ~RESET) != 0 || count > 30000 || (flags & RESET) != 0 && count != 0)
                throw new IOException("Invalid optical batch");
            var batch = new LinkedHashMap<Section, Entry>();
            var patchBits = new HashMap<Section, BitSet>();
            boolean lost = false;
            long candidate = 0;
            int additions = 0;
            for (int n = 0; n < count; n++) {
                var key = new Section(in.readInt(), in.readByte(), in.readInt());
                long epoch = in.readLong();
                boolean patch = epoch < 0;
                if (patch) epoch = -epoch;
                if (!TerrainWire.valid(key.x(), key.y(), key.z()) || !height.includes(key.y()) || epoch < 0)
                    throw new IOException("Invalid optical address");
                UUID space = epoch != 0 && in.readBoolean() ? new UUID(in.readLong(), in.readLong()) : null;
                if (epoch != 0 && !Objects.equals(space, owner.bounds().storageSpace(key.x(), key.z())))
                    throw new IOException("Foreign subspace in optical batch");
                var old = incoming.get(key);
                if (old != null && epoch != 0 && epoch < old.generation) throw new IOException("Stale optical load");
                OpticalPage page;
                if (patch) {
                    long baseline = in.readLong();
                    int length = in.readUnsignedShort();
                    if (length == 0 || length > MAX_PATCH || baseline < 1 || baseline >= sequence)
                        throw new IOException("Invalid optical delta");
                    int[] positions = new int[length];
                    var cells = new OpticalCell[length];
                    var bits = new BitSet();
                    boolean storageCol = space != null;
                    for (int i = 0; i < length; i++) {
                        int pos = positions[i] = in.readUnsignedShort();
                        if (pos >= ZoneSpatialIndex.CELLS || i > 0 && pos <= positions[i - 1]
                            || (storageCol ? source.ownsStorage(key.blockX(pos), key.blockY(pos), key.blockZ(pos))
                                : owner.bounds().ownsBlock(key.blockX(pos), key.blockY(pos), key.blockZ(pos)) == owner.special()))
                            throw new IOException("Invalid optical patch location");
                        cells[i] = OpticalCell.read(in);
                        bits.set(pos);
                    }
                    if (old == null || old.page == null || old.generation != epoch || old.sequence != baseline) {
                        baselineMisses++;
                        lost = true;
                        page = null;
                    } else {
                        page = old.page.patch(positions, cells);
                        patchBits.put(key, bits);
                    }
                } else page = epoch == 0 ? null : OpticalPage.read(in);
                var entry = new Entry(epoch == 0 && old != null ? old.generation : epoch, sequence, space, page);
                if (batch.put(key, entry) != null) throw new IOException("Duplicate optical section");
                if (old == null) additions++;
                candidate += cost(entry);
                if (candidate > 8L << 20) throw new IOException("Optical candidate exceeds publication budget");
            }
            if (in.available() != 0) throw new IOException("Trailing optical bytes");
            if (sequence != applied + 1 && !acceptFence) throw new IOException("Missing optical commit");
            acceptFence = false;

            var notifications = new LinkedHashMap<Section, Change>();
            var editor = snapshot.edit(++snapshotRevision, owner.bounds(), owner.layout(), owner.special());
            if ((flags & RESET) != 0) {
                for (var pair : incoming.entrySet()) {
                    var oldPage = pair.getValue().page;
                    if (oldPage != null && !oldPage.isEmpty()) {
                        var diff = OpticalPage.diff(oldPage, OpticalPage.EMPTY);
                        if (!diff.isEmpty()) notifications.put(pair.getKey(), new Change(diff, oldPage, OpticalPage.EMPTY));
                    }
                }
                memory = 0;
                incoming.clear();
                withdrawn.clear();
                repair.clear();
                editor.clearAll();
            }
            while (!withdrawn.isEmpty() && (withdrawn.size() > TOMBSTONES || additions + incoming.size() > LIMIT)) {
                var key = withdrawn.iterator().next();
                withdrawn.remove(key);
                memory -= cost(incoming.remove(key));
            }
            boolean decline = lost || additions + incoming.size() > LIMIT
                || memory() + candidate > BUDGET || owner.memory() + candidate > 320L << 20;
            for (var pair : batch.entrySet()) {
                var key = pair.getKey();
                var value = pair.getValue();
                var old = incoming.remove(key);
                memory -= cost(old);
                withdrawn.remove(key);
                var oldPage = old == null || old.page == null ? OpticalPage.EMPTY : old.page;
                if (decline) {
                    editor.remove(key.x(), key.y(), key.z());
                    if (!oldPage.isEmpty()) {
                        var diff = OpticalPage.diff(oldPage, OpticalPage.EMPTY);
                        if (!diff.isEmpty()) notifications.put(key, new Change(diff, oldPage, OpticalPage.EMPTY));
                    }
                    if (repair.size() < LIMIT && value.generation != 0) repair.add(key);
                    declined++;
                    continue;
                }
                if (value.page == null) {
                    withdrawn.add(key);
                    editor.remove(key.x(), key.y(), key.z());
                } else {
                    editor.put(key.x(), key.y(), key.z(), value.space, value.page);
                }
                repair.remove(key);
                incoming.put(key, value);
                memory += cost(value);
                var newPage = value.page == null ? OpticalPage.EMPTY : value.page;
                var diff = patchBits.get(key);
                if (diff == null) diff = OpticalPage.diff(oldPage, newPage);
                if (!diff.isEmpty()) notifications.put(key, new Change(diff, oldPage, newPage));
            }
            snapshot = editor.build();
            applied = sequence;
            for (var pair : notifications.entrySet()) {
                var change = pair.getValue();
                source.opticsChanged(pair.getKey(), change.diff, change.previous, change.current);
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid optical page", invalid);
        }
    }
}
