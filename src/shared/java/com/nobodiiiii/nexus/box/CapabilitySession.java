package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.bridge.SyncTiming.Stage;
import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall.Method;
import com.nobodiiiii.nexus.box.PortCall.Query;
import com.nobodiiiii.nexus.box.PortCall.Reply;
import com.nobodiiiii.nexus.box.PortCall.Result;
import com.nobodiiiii.nexus.runtime.DirectionWindow;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorCall;
import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.bridge.GameVersion;

import java.io.IOException;
import java.util.ArrayList;

/** The direction belongs to the callback. Only an explicit native lookup can bind
 * a handler to a device generation. No simulation or balance is reused. */
public final class CapabilitySession implements DirectionWindow.Server {
    public interface Access {
        Object provider();
        /** Statically declared interfaces only. Dynamic providers resolve one query at a time. */
        default int ports() { return 0; }
        default boolean blockEntity() { return true; }
        default boolean current() { return true; }
        default boolean has(Query query) { return handler(query).value()!=null; }
        default PortGenerations.Handler handler(Query query) { return new PortGenerations.Handler(provider()); }
        Result invoke(Query query);
        default long fluidBalance(Query query) {
            return ObservedTransfer.fluidBalance(this,query);
        }

        // Read only the public balance for this identity. Preview sample limits
        // have no bearing on the number of addressable native tanks.
        static long fluidBalance(Query query,int count,java.util.function.IntFunction<Result> read) {
            if (count<=0 || count>PortCall.SLOT_COUNT) return -1;
            long total=0;
            for (int i=0;i<count;i++) {
                var tank=read.apply(i);
                if (tank==null || tank.value()!=0 && tank.resource()==null) return -1;
                if (query.matches(tank.resource())) total+=tank.value();
            }
            return total;
        }
    }
    public interface Host {
        boolean wake(Runnable service);
        default boolean serveMotion() { return false; }
        default void remoteBlockChanged(long pos) {}
        default void windowReleased() {}
        boolean ready();
        default Count blockDenial() { return ready() ? null : Count.BLOCK_SESSION_OFFLINE; }
        boolean bound(long position);
        PortGenerations generations();
        Access access(long position);
        boolean represents(Resource resource);
        int stackLimit(Resource resource);
        void nativeScope(boolean entering);
        default BlockCall.Reply perform(BlockCall call) throws IOException { return BlockCall.Reply.DENIED; }
        default long actorSampleTick() { return 0; }
        default ActorCall.Reply perform(ActorCall call,boolean child) { return ActorCall.Reply.DENIED; }
    }

    private final Host host;
    private final WorldResources.Host site;
    private final DirectionWindow window;
    private final int portMask;
    private final boolean blocks;
    private BlockCall pendingCell;
    private final OperationBook receipts;
    private PortCall lastPort;
    private static final class Frame {
        final ActorCall inbound;
        ActorCall outbound;
        ActorCall lastChild;
        final ArrayList<ActorCall> callbacks = new ArrayList<>();
        long childrenNs;
        Frame(ActorCall inbound) { this.inbound = inbound; }
    }
    private boolean entered, lookupDenied;
    private boolean waitingForBlockRead;
    private final java.util.ArrayDeque<Frame> frames = new java.util.ArrayDeque<>();
    private final ArrayList<ActorCall> batch=new ArrayList<>();
    private final ArrayList<ActorCall> priorChildren=new ArrayList<>();

    public CapabilitySession(Host host,WorldResources.Host site,DirectionWindow window,String local,String peer,OperationBook receipts) {
        this.host=host;
        this.site=site;
        this.window=window;
        this.receipts=receipts;
        boolean energy=!"1.7.10".equals(local) && !"1.7.10".equals(peer);
        portMask=energy ? ProxyBlockFlags.ENABLED_PORTS : ProxyBlockFlags.ports((kind,face) -> kind!=Kind.ENERGY,true);
        blocks=GameVersion.supports(local, GameVersion.Feature.BLOCK_CALLS)
            && GameVersion.supports(peer, GameVersion.Feature.BLOCK_CALLS)
            && (site.manifest() instanceof BlockBoxManifest || site.manifest() instanceof ResourceScope.Columns);
        window.bind(this);
        // The mount's operation book deliberately outlives this physical channel.
        host.generations().newConnection();
    }

