package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Reconstructible, lease-scoped packets only. No save or ledger record depends on this codec. */
public final class BoxWire {
    /** One encoder per packet. After finish the writer relinquishes the array
     * to the asynchronous transport and must never reset or reuse the stream. */
    public static final class Packet extends ByteArrayOutputStream {
        public Packet(int capacity) { super(capacity); }
        public byte[] finish() { return count==buf.length ? buf : toByteArray(); }
    }
    public static final int MAX_SECTIONS = 8192, MAX_PAGES = 64, MAX_CELLS = 32768, JOBS = 8;
    static final int MAX_CELL_CHANGES = ZoneCells.LIMIT * 2;
    private static final int HELLO = 1, DELTA = 2, STATE = 3, AUTOMATION = 4, REQUEST = 5, RESPONSE = 6, CELLS = 7, STOCK = 8, FINISHED = 9;
    private static final int SPARSE = 0, BITMAP = 1, FULL = 2, UNIFORM = 4;

    private static final int STOCKS = 10, BIOMES = 11, NEIGHBORS = 12;
    public sealed interface Message permits BiomeGrid, Hello, Delta, CellDelta, State, Traffic, Stock, Stocks, Request, Response, Finished, NeighborUpdates.Packet {}
    public record Finished(UUID id, Endpoint endpoint) implements Message {}

    /** Ordered cut between two sparse layouts on the same regional lease.
     * The following Delta pages carry native flags. No block state or capability payload is repeated here. */
    public record CellDelta(long baseRevision, long revision, long sentThrough, List<ZoneCells.Change> changes) implements Message {
        public CellDelta {
            changes = List.copyOf(changes);
            if (baseRevision < 0 || revision <= baseRevision || sentThrough < 0 || changes.size() > MAX_CELL_CHANGES
                || changes.size() > revision - baseRevision || ((revision - baseRevision - changes.size()) & 1) != 0)
                throw new IllegalArgumentException("Invalid single-block revision");
            long previous = Long.MIN_VALUE;
            for (var change : changes) {
                if (change.position() <= previous) throw new IllegalArgumentException("Unordered single-block changes");
                previous = change.position();
            }
        }
    }
    public record Digest(long high, long low) {}
    public record Hello(Map<Section, Digest> installed) implements Message {
        public Hello {
            if (installed.size() > MAX_SECTIONS) throw new IllegalArgumentException("Too many section digests");
            installed = Map.copyOf(installed);
        }
    }

    /** Values correspond to the set bits in ascending local y,z,x order. */
    public record Page(Section section, long revision, BitSet cells, short[] values) {
        public Page {
            if (revision < 1 || cells.isEmpty() || cells.length() > ZoneSpatialIndex.CELLS || cells.cardinality() != values.length)
                throw new IllegalArgumentException("Invalid box section");
            for (short flag : values) ProxyBlockFlags.validatePacked(flag);
            cells = (BitSet) cells.clone();
            values = values.clone();
        }
        @Override public BitSet cells() { return (BitSet) cells.clone(); }
        @Override public short[] values() { return values.clone(); }
        public int size() { return values.length; }
        public int value(int ordinal) { return values[ordinal]; }
        public int next(int index) { return cells.nextSetBit(index); }
    }

    public record Delta(long sequence, List<Page> pages) implements Message {
        public Delta {
            if (sequence < 1 || pages.isEmpty() || pages.size() > MAX_PAGES
                || pages.stream().mapToInt(Page::size).sum() > MAX_CELLS)
                throw new IllegalArgumentException("Invalid section delta budget");
            var unique = new HashSet<Section>();
            for (var page : pages) if (!unique.add(page.section)) throw new IllegalArgumentException("Repeated section");
            pages = List.copyOf(pages);
        }
    }

