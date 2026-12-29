package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.MountChannel;
import com.nobodiiiii.nexus.runtime.MountChannel.Op;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

/**
 * Immutable records of a single authenticated mount. The host serializes decisions on this
 * monitor. No native call, disk operation or outbound RPC runs under it. Only named slots
 * exist on the wire. A peer can neither choose file paths nor install an arbitrary layout.
 */
final class MountRecords {
    enum Slot {
        LAYOUT(8 << 20), PLAYER(8 << 20), LOAN(8 << 20), PLOTS(64 << 10), HOST_DROPS(8 << 20), PEER_DROPS(8 << 20),
        TERRAIN(64 << 20), DROP_CHECK(2 << 20), PERMIT(64), RECEIPT(2 << 20), CLEARED(64), REFUSAL(64 << 10),
        REPORT(4 << 20), RULES(1 << 20), EDIT(1024);
        final int limit;
        Slot(int limit) { this.limit=limit; }
        static Slot read(ByteBuffer in) throws IOException {
            int code=in.get()&255;
            if (code>=ALL.length) throw new IOException("Invalid mount slot");
            return ALL[code];
        }
    }
    private static final Slot[] ALL=Slot.values();
    private static final int CHUNK=256 << 10, TIMEOUT=2000, INDEX=8+ALL.length*12;
    private static final int UPLOAD_HEADER=1+8+8+8+4+4;
    private static final byte[] EMPTY=new byte[0];
    private static final byte LOAN_SAVING=1;

    record Value(long version,byte[] data) {}
    private record Upload(long id,Slot slot,long version,long layout,ByteBuffer target) {}
    private final Value[] cache=new Value[ALL.length];
    private final long[] versions=new long[ALL.length];
    private final int[] sizes=new int[ALL.length];
    private final LiveMount mount;
    private final boolean peer;
    private long serial;
    private Upload incoming;
    private final Object uploads=new Object();
    private volatile MountChannel channel;
    private boolean subscribed;

    MountRecords(LiveMount mount,boolean peer) {
        this.mount=mount;
        this.peer=peer;
        Arrays.fill(sizes,-1);
        Arrays.fill(cache,new Value(0,null));
    }

    private MountChannel.Handler guarded(MountChannel source,MountChannel.Handler action) {
        return packet -> {
            synchronized (this) {
                if (channel!=source || !source.open()) throw new IOException("Retired mount connection");
                try { return action.apply(packet); }
                catch (RuntimeException malformed) { throw new IOException("Invalid native mount message",malformed); }
            }
        };
    }

    synchronized void attach(MountChannel next) {
        channel=next;
        subscribed=false;
        incoming=null;
        if (peer) {
            next.bind(Op.INDEX,guarded(next,data -> { observe(data); return EMPTY; }));
        } else {
            next.bind(Op.INDEX,guarded(next,data -> {
                if (data.length!=0) throw new IOException("Invalid mount subscription");
                subscribed=true;
                return index(EMPTY);
            }));
            next.bind(Op.READ,guarded(next,this::read));
            next.bind(Op.WRITE,guarded(next,this::write));
            next.bind(Op.LAYOUT,guarded(next,mount::edit));
            next.bind(Op.SAVE,guarded(next,mount.save::receive));
        }
    }

    MountChannel channel() throws IOException {
        var current=channel;
        if (current==null || !current.open()) throw new IOException("原生挂载控制通道未连接");
        return current;
    }
    boolean connected() { var current=channel; return current!=null && current.open(); }
    synchronized void detach() { channel=null; incoming=null; notifyAll(); }
    byte[] ask(Op op,byte[] data) throws IOException { return channel().ask(op,data,TIMEOUT); }

    void subscribe() throws IOException {
        subscribe(false);
    }

    private void subscribe(boolean command) throws IOException {
        var control=channel();
        byte[] initial;
        try { initial=control.ask(Op.INDEX,EMPTY,TIMEOUT); }
        catch (IOException busy) {
            // Only a missing index reply on the live link is pre-execution.
            // A changed channel or invalid directory still fails validation.
            if (command && control==channel && control.open() && !Thread.currentThread().isInterrupted())
                throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("原生玩家挂载索引暂不可用",busy);
            throw busy;
        }
        synchronized (this) {
            if (channel!=control) throw new IOException("Replaced mount subscription");
            observe(initial);
        }
    }