    public boolean idle() { return window.idle(); }
    public boolean blocks() { return blocks; }
    public boolean beginBlockReads() { return available() && enter(true) && window.beginBlockReads(); }
    public void changedBlock(long pos) {
        host.remoteBlockChanged(pos);
    }
    long servingWindow() { return window.phase()==DirectionWindow.Phase.SERVING ? window.id() : 0; }
    public long blockWindow() { return entered && window.phase()==DirectionWindow.Phase.ACTIVE ? window.id() : 0; }
    public boolean continuing() {
        var phase=window.phase();
        return phase==DirectionWindow.Phase.ACTIVE || phase==DirectionWindow.Phase.SERVING;
    }
    public void block(boolean blocked) {
        window.block(blocked);
        if (!blocked) host.windowReleased();
    }
    public DirectionWindow.Stats stats() { return window.stats(); }

    /** Sample on the owning thread alongside the existing 40-tick world report. */
    public void report(java.util.Map<String,Object> log) {
        if (receipts!=null) receipts.report(log);
        if (!Features.DETAILS) return;
        var w=stats();
        var timing=new java.util.LinkedHashMap<String,Long>();
        timing.put("grants",w.grants()); timing.put("refused",w.refused()); timing.put("calls",w.calls());
        timing.put("admissionNs",w.admissionNs()); timing.put("roundTripNs",w.roundTripNs());
        timing.put("nativeNs",w.nativeNs()); timing.put("callerNs",w.callerNs());
        timing.put("heldNs",w.heldNs()); timing.put("releaseNs",w.releaseNs());
        timing.put("maxWaitNs",w.maxWaitNs()); timing.put("overBudget",w.overBudget());
        log.put("windowTiming",timing);
    }
    @Override public boolean wake(Runnable service) { return host.wake(service); }
    @Override public boolean serveMotion() { return receipts!=null && !receipts.fenced() && host.serveMotion(); }
    private boolean receiptsReady() { return receipts==null || !receipts.fenced() && (continuing() || receipts.idle()); }
    @Override public boolean available() { return receiptsReady() && host.ready(); }

    // DESCRIBE only establishes the native provider identity.
    private boolean allowed(Query query) {
        return query.method()==Method.DESCRIBE ? portMask!=0 : (portMask & 1<<query.kind().ordinal())!=0;
    }

    /** Column projections have no mutation ledger. Their only admitted calls
     * here are provider presence and capability lookup, never storage operations. */
    @Override public byte[] execute(byte[] packet) throws IOException {
        PortCall call=SyncTiming.PORT.measured(Stage.requestDecode,SyncTiming.now(),PortCall.read(packet));
        if (!window.dispatching(call.writes())) throw new IOException("Unadmitted capability method");
        Reply reply;
        if (receipts==null && call.query().method()!=Method.DESCRIBE && !call.query().method().lookup())
            reply=Reply.DENIED;
        else if (!call.writes()) reply=execute(call);
        else {
            reply=receipts.execute(call,() -> execute(call));
            advancePort(call);
        }
        return SyncTiming.PORT.measured(Stage.replyEncode,SyncTiming.now(),reply.encode());
    }

    // A new write on this strictly ordered window proves delivery of the preceding
    // reply. Its issuer gets the same proof from the next reply. Keep only the tail
    // for RELEASE/CLOSED, even for callbacks longer than the journal capacity.
    private void advancePort(PortCall call) {
        if (lastPort!=null) receipts.delivered(lastPort);
        lastPort=call;
    }

    public boolean waitingForBlockRead() { return waitingForBlockRead; }

    /** No replay. Once a mutating request has been sent, an unknown result fences the lane. */
    public BlockCall.Reply block(BlockCall call) throws IOException {
        return block(call,false);
    }

