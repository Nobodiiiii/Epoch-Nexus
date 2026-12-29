package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import com.nobodiiiii.nexus.terrain.TerrainCell.Box;
import com.nobodiiiii.nexus.terrain.TerrainWire;

import java.io.*;
import java.util.UUID;
import java.util.List;

import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;

/** One synchronous native operation. The direction window supplies the peer and sequence. */
public record BlockCall(UUID zone, long epoch, long layout, long position, Method method,
                        State state, int flags, int depth, Move move) {
    public record Move(long to, UUID sourceSpace, UUID targetSpace, int rotation) {
        public Move {
            if (sourceSpace==null && targetSpace==null || rotation<0 || rotation>3)
                throw new IllegalArgumentException("Invalid space transform");
        }
    }
    public enum Method {
        READ, CHUNK_READ, SECTION_READ, PALETTE_READ, FLUID, CHUNK_FLUID, SECTION_FLUID, PROBE,
        SIGNAL, DIRECT_SIGNAL, ANALOG, LIGHT, RAW_LIGHT, HARDNESS, SPACE_VIEW, CHECK_MOVE, MOVE, RELEASE_SPACE, SYNC_MOVE,
        SET, CHUNK_SET, SECTION_SET, PALETTE_SET, PALETTE_EXCHANGE, PALETTE_UNCHECKED, DESTROY, CLAIM, ADOPT, CONFIRM;

        public boolean storageWrite() {
            return this==CHUNK_SET || this==SECTION_SET || this==PALETTE_SET || this==PALETTE_EXCHANGE || this==PALETTE_UNCHECKED;
        }

        public boolean writes() {
            return this == SET || storageWrite() || this == MOVE || this==RELEASE_SPACE
                || this == DESTROY || this == CLAIM || completes();
        }
        public boolean completes() { return this == ADOPT || this == CONFIRM; }
        public boolean signal() { return this==SIGNAL || this==DIRECT_SIGNAL || this==ANALOG; }
        public boolean synchronousRead() {
            return switch (this) {
                case READ, CHUNK_READ, SECTION_READ, PALETTE_READ, FLUID, CHUNK_FLUID, SECTION_FLUID,
                     SIGNAL, DIRECT_SIGNAL, ANALOG, LIGHT, RAW_LIGHT, HARDNESS -> true;
                default -> false;
            };
        }
    }

    public enum Status { DENIED, VALUE, UNMAPPED, PREPARED, RETIRED, SYNCED, UNLOADED, NOT_OWNER }
    private static final Method[] METHODS=Method.values();
    private static final Status[] STATUSES=Status.values();

    public BlockCall(ResourceScope scope, long pos, Method method, State state, int flags, int depth) {
        this(scope.zoneId(), scope.scopeEpoch(), scope.layoutRevision(), pos, method, state, flags, depth, null);
    }

    public BlockCall(ResourceScope scope, long pos, Method method, Move move) {
        this(scope.zoneId(),scope.scopeEpoch(),scope.layoutRevision(),pos,method,ANONYMOUS,0,0,move);
    }

    // MOVE uses the existing two integer fields for the ordered batch index and length.
    public BlockCall(ResourceScope scope,long pos,Method method,Move move,int index,int count) {
        this(scope.zoneId(),scope.scopeEpoch(),scope.layoutRevision(),pos,method,ANONYMOUS,index,count,move);
    }

    public BlockCall {
        if ((method==Method.CHECK_MOVE || method==Method.MOVE)!=(move!=null)
            || (method == Method.SET || method.storageWrite() || method == Method.CLAIM || method == Method.ADOPT) != state.exact()
            || !state.exact() && !state.equals(ANONYMOUS)
            || (method == Method.DESTROY || method.storageWrite() || method == Method.LIGHT) && (flags & ~1) != 0
            || (method == Method.SIGNAL || method == Method.DIRECT_SIGNAL) && (flags<0 || flags>=6))
            throw new IllegalArgumentException("Invalid block call");
    }

    public boolean matches(ResourceScope current) {
        return (current instanceof BlockBoxManifest || current instanceof ResourceScope.Columns && method.signal())
            && zone.equals(current.zoneId())
            && epoch == current.scopeEpoch() && layout == current.layoutRevision();
    }

    /** ADOPT addresses the original revision on the peer after local publication. */
    boolean issuedBy(ResourceScope local, boolean guest) {
        if (method==Method.MOVE && !guest && !matches(local))
            return local instanceof BlockBoxManifest box && zone.equals(local.zoneId()) && epoch==local.scopeEpoch()
                && flags==0 && depth>0 && layout<local.layoutRevision() && local.layoutRevision()-layout<=2L*depth
                && java.util.Objects.equals(box.spaces().get(move.to()),move.targetSpace());
        if (method!=Method.ADOPT) return matches(local);
        return !guest && local instanceof BlockBoxManifest box && zone.equals(box.zoneId())
            && epoch==box.scopeEpoch() && layout==box.layoutRevision()-1 && box.claimed(position);
    }

    public byte[] encode() throws IOException {
        // Even an empty state needs 52 bytes before the window header.
        var bytes = new BoxWire.Packet(state==ANONYMOUS && move==null ? 52 : 96);
        var out = new DataOutputStream(bytes);
        BoxWire.uuid(out, zone);
        out.writeLong(epoch);
        out.writeLong(layout);
        out.writeLong(position);
        out.writeByte(method.ordinal());
        TerrainWire.state(out, state);
        out.writeInt(flags);
        out.writeInt(depth);
        if (move!=null) {
            out.writeLong(move.to());
            out.writeByte(move.rotation());
            out.writeBoolean(move.sourceSpace()!=null);
            if (move.sourceSpace()!=null) BoxWire.uuid(out,move.sourceSpace());
            out.writeBoolean(move.targetSpace()!=null);
            if (move.targetSpace()!=null) BoxWire.uuid(out,move.targetSpace());
        }
        return bytes.finish();
    }

    static BlockCall decode(byte[] bytes) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(bytes));
        var zone=BoxWire.uuid(in);
        long epoch=in.readLong(),layout=in.readLong(),pos=in.readLong();
        var method=METHODS[in.readUnsignedByte()];
        var state=TerrainWire.state(in);
        int flags=in.readInt(),depth=in.readInt();
        Move move=null;
        if (method==Method.CHECK_MOVE || method==Method.MOVE) {
            long to=in.readLong();
            int rotation=in.readUnsignedByte();
            move=new Move(to,in.readBoolean() ? BoxWire.uuid(in) : null,in.readBoolean() ? BoxWire.uuid(in) : null,rotation);
        }
        var call = new BlockCall(zone,epoch,layout,pos,method,state,flags,depth,move);
        if (in.available() != 0) throw new IOException("Trailing block request");
        return call;
    }

    /** Public spatial properties of an owner-resident cell. The model key is a
     * native block state description, never a block entity or a transferable state. */
    public record SpaceView(String model, List<Box> collision, List<Box> outline, int light) {
        public SpaceView {
            if (model.isEmpty() || model.length()>8192 || (light & ~15)!=0)
                throw new IllegalArgumentException("Invalid space cell");
            collision=List.copyOf(collision);
            outline=List.copyOf(outline);
        }
    }

    /** A false native return is a delivered VALUE, distinct from a refused request. */
    public record Reply(Status status, State state, int value, int projection, SpaceView view) {
        public Reply(Status status,State state,int value,int projection) {
            this(status,state,value,projection,null);
        }
        public static final Reply DENIED = new Reply(Status.DENIED);
        public Reply(Status status) { this(status, ANONYMOUS, 0, 0); }
        public Reply(State state, int value, int projection) { this(Status.VALUE, state, value, projection); }

        byte[] encode() throws IOException {
            var bytes = new BoxWire.Packet(state==ANONYMOUS && view==null ? 13 : 64);
            var out = new DataOutputStream(bytes);
            out.writeByte(status.ordinal());
            TerrainWire.state(out, state);
            out.writeInt(value);
            out.writeInt(projection);
            out.writeBoolean(view!=null);
            if (view!=null) {
                out.writeUTF(view.model());
                TerrainWire.shape(out,view.collision());
                TerrainWire.shape(out,view.outline());
                out.writeByte(view.light());
            }
            return bytes.finish();
        }

        static Reply decode(byte[] bytes) throws IOException {
            var in = new DataInputStream(new ByteArrayInputStream(bytes));
            var status=STATUSES[in.readUnsignedByte()];
            var state=TerrainWire.state(in);
            int value=in.readInt(),projection=in.readInt();
            var view=in.readBoolean() ? new SpaceView(in.readUTF(),TerrainWire.shape(in),
                TerrainWire.shape(in),in.readUnsignedByte()) : null;
            var reply = new Reply(status,state,value,projection,view);
            if (in.available() != 0) throw new IOException("Trailing block reply");
            return reply;
        }
    }
}