    /** A command on the handoff connection can overtake an INDEX publication.
     * Order the peer's subsequent read after the coordinator's commit. */
    void syncForCommand() throws IOException {
        if (peer) subscribe(true);
    }

    private byte[] index(byte[] patch) {
        var data=ByteBuffer.allocate(INDEX+LiveSave.BYTES+patch.length);
        data.putLong(serial);
        for (Slot slot : ALL) data.putLong(versions[slot.ordinal()]).putInt(sizes[slot.ordinal()]);
        mount.save.encode(data);
        return data.put(patch).array();
    }

    private void observe(byte[] data) throws IOException {
        if (data.length<INDEX+LiveSave.BYTES) throw new IOException("Short mount directory");
        var in=ByteBuffer.wrap(data);
        long generation=in.getLong();
        if (generation<=serial) return; // An update can overtake the initial subscription response.
        long previous=version(Slot.LAYOUT);
        for (Slot slot : ALL) {
            int n=slot.ordinal();
            long revision=in.getLong();
            int size=in.getInt();
            if (revision<versions[n] || revision>generation || size < -1 || size>slot.limit)
                throw new IOException("Invalid mount directory entry");
            if (revision!=versions[n]) cache[n]=null;
            versions[n]=revision;
            sizes[n]=size;
        }
        mount.save.decode(in);
        serial=generation;
        if (in.hasRemaining()) mount.patch(previous,in);
        if (version(Slot.LAYOUT)!=previous) notifyAll();
    }

    synchronized long version(Slot slot) { return versions[slot.ordinal()]; }
    synchronized boolean has(Slot slot) { return sizes[slot.ordinal()]>=0; }
    synchronized int size(Slot slot) { return sizes[slot.ordinal()]; }
    synchronized void publish(byte[] patch) {
        if (peer) throw new IllegalStateException("Only the native coordinator publishes");
        serial++;
        if (subscribed && connected()) channel.publish(Op.INDEX,index(patch==null ? EMPTY : patch));
    }

    /** The deferred layout image is needed only for subscription and missed deltas. */
    synchronized void change(Slot slot,byte[] value) {
        int n=slot.ordinal();
        if (peer || value!=null && value.length>slot.limit) throw new IllegalArgumentException("Invalid mount value");
        versions[n]=++serial;
        sizes[n]=value==null ? -1 : value.length;
        cache[n]=new Value(serial,value);
        if (slot==Slot.LAYOUT) {
            sizes[n]=0;
            cache[n]=null;
            notifyAll();
        }
    }

    private Value local(Slot slot) {
        int n=slot.ordinal();
        if (cache[n]==null && !peer && slot==Slot.LAYOUT)
            cache[n]=new Value(versions[n],mount.image());
        return cache[n];
    }

    /** Readers retain an immutable byte array. A version change during fragmentation aborts the read. */
    Value value(Slot slot) throws IOException {
        long revision;
        synchronized (this) {
            var found=local(slot);
            if (found!=null) return found;
            revision=version(slot);
            if (!has(slot)) return new Value(revision,null);
        }
        var connection=channel();
        ByteBuffer result=null;
        do {
            int offset=result==null ? 0 : result.position();
            var request=ByteBuffer.allocate(13).put((byte)slot.ordinal()).putLong(revision).putInt(offset);
            var part=ByteBuffer.wrap(connection.ask(Op.READ,request.array(),TIMEOUT));
            if (part.remaining()<4) throw new IOException("Truncated mount fragment");
            int length=part.getInt();
            if (length<0 || length>slot.limit || result!=null && result.capacity()!=length
                || part.remaining()!=Math.min(CHUNK,length-offset)) throw new IOException("Invalid mount fragment");
            if (result==null) result=ByteBuffer.allocate(length);
            result.put(part);
        } while (result.hasRemaining());
        synchronized (this) {
            if (connection!=channel || revision!=version(slot)) throw new IOException("读取期间原生记录已变化");
            return cache[slot.ordinal()]=new Value(revision,result.array());
        }
    }

