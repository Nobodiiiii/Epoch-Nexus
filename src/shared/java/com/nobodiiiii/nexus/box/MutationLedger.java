package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.DirectionWindow;
import com.nobodiiiii.nexus.runtime.MountChannel;
import com.nobodiiiii.nexus.runtime.MountChannel.Op;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * Real operations only. The two records are allocated before native execution can start.
 * One monitor serializes start vs cancellation; neither a native call nor socket I/O runs
 * under it. The book belongs to the mount, not to a socket or the replaceable provider.
 */
public abstract class MutationLedger<C extends MutationLedger.Call,R extends MutationLedger.Outcome> {
    public interface Call {
        UUID operation();
        String caller();
        String owner();
        boolean addresses(ResourceScope address,boolean special);
        boolean writes();
        byte[] encode();
    }
    public interface Outcome { byte[] encode(); }
    abstract C decode(byte[] packet) throws IOException;
    abstract R response(byte[] packet) throws IOException;
    abstract void check(C call,R result);
    private final R denied;
    private final Op resolveOp,confirmOp;
    private enum Phase { RESERVED, EXECUTING, RECORDED, CONFIRMED, UNKNOWN }
    private static final int LIMIT=256;
    private static final byte[] YES={1}, NO={0}, BUSY={2}, UNKNOWN={3};
    private static final long RPC_MS=300;
    private final boolean guest;
    private volatile ResourceScope scope;
    private volatile MountChannel control;
    private final MountChannel.Handler resolve=this::resolve;
    private final MountChannel.Handler confirm=this::confirm;

    private final class Entry {
        final C call;
        Phase phase=Phase.RESERVED;
        R result;
        String issue;
        Entry(C call) { this.call=call; }
    }
    private final Map<UUID,Entry> owned=new HashMap<>(), requested=new HashMap<>();
    private final LinkedHashMap<UUID,Entry> completed=new LinkedHashMap<>();
    private final Map<Long,Long> incoming=new HashMap<>(),outgoing=new HashMap<>();
    private Entry lastConfirmed;
    private int uncertain;

    MutationLedger(ResourceScope initial,boolean guest,R denied,Op resolveOp,Op confirmOp) {
        this.scope=initial;
        this.guest=guest;
        this.denied=denied;
        this.resolveOp=resolveOp;
        this.confirmOp=confirmOp;
    }

    public void geometry(ResourceScope value) {
        if (!scope.zoneId().equals(value.zoneId()) || !scope.mainInstanceId().equals(value.mainInstanceId())
            || !scope.targetInstanceId().equals(value.targetInstanceId())) throw new IllegalArgumentException("Operation mount changed");
        scope=value;
    }
    public synchronized void connect(MountChannel channel) {
        if (control==channel) return;
        if (control!=null) {
            control.unbind(resolveOp,resolve);
            control.unbind(confirmOp,confirm);
        }
        if (channel!=null) {
            channel.bind(resolveOp,resolve);
            channel.bind(confirmOp,confirm);
        }
        control=channel;
    }
    synchronized int pendingCount() { return requested.size()+owned.size(); }
    public synchronized boolean idle() { return requested.isEmpty() && owned.isEmpty(); }
    public synchronized boolean fenced() { return uncertain!=0; }
    synchronized boolean canIssue() { return control!=null && control.open() && requested.size()<LIMIT; }
    public synchronized String issue() {
        if (idle()) return null;
        Entry record=!requested.isEmpty() ? requested.values().iterator().next() : owned.values().iterator().next();
        if (uncertain>0) {
            for (Entry candidate : requested.values()) if (candidate.phase==Phase.UNKNOWN) record=candidate;
            for (Entry candidate : owned.values()) if (candidate.phase==Phase.UNKNOWN) record=candidate;
        }
        return record.call.caller()+" -> "+record.call.owner()+" "+record.call.operation()+" "+record.phase
            +(record.issue==null ? "" : " "+record.issue);
    }

