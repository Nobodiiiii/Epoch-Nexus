package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.*;
import java.util.*;
import java.util.function.Predicate;

/**
 * Proactive base layer of one authenticated world/dimension connection. This endpoint has one
 * writer (the integrated server) and immutable pages. Only closed byte arrays cross the socket.
 * A native load is the sole source of new publication work. No lookup subscribes to this layer.
 */
final class TerrainAtlas {
    private static final int LIMIT = 65536, LOAD_BATCH = 64, MAX_EDITS = 512, MAX_PATCH=128;
    private static final int TOMBSTONES=4096, ATOMIC_CELLS=512;
    private static final long BUDGET = 192L << 20, CAPTURE_NS = 1_500_000L;
    private static final long MAX_AGE = 100, PROOF_PERIOD = 20;
    private final TerrainView owner;
    private final TerrainView.Source source;
    private final GameVersion.Height height;

    // Native residency and sequence numbers, never native section pointers.
    private final Map<Section,Long> loaded = new LinkedHashMap<>();
    private final Set<Section> initial = new LinkedHashSet<>(), edited = new LinkedHashSet<>();
    private record Stamp(long generation,long sequence) {}
    private final Map<Section,Stamp> published = new HashMap<>();
    private final Map<Section,BitSet> pending = new HashMap<>();
    private final ArrayDeque<Batch> history = new ArrayDeque<>();
    private long generation, sent, lastProof, lastProofMillis, captured, patched, declined, failures;
    private int historySize;
    private long peerLayout = -1, peerReceipt;
    private boolean requestSync, awaitingSync;
    private record Batch(long sequence, List<Section> sections) {}

    // Reader side. Any pinned page survives replacement without a mutable reference count.
    record Entry(long generation, long sequence, TerrainPage page, long received, long millis) {}
    private final Map<Section,Entry> incoming = new HashMap<>();
    private final Set<Section> withdrawn = new LinkedHashSet<>();
    private long applied, memory, confirmed = -MAX_AGE, confirmedMillis;
    private final Set<Section> repair=new LinkedHashSet<>();
    private long tick;
    private boolean acceptFence;
    private Entry cached;
    private Section recent;

    TerrainAtlas(TerrainView owner, TerrainView.Source source, GameVersion.Height height) {
        this.owner = owner;
        this.source = source;
        this.height = height;
        lastProofMillis = System.currentTimeMillis();
    }

    long memory() {
        return memory + (loaded.size()+published.size()+initial.size()+edited.size())*112L
            + pending.size()*624L + historySize*48L + withdrawn.size()*64L + repair.size()*96L;
    }
    int size() { return incoming.size(); }
    long applied() { return applied; }
    // A peer still on the previous layout discards our detail requests.
    // Its ordered SYNC (or first accepted batch) proves it has caught up.
    boolean peerReady() { return !acceptFence || peerLayout==owner.layout(); }
    String stats() {
        return "base=" + size() + ",pending=" + (initial.size()+edited.size()) + ",baseBytes=" + memory()
            + ",capturedBase=" + captured + ",patchedCells=" + patched + ",baseErrors=" + failures + ",declined=" + declined;
    }

    private boolean export(Section key) {
        var bounds = owner.bounds();
        return !(owner.special() && source.localColumn(bounds,key.x(),key.z())) && bounds.classifySection(key.x(),key.y(),key.z())
            != (owner.special() ? ZoneBounds.RegionRelation.OUTSIDE : ZoneBounds.RegionRelation.INSIDE);
    }

    void load(int cx,int cz,int first,int end) {
        long epoch = ++generation;
        for (int sy=first; sy<end; sy++) {
            if (!TerrainWire.valid(cx,sy,cz)) continue;
            var key = new Section(cx,sy,cz);
            if (loaded.size() >= LIMIT && !loaded.containsKey(key)) { declined++; continue; }
            loaded.put(key,epoch);
            pending.remove(key);
            if (published.containsKey(key)) edited.add(key);
            else if (export(key)) initial.add(key);
        }
    }