    BlockCall.Reply block(BlockCall call,boolean isolated) throws IOException {
        boolean sync=!isolated && call.method().synchronousRead();
        Count denial=null;
        if (!blocks || !call.issuedBy(site.manifest(),site.special())) denial=Count.BLOCK_SCOPE_DENIED;
        else if (call.method().completes()) {
            if (blockWindow()==0) denial=Count.BLOCK_SESSION_DENIED;
        } else if (!receiptsReady()) denial=Count.BLOCK_RECEIPTS_BUSY;
        else {
            var gate=host.blockDenial();
            if (gate!=null) {
                gate.hit(call.position(),call.method());
                if (call.method()==BlockCall.Method.HARDNESS) Count.BLOCK_HARDNESS_SESSION.rejected(call.position(),null,gate.name());
                denial=Count.BLOCK_SESSION_DENIED;
            } else if (!enter(sync)) denial=Count.BLOCK_ENTRY_DENIED;
        }
        if (denial!=null) {
            denial.hit();
            if (call.method()==BlockCall.Method.HARDNESS && denial!=Count.BLOCK_SESSION_DENIED)
                Count.BLOCK_HARDNESS_LOCAL.rejected(call.position(),denial,
                    denial==Count.BLOCK_ENTRY_DENIED && window.denial()!=null ? window.denial() : denial.name());
            Count.BLOCK_LOCAL_DENIED.hit(call.position(),call.method());
            return BlockCall.Reply.DENIED;
        }
        boolean reuse=window.phase()==DirectionWindow.Phase.ACTIVE;
        byte[] packet=SyncTiming.BLOCK.measured(Stage.requestEncode,SyncTiming.now(),call.encode()), result;
        boolean writes=call.method().writes();
        if (isolated && (writes || reuse)) throw new IllegalArgumentException("Invalid standalone read");
        waitingForBlockRead=!writes;
        try { result=isolated ? window.observe(packet) : window.blockCall(packet,writes,sync); }
        finally { waitingForBlockRead=false; }
        if (result==null) {
            Count.BLOCK_NO_REPLY.hit(call.position(),call.method(),0,window.denial());
            if (call.method()==BlockCall.Method.HARDNESS) {
                Count.BLOCK_HARDNESS_NO_REPLY.rejected(call.position(),call.method(),
                    window.denial()==null ? "NO_WINDOW" : window.denial());
                if ("PEER_REFUSED".equals(window.denial())) Count.BLOCK_HARDNESS_PEER_REFUSED.hit();
                else if ("ADMISSION_TIMEOUT".equals(window.denial())) Count.BLOCK_HARDNESS_TIMEOUT.hit();
            }
            return BlockCall.Reply.DENIED;
        }
        if (call.method()==BlockCall.Method.HARDNESS)
            (reuse ? Count.BLOCK_HARDNESS_REUSE : Count.BLOCK_HARDNESS_OPEN).hit();
        else if (call.method()==BlockCall.Method.READ)
            (reuse ? Count.BLOCK_READ_REUSE : Count.BLOCK_READ_OPEN).hit();
        try {
            var reply=SyncTiming.BLOCK.measured(Stage.replyDecode,SyncTiming.now(),BlockCall.Reply.decode(result));
            if (call.method()==BlockCall.Method.HARDNESS) {
                if (reply.status()==BlockCall.Status.VALUE) Count.BLOCK_HARDNESS_VALUE.hit();
                else Count.BLOCK_HARDNESS_NO_VALUE.hit(call.position(),reply.status());
            }
            if (reply.status()==BlockCall.Status.DENIED) Count.BLOCK_OWNER_DENIED.hit(call.position(),call.method());
            else if (reply.status()==BlockCall.Status.UNLOADED) Count.BLOCK_UNLOADED.hit(call.position(),call.method());
            else if (reply.status()==BlockCall.Status.NOT_OWNER) Count.BLOCK_NOT_OWNER.hit(call.position(),call.method());
            return reply;
        }
        catch (RuntimeException | IOException error) {
            window.fence("Invalid block receipt: "+error);
            throw error;
        }
    }