    /** The shape is installed through this sequence. These cells still hold resources and cannot change owner. */
    public record State(long through, boolean ready, boolean active, ZoneCells retained, boolean repeat) implements Message {
        public State(long through, boolean ready, boolean active) { this(through,ready,active,ZoneCells.EMPTY,false); }
        public State(long through, boolean ready, boolean active, ZoneCells retained) { this(through,ready,active,retained,false); }
        public State(long through, boolean ready, boolean active, Set<Long> retained) { this(through,ready,active,mask(retained)); }
        public State {
            if (through < 0 || retained == null || repeat && !retained.isEmpty())
                throw new IllegalArgumentException("Invalid projection acknowledgement");
        }
        private static ZoneCells mask(Set<Long> positions) {
            var builder = new ZoneCells.Builder();
            for (long at : positions) builder.set(at,true);
            return builder.build();
        }
        State withoutMask() { return new State(through,ready,active,ZoneCells.EMPTY,true); }
    }

    /** A bounded read, never a transfer or a promise that a subsequent extraction will succeed. */
    public record Stock(long id, long position, Kind kind, int face, boolean reply, boolean writable,
                        List<Resource> samples) implements Message {
        public static final int SLOTS = 4;
        /** Report the native quantity across matching slots, without serializing a stack per slot. */
        public static void addItem(List<Resource> samples, Resource item) {
            if (item == null) return;
            for (int i = 0; i < samples.size(); i++) {
                var prior = samples.get(i);
                if (prior.sameIdentity(item)) {
                    samples.set(i, prior.withAmount(Math.min(Integer.MAX_VALUE, prior.amount() + item.amount())));
                    return;
                }
            }
            if (samples.size() < SLOTS) samples.add(item);
        }

        public Stock {
            Objects.requireNonNull(kind);
            BlockBoxManifest.requirePosition(ZoneCells.x(position), ZoneCells.y(position), ZoneCells.z(position));
            samples = List.copyOf(samples);
            if (id <= 0 || face < -1 || face > 5 || !reply && (writable || !samples.isEmpty())
                || samples.size() > (kind == Kind.ITEM ? SLOTS : 1))
                throw new IllegalArgumentException("Invalid capability query");
            for (var sample : samples)
                if (sample.kind() != kind || sample.amount() > Integer.MAX_VALUE)
                    throw new IllegalArgumentException("Invalid capability sample");
        }
    }

    /** Several machines or sides can share a single packet. Requests never carry balances. */
    public record Stocks(List<Stock> values) implements Message {
        public static final int MAX = 32;
        public Stocks {
            values = List.copyOf(values);
            if (values.isEmpty() || values.size() > MAX) throw new IllegalArgumentException("Invalid stock batch");
            for (var stock : values) if (stock.reply() != values.get(0).reply())
                throw new IllegalArgumentException("Mixed stock requests and replies");
        }
    }

    public record Traffic(List<Transfer> transfers, Set<UUID> completed) implements Message {
        public static final Traffic EMPTY = new Traffic(List.of(), Set.of());
        public Traffic {
            if (transfers.size() > JOBS || completed.size() > 4 * JOBS)
                throw new IllegalArgumentException("Too many automation jobs");
            transfers = List.copyOf(transfers);
            completed = Set.copyOf(completed);
        }
    }

    public record Request(UUID id, Endpoint endpoint, Transfer transfer, Next action, Receipt proof) implements Message {
        public Request {
            if (!transfer.source().equals(endpoint) && !transfer.target().equals(endpoint)
                || action == Next.DONE || action == Next.WAIT || action == null && proof != null
                || proof != null && !transfer.equals(proof.transfer()))
                throw new IllegalArgumentException("Invalid boundary command");
        }
    }
    public record Response(UUID id, Observation result) implements Message {}

