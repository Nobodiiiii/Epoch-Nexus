package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.bridge.SyncTiming.Stage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * One arbiter for BOTH directions of a two-server connection. The elected endpoint
 * makes the only admission decision under its short monitor. No Minecraft code is called with
 * that monitor held. The socket reader can deliver grants, refusals and results while either
 * simulation thread is busy. An entity method operates on a single bounded active call stack
 * (up to MAX_DEPTH) where only the current stack top may emit sequential direct child calls.
 * Ordinary capability methods remain strictly one-way.
 */
public final class DirectionWindow {
    public enum Phase { FREE, REQUEST, OFFERED, ACTIVE, SERVING, RELEASING, FENCED }
    public static final int MAX_DEPTH = 4;
    private static final int REQUEST=1, REFUSE=2, READY=3, CALL=4, REPLY=5, RELEASE=6, CLOSED=7, FAULT=8;
    private static final int ACTOR=9, CHILD=10, CHILD_REPLY=11, BLOCK=12, OBSERVE=13;
    private static final int HEADER=18, MAX=64*1024;
    private static final long PRIORITY_NS=2_000_000L, BUDGET_NS=40_000_000L;
    private static final long SERVICE_NS=TimeUnit.SECONDS.toNanos(5);
    private static final byte[] EMPTY = new byte[0];

    public interface Server {
        /** Called on the reader. Only enqueue a wakeup, never run native code. */
        boolean wake(Runnable service);
        /** Called on the server thread at an outer boundary. */
        boolean available();
        /** A read-only motion query can come from the peer holding this very window. */
        default boolean serveMotion() { return false; }
        byte[] execute(byte[] request) throws IOException;
        default byte[] block(byte[] request, boolean writes) throws IOException {
            throw new IOException("Native block calls not bound");
        }
        default byte[] actor(byte[] request,boolean child) throws IOException {
            throw new IOException("Actor calls not bound");
        }
        default void released(long window,long through) {}
    }

    public static final class Unresolved extends IllegalStateException {
        public Unresolved(String message) { super(message); }
    }

    private final boolean arbiter;
    @FunctionalInterface private interface Output {
        boolean send(byte[] packet,SyncTiming kind,boolean reply);
    }
    private final Output output;
    private final BooleanSupplier connected;
    private final long admissionNanos;
    private volatile Phase phase = Phase.FREE;
    private volatile Thread owner;
    private volatile Server server;
    private boolean inCallback, blocked, intent, release, mutating, serviceQueued;
    private boolean priorityArbiter, preferredOffer;
    private long priorityUntil, serial, window, lastPeer, issued, finished, opened, callback;
    private byte[] next, reply;
    private boolean actor,blockCall,executing,terminalRead;
    // Bounded single-active-stack state for actor calls (depth 0 = ACTIVE root caller,
    // odd depths execute on SERVING, even depths >= 2 execute on ACTIVE).
    private int execDepth, waitDepth = -1;
    private long childSerial, receivedChild;
    private final long[] waitSeq = new long[MAX_DEPTH + 1];
    private volatile byte[] childRequest;
    private long childRequestSeq;
    private int childRequestDepth;
    private byte[] childReply;
    private long childReplySeq;
    private int childReplyDepth;
    // Only the owning server issues calls. Any write (including an actor or port
    // operation) can invalidate previously observed native block state.
    private long writes;
    public long writes() { return writes; }

    private long grants, refused, calls, queuedNs, nativeNs, waitNs, heldNs, releaseNs, maxWaitNs, overBudget;
    private long grantedAt, waitedAtGrant, callerNs;
    // Sequence validation permits a single pending root and a single pending
    // child. Publish these stamps under the same monitor as their payloads.
    private long requestReady, replyReady, childReady, childReplyReady;
    private String failure;
    // Read by the issuing server after a failed call. The reader may already
    // have released the window, so phase alone would lose the admission result.
    private String denial;
    public String denial() { return denial; }
    private boolean deny(String reason) { denial=reason; return false; }