    @Override public byte[] block(byte[] packet, boolean writes) throws IOException {
        var call=SyncTiming.BLOCK.measured(Stage.requestDecode,SyncTiming.now(),BlockCall.decode(packet));
        if (writes!=call.method().writes() || !blocks || !call.matches(site.manifest()))
            return SyncTiming.BLOCK.measured(Stage.replyEncode,SyncTiming.now(),BlockCall.Reply.DENIED.encode());
        if (call.method().completes()) {
            if (pendingCell==null || call.position()!=pendingCell.position()
                    || (site.special() ? call.method()!=BlockCall.Method.ADOPT || !pendingCell.state().equals(call.state())
                                       : call.method()!=BlockCall.Method.CONFIRM))
                throw new IOException("Unexpected block ownership confirmation");
        } else if (pendingCell!=null || !available())
            return SyncTiming.BLOCK.measured(Stage.replyEncode,SyncTiming.now(),BlockCall.Reply.DENIED.encode());
        host.nativeScope(true);
        try {
            var reply=SyncTiming.BLOCK.measured(Stage.nativeCall,SyncTiming.now(),host.perform(call));
            if (call.method()==BlockCall.Method.CLAIM && reply.status()!=BlockCall.Status.DENIED) pendingCell=call;
            if (call.method().completes()) pendingCell=null;
            return SyncTiming.BLOCK.measured(Stage.replyEncode,SyncTiming.now(),reply.encode());
        } finally { host.nativeScope(false); }
    }

    /** Separate method family on the same direction arbiter. The socket reader cannot dispatch it. */
    @Override public byte[] actor(byte[] packet,boolean child) throws IOException {
        var timing=child ? SyncTiming.CHILD : SyncTiming.ACTOR;
        if (receipts==null) return timing.measured(Stage.replyEncode,SyncTiming.now(),ActorCall.Reply.DENIED.encode());
        ActorCall call=timing.measured(Stage.requestDecode,SyncTiming.now(),ActorCall.read(packet));
        Frame parentFrame=frames.peek();
        if (child) {
            if (parentFrame==null || parentFrame.outbound==null || !parentFrame.outbound.accepts(call))
                throw new IOException("Unrelated entity operation");
            // A subsequent sibling callback in the same parent frame proves delivery of prior sibling replies.
            if (!parentFrame.callbacks.isEmpty()) {
                for (var prior:parentFrame.callbacks) receipts.actors().delivered(prior);
                parentFrame.callbacks.clear();
            }
        } else if (parentFrame!=null || call.parent()!=null) {
            throw new IOException("Unrelated entity operation");
        } else if (!priorChildren.isEmpty()) {
            // Receiving the next root call in the same window proves the peer retired callbacks from prior roots.
            for (var done:priorChildren) receipts.actors().delivered(done);
            priorChildren.clear();
        }
        var result=receipts.actors().admitted(call,() -> {
            if (!available() || !call.addresses(site.manifest(),site.special())) return ActorCall.Reply.DENIED;
            Frame frame=new Frame(call);
            frames.push(frame);
            long start=SyncTiming.now();
            try { return host.perform(call,child); }
            finally {
                frames.pop();
                if (Features.DETAILS) {
                    long elapsed=System.nanoTime()-start;
                    timing.record(Stage.nativeCall,elapsed);
                    // Direct child spans already contain their own descendants.
                    timing.record(Stage.nativeSelf,elapsed-frame.childrenNs);
                }
                if (frame.lastChild!=null) priorChildren.add(frame.lastChild);
            }
        });
        if (child) parentFrame.callbacks.add(call);
        else batch.add(call);
        return timing.measured(Stage.replyEncode,SyncTiming.now(),result.encode());
    }

    /** RELEASE follows the last accepted parent reply. CLOSED proves delivery to the issuer.
     * No native work or acknowledgements from unrelated windows are included. */
    @Override public void released(long window,long through) {
        if (pendingCell!=null) throw new IllegalStateException("Unconfirmed block handoff");
        closeBatch(true);
        if (through>0) host.windowReleased();
    }

    private void closeBatch(boolean confirmed) {
        if (confirmed && lastPort!=null) receipts.delivered(lastPort);
        lastPort=null;
        if (confirmed) for (var call:batch) receipts.actors().delivered(call);
        batch.clear();
        priorChildren.clear();
        frames.clear();
    }

    public ActorCall.Reply affect(ActorBody receiver,ActorBody source,ActorCall.Method method,double x,double y,double z) {
        return affect(receiver,source,method,x,y,z,null,null);
    }

