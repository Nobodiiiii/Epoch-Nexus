package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.*;
import java.util.*;

import static com.nobodiiiii.nexus.zone.ZoneSpatialIndex.CELLS;

/** An authenticated, ordered connection carries interest, palette baselines and sparse corrections.
 * A new subscription has a fresh serial even when it replaces a recently evicted section. */
public final class TerrainWire {
    // All producers on the environment link share this first byte. TerrainView
    // dispatches every tag in one switch so duplicate assignments fail to compile.
    static final int WANT = 1, RELEASE = 2, FULL = 3, PATCH = 4, UNAVAILABLE = 5, BODIES = 6, DEMAND = 7;
    static final int BASE_PAGES = 8, BASE_SYNC = 9, CONFIRM = 10, BASE_REPAIR = 11;
    public static final int ACTORS = 12;
    static final int OPTICAL_PAGES = 13, OPTICAL_SYNC = 14, OPTICAL_REPAIR = 15;
    static final int REVOKE = 16, COLLISION_TICKETS = 17;

    static final int MAX_REQUESTS = 128;
    static final int MAX_BODIES = 4096;
    // One center, an ordinary region radius and a separate force-tick radius.
    static final int MAX_COLLISION_COLUMNS = (ZoneBoxLink.MAX_PACKET-64)/10;
    private TerrainWire() {}

    record Request(Section section, long serial) {
        Request {
            if (serial <= 0 || !valid(section.x(), section.y(), section.z()))
                throw new IllegalArgumentException("Invalid terrain subscription");
        }
    }

    static boolean valid(int x, int y, int z) {
        return x >= -ChunkKey.LIMIT && x < ChunkKey.LIMIT && z >= -ChunkKey.LIMIT && z < ChunkKey.LIMIT
            && y >= ZoneBounds.MIN_BOX_Y >> 4 && y < ZoneBounds.MAX_BOX_Y >> 4;
    }

    interface Receiver {
        void interest(int kind, Request request, long applied) throws IOException;
        void page(Request request, long sequence, long time, BitSet indices, TerrainCell[] values) throws IOException;
        default void confirm(Request request,long sequence,long time) {}
        default void revoked(long position,long through) {}
        default void collisionTickets(Map<ChunkKey,ColumnDemand> columns) throws IOException {
            throw new IOException("Unexpected collision tickets");
        }
        void bodies(List<Presence> bodies);
    }

    @FunctionalInterface private interface Writer { void write(DataOutputStream out) throws IOException; }

    private static DataOutputStream header(ByteArrayOutputStream bytes, int kind, long layout) throws IOException {
        var out = new DataOutputStream(bytes);
        out.writeByte(kind);
        out.writeLong(layout);
        return out;
    }

    private static byte[] finish(ByteArrayOutputStream bytes) {
        if (bytes.size() > ZoneBoxLink.MAX_PACKET) throw new IllegalArgumentException("Oversize terrain packet");
        return bytes.toByteArray();
    }

    private static byte[] encode(int kind, long layout, Writer writer) {
        try {
            var bytes = new ByteArrayOutputStream();
            writer.write(header(bytes,kind,layout));
            return finish(bytes);
        } catch (IOException unexpected) { throw new IllegalStateException(unexpected); }
    }

    static byte[] interest(long layout, int kind, List<Request> requests, java.util.function.ToLongFunction<Request> applied) {
        if (kind != WANT && kind != DEMAND && kind != RELEASE) throw new IllegalArgumentException("Invalid interest");
        if (requests.isEmpty() || requests.size() > MAX_REQUESTS) throw new IllegalArgumentException("Invalid terrain request count");
        return encode(kind, layout, out -> {
            out.writeByte(requests.size());
            for (var request : requests) {
                address(out, request);
                if (kind != RELEASE) out.writeLong(applied.applyAsLong(request));
            }
        });
    }

    private static void address(DataOutputStream out, Request request) throws IOException {
        var key = request.section;
        out.writeInt(key.x());
        out.writeByte(key.y());
        out.writeInt(key.z());
        out.writeLong(request.serial);
    }

    private static Request address(DataInputStream in) throws IOException {
        return new Request(new Section(in.readInt(), in.readByte(), in.readInt()), in.readLong());
    }

    private static void stamp(DataOutputStream out,Request request,long sequence) throws IOException {
        address(out,request);
        out.writeLong(sequence);
        out.writeLong(System.currentTimeMillis());
    }

    static byte[] unavailable(long layout, Request request, long sequence) {
        return encode(UNAVAILABLE,layout,out -> stamp(out,request,sequence));
    }

    record Confirmation(Request request,long sequence) {}