    public DirectionWindow(boolean arbiter,Predicate<byte[]> output,BooleanSupplier connected) {
        this(arbiter,output,connected,60_000_000L);
    }
    DirectionWindow(boolean arbiter,Predicate<byte[]> output,BooleanSupplier connected,long admissionNanos) {
        this(arbiter,(bytes,kind,response) -> output.test(bytes),connected,admissionNanos);
    }
    DirectionWindow(boolean arbiter,ZoneBoxLink link) {
        this(arbiter,(Output)link::send,link::open,60_000_000L);
    }
    private DirectionWindow(boolean arbiter,Output output,BooleanSupplier connected,long admissionNanos) {
        this.arbiter=arbiter;
        this.output=output;
        this.connected=connected;
        this.admissionNanos=admissionNanos;
    }

    public synchronized void bind(Server server) {
        if (this.server==server && owner==Thread.currentThread()) return;
        if (this.server!=null || phase!=Phase.FREE) throw new IllegalStateException("Capability lane already bound");
        this.owner=Thread.currentThread();
        this.server=server;
    }

    public Phase phase() { return phase; }
    public synchronized boolean idle() { return phase==Phase.FREE && !inCallback; }
    /** A fenced channel cannot return to FREE. Its server may retire the
     * binding only after the last native caller and provider have unwound. */
    public synchronized boolean canRetire() {
        return owner==Thread.currentThread() && phase==Phase.FENCED && !inCallback && !executing;
    }
    public synchronized String failure() { return failure; }
    public synchronized void block(boolean value) { blocked=value; }
    public synchronized long id() { return window; }
    public synchronized int actorDepth() { return execDepth; }
    public boolean dispatching(boolean writes) {
        return owner==Thread.currentThread() && phase==Phase.SERVING && executing
            && !actor && !blockCall && mutating==writes;
    }

    public record Stats(long grants,long refused,long calls,long admissionNs,long roundTripNs,long nativeNs,
                        long heldNs,long releaseNs,long maxWaitNs,long overBudget,long callerNs) {}
    public synchronized Stats stats() {
        return new Stats(grants,refused,calls,queuedNs,waitNs,nativeNs,heldNs,releaseNs,maxWaitNs,overBudget,callerNs);
    }

    public synchronized boolean canDeclineOffer() {
        return phase==Phase.OFFERED && !blocked && !preferredOffer;
    }

    /** A synchronous native callback cannot reach the outer service point until
     * its read returns. Resolve an unaccepted offer now instead of leaving both
     * threads waiting for that boundary. READY and all admitted calls are final. */
    private void beforeSynchronousRead() {
        // A requester that actually used its priority gets the next outer
        // service point. Further reads in this callback cannot take it back.
        if (!canDeclineOffer()) return;
        Count.BLOCK_READ_CONTENTION.hit();
        intent=true;
        refuse();
    }

    /** Lazy entry at the first cross-version operation. The native hook always exits in finally. */
    public boolean enter() { return enter(false); }
    public synchronized boolean enter(boolean synchronousRead) {
        if (owner!=Thread.currentThread()) return false;
        if (inCallback) return deny("IN_CALLBACK");
        if (phase==Phase.FENCED) return deny("FENCED");
        if (synchronousRead) beforeSynchronousRead();
        if (phase!=Phase.FREE) {
            if (phase==Phase.OFFERED || phase==Phase.SERVING) intent=true;
            if (Features.DETAILS) refused++;
            return deny(phase.name());
        }
        if (blocked || !connected.getAsBoolean()) return deny(blocked ? "BLOCKED" : "DISCONNECTED");
        writes=0;
        inCallback=true;
        callback=0;
        return true;
    }

    private boolean grantable(boolean applicantArbiter) {
        return !blocked && phase==Phase.FREE && server!=null && connected.getAsBoolean()
            && (!arbiter || System.nanoTime()>=priorityUntil || priorityArbiter==applicantArbiter);
    }

    private void start(long id,Phase value) {
        preferredOffer=value==Phase.OFFERED && arbiter && !priorityArbiter && System.nanoTime()<priorityUntil;
        phase=value;
        window=id;
        issued=finished=0;
        intent=release=mutating=terminalRead=false;
        reply=next=null;
        execDepth=0;
        waitDepth=-1;
        childSerial=receivedChild=0;
        childRequest=null;
        childRequestSeq=0;
        childRequestDepth=0;
        childReply=null;
        childReplySeq=0;
        childReplyDepth=0;
        if (Features.DETAILS) opened=System.nanoTime();
        if (arbiter) priorityUntil=0;
    }