    public static byte[] encode(ResourceScope manifest, Message message) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeByte(ZoneBoxLink.VERSION);
            uuid(out, manifest.zoneId());
            out.writeLong(manifest.scopeEpoch());
            out.writeLong(manifest.layoutRevision());
            if (message instanceof CellDelta edit) {
                if (edit.revision != manifest.layoutRevision() || edit.baseRevision < manifest.geometryRevision())
                    throw new IllegalArgumentException("Cell patch does not describe this layout");
                out.writeByte(CELLS);
                out.writeLong(manifest.geometryRevision());
                out.writeLong(edit.baseRevision);
                out.writeLong(edit.sentThrough);
                out.writeShort(edit.changes.size());
                for (var change : edit.changes) {
                    out.writeLong(change.position());
                    out.writeBoolean(change.present());
                }
            } else if (message instanceof NeighborUpdates.Packet packet) {
                out.writeByte(NEIGHBORS);
                out.writeLong(manifest.geometryRevision());
                packet.write(out);
            } else if (message instanceof BiomeGrid grid) {
                out.writeByte(BIOMES);
                out.writeLong(manifest.geometryRevision());
                grid.write(out);
            } else if (message instanceof Hello hello) {
                out.writeByte(HELLO);
                out.writeShort(hello.installed.size());
                for (var entry : hello.installed.entrySet()) {
                    section(out, entry.getKey());
                    out.writeLong(entry.getValue().high);
                    out.writeLong(entry.getValue().low);
                }
            } else if (message instanceof Delta delta) {
                out.writeByte(DELTA);
                out.writeLong(delta.sequence);
                out.writeByte(delta.pages.size());
                for (var page : delta.pages) page(out, page);
            } else if (message instanceof State state) {
                out.writeByte(STATE);
                out.writeLong(state.through);
                out.writeBoolean(state.ready);
                out.writeBoolean(state.active);
                if (state.repeat) out.writeInt(-1);
                else {
                    if (!state.retained.subsetOf(manifest.bounds().cells()))
                        throw new IllegalArgumentException("Not a single-block zone");
                    byte[] receipt = java.util.Base64.getDecoder().decode(state.retained.encode());
                    out.writeInt(receipt.length);
                    out.write(receipt);
                }
            } else if (message instanceof Traffic traffic) {
                out.writeByte(AUTOMATION);
                out.writeByte(traffic.transfers.size());
                for (var transfer : traffic.transfers) transfer(out, transfer, manifest);
                out.writeByte(traffic.completed.size());
                for (var id : traffic.completed) uuid(out, id);
            } else if (message instanceof Stock stock) {
                out.writeByte(STOCK);
                stock(out,stock);
            } else if (message instanceof Stocks batch) {
                out.writeByte(STOCKS);
                out.writeByte(batch.values.size());
                for (var value : batch.values) stock(out,value);
            } else if (message instanceof Finished finished) {
                out.writeByte(FINISHED);
                uuid(out, finished.id);
                endpoint(out, finished.endpoint);
            } else if (message instanceof Request request) {
                out.writeByte(REQUEST);
                uuid(out, request.id);
                endpoint(out, request.endpoint);
                transfer(out, request.transfer, manifest);
                out.writeByte(request.action == null ? -1 : request.action.ordinal());
                out.writeByte(request.proof == null ? -1 : request.proof.state().ordinal());
                if (request.proof != null) out.writeLong(request.proof.amount());
            } else if (message instanceof Response response) {
                out.writeByte(RESPONSE);
                uuid(out, response.id);
                out.writeBoolean(response.result.reachable());
                var receipt = response.result.receipt();
                out.writeByte(receipt == null ? -1 : receipt.state().ordinal());
                if (receipt != null) {
                    transfer(out, receipt.transfer(), manifest);
                    out.writeLong(receipt.amount());
                }
            } else throw new IllegalArgumentException("Missing box message");
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        if (bytes.size() > (message instanceof State ? ZoneBoxLink.MAX_MESSAGE : ZoneBoxLink.MAX_PACKET)) throw new IllegalArgumentException("Box message exceeds byte budget");
        return bytes.toByteArray();
    }

    /** A previous geometry can still be draining while the two servers install an edit. */
    public static Message decode(ResourceScope manifest, byte[] bytes) throws IOException {
        if (bytes.length > ZoneBoxLink.MAX_MESSAGE) throw new IOException("Box message exceeds byte budget");
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readUnsignedByte() != ZoneBoxLink.VERSION || !uuid(in).equals(manifest.zoneId())
                || in.readLong() != manifest.scopeEpoch()) throw new IOException("Invalid box lease");
            long layout = in.readLong();
            int type = in.readUnsignedByte();
            if (bytes.length > ZoneBoxLink.MAX_PACKET && type != STATE) throw new IOException("Oversize box packet");
            if (manifest instanceof ResourceScope.Columns && type != STOCK && type != STOCKS && type != NEIGHBORS)
                throw new IOException("Unexpected message on a column lease");
            // An edit can arrive before the inventory receipt or disk poll. Only the edit marker
            // and revalidated position-based messages can cross a sparse edit.
            if (type == BIOMES || type == CELLS || type == NEIGHBORS) {
                if (in.readLong() != manifest.geometryRevision()) return null;
            } else if (layout != manifest.layoutRevision()) return null;
            Message result = switch (type) {
                case NEIGHBORS -> NeighborUpdates.Packet.read(in);
                case CELLS -> {
                    long base = in.readLong(), through = in.readLong();
                    if (base < manifest.geometryRevision()) throw new IOException("Invalid cell patch generation");
                    int n = bounded(in.readUnsignedShort(), MAX_CELL_CHANGES);
                    var changes = new ArrayList<ZoneCells.Change>(n);
                    for (int i = 0; i < n; i++) changes.add(new ZoneCells.Change(in.readLong(), bounded(in.readUnsignedByte(), 1) == 1));
                    yield new CellDelta(base, layout, through, changes);
                }
                case BIOMES -> BiomeGrid.read(in);
                case HELLO -> {
                    int n = bounded(in.readUnsignedShort(), MAX_SECTIONS);
                    Map<Section, Digest> hashes = new LinkedHashMap<>();
                    for (int i = 0; i < n; i++)
                        if (hashes.put(section(in), new Digest(in.readLong(), in.readLong())) != null)
                            throw new IOException("Duplicate box digest");
                    yield new Hello(hashes);
                }
                case DELTA -> {
                    long sequence = in.readLong();
                    int n = bounded(in.readUnsignedByte(), MAX_PAGES);
                    var pages = new ArrayList<Page>(n);
                    int remaining = MAX_CELLS;
                    for (int i = 0; i < n; i++) {
                        var page = page(in, remaining);
                        remaining -= page.size();
                        pages.add(page);
                    }
                    yield new Delta(sequence, pages);
                }
                case STATE -> {
                    long through = in.readLong();
                    boolean ready = bounded(in.readUnsignedByte(), 1) == 1;
                    boolean active = bounded(in.readUnsignedByte(), 1) == 1;
                    int length = in.readInt();
                    if (length == -1) yield new State(through,ready,active,ZoneCells.EMPTY,true);
                    if (length < 0 || length != in.available()) throw new IOException("Invalid receipt length");
                    if (length == 0) yield new State(through,ready,active);
                    byte[] mask = new byte[length];
                    in.readFully(mask);
                    var retained = ZoneCells.decode(java.util.Base64.getEncoder().encodeToString(mask));
                    if (!retained.subsetOf(manifest.bounds().cells())) throw new IOException("Invalid retained single-block zone");
                    yield new State(through,ready,active,retained);
                }
                case AUTOMATION -> {
                    var jobs = new ArrayList<Transfer>();
                    var done = new LinkedHashSet<UUID>();
                    for (int i = bounded(in.readUnsignedByte(), JOBS); i > 0; i--) {
                        var job = transfer(in, manifest);
                        var a = job.source();
                        var b = job.target();
                        if (a.x() != b.x() || a.y() != b.y() || a.z() != b.z())
                            throw new IOException("Automatic transfer crosses positions");
                        jobs.add(job);
                    }
                    for (int i = bounded(in.readUnsignedByte(), 4 * JOBS); i > 0; i--) done.add(uuid(in));
                    yield new Traffic(jobs, done);
                }
                case STOCK -> stock(in);
                case STOCKS -> {
                    var values = new ArrayList<Stock>();
                    for (int i = bounded(in.readUnsignedByte(), Stocks.MAX); i > 0; i--) values.add(stock(in));
                    yield new Stocks(values);
                }
                case FINISHED -> new Finished(uuid(in), endpoint(in));
                case REQUEST -> {
                    var id = uuid(in);
                    var endpoint = endpoint(in);
                    var job = transfer(in, manifest);
                    int action = in.readByte(), proof = in.readByte();
                    yield new Request(id, endpoint, job, action == -1 ? null : kind(Next.values(), action),
                        proof == -1 ? null : new Receipt(job, kind(ReceiptState.values(), proof), in.readLong()));
                }
                case RESPONSE -> {
                    var id = uuid(in);
                    boolean reachable = in.readBoolean();
                    int state = in.readByte();
                    yield new Response(id, new Observation(reachable, state == -1 ? null :
                        new Receipt(transfer(in, manifest), kind(ReceiptState.values(), state), in.readLong())));
                }
                default -> throw new IOException("Unknown box packet");
            };
            if (in.available() != 0) throw new IOException("Unexpected trailing box data");
            return result;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid box packet", invalid);
        }
    }

    private static void page(DataOutputStream out, Page page) throws IOException {
        section(out, page.section);
        out.writeLong(page.revision);
        int count = page.size();
        int mode = count == ZoneSpatialIndex.CELLS ? FULL : count <= 256 ? SPARSE : BITMAP;
        boolean uniform = true;
        for (short value : page.values) if (value != page.values[0]) { uniform = false; break; }
        out.writeByte(mode | (uniform ? UNIFORM : 0));
        if (mode == SPARSE) {
            out.writeShort(count);
            for (int i = page.next(0); i >= 0; i = page.next(i + 1)) out.writeShort(i);
        } else if (mode == BITMAP) {
            var words = page.cells.toLongArray();
            for (int i = 0; i < 64; i++) out.writeLong(i < words.length ? words[i] : 0);
        }
        if (uniform) out.writeShort(page.values[0]);
        else for (short value : page.values) out.writeShort(value);
    }

    private static Page page(DataInputStream in, int remaining) throws IOException {
        var section = section(in);
        long revision = in.readLong();
        int encoding = in.readUnsignedByte();
        BitSet mask = new BitSet();
        switch (encoding & ~UNIFORM) {
            case FULL -> mask.set(0, ZoneSpatialIndex.CELLS);
            case SPARSE -> {
                int n = bounded(in.readUnsignedShort(), 256);
                int previous = -1;
                for (int i = 0; i < n; i++) {
                    int cell = bounded(in.readUnsignedShort(), ZoneSpatialIndex.CELLS - 1);
                    if (cell <= previous) throw new IOException("Sparse cells are out of order");
                    mask.set(cell);
                    previous = cell;
                }
            }
            case BITMAP -> {
                long[] words = new long[64];
                for (int i = 0; i < words.length; i++) words[i] = in.readLong();
                mask = BitSet.valueOf(words);
            }
            default -> throw new IOException("Invalid section encoding");
        }
        var flags = new short[bounded(mask.cardinality(), remaining)];
        if ((encoding & UNIFORM) != 0) Arrays.fill(flags, in.readShort());
        else for (int i = 0; i < flags.length; i++) flags[i] = in.readShort();
        return new Page(section, revision, mask, flags);
    }

    private static void transfer(DataOutputStream out, Transfer job, ResourceScope manifest) throws IOException {
        job.validateFor(manifest);
        uuid(out, job.txId());
        endpoint(out, job.source());
        endpoint(out, job.target());
        resource(out, job.resource());
        out.writeByte(job.face());
        out.writeBoolean(job.returning());
    }

    private static void stock(DataOutputStream out, Stock stock) throws IOException {
        out.writeLong(stock.id);
        out.writeLong(stock.position);
        out.writeByte(stock.kind.ordinal());
        out.writeByte(stock.face);
        out.writeBoolean(stock.reply);
        out.writeBoolean(stock.writable);
        out.writeByte(stock.samples.size());
        for (var sample : stock.samples) resource(out,sample);
    }

    private static Stock stock(DataInputStream in) throws IOException {
        long id = in.readLong(), pos = in.readLong();
        Kind kind = kind(Kind.values(), in.readUnsignedByte());
        int face = in.readByte();
        boolean reply = bounded(in.readUnsignedByte(), 1) == 1;
        boolean writable = bounded(in.readUnsignedByte(), 1) == 1;
        var samples = new ArrayList<Resource>();
        for (int i = bounded(in.readUnsignedByte(), Stock.SLOTS); i > 0; i--) samples.add(resource(in));
        return new Stock(id,pos,kind,face,reply,writable,samples);
    }

    static void resource(DataOutputStream out, Resource resource) throws IOException {
        out.writeByte(resource.kind().ordinal());
        string(out, resource.id());
        out.writeLong(resource.amount());
        string(out, resource.nbt());
        if (resource.kind()==Kind.ITEM) {
            string(out,resource.item().icon());
            out.writeInt(resource.item().limit());
        }
    }

    static Resource resource(DataInputStream in) throws IOException {
        var kind=kind(Kind.values(),in.readUnsignedByte());
        String id=string(in,256);
        long amount=in.readLong();
        String nbt=string(in,16384);
        if (kind!=Kind.ITEM) return new Resource(kind,id,amount,nbt);
        return Resource.item(new PortableItem(new ItemIdentity(id,nbt),1,null,string(in,80),in.readInt()),amount);
    }

    private static Transfer transfer(DataInputStream in, ResourceScope manifest) throws IOException {
        var job = new Transfer(uuid(in), manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(),
            endpoint(in), endpoint(in), resource(in), in.readByte(), bounded(in.readUnsignedByte(), 1) == 1);
        job.validateFor(manifest);
        return job;
    }

    private static void endpoint(DataOutputStream out, Endpoint endpoint) throws IOException {
        string(out, endpoint.instanceId());
        out.writeInt(endpoint.x());
        out.writeInt(endpoint.y());
        out.writeInt(endpoint.z());
    }

    private static Endpoint endpoint(DataInputStream in) throws IOException {
        return new Endpoint(string(in, 128), in.readInt(), in.readInt(), in.readInt());
    }

    static void string(DataOutputStream out, String value) throws IOException {
        if (value.isEmpty()) { out.writeInt(0); return; }
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static String string(DataInputStream in, int max) throws IOException {
        int size=bounded(in.readInt(), max * 3);
        if (size==0) return "";
        byte[] bytes = new byte[size];
        in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    static void uuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    static UUID uuid(DataInputStream in) throws IOException { return new UUID(in.readLong(), in.readLong()); }

    private static void section(DataOutputStream out, Section section) throws IOException {
        out.writeInt(section.x());
        out.writeInt(section.y());
        out.writeInt(section.z());
    }

    private static Section section(DataInputStream in) throws IOException {
        return new Section(in.readInt(), in.readInt(), in.readInt());
    }

    private static int bounded(int value, int max) throws IOException {
        if (value < 0 || value > max) throw new IOException("Box packet exceeds collection budget");
        return value;
    }

    private static <T> T kind(T[] values, int ordinal) throws IOException {
        return values[bounded(ordinal, values.length - 1)];
    }

    private BoxWire() {}
}
