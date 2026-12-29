package com.nobodiiiii.nexus.actor;

import com.nobodiiiii.nexus.box.MutationLedger;
import com.nobodiiiii.nexus.box.ResourceScope;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** A receiver-directed native operation. No remote class names, field offsets or executable payloads. */
public record ActorCall(UUID zone,String caller,String owner,long epoch,long layout,UUID operation,UUID parent,
                        ActorBody receiver,ActorBody source,Method method,double x,double y,double z,
                        ActorDamage damage,Payload payload,long callerTick)
        implements MutationLedger.Call {
    private static final long PROCESS=UUID.randomUUID().getMostSignificantBits();
    private static final AtomicLong NEXT=new AtomicLong();
    public enum Method {
        PUSH, VELOCITY, HURT, KNOCKBACK, KILLED,
        SET_VELOCITY, HEAL, IGNITE, EFFECT_TICK, EFFECT_CURE, EFFECT_SYNC, ATTRIBUTE_MOD,
        EFFECT_HAS, EFFECT_GET, EFFECT_UPDATE, EFFECT_HURT, EFFECT_END, EFFECT_CLEAR, SET_HEALTH, SET_ABSORPTION
    }
    public static final int IGNITE_SECONDS=0, IGNITE_TICKS=1, IGNITE_REMAINING=2;
    public static final int CURE_ALL=0, CURE_ITEM=1, CURE_KEY=2;
    public static final int VEL_SYNC_MARK=1, EFFECT_SELF=16, EFFECT_OWNER_SOURCE=32, EFFECT_PROBE=64;
    public static final int MAX_ITEM_CHARS=16000;

    /** Typed optional arguments for native status, cure and attribute operations. */
    public record Payload(String primary,String secondary,int a,int b,int flags,String operand) {
        public Payload(String primary,String secondary,int a,int b,int flags) {
            this(primary,secondary,a,b,flags,"");
        }
        public Payload {
            Objects.requireNonNull(primary);
            Objects.requireNonNull(secondary);
            if (primary.length()>MAX_ITEM_CHARS || secondary.length()>256 || operand.length()>256)
                throw new IllegalArgumentException("Oversize actor payload");
        }
        void write(DataOutput out) throws IOException {
            out.writeUTF(primary); out.writeUTF(secondary);
            out.writeInt(a); out.writeInt(b); out.writeInt(flags); out.writeUTF(operand);
        }
        static Payload read(DataInput in) throws IOException {
            return new Payload(in.readUTF(),in.readUTF(),in.readInt(),in.readInt(),in.readInt(),in.readUTF());
        }
    }

    /** Backwards-compatible constructor for existing call sites and tests without extra payload. */
    public ActorCall(UUID zone,String caller,String owner,long epoch,long layout,UUID operation,UUID parent,
                     ActorBody receiver,ActorBody source,Method method,double x,double y,double z,ActorDamage damage) {
        this(zone,caller,owner,epoch,layout,operation,parent,receiver,source,method,x,y,z,damage,null);
    }

    public ActorCall(UUID zone,String caller,String owner,long epoch,long layout,UUID operation,UUID parent,
                     ActorBody receiver,ActorBody source,Method method,double x,double y,double z,ActorDamage damage,Payload payload) {
        this(zone,caller,owner,epoch,layout,operation,parent,receiver,source,method,x,y,z,damage,payload,0);
    }

    public ActorCall {
        Objects.requireNonNull(zone);
        Objects.requireNonNull(receiver);
        Objects.requireNonNull(method);
        boolean requiresSource=method==Method.PUSH || method==Method.KILLED;
        boolean read=method==Method.EFFECT_HAS || method==Method.EFFECT_GET;
        boolean requiresPayload=method==Method.EFFECT_CURE || method==Method.EFFECT_SYNC || method==Method.ATTRIBUTE_MOD
            || read || method==Method.EFFECT_UPDATE || method==Method.EFFECT_CLEAR;
        if (caller.isEmpty() || caller.length()>128 || owner.isEmpty() || owner.length()>128 || caller.equals(owner)
                || epoch<1 || layout<0 || callerTick<0 || operation.getLeastSignificantBits()<=0 || operation.equals(parent)
                || requiresSource && source==null
                || parent!=null && (parent.getLeastSignificantBits()<=0
                    || method==Method.PUSH || method==Method.EFFECT_TICK)
                || method==Method.KILLED && (parent==null || source==null || !source.has(ActorBody.LIVING))
                || (method==Method.KNOCKBACK || method==Method.HEAL || method==Method.EFFECT_TICK
                    || method==Method.SET_HEALTH || method==Method.SET_ABSORPTION
                    || method==Method.EFFECT_HURT || method==Method.EFFECT_END || requiresPayload)
                    && !receiver.has(ActorBody.LIVING)
                || (method==Method.HURT || method==Method.EFFECT_HURT)!=(damage!=null)
                || (damage!=null || method==Method.SET_HEALTH || method==Method.SET_ABSORPTION) && (x!=(float)x || y!=0 || z!=0)
                || method==Method.EFFECT_END && (x!=0 && x!=1 || y!=0 || z!=0)
                || method==Method.HEAL && (x!=(float)x || x<0 || y!=0 || z!=0)
                || method==Method.IGNITE && (x!=(int)x || y!=IGNITE_SECONDS && y!=IGNITE_TICKS && y!=IGNITE_REMAINING || z!=0)
                || source!=null && receiver.key().uuid().equals(source.key().uuid())
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || (method==Method.PUSH || method==Method.KILLED) && (x!=0 || y!=0 || z!=0)
                || requiresPayload && payload==null
                || (read || method==Method.EFFECT_UPDATE) && (payload.primary.isEmpty() || source!=null || x!=0 || y!=0 || z!=0)
                || method==Method.EFFECT_UPDATE && payload.secondary.isEmpty()
                || payload!=null && (method==Method.EFFECT_UPDATE ? payload.operand.isEmpty() : !payload.operand.isEmpty())
                || payload!=null && payload.primary.length()>256 && !((method==Method.EFFECT_CURE || method==Method.EFFECT_CLEAR) && payload.a==CURE_ITEM)
                || method==Method.EFFECT_TICK && (x!=(int)x || y!=0 || z!=0)
                || method==Method.ATTRIBUTE_MOD && (payload.a<0 || payload.a>2)
                || (method==Method.EFFECT_CURE || method==Method.EFFECT_CLEAR) && (payload.a<CURE_ALL || payload.a>CURE_KEY)
                || !requiresPayload && method!=Method.SET_VELOCITY && payload!=null)
            throw new IllegalArgumentException("Invalid entity operation");
    }

    @Override public boolean writes() { return true; }

    public boolean ownerSource() {
        return method==Method.EFFECT_SYNC && (payload.flags&EFFECT_OWNER_SOURCE)!=0;
    }

    /** True when the receiver lives on the caller side and the peer hosts companion state for it. */
    public boolean companion() {
        return method==Method.EFFECT_TICK || method==Method.EFFECT_CURE
            || method==Method.EFFECT_HURT || method==Method.EFFECT_END;
    }

    /** Mobile actors are located by instance and lifetime, not the block under their feet. */
    @Override public boolean addresses(ResourceScope scope,boolean guest) {
        return scope.zoneId().equals(zone) && scope.scopeEpoch()==epoch && scope.layoutRevision()==layout
            && caller.equals(guest ? scope.mainInstanceId() : scope.targetInstanceId())
            && owner.equals(guest ? scope.targetInstanceId() : scope.mainInstanceId());
    }

    public static ActorCall create(ResourceScope scope,boolean guest,ActorCall parent,ActorBody target,ActorBody source,
                                   Method method,double x,double y,double z,ActorDamage damage) {
        return create(scope,guest,parent,target,source,method,x,y,z,damage,null);
    }

    public static ActorCall create(ResourceScope scope,boolean guest,ActorCall parent,ActorBody target,ActorBody source,
                                   Method method,double x,double y,double z,ActorDamage damage,Payload payload) {
        return create(scope,guest,parent,target,source,method,x,y,z,damage,payload,0);
    }

    public static ActorCall create(ResourceScope scope,boolean guest,ActorCall parent,ActorBody target,ActorBody source,
                                   Method method,double x,double y,double z,ActorDamage damage,Payload payload,long callerTick) {
        return new ActorCall(scope.zoneId(),guest ? scope.targetInstanceId() : scope.mainInstanceId(),
            guest ? scope.mainInstanceId() : scope.targetInstanceId(),scope.scopeEpoch(),scope.layoutRevision(),
            new UUID(PROCESS,NEXT.incrementAndGet()),parent==null ? null : parent.operation,
            target,source,method,x,y,z,damage,payload,callerTick);
    }

    /** Only arguments actually exposed as foreign native entities grant a return path.
     * Metadata on a numeric operation (for example a velocity change) grants none. */
    private boolean exposes(ActorBody.Key key) {
        if (damage!=null && damage.references(key,false)) return true;
        if (companion()) return receiver.key().equals(key);
        return switch (method) {
            case PUSH, KILLED, KNOCKBACK, EFFECT_SYNC -> source!=null && !ownerSource() && source.key().equals(key);
            default -> false;
        };
    }

    /** A child may pass a borrowed handle back to its owner, or identify the
     * executing receiver. A companion has no local receiver and samples its
     * own native sources at the call site. Never invent a missing source. */
    private boolean acceptsSource(ActorBody body,boolean atOwner) {
        if (atOwner) return exposes(body.key());
        return companion() || receiver.key().equals(body.key()) || damage!=null && damage.references(body.key(),true);
    }

    private boolean acceptsSubject(ActorDamage.Subject subject) {
        return subject==null || acceptsSource(subject.body(),subject.atReceiver());
    }

    public boolean accepts(ActorCall child) {
        if (child==null || !operation.equals(child.parent) || !zone.equals(child.zone)
                || epoch!=child.epoch || layout!=child.layout
                || !owner.equals(child.caller) || !caller.equals(child.owner)) return false;
        var key=child.receiver.key();
        if (child.method==Method.KILLED)
            return method==Method.HURT && damage.cause()!=null && damage.cause().matches(key,false)
                && receiver.key().equals(child.source.key());
        if (child.companion()) {
            // A companion callback runs on the peer, but its entity is the
            // current native receiver. Never substitute a different binding.
            if (companion() || !receiver.key().equals(key) || receiver.companion()==0
                    || receiver.companion()!=child.receiver.companion()
                    || child.damage!=null && method!=Method.HURT) return false;
        } else if (!exposes(key)) return false;
        if (child.source!=null && !acceptsSource(child.source,child.ownerSource())) return false;
        return child.damage==null || acceptsSubject(child.damage.direct()) && acceptsSubject(child.damage.cause());
    }

    @Override public byte[] encode() {
        return packet(out -> {
            uuid(out,zone);
            out.writeUTF(caller);out.writeUTF(owner);
            out.writeLong(epoch);out.writeLong(layout);out.writeLong(callerTick);
            uuid(out,operation);
            int mask=(parent!=null?1:0) | (source!=null?2:0) | (payload!=null?4:0);
            out.writeByte(mask);
            if (parent!=null) uuid(out,parent);
            receiver.write(out);
            if (source!=null) source.write(out);
            out.writeByte(method.ordinal());
            out.writeDouble(x);out.writeDouble(y);out.writeDouble(z);
            if (damage!=null) damage.write(out,source);
            if (payload!=null) payload.write(out);
        });
    }

    public static ActorCall read(byte[] packet)throws IOException {
        try (var in=input(packet)) {
            UUID zone=uuid(in);
            String caller=in.readUTF(),owner=in.readUTF();
            long epoch=in.readLong(),layout=in.readLong(),callerTick=in.readLong();
            UUID operation=uuid(in);
            int mask=in.readUnsignedByte();
            if ((mask&~7)!=0) throw new IOException("Bad actor mask");
            UUID parent=(mask&1)!=0 ? uuid(in) : null;
            ActorBody receiver=ActorBody.read(in);
            ActorBody source=(mask&2)!=0 ? ActorBody.read(in) : null;
            Method method=Method.values()[in.readUnsignedByte()];
            double x=in.readDouble(), y=in.readDouble(), z=in.readDouble();
            ActorDamage damage=method==Method.HURT || method==Method.EFFECT_HURT ? ActorDamage.read(in,source) : null;
            Payload payload=(mask&4)!=0 ? Payload.read(in) : null;
            var call=new ActorCall(zone,caller,owner,epoch,layout,operation,parent,receiver,source,method,
                x,y,z,damage,payload,callerTick);
            if(in.available()!=0)throw new IOException("Trailing entity arguments");
            return call;
        } catch(IllegalArgumentException|IndexOutOfBoundsException bad) {
            throw new IOException("Invalid entity request",bad);
        }
    }

    /** A native false response can still have effects. Only a null operation denotes non-execution. */
    public record Reply(UUID operation,boolean result,long observed,ActorBody state,boolean missingEffect,Payload effect) implements MutationLedger.Outcome {
        public Reply(UUID operation,boolean result,long observed,ActorBody state,boolean missingEffect) {
            this(operation,result,observed,state,missingEffect,null);
        }
        public Reply(UUID operation,boolean result,long observed,ActorBody state) {
            this(operation,result,observed,state,false);
        }
        public static final Reply DENIED=new Reply(null,false,0,null);
        public Reply {
            if (operation==null ? result || observed!=0 || state!=null || missingEffect || effect!=null : observed<1 || missingEffect && result)
                throw new IllegalArgumentException("Invalid entity receipt");
        }
        public boolean executed() { return operation!=null; }
        public void validate(ActorCall call) {
            if (effect!=null && ((call.method()!=Method.EFFECT_GET && call.method()!=Method.EFFECT_UPDATE)
                    || !call.payload.primary.equals(effect.primary) || effect.secondary.isEmpty()
                    || call.method()==Method.EFFECT_UPDATE && !call.payload.secondary.equals(effect.secondary))
                    || call.method()==Method.EFFECT_GET && result!=(effect!=null))
                throw new IllegalArgumentException("Different native effect in receipt");
            if (missingEffect && call.method()!=Method.EFFECT_SYNC || executed() && (!operation.equals(call.operation())
                    || state!=null && !call.receiver.key().equals(state.key())))
                throw new IllegalArgumentException("Different entity or operation in receipt");
        }
        @Override public byte[] encode() {
            return packet(out -> {
                out.writeBoolean(executed());out.writeBoolean(result);
                if (executed()) {
                    uuid(out,operation);
                    out.writeLong(observed);
                    out.writeBoolean(missingEffect);
                    out.writeBoolean(effect!=null);
                    if (effect!=null) effect.write(out);
                    out.writeBoolean(state!=null);
                    if(state!=null)state.write(out);
                }
            });
        }
        public static Reply read(byte[] bytes)throws IOException {
            try (var in=input(bytes)) {
                boolean executed=bit(in),result=bit(in);
                UUID operation=executed?uuid(in):null;
                long observed=executed?in.readLong():0;
                boolean missing=executed&&bit(in);
                Payload effect=executed&&bit(in)?Payload.read(in):null;
                var reply=new Reply(operation,result,observed,executed&&bit(in)?ActorBody.read(in):null,missing,effect);
                if(in.available()!=0)throw new IOException("Trailing entity receipt");
                return reply;
            } catch(IllegalArgumentException bad) { throw new IOException("Invalid entity receipt",bad); }
        }
    }

    private static boolean bit(DataInput in)throws IOException {
        int value=in.readUnsignedByte();
        if(value>1)throw new IOException("Bad entity flag");
        return value==1;
    }
    private static void uuid(DataOutput out,UUID id)throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }
    private static UUID uuid(DataInput in)throws IOException { return new UUID(in.readLong(),in.readLong()); }
    private static DataInputStream input(byte[] packet)throws IOException {
        if(packet.length>64*1024)throw new IOException("Oversize entity operation");
        return new DataInputStream(new ByteArrayInputStream(packet));
    }
    @FunctionalInterface private interface Writer {void write(DataOutputStream out)throws IOException;}
    private static byte[] packet(Writer writer) {
        try {
            var bytes=new ByteArrayOutputStream();
            writer.write(new DataOutputStream(bytes));
            if (bytes.size()>64*1024) throw new IllegalArgumentException("Oversize entity packet");
            return bytes.toByteArray();
        } catch(IOException bad) { throw new IllegalStateException(bad); }
    }
}