    static byte[] confirmations(long layout,List<Confirmation> batch) {
        if (batch.isEmpty() || batch.size()>MAX_REQUESTS) throw new IllegalArgumentException("Invalid confirmation count");
        return encode(CONFIRM,layout,out -> {
            out.writeByte(batch.size());
            for (var item:batch) stamp(out,item.request,item.sequence);
        });
    }

    /** Complete per-lease snapshot. One native ticket kind may disappear independently. */
    static byte[] collisionTickets(long layout,Map<ChunkKey,ColumnDemand> columns) {
        if (columns.size()>MAX_COLLISION_COLUMNS) throw new IllegalArgumentException("Too many collision columns");
        return encode(COLLISION_TICKETS,layout,out -> {
            out.writeShort(columns.size());
            for (var entry : columns.entrySet()) {
                out.writeInt(entry.getKey().x);
                out.writeInt(entry.getKey().z);
                out.writeByte(entry.getValue().resident());
                out.writeByte(entry.getValue().forced());
            }
        });
    }

    static byte[] bodies(long layout, List<Presence> bodies) {
        if (bodies.size() > MAX_BODIES) throw new IllegalArgumentException("Too many roaming bounds");
        return encode(BODIES, layout, out -> {
            out.writeShort(bodies.size());
            for (var body : bodies) {
                out.writeInt(body.actor());
                out.writeDouble(body.x0()); out.writeDouble(body.y0()); out.writeDouble(body.z0());
                out.writeDouble(body.x1()); out.writeDouble(body.y1()); out.writeDouble(body.z1());
                out.writeBoolean(body.pickable());
            }
        });
    }

    /** Null indices denote a baseline. A uniform page has no index array on the wire. */
    static byte[] page(long layout, Request request, long sequence, BitSet indices, TerrainCell[] samples) {
        return page(layout,request,sequence,indices,samples,null);
    }

    static byte[] page(long layout,Request request,long sequence,BitSet indices,TerrainCell[] samples,BitSet deferred) {
        if (samples.length != CELLS || indices != null && (indices.isEmpty() || indices.length() > CELLS))
            throw new IllegalArgumentException("Invalid terrain update");
        // Keep the live capture masks out of the writer closure. The old combined
        // page lambda faulted in compiled code on 8u51 near the patch mask read.
        boolean full = indices == null;
        try {
            var bytes = new ByteArrayOutputStream();
            var out = header(bytes, full ? FULL : PATCH, layout);
            stamp(out,request,sequence);
            short[] ids = full ? new short[CELLS] : patchIndices(out,indices);
            palette(out,ids,full,samples,deferred);
            return finish(bytes);
        } catch (IOException unexpected) { throw new IllegalStateException(unexpected); }
    }

    private static short[] patchIndices(DataOutputStream out, BitSet indices) throws IOException {
        short[] positions = new short[indices.cardinality()];
        out.writeShort(positions.length);
        int n = 0;
        for (int i = indices.nextSetBit(0); i >= 0; i = indices.nextSetBit(i+1)) {
            out.writeShort(i);
            positions[n++] = (short)i;
        }
        return positions;
    }

    private static void palette(DataOutputStream out, short[] ids, boolean full, TerrainCell[] samples,
                                BitSet deferred) throws IOException {
        var palette = new LinkedHashMap<TerrainCell,Integer>();
        int cost = 0;
        // Once written, each patch position can be replaced in place by its palette id.
        for (int n = 0; n < ids.length; n++) {
            int i = full ? n : ids[n];
            TerrainCell sample = Objects.requireNonNull(samples[i]);
            Integer id = palette.get(sample);
            if (id == null) {
                // Bound pathological per-position geometry. Keep unknown cells closed, never turn them into air.
                if (cost + weight(sample) > 384 * 1024) {
                    if (deferred!=null && sample!=TerrainCell.UNKNOWN) deferred.set(i);
                    sample = TerrainCell.UNKNOWN;
                    id = palette.get(sample);
                }
                if (id == null) {
                    id = palette.size();
                    palette.put(sample, id);
                    cost += weight(sample);
                }
            }
            ids[n] = id.shortValue();
        }
        out.writeShort(palette.size());
        for (var cell : palette.keySet()) cell(out, cell);
        pack(out,ids,width(palette.size()));
    }

    private static void pack(DataOutputStream out, short[] ids, int bits) throws IOException {
        if (bits == 0) return;
        int accum = 0, shift = 0;
        for (int id : ids) {
            accum |= id << shift;
            shift += bits;
            while (shift >= 8) { out.writeByte(accum); accum >>>= 8; shift -= 8; }
        }
        if (shift != 0) out.writeByte(accum);
    }

    private static int width(int count) { return Integer.SIZE - Integer.numberOfLeadingZeros(count - 1); }

    private static int weight(TerrainCell cell) {
        return 20 + cell.state().name().length() + 100 * cell.state().properties().size() + 24 * cell.collision().size();
    }