    private C mutation(byte[] data) throws IOException {
        var call=decode(data);
        if (!call.writes()) throw new IOException("Non-mutating operation in receipt book");
        return call;
    }
    private Entry local(C call) throws IOException {
        var entry=owned.get(call.operation());
        if (entry==null) entry=completed.get(call.operation());
        if (entry==null && lastConfirmed!=null && lastConfirmed.call.operation().equals(call.operation())) entry=lastConfirmed;
        if (entry!=null && !entry.call.equals(call)) throw new IOException("Operation identity reused");
        return entry;
    }
    /** The result cache is finite. Never let retiring one of its receipts grant the
     * right to execute an earlier operation again. There is one issuer per direction. */
    private static boolean advance(Map<Long,Long> watermarks,UUID operation) {
        long process=operation.getMostSignificantBits(),serial=operation.getLeastSignificantBits();
        var last=watermarks.get(process);
        if (last==null ? watermarks.size()>=64 : serial<=last) return false;
        watermarks.put(process,serial);
        return true;
    }
    synchronized boolean reserve(C call) throws IOException {
        if (!call.writes() || !call.addresses(scope,guest) || fenced()) return false;
        var prior=local(call);
        if (prior!=null) return prior.phase==Phase.RESERVED;
        if (owned.size()>=LIMIT || requested.containsKey(call.operation()) || !advance(incoming,call.operation())) return false;
        owned.put(call.operation(),new Entry(call));
        return true;
    }

    /** A remote mutation is admitted only by the authenticated server-thread window. A lost
     * frame may have been cancelled on the control lane before this service point. */
    R admitted(C call,Supplier<R> nativeMethod)throws IOException {
        synchronized (this) {
            if (local(call)==null && !reserve(call)) throw new IOException("Unadmitted operation");
        }
        return execute(call,nativeMethod);
    }

    /** A duplicate EXECUTE returns the actual recorded result, never invokes the machine twice. */
    public R execute(C call,Supplier<R> nativeMethod) throws IOException {
        Entry record;
        synchronized (this) {
            record=local(call);
            if (record==null) throw new IOException("No reserved result for "+call.operation());
            if (record.result!=null) return record.result;
            if (record.phase!=Phase.RESERVED) throw new IOException("Unresolved operation "+call.operation());
            record.phase=Phase.EXECUTING;
        }
        try {
            var result=Objects.requireNonNull(nativeMethod.get());
            check(call,result);
            synchronized (this) {
                record.result=result;
                record.phase=Phase.RECORDED;
            }
            return result;
        } catch (RuntimeException | LinkageError failed) {
            synchronized (this) { unknown(record,failed.toString()); }
            throw new DirectionWindow.Unresolved("Native outcome unknown: "+call.operation()+" "+failed);
        }
    }

    private void unknown(Entry record,String message) {
        if (record.phase!=Phase.UNKNOWN) uncertain++;
        record.phase=Phase.UNKNOWN;
        record.issue=message;
    }

    private byte[] resolve(byte[] data) throws IOException {
        var call=mutation(data);
        synchronized (this) {
            var record=local(call);
            if (record==null) {
                // For in-band reservation a lost command and RESOLVE can cross. Reserve
                // and cancel atomically so a late command cannot apply after a denial.
                if (!reserve(call)) return NO;
                record=local(call);
            }
            if (record.phase==Phase.EXECUTING) return BUSY;
            if (record.phase==Phase.UNKNOWN) return UNKNOWN;
            return cancelOrResult(call).encode();
        }
    }

    synchronized R cancelOrResult(C call) throws IOException {
        var record=local(call);
        if (record==null) throw new IOException("No reservation");
        if (record.phase==Phase.RESERVED) {
            record.phase=Phase.RECORDED;
            record.result=denied;
        }
        return record.result;
    }

