package com.nobodiiiii.nexus.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Bounded control path for the selected native mount. Independent of both page traffic
 * and the capability window. Handlers inspect closed memory records only. They must not
 * call Minecraft, wait on a server or issue another exchange on the reader thread.
 */
public final class MountChannel {
    public enum Op { RESOLVE, CONFIRM, SAVE, LAYOUT, INDEX, READ, WRITE, ACTOR_RESOLVE, ACTOR_CONFIRM, GENERATE, GENERATION_TURN }
    @FunctionalInterface public interface Handler { byte[] apply(byte[] packet) throws IOException; }
    private static final int HEADER=10, OUTSTANDING=6;
    private static final byte REQUEST=0, ANSWER=1, REJECT=2, EVENT=3;
    private final ConcurrentMap<Op,Handler> handlers=new ConcurrentHashMap<>();
    private record Pending(Op op,CompletableFuture<byte[]> result) {}
    private final ConcurrentMap<Long,Pending> waiting=new ConcurrentHashMap<>();
    private final Semaphore slots=new Semaphore(OUTSTANDING);
    private final AtomicLong ticket=new AtomicLong();
    private final Predicate<byte[]> send;
    private final BooleanSupplier open;
    private final BooleanSupplier writable;
    private final Runnable disconnect;

    MountChannel(Predicate<byte[]> send,BooleanSupplier open,Runnable disconnect,BooleanSupplier writable) {
        this.send=send;
        this.open=open;
        this.disconnect=disconnect;
        this.writable=writable;
    }
    /** Reserve queue space for the directory, save barriers and interactive calls. */
    public boolean generationWritable() { return open() && writable.getAsBoolean(); }
    public boolean open() { return open.getAsBoolean(); }
    public void bind(Op op, Handler handler) {
        if (handlers.putIfAbsent(op,handler)!=null) throw new IllegalStateException("Duplicate native control "+op);
    }
    public void unbind(Op op,Handler handler) { handlers.remove(op,handler); }

    /** A lost revision notification invalidates the subscription. Reconnect obtains a new index. */
    public void publish(Op op,byte[] data) {
        if (!open()) return;
        try {
            if (offer(EVENT,op,ticket.incrementAndGet(),data)) return;
        } catch (IOException oversized) { /* close rather than leave an old grant live */ }
        disconnect.run();
    }

    private boolean offer(byte type,Op op,long id,byte[] payload) throws IOException {
        if (payload.length>ZoneBoxLink.MAX_MESSAGE-HEADER) throw new IOException("Oversize native control");
        var frame=ByteBuffer.allocate(HEADER+payload.length);
        frame.put(type).put((byte)op.ordinal()).putLong(id).put(payload);
        return send.test(frame.array());
    }

    public byte[] ask(Op op,byte[] request,long timeoutMillis) throws IOException {
        if (!open() || !slots.tryAcquire()) throw new IOException("Control unavailable for "+op);
        long id=ticket.incrementAndGet();
        var entry=new Pending(op,new CompletableFuture<>());
        waiting.put(id,entry);
        try {
            if (!offer(REQUEST,op,id,request)) throw new IOException("Control queue full for "+op);
            return entry.result.get(timeoutMillis,TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted native control "+op,interrupt);
        } catch (TimeoutException | ExecutionException lost) {
            throw new IOException("Missing native confirmation "+op,lost);
        } finally {
            waiting.remove(id);
            slots.release();
        }
    }

    void receive(byte[] data) throws IOException {
        if (data.length<HEADER) throw new IOException("Truncated native control");
        var frame=ByteBuffer.wrap(data);
        int type=frame.get()&255, code=frame.get()&255;
        long id=frame.getLong();
        if (id<=0 || code>=Op.values().length || type>EVENT) throw new IOException("Invalid native control");
        var op=Op.values()[code];
        byte[] payload=new byte[frame.remaining()];
        frame.get(payload);
        if (type==EVENT) {
            var handler=handlers.get(op);
            if (handler==null) throw new IOException("Unregistered mount publication");
            handler.apply(payload);
        } else if (type==REQUEST) {
            if (op==Op.GENERATE) throw new IOException("Terrain requests require the ordered event stream");
            var handler=handlers.get(op);
            byte[] result=null;
            if (handler!=null) {
                try { result=handler.apply(payload); }
                catch (IOException | IllegalArgumentException refused) { /* A refusal cannot acknowledge a write. */ }
            }
            if (!offer(result==null ? REJECT : ANSWER,op,id,result==null ? new byte[0] : result))
                throw new IOException("Native control reply queue full");
        } else {
            var entry=waiting.get(id);
            if (entry==null) return; // A late response cannot satisfy a later request.
            if (entry.op!=op) throw new IOException("Unmatched native control response");
            if (type==ANSWER) entry.result.complete(payload);
            else entry.result.completeExceptionally(new IOException("Peer refused "+op));
        }
    }

    void close() {
        waiting.forEach((id,entry) -> entry.result.completeExceptionally(new IOException("Native control closed")));
        handlers.clear();
    }
}