    public static void state(DataOutputStream out, TerrainCell.State state) throws IOException {
        out.writeUTF(state.name());
        out.writeByte(state.exact() ? state.properties().size() : 255);
        for (var entry : state.properties().entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeUTF(entry.getValue());
        }
    }

    public static TerrainCell.State state(DataInputStream in) throws IOException {
        String name = in.readUTF();
        int properties = in.readUnsignedByte();
        boolean exact = properties != 255;
        if (!exact) properties = 0;
        if (properties > 16 || name.length() > 160) throw new IOException("Invalid terrain identity");
        Map<String,String> values = properties == 0 ? Map.of() : new HashMap<>();
        for (int n = 0; n < properties; n++)
            if (values.put(in.readUTF(), in.readUTF()) != null) throw new IOException("Duplicate terrain property");
        return !exact && name.isEmpty() ? TerrainCell.ANONYMOUS : new TerrainCell.State(name,values,exact);
    }

    private static void cell(DataOutputStream out, TerrainCell cell) throws IOException {
        if (cell.has(TerrainCell.BASIC)) throw new IOException("Base identity in a terrain detail page");
        out.writeByte(cell.flags() | (cell.ports() == 0 ? 0 : 128));
        if (cell.ports() != 0) {
            out.writeByte(cell.ports() >>> 16);
            out.writeShort(cell.ports());
            out.writeLong(cell.provider());
        }
        out.writeByte(cell.fluid());
        out.writeByte(cell.light());
        state(out,cell.state());
        if (cell.has(TerrainCell.UNAVAILABLE)) { out.writeByte(254); return; }
        shape(out,cell.collision());
    }

    public static void shape(DataOutputStream out,List<TerrainCell.Box> boxes) throws IOException {
        if (boxes.equals(TerrainCell.FULL)) { out.writeByte(255); return; }
        if (boxes.size()>TerrainCell.MAX_BOXES) throw new IOException("Invalid terrain shape");
        out.writeByte(boxes.size());
        for (var b : boxes) {
            out.writeFloat(b.x0()); out.writeFloat(b.y0()); out.writeFloat(b.z0());
            out.writeFloat(b.x1()); out.writeFloat(b.y1()); out.writeFloat(b.z1());
        }
    }

    private static TerrainCell cell(DataInputStream in) throws IOException {
        int header = in.readUnsignedByte();
        int ports = header < 128 ? 0 : in.readUnsignedByte() << 16 | in.readUnsignedShort();
        long provider = header<128 ? 0 : in.readLong();
        int flags = header & 127, fluid = in.readUnsignedByte(), light = in.readUnsignedByte();
        var state = state(in);
        int count = in.readUnsignedByte();
        if (count==254) {
            if (header!=0 || fluid!=0 || light!=0 || !state.equals(TerrainCell.ANONYMOUS))
                throw new IOException("Invalid unavailable terrain marker");
            return TerrainCell.UNKNOWN;
        }
        return new TerrainCell(state, shape(in,count), flags, fluid, light, ports,provider);
    }

    public static List<TerrainCell.Box> shape(DataInputStream in) throws IOException {
        return shape(in,in.readUnsignedByte());
    }

    private static List<TerrainCell.Box> shape(DataInputStream in,int count) throws IOException {
        if (count != 255 && count > TerrainCell.MAX_BOXES) throw new IOException("Invalid terrain shape");
        var boxes = count == 255 ? TerrainCell.FULL : count == 0 ? TerrainCell.EMPTY : new ArrayList<TerrainCell.Box>(count);
        if (count != 255) for (int n = 0; n < count; n++)
            boxes.add(new TerrainCell.Box(in.readFloat(),in.readFloat(),in.readFloat(),in.readFloat(),in.readFloat(),in.readFloat()));
        return boxes;
    }

    static byte[] revoke(long layout,List<Long> positions,Map<Long,Long> changes) {
        return encode(REVOKE,layout,out -> {
            out.writeByte(positions.size());
            for (long pos:positions) { out.writeLong(pos); out.writeLong(changes.get(pos)); }
        });
    }