    void unload(int cx,int cz) {
        for (int sy=ZoneBounds.MIN_BOX_Y>>4; sy<ZoneBounds.MAX_BOX_Y>>4; sy++) {
            var key = new Section(cx,sy,cz);
            loaded.remove(key);
            pending.remove(key);
            initial.remove(key);
            if (published.containsKey(key)) edited.add(key);
        }
    }

    void changed(int x,int y,int z) {
        if (published.isEmpty()) return;
        var key = new Section(x>>4,y>>4,z>>4);
        if (!published.containsKey(key) || owner.bounds().ownsBlock(x,y,z)!=owner.special()) return;
        if (edited.add(key) && pending.size()<MAX_EDITS) pending.put(key,new BitSet());
        var cells=pending.get(key);
        if (cells!=null) {
            cells.set(ZoneSpatialIndex.local(x,y,z));
            if (cells.cardinality()>MAX_PATCH) pending.remove(key);
        }
    }

    /** Keep unrelated pages and their generations. Reconcile in-flight frames at the layout fence. */
    void relayout(ZoneBounds old, Set<Section> affected) {
        if (affected!=null) {
            for (var key : affected) {
                repair.remove(key);
                if (loaded.containsKey(key)) republish(key);
                var entry=incoming.remove(key);
                // A sparse ownership change retires the base mask. The
                // detail stream fences its own cursor and invalidates cells.
                if (entry!=null) {
                    if (old.generated()!=owner.bounds().generated()) owner.baseChanged(key,true);
                    releaseBase(key,entry);
                }
            }
        } else {
            var before = old.spatial();
            var after = owner.bounds().spatial();
            repair.removeIf(key -> !after.unchanged(before,key) || owner.rebound(old,key));
            for (var key : loaded.keySet()) if (!after.unchanged(before,key) || owner.rebound(old,key)) republish(key);
            for (var it = incoming.entrySet().iterator(); it.hasNext();) {
                var pair = it.next();
                if (!after.unchanged(before,pair.getKey()) || owner.rebound(old,pair.getKey())) {
                    owner.baseChanged(pair.getKey(),true);
                    releaseBase(pair.getKey(),pair.getValue());
                    it.remove();
                }
            }
        }
        recent = null;
        cached = null;
        requestSync = true;
        acceptFence = true;
        awaitingSync = !published.isEmpty() || sent != 0;
        if (peerLayout == owner.layout()) reconcile();
    }

    private void republish(Section key) {
        // A cell receipt may defer relayout until after the FULL load event.
        // Y=0 belongs to every supported native column. Reuse the resident index.
        if (key.y()==0) owner.residentColumn(key.x(),key.z());
        pending.remove(key);
        if (published.containsKey(key)) edited.add(key);
        else if (export(key)) initial.add(key);
        else initial.remove(key);
    }

    private void releaseBase(Section key,Entry entry) {
        owner.release(entry.page);
        withdrawn.remove(key);
        memory-=cost(entry);
    }

    private void reconcile() {
        if (peerReceipt > sent) throw new IllegalArgumentException("Invalid base receipt");
        if (sent > peerReceipt) {
            if (history.isEmpty() || history.peekFirst().sequence > peerReceipt+1) {
                // Only possible on a long-delayed layout change. Refuse inconsistent peers.
                throw new IllegalStateException("Peer missed terrain history");
            }
            for (var batch : history) if (batch.sequence > peerReceipt) {
                edited.addAll(batch.sections);
                for (var key : batch.sections) pending.remove(key);
            }
        }
        awaitingSync = false;
    }

    Entry entry(int x,int y,int z) {
        if (incoming.isEmpty()) return null;
        if (recent == null || recent.x()!=x || recent.y()!=y || recent.z()!=z) {
            recent = new Section(x,y,z);
            cached = incoming.get(recent);
        }
        return cached;
    }

