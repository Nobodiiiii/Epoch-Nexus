package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.*;
import java.util.Objects;
import java.util.UUID;

/** One public capability method, including the face actually supplied by the caller.
 * The native world/dimension is fixed by the authenticated overworld mount. */
public record PortCall(UUID zone, UUID space, String caller, String owner, long epoch, long layout,
                       long position, long provider, UUID operation, Query query) implements MutationLedger.Call {
    @Override public boolean writes() { return query.writes(); }
    private static final Method[] METHODS=Method.values();
    private static final Kind[] KINDS=Kind.values();
    // One native server issues mutations in order. The process nonce survives a link reconnect.
    private static final long PROCESS=UUID.randomUUID().getMostSignificantBits();
    private static final java.util.concurrent.atomic.AtomicLong NEXT=new java.util.concurrent.atomic.AtomicLong();
    // Native slot indices are encoded as unsigned shorts.
    static final int SLOT_COUNT = 1 << 16;
    public enum Method {
        DESCRIBE, SIZE, READ, LIMIT, VALID, CAN_INSERT, CAN_EXTRACT, STACK_LIMIT,
        TEST_INSERT, TEST_EXTRACT, INSERT, EXTRACT, LOOKUP, HAS;

        public boolean lookup() { return this==LOOKUP || this==HAS; }
        public boolean writes() { return this==INSERT || this==EXTRACT; }
        public boolean moves() { return writes() || this==TEST_INSERT || this==TEST_EXTRACT; }
        public boolean inserting() { return this==INSERT || this==TEST_INSERT; }
    }

    // resource is the caller's argument. For an unfiltered extraction, witness
    // carries the identity observed during simulation for receipt validation.
    public record Query(Method method,Kind kind,int face,int slot,int amount,Resource resource,Resource witness) {
        public Query(Method method,Kind kind,int face,int slot,int amount,Resource resource) {
            this(method,kind,face,slot,amount,resource,null);
        }

        public Query {
            Objects.requireNonNull(method);
            Objects.requireNonNull(kind);
            if (face < -1 || face > 5 || !canEncodeSlot(slot) || amount < 0
                || witness!=null && (method!=Method.EXTRACT || resource!=null || witness.kind()!=kind || witness.amount()!=amount)
                || method.moves()!=(amount>0) || resource!=null && (resource.kind()!=kind
                    || resource.amount()>Integer.MAX_VALUE || method.moves() && amount!=resource.amount())
                || (method.inserting() || method==Method.VALID || method==Method.STACK_LIMIT) && resource==null
                || resource!=null && !method.moves() && method!=Method.VALID && method!=Method.STACK_LIMIT
                || method==Method.STACK_LIMIT && kind!=Kind.ITEM
                || kind==Kind.ENERGY && slot!=0 || (method==Method.CAN_EXTRACT || method==Method.CAN_INSERT)
                    && kind!=Kind.ENERGY) throw new IllegalArgumentException("Invalid native capability arguments");
        }

        /** Only checks the wire index. The native handler determines which slots or tanks exist. */
        public static boolean canEncodeSlot(int slot) {
            return slot >= 0 && slot < SLOT_COUNT;
        }

        public static Query inspect(Method method, Kind kind, int face, int slot) {
            return new Query(method, kind, face, slot, 0, null);
        }

        public static Query insert(Kind kind, int face, int slot, int amount, Resource value, boolean simulate) {
            return new Query(simulate ? Method.TEST_INSERT : Method.INSERT, kind, face, slot, amount, value);
        }

        public static Query extract(Kind kind, int face, int slot, int amount, Resource value, boolean simulate) {
            return new Query(simulate ? Method.TEST_EXTRACT : Method.EXTRACT, kind, face, slot, amount, value);
        }

        public static Query move(Kind kind, int face, int slot, int amount, Resource value, boolean inserting, boolean simulate) {
            return inserting ? insert(kind, face, slot, amount, value, simulate)
                : extract(kind, face, slot, amount, value, simulate);
        }

        public boolean writes() { return method.writes(); }
        public boolean inserting() { return method.inserting(); }
        public boolean requiresInput() { return inserting() || method==Method.VALID || method==Method.CAN_INSERT; }
        Resource identity() { return resource==null ? witness : resource; }
        public boolean matches(Resource other) {
            return other!=null && other.kind()==kind && (identity()==null || identity().sameIdentity(other));
        }
    }

    /** The quantity is an actual accepted/extracted amount, a limit, a boolean, or a described mask.
     * A negative result cannot be represented. A missing provider never grants a device lease. */
    public record Result(int value,Resource resource) {
        public static final Result ZERO=new Result(0,null);
        public Result {
            if (value<0 || resource!=null && value!=resource.amount()) throw new IllegalArgumentException("Invalid native result");
        }
        public static Result number(int n) { return n==0 ? ZERO : new Result(n,null); }
        public static Result flag(boolean ok) { return ok ? number(1) : ZERO; }
        public static Result resource(Resource resource) {
            return resource==null ? ZERO : new Result(Math.toIntExact(resource.amount()),resource);
        }
        public Result validate(Query query) {
            if (query.method.moves() && value>query.amount || resource!=null && !query.matches(resource)
                || query.method.moves() && !query.inserting() && query.kind!=Kind.ENERGY && value>0 && resource==null
                || query.method==Method.DESCRIBE && value>>>21!=0 || query.method.lookup() && value>1
                || query.method==Method.SIZE && value>SLOT_COUNT
                || (query.method==Method.CAN_INSERT || query.method==Method.CAN_EXTRACT || query.method==Method.VALID)
                    && value>1) throw new IllegalArgumentException("Mismatched capability result");
            return this;
        }
    }

    public record Reply(long provider, Result result,boolean denied) implements MutationLedger.Outcome {
        public static final Reply DENIED = new Reply(0,Result.ZERO,true);
        public Reply(long provider,Result result) { this(provider,result,false); }
        public Reply {
            Objects.requireNonNull(result);
            if (provider<0 || provider==0 && result.value!=0 || denied && provider!=0)
                throw new IllegalArgumentException("Invalid provider receipt");
        }
        public byte[] encode() {
            return packet(result.resource==null ? 14 : 128,out -> {
                out.writeLong(provider);
                out.writeInt(result.value);
                optional(out,result.resource);
                out.writeBoolean(denied);
            });
        }
        public static Reply read(byte[] data) throws IOException {
            try (var in = input(data)) {
                var reply = new Reply(in.readLong(),new Result(in.readInt(),optional(in)),present(in));
                end(in);
                return reply;
            } catch (IllegalArgumentException invalid) { throw new IOException("Malformed capability result",invalid); }
        }
    }

    public PortCall {
        Objects.requireNonNull(zone);
        Objects.requireNonNull(query);
        BlockBoxManifest.requireInstance(caller);
        BlockBoxManifest.requireInstance(owner);
        BlockBoxManifest.requirePosition(ZoneCells.x(position),ZoneCells.y(position),ZoneCells.z(position));
        if (caller.equals(owner) || epoch<1 || layout<0 || provider<0
            || !query.method.lookup() && (provider==0)!=(query.method==Method.DESCRIBE)
            || (operation!=null)!=query.writes() || query.writes() && (query.identity()==null || operation.getLeastSignificantBits()<=0))
            throw new IllegalArgumentException("Invalid capability authority");
    }

    public static PortCall create(ResourceScope scope,boolean guest,long position,long provider,Query query) {
        return new PortCall(scope.zoneId(),scope.portSpace(position),
            guest ? scope.targetInstanceId() : scope.mainInstanceId(),guest ? scope.mainInstanceId() : scope.targetInstanceId(),
            scope.scopeEpoch(),scope.layoutRevision(),position,provider,query.writes() ? new UUID(PROCESS,NEXT.incrementAndGet()) : null,query);
    }

    public boolean addresses(ResourceScope scope,boolean guest) {
        return zone.equals(scope.zoneId()) && epoch==scope.scopeEpoch() && layout==scope.layoutRevision()
            && owner.equals(guest ? scope.targetInstanceId() : scope.mainInstanceId())
            && caller.equals(guest ? scope.mainInstanceId() : scope.targetInstanceId())
            && scope.ownsPort(position,guest) && Objects.equals(space,scope.portSpace(position));
    }

    public byte[] encode() {
        // 67 fixed bytes, then the two instance ids and any optional fields.
        return packet(67+caller.length()+owner.length()+(space==null ? 0 : 16)+(operation==null ? 0 : 16)
            +(query.resource==null ? 0 : 96),out -> {
            BoxWire.uuid(out,zone);
            out.writeBoolean(space!=null);
            if (space!=null) BoxWire.uuid(out,space);
            BoxWire.string(out,caller);
            BoxWire.string(out,owner);
            out.writeLong(epoch);
            out.writeLong(layout);
            out.writeLong(position);
            out.writeLong(provider);
            out.writeByte(query.method.ordinal());
            if (operation!=null) BoxWire.uuid(out,operation);
            out.writeByte(query.kind.ordinal());
            out.writeByte(query.face);
            out.writeShort(query.slot);
            out.writeInt(query.amount);
            optional(out,query.resource);
            if (query.witness!=null) BoxWire.resource(out,query.witness);
        });
    }

    public static PortCall read(byte[] data) throws IOException {
        try (var in = input(data)) {
            var zone = BoxWire.uuid(in);
            UUID space = present(in) ? BoxWire.uuid(in) : null;
            String caller=BoxWire.string(in,128),owner=BoxWire.string(in,128);
            long epoch=in.readLong(),layout=in.readLong(),pos=in.readLong(),device=in.readLong();
            Method method=METHODS[in.readUnsignedByte()];
            UUID id=method.writes() ? BoxWire.uuid(in) : null;
            var kind=KINDS[in.readUnsignedByte()];
            int face=in.readByte(),slot=in.readUnsignedShort(),amount=in.readInt();
            var resource=optional(in);
            var witness=method==Method.EXTRACT && resource==null ? BoxWire.resource(in) : null;
            var query=new Query(method,kind,face,slot,amount,resource,witness);
            end(in);
            return new PortCall(zone,space,caller,owner,epoch,layout,pos,device,id,query);
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            throw new IOException("Malformed capability request",invalid);
        }
    }

    private static void optional(DataOutputStream out,Resource value) throws IOException {
        out.writeBoolean(value!=null);
        if (value!=null) BoxWire.resource(out,value);
    }
    private static boolean present(DataInputStream in) throws IOException {
        int value=in.readUnsignedByte();
        if (value>1) throw new IOException("Invalid optional field");
        return value==1;
    }
    private static Resource optional(DataInputStream in) throws IOException { return present(in) ? BoxWire.resource(in) : null; }
    private static DataInputStream input(byte[] bytes) throws IOException {
        if (bytes.length>65536) throw new IOException("Oversize capability packet");
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
    private static void end(DataInputStream in) throws IOException {
        if (in.available()!=0) throw new IOException("Trailing capability bytes");
    }
    @FunctionalInterface private interface Writer { void write(DataOutputStream out) throws IOException; }
    private static byte[] packet(int capacity,Writer writer) {
        try {
            var bytes=new BoxWire.Packet(capacity);
            writer.write(new DataOutputStream(bytes));
            if (bytes.size()>65536) throw new IllegalArgumentException("Capability packet too large");
            return bytes.finish();
        } catch (IOException internal) { throw new IllegalStateException(internal); }
    }
}