    static void receive(byte[] data, long layout, Receiver receiver) throws IOException {
        if (data.length > ZoneBoxLink.MAX_PACKET) throw new IOException("Oversize terrain packet");
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            int kind = in.readUnsignedByte();
            long revision=in.readLong();
            // A revocation never grants access. A layout change on the same connection
            // must not swallow a native invalidation of a previously cached lookup.
            if (kind==REVOKE) {
                int count=in.readUnsignedByte();
                if (count==0 || count>MAX_REQUESTS || in.available()!=count*16) throw new IOException("Invalid port changes");
                for (int i=0;i<count;i++) {
                    long pos=in.readLong(), through=in.readLong();
                    if (through<=0 || !valid(ZoneCells.x(pos)>>4,ZoneCells.y(pos)>>4,ZoneCells.z(pos)>>4))
                        throw new IOException("Invalid port address");
                    receiver.revoked(pos,through);
                }
                return;
            }
            if (revision != layout) return; // Old geometry can still have messages in flight.
            if (kind == WANT || kind == DEMAND || kind == RELEASE) {
                int count = in.readUnsignedByte();
                if (count < 1 || count > MAX_REQUESTS) throw new IOException("Invalid terrain request count");
                var requests = new Request[count];
                var applied = new long[count];
                for (int i = 0; i < count; i++) {
                    requests[i] = address(in);
                    if (kind != RELEASE) applied[i] = in.readLong();
                    if (applied[i] < 0 || applied[i] > Long.MAX_VALUE / 2) throw new IOException("Invalid terrain receipt");
                }
                end(in);
                for (int i = 0; i < count; i++) receiver.interest(kind, requests[i], applied[i]);
            } else if (kind == COLLISION_TICKETS) {
                int count=in.readUnsignedShort();
                if (count>MAX_COLLISION_COLUMNS || in.available()!=count*10) throw new IOException("Invalid collision ticket count");
                var columns=new LinkedHashMap<ChunkKey,ColumnDemand>();
                for (int i=0;i<count;i++) {
                    var key=new ChunkKey(in.readInt(),in.readInt());
                    var demand=new ColumnDemand(in.readByte(),in.readByte());
                    if (columns.put(key,demand)!=null) throw new IOException("Duplicate region ticket center");
                }
                receiver.collisionTickets(columns);
            } else if (kind == CONFIRM) {
                int count=in.readUnsignedByte();
                if (count<1 || count>MAX_REQUESTS) throw new IOException("Invalid confirmation count");
                var requests=new Request[count];
                var sequences=new long[count];
                var times=new long[count];
                for (int i=0;i<count;i++) {
                    requests[i]=address(in);
                    sequences[i]=in.readLong();
                    times[i]=in.readLong();
                    if (sequences[i]<=0 || sequences[i]>Long.MAX_VALUE/2 || times[i]<=0)
                        throw new IOException("Invalid detail stamp");
                }
                end(in);
                for (int i=0;i<count;i++) receiver.confirm(requests[i],sequences[i],times[i]);
            } else if (kind == BODIES) {
                int count = in.readUnsignedShort();
                if (count > MAX_BODIES) throw new IOException("Too many roaming bounds");
                List<Presence> result = new ArrayList<>(count);
                for (int i = 0; i < count; i++) result.add(new Presence(in.readInt(),in.readDouble(),in.readDouble(),in.readDouble(),
                    in.readDouble(),in.readDouble(),in.readDouble(),in.readBoolean()));
                end(in);
                receiver.bodies(List.copyOf(result));
            } else {
                Request request = address(in);
                long sequence = in.readLong(), time = in.readLong();
                if (sequence<=0 || sequence>Long.MAX_VALUE/2 || time<=0) throw new IOException("Invalid detail stamp");
                if (kind == UNAVAILABLE) {
                    end(in);
                    receiver.page(request,sequence,time,null,null);
                    return;
                }
                if (kind != FULL && kind != PATCH) throw new IOException("Invalid terrain opcode");
                BitSet indices = null;
                int count = CELLS;
                if (kind == PATCH) {
                    count = in.readUnsignedShort();
                    if (count < 1 || count > CELLS) throw new IOException("Invalid terrain patch length");
                    indices = new BitSet(CELLS);
                    for (int i = 0, last = -1; i < count; i++) {
                        int index = in.readUnsignedShort();
                        if (index <= last || index >= CELLS) throw new IOException("Unordered terrain patch");
                        indices.set(last = index);
                    }
                }
                int size = in.readUnsignedShort();
                if (size < 1 || size > count) throw new IOException("Invalid terrain palette length");
                TerrainCell[] palette = new TerrainCell[size];
                for (int n = 0; n < size; n++) palette[n] = cell(in);
                int bits = width(size), mask = (1 << bits) - 1;
                TerrainCell[] cells = new TerrainCell[count];
                for (int n = 0, accum = 0, have = 0; n < count; n++) {
                    while (have < bits) { accum |= in.readUnsignedByte() << have; have += 8; }
                    int id = accum & mask;
                    if (id >= size) throw new IOException("Invalid terrain palette index");
                    cells[n] = palette[id];
                    accum >>>= bits;
                    have -= bits;
                    if (n == count - 1 && accum != 0) throw new IOException("Invalid terrain padding");
                }
                end(in);
                receiver.page(request,sequence,time,indices,cells);
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid terrain message", invalid);
        }
    }

    private static void end(DataInputStream in) throws IOException {
        if (in.read() != -1) throw new IOException("Trailing terrain bytes");
    }
}