    /** An actor can reserve in-band only after a successful grant. */
    public boolean acquire() { return acquire(false,false); }
    /** A queued notification can wait before entering native code. Once
     * entered it cannot be restarted if its first synchronous read loses admission. */
    public boolean beginBlockReads() { return acquire(true,true); }

    private boolean acquire(boolean synchronousRead,boolean block) {
        long before=System.nanoTime();
        long deadline=before+admissionNanos;
        // A peer's short first-refusal interval may outlive its actual demand.
        // Use the existing admission budget before sending the single REQUEST.
        // The reader can still accept a competing offer and wake this thread.
        if (synchronousRead && arbiter && phase==Phase.FREE) {
            long until;
            synchronized (this) {
                if (!inCallback || owner!=Thread.currentThread()) return false;
                until=blocked || priorityArbiter ? before : Math.min(deadline,priorityUntil);
            }
            if (until>before) {
                Count.BLOCK_READ_PRIORITY_WAIT.hit();
                while (phase==Phase.FREE && connected.getAsBoolean() && !Thread.currentThread().isInterrupted()) {
                    long left=until-System.nanoTime();
                    if (left<=0) break;
                    if (!server.serveMotion()) LockSupport.parkNanos(this,Math.max(1,until-System.nanoTime()));
                }
                if (Thread.currentThread().isInterrupted()) return deny("INTERRUPTED");
                if (System.nanoTime()>=deadline) {
                    Count.BLOCK_ADMISSION_TIMEOUT.hit();
                    return deny("ADMISSION_TIMEOUT");
                }
                if (!server.available()) return deny("SESSION_CHANGED");
            }
        }
        long id;
        synchronized (this) {
            if (!inCallback || owner!=Thread.currentThread()) return false;
            denial=null;
            if (phase==Phase.ACTIVE && window==callback) {
                if (terminalRead) return deny("TERMINAL_READ");
                return true;
            }
            // An offer can arrive between enter() and the first encoded read,
            // or while a callback with no grant is still running.
            if (synchronousRead) beforeSynchronousRead();
            // Each native call gets one attempt. Only a granted direction belongs
            // to the whole callback. A refused request is never replayed.
            if (!grantable(arbiter)) {
                if (phase==Phase.OFFERED || phase==Phase.SERVING) intent=true;
                if (Features.DETAILS) refused++;
                return deny(blocked ? "BLOCKED" : phase!=Phase.FREE ? phase.name()
                    : !connected.getAsBoolean() ? "DISCONNECTED" : "PEER_PRIORITY");
            }
            // The two endpoints use disjoint monotonically increasing numbers. The physical
            // authenticated socket is the connection generation, never reused on reconnect.
            id=callback=(++serial<<1) | (arbiter ? 0 : 1);
            start(id,Phase.REQUEST);
            if (!send(REQUEST,id,0,false,EMPTY)) return deny("REQUEST_FAILED");
        }
        boolean interrupted=false;
        try {
            for (;;) {
                synchronized (this) {
                    if (window!=id || phase!=Phase.REQUEST) {
                        boolean granted=window==id && phase==Phase.ACTIVE;
                        if (Features.DETAILS) {
                            long elapsed=System.nanoTime()-before;
                            queuedNs+=elapsed;
                            SyncTiming.WINDOW.record(granted ? Stage.admission : Stage.admissionDenied,elapsed);
                            maxWaitNs=Math.max(maxWaitNs,elapsed);
                            if (granted) {
                                grants++;
                                grantedAt=before+elapsed;
                                waitedAtGrant=waitNs;
                            } else refused++;
                        }
                        if (!granted) denial=phase==Phase.FREE ? "PEER_REFUSED" : phase.name();
                        return granted;
                    }
                    interrupted |= Thread.interrupted();
                    if (interrupted || System.nanoTime()>=deadline) {
                        // No CALL has been admitted. Release still requires peer confirmation.
                        if (block && !interrupted) Count.BLOCK_ADMISSION_TIMEOUT.hit();
                        SyncTiming.WINDOW.finish(interrupted ? Stage.cancelled : Stage.timeout,before);
                        phase=Phase.RELEASING;
                        send(RELEASE,id,0,false,EMPTY);
                        if (Features.DETAILS) refused++;
                        return deny(interrupted ? "INTERRUPTED" : "ADMISSION_TIMEOUT");
                    }
                }
                if (server.serveMotion()) continue;
                LockSupport.parkNanos(this,Math.max(1,deadline-System.nanoTime()));
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    /** Null is possible only for a pre-execution refusal or a failed read-only request. */
    public byte[] call(byte[] body,boolean modifies) { return exchange(body,modifies,CALL); }
    public byte[] lookup(byte[] body) { return exchange(body,false,CALL,true); }
    public byte[] actor(byte[] body) { return exchange(body,true,ACTOR); }
    public byte[] blockCall(byte[] body,boolean modifies,boolean synchronousRead) {
        return exchange(body,modifies,BLOCK,synchronousRead && !modifies);
    }
    /** A single scalar query with no enclosing callback has no possible successor. */
    public byte[] observe(byte[] body) { return exchange(body,false,OBSERVE); }

    private byte[] exchange(byte[] body,boolean modifies,int type) {
        return exchange(body,modifies,type,false);
    }
    private byte[] exchange(byte[] body,boolean modifies,int type,boolean synchronousRead) {
        boolean block=type==BLOCK || type==OBSERVE;
        var timing=type==ACTOR ? SyncTiming.ACTOR : block ? SyncTiming.BLOCK : SyncTiming.PORT;
        if (body==null || body.length==0 || body.length>MAX || !acquire(synchronousRead,block)) {
            if (block) Count.BLOCK_ADMISSION_REFUSED.hit();
            return null;
        }
        long before=System.nanoTime(), deadline=before+SERVICE_NS;
        synchronized (this) {
            if (phase!=Phase.ACTIVE || window!=callback || issued!=finished || execDepth!=0 || waitDepth!=-1) {
                if (block) Count.BLOCK_UNSENT.hit();
                denial="NOT_DISPATCHABLE";
                return null;
            }
            if (type==OBSERVE && issued!=0) throw new IllegalStateException("Observation inside a borrowed window");
            terminalRead=type==OBSERVE;
            mutating=modifies;
            actor=type==ACTOR;
            if (actor) waitDepth=0;
            if (!send(type,window,++issued,modifies,body)) {
                if (block) Count.BLOCK_UNSENT.hit();
                if (actor) waitDepth=-1;
                denial="SEND_FAILED";
                return null;
            }
            if (modifies) writes++;
            if (Features.DETAILS) calls++;
        }
        boolean interrupted=false;
        try {
            for (;;) {
                if (childRequest!=null) {
                    respondToChild();
                    deadline=System.nanoTime()+SERVICE_NS;
                }
                synchronized (this) {
                    if (reply!=null) {
                        byte[] value=reply;
                        reply=null;
                        mutating=false;
                        if (actor) waitDepth=-1;
                        if (Features.DETAILS) {
                            long now=System.nanoTime();
                            long elapsed=now-before;
                            waitNs+=elapsed;
                            timing.record(Stage.roundTrip,elapsed);
                            timing.record(Stage.callerWake,now-replyReady);
                            maxWaitNs=Math.max(elapsed,maxWaitNs);
                        }
                        return value;
                    }
                    if (phase==Phase.FENCED || !connected.getAsBoolean() || System.nanoTime()>=deadline) {
                        if (actor) waitDepth=-1;
                        denial=phase==Phase.FENCED ? "FENCED" : !connected.getAsBoolean() ? "DISCONNECTED" : "REPLY_TIMEOUT";
                        timing.finish("REPLY_TIMEOUT".equals(denial) ? Stage.timeout : Stage.cancelled,before);
                        fence("Missing capability result "+window+"/"+issued);
                        if (block) Count.BLOCK_REPLY_LOST.hit();
                        if (modifies) throw new Unresolved(failure);
                        return null;
                    }
                }
                interrupted |= Thread.interrupted();
                if (childRequest!=null || server.serveMotion()) continue;
                LockSupport.parkNanos(this,Math.max(1,deadline-System.nanoTime()));
            }
        } finally {
            if (type==ACTOR) synchronized (this) { if (waitDepth==0) waitDepth=-1; }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Only the active stack top handling an actor frame may emit a direct child to its peer.
     * Supports sequential siblings and bounded nesting up to MAX_DEPTH along the same single stack.
     * No second root or unrelated task queue is pumped on either simulation thread. */
    public byte[] child(byte[] body) {
        if (body==null || body.length==0 || body.length>MAX) return null;
        long before=System.nanoTime(), deadline=before+SERVICE_NS;
        int myDepth, prevExec, prevWait;
        long mySeq;
        synchronized (this) {
            if (owner!=Thread.currentThread() || !actor || release || issued!=finished+1
                    || execDepth<1 || execDepth>=MAX_DEPTH || waitDepth!=-1) return null;
            Phase expected=(execDepth&1)==1 ? Phase.SERVING : Phase.ACTIVE;
            if (phase!=expected) return null;
            myDepth=execDepth;
            prevExec=execDepth;
            prevWait=waitDepth;
            mySeq=++childSerial;
            execDepth=0;
            waitDepth=myDepth;
            waitSeq[myDepth]=mySeq;
            if (!sendRaw(CHILD,window,mySeq,myDepth,body)) {
                execDepth=prevExec;
                waitDepth=prevWait;
                throw new Unresolved(failure);
            }
            calls++;
        }
        boolean interrupted=false;
        try {
            for (;;) {
                if (childRequest!=null) {
                    respondToChild();
                    deadline=System.nanoTime()+SERVICE_NS;
                }
                synchronized (this) {
                    if (childReply!=null && childReplyDepth==myDepth && childReplySeq==mySeq) {
                        byte[] value=childReply;
                        childReply=null;
                        childReplySeq=0;
                        childReplyDepth=0;
                        if (Features.DETAILS) {
                            long now=System.nanoTime();
                            SyncTiming.CHILD.record(Stage.roundTrip,now-before);
                            SyncTiming.CHILD.record(Stage.callerWake,now-childReplyReady);
                        }
                        return value;
                    }
                    if (phase==Phase.FENCED || !connected.getAsBoolean() || System.nanoTime()>=deadline) {
                        SyncTiming.CHILD.finish(phase==Phase.FENCED || !connected.getAsBoolean()
                            ? Stage.cancelled : Stage.timeout,before);
                        fail("Unconfirmed direct actor callback "+window+"/"+issued+"/"+myDepth+"/"+mySeq);
                        throw new Unresolved(failure);
                    }
                }
                interrupted |= Thread.interrupted();
                if (childRequest!=null || server.serveMotion()) continue;
                LockSupport.parkNanos(this,Math.max(1,deadline-System.nanoTime()));
            }
        } finally {
            synchronized (this) {
                waitDepth=prevWait;
                execDepth=prevExec;
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void respondToChild() {
        byte[] request;
        long seq;
        int depth, prevWait;
        Phase expected;
        synchronized(this) {
            if (childRequest==null || waitDepth<0) return;
            request=childRequest;
            seq=childRequestSeq;
            depth=childRequestDepth;
            expected=(depth&1)==1 ? Phase.ACTIVE : Phase.SERVING;
            if (phase!=expected || depth!=waitDepth+1) return;
            childRequest=null;
            childRequestSeq=0;
            childRequestDepth=0;
            prevWait=waitDepth;
            waitDepth=-1;
            execDepth=depth+1;
            SyncTiming.CHILD.finish(Stage.ownerQueue,childReady);
        }
        try {
            long start=SyncTiming.now();
            byte[] result=server.actor(request,true);
            SyncTiming.CHILD.finish(Stage.dispatch,start);
            synchronized(this) {
                execDepth=0;
                waitDepth=prevWait;
                if (phase!=expected || result==null || result.length==0 || result.length>MAX
                        || !sendRaw(CHILD_REPLY,window,seq,depth,result))
                    throw new Unresolved("Direct actor response failed");
            }
        } catch(IOException | RuntimeException | LinkageError error) {
            synchronized (this) {
                execDepth=0;
                waitDepth=prevWait;
                fail("Native actor callback "+window+"/"+issued+"/"+depth+"/"+seq+" failed: "+error);
            }
            throw new Unresolved(failure);
        }
    }

    private long closed;

    /** Only CLOSED for this generation proves that the peer saw all the replies acknowledged. */
    public boolean exit() {
        long before=System.nanoTime();
        long id;
        synchronized (this) {
            if (!inCallback || owner!=Thread.currentThread()) return false;
            writes=0;
            inCallback=false;
            id=callback;
            if (id==0 || window!=id) return false;
            if (phase==Phase.ACTIVE) {
                if (issued!=finished || reply!=null || execDepth!=0 || waitDepth!=-1) {
                    fence("Unconfirmed operation on release");
                    return false;
                }
                if (Features.DETAILS) {
                    long duration=before-opened;
                    heldNs+=duration;
                    callerNs+=before-grantedAt-(waitNs-waitedAtGrant);
                    // A long native callback is observable, but elapsed time alone
                    // cannot invalidate the next read. finish() honours peer intent.
                    if (duration>BUDGET_NS) overBudget++;
                }
                if (terminalRead) {
                    // The sole reply carried the provider's close confirmation.
                    closed=id;
                    finish();
                    return true;
                }
                phase=Phase.RELEASING;
                send(RELEASE,id,issued,false,EMPTY);
            }
            if (phase!=Phase.RELEASING) return false;
        }
        long deadline=before+admissionNanos;
        boolean interrupted=false;
        try {
            for (;;) {
                synchronized (this) {
                    if (phase!=Phase.RELEASING || window!=id) break;
                    if (System.nanoTime()>=deadline) {
                        // Never steal an outstanding direction. An eventual CLOSED may finish this release.
                        break;
                    }
                }
                interrupted |= Thread.interrupted();
                if (server.serveMotion()) continue;
                LockSupport.parkNanos(this,Math.max(1,deadline-System.nanoTime()));
            }
        } finally {
            if (Features.DETAILS) synchronized (this) {
                long elapsed=System.nanoTime()-before;
                releaseNs+=elapsed;
                SyncTiming.WINDOW.record(closed==id ? Stage.release : Stage.cancelled,elapsed);
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        synchronized (this) { return closed==id; }
    }

    /** Called by the independent socket reader. No application tasks are pumped here. */
    public void receive(byte[] bytes) throws IOException {
        if (bytes.length<HEADER || bytes.length>MAX+HEADER) throw new IOException("Invalid capability frame size");
        var frame=ByteBuffer.wrap(bytes);
        int type=frame.get()&255;
        long id=frame.getLong(), sequence=frame.getLong();
        int flag=frame.get()&255;
        boolean fromArbiter=(id&1)==0;
        boolean childFrame=type==CHILD || type==CHILD_REPLY;
        if (id<2 || sequence<0 || (!childFrame && flag>1) || (childFrame && (flag<1 || flag>=MAX_DEPTH || sequence<=0))
            || (type==CALL || type==BLOCK || type==OBSERVE || type==REPLY || type==ACTOR || childFrame)!=frame.hasRemaining()
            || type==OBSERVE && (sequence!=1 || flag!=0)
            || type==ACTOR && flag!=1
            || (type==REQUEST || type==REFUSE || type==READY) && sequence!=0)
            throw new IOException("Invalid capability frame");
        Server scheduled=null;
        synchronized (this) {
            if (phase==Phase.FENCED) return;
            switch (type) {
                case REQUEST -> {
                    if (fromArbiter==arbiter || id<=lastPeer) throw new IOException("Replayed capability window");
                    lastPeer=id;
                    // Only the elected endpoint arbitrates. Its pending request overrides a
                    // simultaneous peer request before either direction executes a method.
                    boolean lost=!arbiter && (phase==Phase.REQUEST || phase==Phase.RELEASING && issued==0);
                    if (!lost && !grantable(fromArbiter) || blocked || server==null) {
                        if (arbiter && (phase==Phase.ACTIVE || phase==Phase.REQUEST || phase==Phase.RELEASING)) intent=true;
                        send(REFUSE,id,0,false,EMPTY);
                        return;
                    }
                    start(id,Phase.OFFERED);
                    intent=lost;
                    // One wakeup per bound lane. A withdrawn offer may still
                    // have its wakeup in the server's single pending slot.
                    if (!serviceQueued) {
                        serviceQueued=true;
                        scheduled=server;
                    }
                }
                case REFUSE -> {
                    if (fromArbiter!=arbiter) throw new IOException("Invalid refusal");
                    if (window==id && (phase==Phase.REQUEST || phase==Phase.RELEASING && issued==0)) finish();
                }
                case READY -> {
                    if (fromArbiter!=arbiter || window!=id) throw new IOException("Unexpected ready");
                    if (phase==Phase.REQUEST) phase=Phase.ACTIVE;
                    else if (phase!=Phase.RELEASING) throw new IOException("Duplicate ready");
                }
                case CALL, ACTOR, BLOCK, OBSERVE -> {
                    if (phase!=Phase.SERVING || window!=id || release || issued!=finished || sequence!=issued+1)
                        throw new IOException("Unadmitted capability call");
                    issued=sequence;
                    mutating=flag!=0;
                    actor=type==ACTOR;
                    terminalRead=type==OBSERVE;
                    blockCall=type==BLOCK || terminalRead;
                    next=new byte[frame.remaining()];
                    frame.get(next);
                    requestReady=SyncTiming.now();
                }
                case CHILD -> {
                    Phase expected=(flag&1)==1 ? Phase.ACTIVE : Phase.SERVING;
                    if (phase!=expected || id!=window || !actor || issued!=finished+1 || release
                            || waitDepth!=flag-1 || childRequest!=null || childReply!=null || reply!=null
                            || sequence!=receivedChild+1)
                        throw new IOException("Unauthorized actor callback");
                    byte[] data=new byte[frame.remaining()];
                    frame.get(data);
                    childRequestSeq=receivedChild=sequence;
                    childRequestDepth=flag;
                    childReady=SyncTiming.now();
                    childRequest=data;
                }
                case CHILD_REPLY -> {
                    Phase expected=(flag&1)==1 ? Phase.SERVING : Phase.ACTIVE;
                    if (phase!=expected || id!=window || !actor || issued!=finished+1
                            || waitDepth!=flag || waitSeq[flag]!=sequence || childReply!=null || childRequest!=null)
                        throw new IOException("Unmatched actor callback");
                    childReply=new byte[frame.remaining()];
                    frame.get(childReply);
                    childReplySeq=sequence;
                    childReplyDepth=flag;
                    childReplyReady=SyncTiming.now();
                }
                case REPLY -> {
                    if (actor && (waitDepth!=0 || childRequest!=null || execDepth!=0))
                        throw new IOException("Actor reply before callback completed");
                    if (phase!=Phase.ACTIVE || window!=id || sequence!=issued || finished+1!=issued || reply!=null)
                        throw new IOException("Unmatched capability result");
                    reply=new byte[frame.remaining()];
                    frame.get(reply);
                    replyReady=SyncTiming.now();
                    finished=issued;
                    if (terminalRead) intent |= flag!=0;
                }
                case RELEASE -> {
                    if (id!=window && sequence==0 && id<=lastPeer) return; // Refused while cancellation crossed the wire.
                    if (fromArbiter==arbiter || window!=id || issued!=sequence || finished!=issued)
                        throw new IOException("Mismatched capability release");
                    if (phase==Phase.OFFERED && sequence==0) acknowledge();
                    else if (phase==Phase.SERVING) release=true;
                    else throw new IOException("Unexpected capability release");
                }
                case CLOSED -> {
                    if (phase!=Phase.RELEASING || id!=window || sequence!=finished || issued!=finished)
                        throw new IOException("Unconfirmed capability close");
                    closed=id;
                    intent |= flag!=0;
                    finish();
                }
                case FAULT -> fence("Peer fenced capability window "+id+"/"+sequence);
                default -> throw new IOException("Unknown capability control");
            }
            if (owner!=null) LockSupport.unpark(owner);
        }
        if (scheduled!=null && !scheduled.wake(this::serve)) synchronized (this) {
            serviceQueued=false;
            if (window==id && phase==Phase.OFFERED) refuse();
        }
    }

    /** This is the only method running a remote operation, on the provider's own server. */
    private void serve() {
        if (owner!=Thread.currentThread()) throw new IllegalStateException("Wrong capability server");
        long id;
        synchronized (this) {
            serviceQueued=false;
            if (phase!=Phase.OFFERED) return;
            SyncTiming.WINDOW.finish(Stage.ownerQueue,opened);
            id=window;
            if (inCallback || blocked) { refuse(); return; }
        }
        boolean available=server.available();
        synchronized (this) {
            if (id!=window || phase!=Phase.OFFERED) return;
            if (!available || blocked) { refuse(); return; }
            phase=Phase.SERVING;
            if (!send(READY,id,0,false,EMPTY)) return;
        }
        long deadline=System.nanoTime()+SERVICE_NS;
        boolean interrupted=false;
        try {
            for (;;) {
                byte[] item;
                synchronized (this) {
                    if (phase!=Phase.SERVING || id!=window) return;
                    if (release) break;
                    item=next;
                    next=null;
                    if (item==null && System.nanoTime()>=deadline) {
                        fail("Active callback did not release");
                        return;
                    }
                }
                if (item==null) {
                    // This is the provider's outer safe point, between completed calls.
                    // The peer cannot release the window until its collision query returns.
                    if (server.serveMotion()) continue;
                    interrupted |= Thread.interrupted();
                    LockSupport.parkNanos(this,Math.max(1,deadline-System.nanoTime()));
                    continue;
                }
                long start=Features.DETAILS ? System.nanoTime() : 0;
                var kind=actor ? SyncTiming.ACTOR : blockCall ? SyncTiming.BLOCK : SyncTiming.PORT;
                if (Features.DETAILS) kind.record(Stage.ownerQueue,start-requestReady);
                byte[] result;
                synchronized (this) {
                    executing=true;
                    if (actor) execDepth=1;
                }
                try {
                    result=actor ? server.actor(item,false)
                        : blockCall ? server.block(item,mutating) : server.execute(item);
                } finally {
                    synchronized (this) {
                        executing=false;
                        if (actor) execDepth=0;
                    }
                }
                // OBSERVE is admitted separately and can only be sequence 1, read-only.
                // No receipt, callback or native owner mutation may depend on a later RELEASE.
                if (terminalRead) server.released(id,issued);
                synchronized (this) {
                    if (Features.DETAILS) {
                        long elapsed=System.nanoTime()-start;
                        nativeNs+=elapsed;
                        kind.record(Stage.dispatch,elapsed);
                    }
                    if (phase!=Phase.SERVING || window!=id) return;
                    if (result==null || result.length==0 || result.length>MAX) {
                        fail("Invalid native capability result");
                        return;
                    }
                    finished=issued;
                    if (!send(REPLY,id,finished,terminalRead ? intent : mutating,result)) return;
                    if (terminalRead) {
                        finish();
                        return;
                    }
                    mutating=false;
                }
                deadline=System.nanoTime()+SERVICE_NS;
            }
            server.released(id,finished);
            synchronized (this) { if (phase==Phase.SERVING && window==id) acknowledge(); }
        } catch (IOException | RuntimeException | LinkageError error) {
            synchronized (this) { fail("Native operation "+id+"/"+issued+" failed: "+error); }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    private void refuse() { if (send(REFUSE,window,0,false,EMPTY)) finish(); }
    private void acknowledge() { if (send(CLOSED,window,finished,intent,EMPTY)) finish(); }
    private void finish() {
        if (arbiter && intent) {
            priorityArbiter=(window&1)!=0;
            priorityUntil=System.nanoTime()+PRIORITY_NS;
        }
        phase=Phase.FREE;
        window=0;
        next=null;
        execDepth=0;
        waitDepth=-1;
        childRequest=null;
        childReply=null;
    }

    private boolean send(int type,long id,long seq,boolean flag,byte[] payload) {
        return sendRaw(type,id,seq,flag ? 1 : 0,payload);
    }

    private boolean sendRaw(int type,long id,long seq,int flag,byte[] payload) {
        long before=SyncTiming.now();
        var frame=ByteBuffer.allocate(HEADER+payload.length);
        frame.put((byte)type).putLong(id).putLong(seq).put((byte)flag).put(payload);
        SyncTiming kind=null;
        boolean response=type==REPLY || type==CHILD_REPLY || type==READY || type==REFUSE || type==CLOSED;
        if (Features.DETAILS) {
            kind=switch (type) {
                case ACTOR -> SyncTiming.ACTOR;
                case CHILD,CHILD_REPLY -> SyncTiming.CHILD;
                case BLOCK,OBSERVE -> SyncTiming.BLOCK;
                case CALL -> SyncTiming.PORT;
                case REPLY -> actor ? SyncTiming.ACTOR : blockCall ? SyncTiming.BLOCK : SyncTiming.PORT;
                default -> SyncTiming.WINDOW;
            };
            kind.finish(response ? Stage.replyFrame : Stage.requestFrame,before);
        }
        if (output.send(frame.array(),kind,response)) return true;
        fence("Capability channel unavailable");
        return false;
    }

    private void fail(String detail) {
        if (phase!=Phase.FENCED) send(FAULT,window,issued,false,EMPTY);
        fence(detail);
    }
    public synchronized void fence(String reason) {
        if (phase!=Phase.FENCED) failure=reason;
        phase=Phase.FENCED;
        if (owner!=null) LockSupport.unpark(owner);
    }
}