    public ActorCall.Reply affect(ActorBody receiver,ActorBody source,ActorCall.Method method,
                                 double x,double y,double z,ActorDamage damage) {
        return affect(receiver,source,method,x,y,z,damage,null);
    }

    public ActorCall.Reply affect(ActorBody receiver,ActorBody source,ActorCall.Method method,
                                 double x,double y,double z,ActorDamage damage,ActorCall.Payload payload) {
        Count.ACTOR_REQUEST.hit();
        Frame parentFrame=frames.peek();
        boolean child=parentFrame!=null;
        if (receipts==null || !available()) return unavailable(Count.ACTOR_SESSION_DENIED);
        if (!receipts.actors().canIssue()) return unavailable(Count.ACTOR_RECEIPTS_BUSY);
        ActorCall parent=child ? parentFrame.inbound : null;
        if (child) {
            if (parent==null || parentFrame.outbound!=null) return denyChild(parent,method,"FRAME");
            if (window.actorDepth()>=DirectionWindow.MAX_DEPTH) return denyChild(parent,method,"DEPTH");
            if (method==ActorCall.Method.PUSH || method==ActorCall.Method.EFFECT_TICK)
                return denyChild(parent,method,"ROOT_ONLY");
        }
        var call=ActorCall.create(site.manifest(),site.special(),parent,receiver,source,method,x,y,z,damage,payload,
            host.actorSampleTick());
        if (child && !parent.accepts(call)) return denyChild(parent,method,"ARGUMENT");
        if (!child && !enter()) return unavailable(Count.ACTOR_ENTRY_DENIED);
        if (!child && !window.acquire()) return unavailable(Count.ACTOR_ADMISSION_REFUSED);
        Frame activeFrame;
        if (child) {
            activeFrame=parentFrame;
            activeFrame.outbound=call;
        } else {
            activeFrame=new Frame(null);
            activeFrame.outbound=call;
            frames.push(activeFrame);
        }
        try {
            var response=receipts.actors().submit(call,() -> {
                var timing=child ? SyncTiming.CHILD : SyncTiming.ACTOR;
                var packet=timing.measured(Stage.requestEncode,SyncTiming.now(),call.encode());
                byte[] bytes;
                if (child) {
                    long start=SyncTiming.now();
                    try { bytes=window.child(packet); }
                    finally { if (Features.DETAILS) activeFrame.childrenNs+=System.nanoTime()-start; }
                } else bytes=window.actor(packet);
                if (bytes==null) return null;
                try {
                    var result=timing.measured(Stage.replyDecode,SyncTiming.now(),ActorCall.Reply.read(bytes));
                    result.validate(call);
                    return result;
                } catch (IOException | RuntimeException bad) {
                    window.fence("Invalid entity response: "+bad);
                    return null;
                }
            });
            if (response.executed()) Count.ACTOR_RECEIPT.hit();
            else Count.ACTOR_REJECTED.hit();
            // DENIED is a delivered outcome too. Only the ledger can declare an outcome unknown.
            if (!activeFrame.callbacks.isEmpty()) {
                // A parent cannot reply until all direct callbacks emitted during its execution have returned.
                for (var cb:activeFrame.callbacks) receipts.actors().delivered(cb);
                activeFrame.callbacks.clear();
            }
            if (child) {
                if (Features.DETAILS) {
                    var count=response.executed() ? Count.ACTOR_CHILD_RECEIPT : Count.ACTOR_CHILD_REJECTED;
                    count.event(method.name(),parent.method()+" -> "+method+" "+
                        (response.executed() ? Boolean.toString(response.result()) : "DENIED"));
                    if (response.executed() && !response.result()) Count.ACTOR_CHILD_FALSE.hit();
                }
                // A subsequent sibling reply proves the peer already retired the prior sibling receipt.
                if (activeFrame.lastChild!=null) receipts.actors().delivered(activeFrame.lastChild);
                activeFrame.lastChild=call;
            }
            batch.add(call);
            return response;
        } finally {
            activeFrame.outbound=null;
            if (!child) frames.pop();
        }
    }

    private static ActorCall.Reply denyChild(ActorCall parent,ActorCall.Method method,String reason) {
        if (Features.DETAILS) Count.ACTOR_CHILD_DENIED.event(reason,
            (parent==null ? "NONE" : parent.method().name())+" -> "+method+" "+reason);
        Count.ACTOR_UNAVAILABLE.hit();
        return ActorCall.Reply.DENIED;
    }