    boolean fresh(Entry value) {
        if (value==null || value.page==null || tick-Math.max(value.received,confirmed)>=MAX_AGE) return false;
        long age=System.currentTimeMillis()-Math.max(value.millis,confirmedMillis);
        return age>=0 && age<5_000L;
    }

    private static long cost(Entry value) { return value==null ? 0 : 144L+(value.page==null ? 0 : value.page.bytes()); }

    private record Update(Section key,long generation,TerrainPage page) {
        boolean unavailable() { return generation==0; }
        boolean patch() { return !unavailable() && page==null; }
    }
    private static final int RESET = 1, CONFIRMED = 2;
    private static void address(DataOutputStream out, Section section) throws IOException {
        out.writeInt(section.x());
        out.writeByte(section.y());
        out.writeInt(section.z());
    }

    private byte[] sync() throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeByte(TerrainWire.BASE_SYNC);
        out.writeLong(owner.layout());
        out.writeLong(applied);
        return bytes.toByteArray();
    }

    void advance(long tick) { this.tick = tick; }

    boolean editsPending() { return !edited.isEmpty(); }

    private boolean proofDue() {
        return tick-lastProof>=PROOF_PERIOD || System.currentTimeMillis()-lastProofMillis>=1_000;
    }

    private boolean delta(Section key,long epoch,TerrainPage.Reader reader,DataOutputStream out) throws IOException {
        var cells=pending.get(key);
        var base=published.get(key);
        if (cells==null || base==null || base.generation!=epoch) return false;
        int count=cells.cardinality();
        out.writeLong(base.sequence);
        out.writeShort(count);
        for (int i=cells.nextSetBit(0);i>=0;i=cells.nextSetBit(i+1)) {
            if (owner.bounds().ownsBlock(key.blockX(i),key.blockY(i),key.blockZ(i))!=owner.special()
                    || source.storageColumn(key.x(),key.z())!=null
                    && !source.ownsStorage(key.blockX(i),key.blockY(i),key.blockZ(i))) return false;
            out.writeShort(i);
            TerrainWire.state(out,Objects.requireNonNull(reader.get(i)));
        }
        patched+=count;
        return true;
    }

    private Update capture(Section key,DataOutputStream patch) {
        Long epoch = loaded.get(key);
        if (epoch==null || !export(key)) return new Update(key,0,null);
        try {
            if (!source.bound(owner.bounds(),key.x(),key.z()) || !source.loaded(key)) return new Update(key,0,null);
            var reader = source.base(key);
            if (reader==null) return new Update(key,0,null);
            if (patch!=null && delta(key,epoch,reader,patch)) return new Update(key,epoch,null);
            var bounds = owner.bounds();
            boolean mixed = bounds.classifySection(key.x(),key.y(),key.z())==ZoneBounds.RegionRelation.MIXED;
            boolean storage=source.storageColumn(key.x(),key.z())!=null;
            var page = TerrainPage.capture(reader, mixed || storage ? i ->
                bounds.ownsBlock(key.blockX(i),key.blockY(i),key.blockZ(i))==owner.special()
                && (!storage || source.ownsStorage(key.blockX(i),key.blockY(i),key.blockZ(i))) : null);
            captured++;
            return new Update(key,epoch,page);
        } catch (IOException | RuntimeException | LinkageError unsupported) {
            failures++;
            return new Update(key,0,null);
        }
    }

    /** Changed sections are one atomic batch. If it is too expensive to sample together,
     * withdraw them together and restage through the bounded initial capture queue. */
    boolean publishUpdates(Predicate<byte[]> send) throws IOException {
        if (requestSync) {
            if (!send.test(sync())) return false;
            requestSync = false;
        }
        if (awaitingSync) return false;
        if (!repair.isEmpty() && memory()+owner.heldBytes()<BUDGET) {
            int n=Math.min(LOAD_BATCH,repair.size());
            var keys=new ArrayList<Section>(n);
            var bytes=new ByteArrayOutputStream();
            var out=new DataOutputStream(bytes);
            out.writeByte(TerrainWire.BASE_REPAIR);
            out.writeLong(owner.layout());
            out.writeLong(applied);
            out.writeShort(n);
            for (var key : repair) {
                keys.add(key);
                address(out,key);
                if (keys.size()==n) break;
            }
            if (send.test(bytes.toByteArray())) repair.removeAll(keys);
        }
        boolean busy=!edited.isEmpty();
        // A proof covers the ordered prefix, never an outstanding edit. Send
        // it even if foreground detail leaves no time to capture another base.
        if (busy || !published.isEmpty() && proofDue()) publishBatch(send,false);
        return edited.isEmpty() && (!busy || (tick&3)==0);
    }

    void publishInitial(Predicate<byte[]> send) throws IOException {
        if (!initial.isEmpty() && edited.isEmpty()) publishBatch(send,true);
    }

    private void publishBatch(Predicate<byte[]> send,boolean cold) throws IOException {
        boolean changes = !edited.isEmpty();
        boolean withdraw = changes && edited.size()>MAX_EDITS;
        boolean reset = changes && edited.size()>30000;
        // A scheduler or GC pause between two cheap cell reads must not turn a
        // bounded patch into hundreds of 4096-cell recaptures. Bound these groups
        // by actual reads and wire bytes. The time slice applies to whole pages.
        boolean bounded=changes && !withdraw && pending.size()==edited.size();
        if (bounded) {
            int work=0;
            for (var bits : pending.values()) {
                work+=bits.cardinality();
                if (work>ATOMIC_CELLS) { bounded=false; break; }
            }
        }
        long start = System.nanoTime();
        var batch = new ArrayList<Update>();
        long bytesInMemory=0;
        var body = new ByteArrayOutputStream();
        var out = new DataOutputStream(body);
        if (!withdraw && (changes || cold)) {
            // Serialize one section at a time. Only the closed batch is sent.
            // Never retain a per-section stream or a copy of its delta.
            var record = new ByteArrayOutputStream();
            var data = new DataOutputStream(record);
            var patch = pending.isEmpty() ? null : new ByteArrayOutputStream();
            var delta = patch==null ? null : new DataOutputStream(patch);
            for (Section key : changes ? edited : initial) {
                if (patch!=null) patch.reset();
                var update = capture(key,delta);
                if (!changes && update.unavailable()) {
                    // A load event can precede the FULL future. Rotate without obtaining a ticket.
                    batch.add(update);
                } else {
                    record.reset();
                    address(data,key);
                    data.writeLong(update.patch() ? -update.generation : update.generation);
                    if (!update.unavailable()) {
                        var space = owner.bounds().storageSpace(key.x(),key.z());
                        data.writeBoolean(space!=null);
                        if (space!=null) {
                            data.writeLong(space.getMostSignificantBits());
                            data.writeLong(space.getLeastSignificantBits());
                        }
                        if (update.patch()) patch.writeTo(record);
                        else update.page.write(data);
                    }
                    bytesInMemory+=144+(update.page==null ? 0 : update.page.bytes());
                    if (body.size()+record.size()>ZoneBoxLink.MAX_PACKET-48 || bytesInMemory>8L<<20) {
                        withdraw = changes;
                        break;
                    }
                    record.writeTo(body);
                    batch.add(update);
                }
                if (!bounded && (System.nanoTime()-start>=CAPTURE_NS || !changes && batch.size()>=LOAD_BATCH)) {
                    withdraw = changes && batch.size()!=edited.size();
                    break;
                }
            }
        }
        if (withdraw) {
            body.reset();
            batch.clear();
            if (!reset) for (var key : edited) {
                address(out,key);
                out.writeLong(0);
                batch.add(new Update(key,0,null));
            }
        }
        int count = batch.size();
        if (!changes) for (var update : batch) if (update.unavailable()) {
            initial.remove(update.key);
            if (loaded.containsKey(update.key) && export(update.key)) initial.add(update.key);
            count--;
        }
        boolean proof = !withdraw && proofDue();
        if (count==0 && !proof && !reset) return;
        var bytes = new ByteArrayOutputStream(body.size()+40);
        var frame = new DataOutputStream(bytes);
        frame.writeByte(TerrainWire.BASE_PAGES);
        frame.writeLong(owner.layout());
        frame.writeLong(sent+1);
        long now=System.currentTimeMillis();
        frame.writeLong(now);
        frame.writeByte((reset ? RESET : 0) | (proof ? CONFIRMED : 0));
        frame.writeShort(count);
        body.writeTo(bytes);
        if (!send.test(bytes.toByteArray())) return;
        sent++;
        if (proof) {
            lastProof = tick;
            lastProofMillis = now;
        }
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
                published.put(key,new Stamp(update.generation,sent));
            }
        }
        history.addLast(new Batch(sent,touched));
        historySize+=touched.size();
        while (history.size()>32 || historySize>LIMIT) historySize-=history.removeFirst().sections.size();
    }

    void receive(byte[] packet) throws IOException {
        if (packet.length>ZoneBoxLink.MAX_PACKET) throw new IOException("Oversize base terrain packet");
        try (var in = new DataInputStream(new ByteArrayInputStream(packet))) {
            int kind = in.readUnsignedByte();
            long revision = in.readLong(), sequence = in.readLong();
            if (revision<0 || sequence<0) throw new IOException("Invalid base terrain stamp");
            if (kind==TerrainWire.BASE_REPAIR) {
                int count=in.readUnsignedShort();
                if (count==0 || count>LOAD_BATCH || sequence>sent || in.available()!=count*9)
                    throw new IOException("Invalid page repair");
                if (owner.layout()!=revision) return;
                for (int n=0;n<count;n++) {
                    var key=new Section(in.readInt(),in.readByte(),in.readInt());
                    if (published.containsKey(key)) {
                        edited.add(key);
                        pending.remove(key);
                    }
                }
                return;
            }
            if (kind==TerrainWire.BASE_SYNC) {
                if (in.available()!=0 || sequence>sent) throw new IOException("Invalid terrain sync");
                if (revision<owner.layout() || revision<=peerLayout) return;
                peerLayout = revision;
                peerReceipt = sequence;
                if (revision==owner.layout()) reconcile();
                return;
            }
            if (revision!=owner.layout() || sequence<=applied) return;
            long publishedAt = in.readLong();
            int flags = in.readUnsignedByte(), count = in.readUnsignedShort();
            if ((flags & ~(RESET|CONFIRMED))!=0 || count>30000 || (flags&RESET)!=0 && count!=0)
                throw new IOException("Invalid terrain batch");
            var batch = new LinkedHashMap<Section,Entry>();
            var amended=new HashMap<Section,int[]>();
            boolean lost=false;
            long candidate = 0;
            int additions=0;
            for (int n=0; n<count; n++) {
                var key = new Section(in.readInt(),in.readByte(),in.readInt());
                long epoch = in.readLong();
                boolean patch=epoch<0;
                if (patch) epoch=-epoch;
                if (!TerrainWire.valid(key.x(),key.y(),key.z()) || !height.includes(key.y()) || epoch<0)
                    throw new IOException("Invalid terrain address");
                UUID space = epoch!=0 && in.readBoolean() ? new UUID(in.readLong(),in.readLong()) : null;
                if (epoch!=0 && !Objects.equals(space,owner.bounds().storageSpace(key.x(),key.z())))
                    throw new IOException("Foreign subspace in terrain batch");
                var old = incoming.get(key);
                if (old!=null && epoch!=0 && epoch<old.generation) throw new IOException("Stale terrain load");
                TerrainPage page;
                if (patch) {
                    long baseline=in.readLong();
                    int length=in.readUnsignedShort();
                    if (length==0 || length>MAX_PATCH || baseline<1 || baseline>=sequence)
                        throw new IOException("Invalid terrain delta");
                    int[] positions=new int[length];
                    var cells=new TerrainCell.State[length];
                    for (int i=0;i<length;i++) {
                        int pos=positions[i]=in.readUnsignedShort();
                        if (pos>=ZoneSpatialIndex.CELLS || i>0 && pos<=positions[i-1]
                            || owner.bounds().ownsBlock(key.blockX(pos),key.blockY(pos),key.blockZ(pos))==owner.special())
                            throw new IOException("Invalid terrain patch location");
                        cells[i]=TerrainWire.state(in);
                    }
                    if (old==null || old.page==null || old.generation!=epoch || old.sequence!=baseline) {
                        lost=true;
                        page=null;
                    } else {
                        page=old.page.patch(positions,cells);
                        amended.put(key,positions);
                    }
                } else page=epoch==0 ? null : TerrainPage.read(in);
                var entry = new Entry(epoch==0 && old!=null ? old.generation : epoch,sequence,page,tick,publishedAt);
                if (batch.put(key,entry)!=null) throw new IOException("Duplicate base section");
                if (old==null) additions++;
                candidate += cost(entry);
                if (candidate>16L<<20) throw new IOException("Terrain candidate exceeds publication budget");
            }
            if (in.available()!=0) throw new IOException("Trailing base terrain bytes");
            if (sequence!=applied+1 && !acceptFence) throw new IOException("Missing terrain commit");
            acceptFence = false;
            if ((flags&RESET)!=0) {
                incoming.forEach((key,value) -> { owner.baseChanged(key,true); owner.release(value.page); });
                memory = 0;
                incoming.clear();
                withdrawn.clear();
                repair.clear();
            }
            long age = System.currentTimeMillis()-publishedAt;
            if (age<0 || age>=5_000L) {
                // Never refresh a hot page with a queued proof from before a pause.
                confirmed = -MAX_AGE;
                confirmedMillis = 0;
            } else if ((flags&CONFIRMED)!=0) {
                confirmed = tick;
                confirmedMillis = publishedAt;
            }
            // Budget the candidate and still-pinned old revisions at the same time. Evict
            // optional detail first. Never publish just one half of a cross-page movement.
            while (!withdrawn.isEmpty() && (withdrawn.size()>TOMBSTONES || additions+incoming.size()>LIMIT)) {
                var key=withdrawn.iterator().next();
                withdrawn.remove(key);
                memory-=cost(incoming.remove(key));
            }
            if (!batch.isEmpty()) owner.trimDetails(candidate);
            // Preserve ordered deltas queued during a pause. fresh() still excludes
            // them until the publisher confirms the entire prefix with a new proof.
            boolean decline=lost || age<0 || additions+incoming.size()>LIMIT
                || memory()+candidate>BUDGET || owner.memory()+candidate>320L<<20;
            for (var pair : batch.entrySet()) {
                var key = pair.getKey();
                var value = pair.getValue();
                var old = incoming.remove(key);
                memory -= cost(old);
                withdrawn.remove(key);
                if (old!=null && (decline || old.page!=value.page)) owner.release(old.page);
                if (decline) {
                    owner.baseChanged(key,true);
                    if (repair.size()<LIMIT && value.generation!=0) repair.add(key);
                    declined++;
                    continue;
                }
                if (value.page==null) withdrawn.add(key);
                repair.remove(key);
                var positions=amended.get(key);
                if (positions!=null) owner.amended(key,positions);
                else if (value.page==null || old!=null) owner.baseChanged(key,value.page==null || old.generation!=value.generation);
                incoming.put(key,value);
                memory += cost(value);
            }
            owner.finishAmendments();
            applied = sequence;
            recent = null;
            cached = null;
        } catch (IllegalArgumentException invalid) { throw new IOException("Invalid base terrain page",invalid); }
    }
}