    private byte[] confirm(byte[] bytes) throws IOException {
        var call=mutation(bytes);
        synchronized (this) {
            var record=local(call);
            if (record==null || record.result==null) return NO;
            if (record.phase!=Phase.CONFIRMED) retire(record);
            return YES;
        }
    }

    /** The close handshake covers only the exact calls observed in this physical window.
     * A failed close leaves the journal intact for independent confirmation on reconnect. */
    synchronized void delivered(C call) {
        var record=owned.get(call.operation());
        if (record==null) record=requested.get(call.operation());
        if (record!=null && record.phase==Phase.RECORDED && record.call.equals(call)) retire(record);
    }

    private void retire(Entry record) {
        record.phase=Phase.CONFIRMED;
        if (owned.remove(record.call.operation(),record)) lastConfirmed=record;
        else requested.remove(record.call.operation(),record);
        remember(record);
    }

    private void remember(Entry record) {
        completed.put(record.call.operation(),record);
        // A full entity window may carry multiple sequential or nested callbacks per root.
        // Retain completed receipts until a lost CLOSED can be resolved on the control channel.
        if (completed.size()>(resolveOp==Op.ACTOR_RESOLVE ? LIMIT*4 : LIMIT)) completed.remove(completed.keySet().iterator().next());
    }

    /** Reserve the receiving record before sending any command capable of a debit. If the
     * result frame is lost, only query/cancel this same number over the independent lane. */
    public R submit(C call,Supplier<R> transmit) {
        if (!call.writes() || !call.addresses(scope,!guest)) return denied;
        Entry record;
        var lane=control;
        synchronized (this) {
            // Keep the owner's last confirmation retrievable until we have observed the ACK.
            if (lane==null || !lane.open() || requested.size()>=LIMIT || fenced()
                || completed.containsKey(call.operation()) || !advance(outgoing,call.operation())) return denied;
            record=new Entry(call);
            record.phase=Phase.EXECUTING;
            requested.put(call.operation(),record);
        }
        // The matching grant has already been acquired. The receiver reserves before
        // native dispatch. Normal delivery is acknowledged by the enclosing window.
        R result;
        try {
            result=transmit.get();
            if (result!=null) check(call,result);
        } catch (RuntimeException lost) { result=null; }
        boolean recovered=result==null;
        if (recovered) result=reconcile(record,call.encode());
        synchronized (this) { record.result=result; record.phase=Phase.RECORDED; }
        if (recovered) acknowledge(record);
        return result;
    }

    private R reconcile(Entry record,byte[] bytes) {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        boolean interrupted=Thread.interrupted();
        try {
            while (System.nanoTime()<deadline) {
                var lane=control;
                if (lane!=null && lane.open()) try {
                    byte[] status=lane.ask(resolveOp,bytes,RPC_MS);
                    if (Arrays.equals(status,UNKNOWN)) break;
                    if (status.length>1) {
                        var reply=response(status);
                        check(record.call,reply);
                        return reply;
                    }
                } catch (IOException | RuntimeException retry) { /* Wait only for the same receipt. */ }
                interrupted |= Thread.interrupted();
                LockSupport.parkNanos(this,1_000_000L);
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
        synchronized (this) { unknown(record,"No unique execution receipt"); }
        throw new DirectionWindow.Unresolved("Unconfirmed operation "+record.call.operation());
    }

    private void acknowledge(Entry entry) {
        var lane=control;
        if (lane==null || !lane.open()) return;
        try {
            if (!Arrays.equals(lane.ask(confirmOp,entry.call.encode(),RPC_MS),YES)) return;
            synchronized (this) {
                if (entry.phase==Phase.RECORDED) retire(entry);
            }
        } catch (IOException retry) { /* The exact delivery remains recorded. */ }
    }

    /** Safe to call during a save cut. No new native work may be started here. */
    public void settle() {
        Entry retry=null;
        synchronized (this) {
            for (var record : requested.values()) if (record.phase==Phase.RECORDED) {
                retry=record;
                break;
            }
        }
        if (retry!=null) acknowledge(retry);
    }
}