    private static void observe(PortCall call, Count count, String reason) {
        Query q=call.query();
        int mask=q.method()==Method.DESCRIBE ? 0 : 1 << (3*(q.face()+1)+q.kind().ordinal());
        count.hit(call.position(),q.method(),mask,reason);
    }

    private static Reply denied(PortCall call, Count reason) {
        observe(call,reason,null);
        return Reply.DENIED;
    }

    private Reply execute(PortCall call) {
        if (!allowed(call.query())) return denied(call,Count.PORT_MISSING);
        if (!available()) return denied(call,Count.PORT_OFFLINE);
        if (!call.addresses(site.portScope(),site.special()) || !site.owns(call.position())
            || !host.bound(call.position())) return denied(call,Count.PORT_NOT_OWNER);
        host.nativeScope(true);
        boolean started=false;
        long begin=SyncTiming.now();
        try {
            Query q=call.query();
            long pos=call.position();
            var devices=host.generations();
            boolean discovering=q.method().lookup() || q.method()==Method.DESCRIBE;
            Access access=discovering ? host.access(pos) : devices.bound(pos,call.provider(),q,host);
            if (access==null || access.provider()==null) {
                if (q.method().lookup()) {
                    devices.describe(pos,null,0);
                    return new Reply(0,Result.ZERO);
                }
                return denied(call,discovering ? Count.PORT_MISSING : Count.PORT_PROVIDER_CHANGED);
            }
            if (q.method()==Method.DESCRIBE) {
                if (!access.blockEntity()) return denied(call,Count.PORT_MISSING);
                int bits=access.ports();
                long token=devices.describe(pos,access.provider(),bits);
                return new Reply(token,Result.number(bits & portMask));
            }
            if (q.method().lookup()) {
                long token=devices.describe(pos,access.provider(),access.ports());
                if (call.provider()!=0 && call.provider()!=token) return denied(call,Count.PORT_PROVIDER_CHANGED);
                if (q.method()==Method.HAS) return new Reply(token,Result.flag(access.has(q)));
                long granted=devices.attach(pos,token,q,access.handler(q),access);
                if (granted!=0 && call.provider()!=0 && granted!=call.provider()) return denied(call,Count.PORT_PROVIDER_CHANGED);
                return new Reply(granted,Result.flag(granted!=0));
            }
            if (q.identity()!=null && !host.represents(q.identity())) return denied(call,Count.PORT_UNREPRESENTABLE);
            observe(call,Count.PORT_DISPATCH,null);
            started=q.writes();
            if (started) Count.PORT_WRITE.hit();
            Result result=q.method()==Method.STACK_LIMIT ? Result.number(host.stackLimit(q.resource()))
                : q.writes() ? ObservedTransfer.run(access,q) : access.invoke(q);
            return result==null ? denied(call,Count.PORT_MISSING) : new Reply(call.provider(),result.validate(q));
        } catch (RuntimeException | LinkageError unsupported) {
            Count.PORT_ERROR.hit();
            if (started) throw unsupported;
            return Reply.DENIED;
        } finally {
            SyncTiming.PORT.finish(Stage.nativeCall,begin);
            host.nativeScope(false);
        }
    }

    private static ActorCall.Reply unavailable(Count reason) {
        reason.hit();
        Count.ACTOR_UNAVAILABLE.hit();
        return ActorCall.Reply.DENIED;
    }

    private boolean enter() { return enter(false); }
    private boolean enter(boolean synchronousRead) {
        if (!entered) entered=window.enter(synchronousRead);
        return entered;
    }