    private byte[] read(byte[] request) throws IOException {
        if (request.length!=13) throw new IOException("Invalid mount read");
        var in=ByteBuffer.wrap(request);
        Slot slot=Slot.read(in);
        long revision=in.getLong();
        int offset=in.getInt();
        if (version(slot)!=revision || !has(slot)) throw new IOException("Stale mount read");
        byte[] data=local(slot).data;
        if (offset<0 || offset>data.length) throw new IOException("Invalid mount offset");
        int n=Math.min(CHUNK,data.length-offset);
        return ByteBuffer.allocate(4+n).putInt(data.length).put(data,offset,n).array();
    }

    void replace(Slot slot,long before,long layout,byte[] value) throws IOException {
        if (slot==Slot.LAYOUT || value!=null && value.length>slot.limit) throw new IOException("原生挂载记录过大或类型错误");
        if (!peer) {
            synchronized (this) { commit(slot,before,layout,value,false); }
            return;
        }
        // A single in-progress body per connection. Partial bodies have no publication or write rights.
        synchronized (uploads) {
            var control=channel();
            long id=UUID.randomUUID().getLeastSignificantBits();
            int offset=0, size=value==null ? -1 : value.length;
            do {
                int n=Math.max(0,Math.min(CHUNK,size-offset));
                var part=ByteBuffer.allocate(UPLOAD_HEADER+n).put((byte)slot.ordinal()).putLong(id)
                    .putLong(before).putLong(layout).putInt(size).putInt(offset);
                if (n!=0) part.put(value,offset,n);
                var reply=control.ask(Op.WRITE,part.array(),TIMEOUT);
                if (slot==Slot.LOAN && size>0 && offset+n==size && reply.length==1 && reply[0]==LOAN_SAVING)
                    throw new LiveMount.LoanSaving();
                if (reply.length!=0) throw new IOException("Invalid mount record receipt");
                offset+=n;
            } while (offset<size);
        }
    }

    private byte[] write(byte[] packet) throws IOException {
        if (packet.length<UPLOAD_HEADER) throw new IOException("Truncated mount write");
        var in=ByteBuffer.wrap(packet);
        Slot slot=Slot.read(in);
        long id=in.getLong(), before=in.getLong(), layout=in.getLong();
        int size=in.getInt(), offset=in.getInt();
        if (slot==Slot.LAYOUT || before!=version(slot) || layout!=version(Slot.LAYOUT)
            || size < -1 || size>slot.limit || offset<0 || offset>Math.max(0,size)
            || in.remaining()!=Math.max(0,Math.min(CHUNK,size-offset))) throw new IOException("Stale or invalid mount fragment");
        if (offset==0) incoming=new Upload(id,slot,before,layout,ByteBuffer.allocate(Math.max(0,size)));
        var upload=incoming;
        if (upload==null || upload.id!=id || upload.slot!=slot || upload.version!=before || upload.layout!=layout
            || upload.target.capacity()!=Math.max(0,size) || upload.target.position()!=offset)
            throw new IOException("Unmatched mount fragment");
        upload.target.put(in);
        if (!upload.target.hasRemaining()) {
            incoming=null;
            try { commit(slot,before,layout,size<0 ? null : upload.target.array(),true); }
            catch (LiveMount.LoanSaving refused) { return new byte[]{LOAN_SAVING}; }
        }
        return EMPTY;
    }

    private void commit(Slot slot,long before,long layout,byte[] value,boolean guest) throws IOException {
        if (before!=version(slot) || layout!=version(Slot.LAYOUT)) throw new IOException("原生挂载记录已经变化");
        if (slot==Slot.EDIT || slot==Slot.PLOTS || slot==Slot.LOAN || slot==Slot.HOST_DROPS || slot==Slot.PEER_DROPS) {
            mount.terrain.turn.seal();
            if (layout!=version(Slot.LAYOUT)) throw new IOException("原生挂载记录已经变化");
        }
        mount.validate(slot,local(slot).data,value,guest);
        if (slot==Slot.PLAYER && layout!=version(Slot.LAYOUT)) throw new IOException("原生挂载记录已经变化");
        change(slot,value);
        publish(null);
    }
}