    private Reply invoke(PortCall call) {
        observe(call,Count.PORT_REQUEST,null);
        // Provider and interface lookups are synchronous reads. A pending offer
        // cannot be served until the native caller returns from this lookup.
        boolean lookup=call.query().method().lookup() || call.query().method()==Method.DESCRIBE;
        boolean admitted=enter(lookup);
        byte[] response=null;
        if (admitted) {
            var packet=SyncTiming.PORT.measured(Stage.requestEncode,SyncTiming.now(),call.encode());
            response=lookup ? window.lookup(packet) : window.call(packet,call.query().writes());
        }
        if (response==null) {
            observe(call,Count.PORT_OFFLINE,window.denial());
            return call.query().method().lookup() || admitted && call.query().writes() ? null : Reply.DENIED;
        }
        try {
            var result=SyncTiming.PORT.measured(Stage.replyDecode,SyncTiming.now(),Reply.read(response));
            if (result.provider()!=0 && call.provider()!=0 && result.provider()!=call.provider())
                throw new IOException("Mismatched capability provider");
            result.result().validate(call.query());
            if (call.writes()) advancePort(call);
            observe(call,result.denied() ? Count.PORT_REFUSED : Count.PORT_RECEIPT,null);
            if (call.query().method().lookup() && result.denied()) {
                lookupDenied=true;
                return null;
            }
            return result;
        } catch (IOException | RuntimeException bad) {
            Count.PORT_ERROR.hit();
            window.fence("Invalid capability response: "+bad);
            if (call.query().writes()) return null;
            return Reply.DENIED;
        }
    }

    public Reply describe(long position) {
        if (portMask==0 || !available() || !host.bound(position) || site.owns(position)) return Reply.DENIED;
        return invoke(PortCall.create(site.portScope(),site.special(),position,0,Query.inspect(Method.DESCRIBE,Kind.ITEM,-1,0)));
    }

    /** Null means no reply. A native empty result is a completed query. */
    public Reply lookup(long position,long expected,Kind kind,int face,boolean presence) {
        var query=Query.inspect(presence ? Method.HAS : Method.LOOKUP,kind,face,0);
        if (!allowed(query) || site.owns(position)) return Reply.DENIED;
        if (!available() || !host.bound(position)) return null;
        return invoke(PortCall.create(site.portScope(),site.special(),position,expected,query));
    }

    private static Result rejected(long position,Query query,Count reason) {
        reason.hit(position,query.method());
        return Result.ZERO;
    }

    public Result call(long position,long expected,Query query) {
        if (receipts==null || !allowed(query) || expected==0 || !available() || !host.bound(position) || site.owns(position)) return Result.ZERO;
        // An unfiltered extraction needs a representable identity before execution. This
        // simulation neither reserves a quantity nor changes the original requested amount.
        if (query.writes() && query.resource()==null) {
            var test = Query.extract(query.kind(), query.face(), query.slot(), query.amount(), null, true);
            var probe=call(position,expected,test);
            if (probe.resource()==null) return Result.ZERO;
            // Keep the witness separate. Passing it as the argument would turn
            // drain(amount) into a filtered drain(stack) on the owning server.
            query=new Query(query.method(),query.kind(),query.face(),query.slot(),query.amount(),
                null,probe.resource().withAmount(query.amount()));
        }
        if (query.identity()!=null && !host.represents(query.identity())) return rejected(position,query,Count.PORT_UNREPRESENTABLE);
        if (query.writes() && query.kind()==Kind.ITEM) {
            int local=host.stackLimit(query.identity());
            if (local<=0 || local!=call(position,expected,new Query(Method.STACK_LIMIT,Kind.ITEM,query.face(),
                query.slot(),0,query.identity())).value()) return rejected(position,query,Count.PORT_STACK_LIMIT);
        }
        var request=PortCall.create(site.portScope(),site.special(),position,expected,query);
        if (query.writes() && (!enter() || !window.acquire())) return rejected(position,query,Count.PORT_NO_WINDOW);
        var reply=query.writes() ? receipts.submit(request,() -> invoke(request)) : invoke(request);
        var result=reply.result();
        // A committed result has already passed both identity checks. It cannot be converted to refusal.
        return !query.writes() && result.resource()!=null && !host.represents(result.resource())
            ? rejected(position,query,Count.PORT_UNREPRESENTABLE) : result;
    }

    public void exit() {
        if (entered) {
            boolean granted=blockWindow()!=0;
            boolean closed=window.exit();
            closeBatch(closed);
            // A denied lookup cannot itself wake the cache that just missed.
            if (granted && closed && !lookupDenied) host.windowReleased();
        }
        lookupDenied=false;
        entered=false;
    }
}
