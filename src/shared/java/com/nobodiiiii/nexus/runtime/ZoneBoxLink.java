package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.bridge.SyncTiming;
import com.nobodiiiii.nexus.bridge.SyncTiming.Stage;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A reliable, bounded binary stream. Neither socket I/O nor backpressure blocks the integrated server. */
public final class ZoneBoxLink implements AutoCloseable {
    public static final int VERSION = 64;
    public static final int MAX_PACKET = 512 * 1024;
    public static final int MAX_MESSAGE = 2 * MAX_PACKET;
    private static final int QUEUE = 16;
    private final Socket socket;
    private final java.util.function.BooleanSupplier hubLease;
    private volatile boolean closed;
    // Negotiated before publishing this link. Only the methods channel uses it.
    CapabilityMemory memory;
    private volatile long received, sent;
    private final DataInputStream input;
    private final DataOutputStream output;
    private final String scope;
    private final ArrayBlockingQueue<byte[]> incoming = new ArrayBlockingQueue<>(QUEUE);
    // Only detailed synchronous traffic carries a timestamp. Keep the raw byte[]
    // path for bulk streams and when instrumentation is disabled.
    private record Timed(byte[] packet,SyncTiming kind,boolean reply,long queued) {}
    private final ArrayBlockingQueue<Object> outgoing = new ArrayBlockingQueue<>(QUEUE);
    private final Thread writer;
    private final DirectionWindow window;
    private final SpaceMotion motion;
    private final SpaceCellViews cells;
    private final MountChannel control;

    ZoneBoxLink(Socket socket, DataInputStream input, DataOutputStream output, String scope) {
        this(socket,input,output,scope,null,false);
    }

    ZoneBoxLink(Socket socket,DataInputStream input,DataOutputStream output,String scope,Boolean arbiter,boolean mount) {
        this(socket,input,output,scope,arbiter,mount,null);
    }

    ZoneBoxLink(Socket socket,DataInputStream input,DataOutputStream output,String scope,Boolean arbiter,boolean mount,
                java.util.function.BooleanSupplier hubLease) {
        this.socket = socket;
        this.closed = socket.isClosed();
        this.hubLease = hubLease;
        this.input = input;
        this.output = output;
        this.scope = ZoneProtocol.requireScope(scope);
        if (ZoneProtocol.MAIN.equals(scope)) throw new IllegalArgumentException("Missing box scope");
        writer = thread(this::write, "Epoch Nexus box writer");
        window = arbiter==null ? null : new DirectionWindow(arbiter,this);
        cells = window==null ? null : new SpaceCellViews(this);
        motion = window==null ? null : new SpaceMotion(this);
        control = mount ? new MountChannel(this::send,this::open,this::close,
            () -> outgoing.remainingCapacity()>QUEUE/2) : null;
    }

    // Socket.isClosed takes closeLock on Java 8. The hub can revoke the lease
    // before the reader notices EOF, so include that fence on every fast read.
    public boolean open() { return !closed && (hubLease==null || hubLease.getAsBoolean()); }
    public String transport() {
        return (memory == null ? "tcp" : "shm") + " tx=" + sent + " rx=" + received;
    }
    public String scope() { return scope; }
    public DirectionWindow window() { return window; }
    public SpaceCellViews cells() { return cells; }
    public SpaceMotion motion() { return motion; }
    public MountChannel control() { return control; }

    /** Ownership of the encoded packet is transferred on success. */
    public boolean send(byte[] packet) {
        return send(packet,null,false);
    }

    boolean send(byte[] packet,SyncTiming kind,boolean reply) {
        if (packet.length == 0 || packet.length > MAX_MESSAGE) throw new IllegalArgumentException("Invalid box packet length");
        return open() && outgoing.offer(Features.DETAILS && kind!=null
            ? new Timed(packet,kind,reply,System.nanoTime()) : packet);
    }

    // Leave headroom for grants, replies and motion on the ordered method stream.
    public boolean sendView(byte[] packet) { return outgoing.remainingCapacity()>QUEUE/2 && send(packet); }

    /** The sole consumer may inspect the head without taking ownership or reordering it. */
    public byte[] peek() { return open() ? incoming.peek() : null; }
    public byte[] poll() { return open() ? incoming.poll() : null; }

    /** Only a server awaiting the matching projection marker may block. Wake on
     * arrival and recheck a revoked lease even if the queue remains empty. */
    public byte[] poll(long waitNanos) {
        if (!open()) return null;
        try {
            var packet=incoming.poll(Math.min(waitNanos,5_000_000L),TimeUnit.NANOSECONDS);
            return open() ? packet : null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return poll();
        }
    }

    /** Only for background bulk transfers, never called from a tick or render thread. */
    public byte[] receiveBulk() throws InterruptedException {
        return open() ? incoming.poll(1, TimeUnit.SECONDS) : null;
    }

    public boolean sendBulk(byte[] packet) throws InterruptedException {
        if (packet.length == 0 || packet.length > MAX_MESSAGE) throw new IllegalArgumentException("Invalid bulk packet length");
        return open() && outgoing.offer(packet, 1, TimeUnit.SECONDS);
    }

    void start() { thread(this::read, "Epoch Nexus box reader").start(); }

    private void watchControl() {
        try {
            if (input.read() == -1 && open()) {
                memory.finishInput();
                return;
            }
        } catch (IOException disconnected) {
            // Aborted connection, including revocation of this lease.
        }
        close();
    }

    void read() {
        try {
            if (memory != null) thread(this::watchControl, "Epoch Nexus method control").start();
            writer.start();
            while (open()) {
                byte[] bytes = memory == null ? readMessage(input) : memory.read();
                if (!open()) break;
                if (control!=null) {
                    control.receive(bytes);
                    continue;
                }
                if (window!=null) {
                    if (!cells.receive(bytes) && !motion.receive(bytes)) window.receive(bytes);
                    received++;
                    continue;
                }
                while (open() && !incoming.offer(bytes, 250, TimeUnit.MILLISECONDS)) {
                    // Preserve stream ordering when the other game is paused.
                }
            }
        } catch (IOException | InterruptedException failure) {
            if (memory != null && open() && !memory.ending())
                com.nobodiiiii.nexus.bridge.NexusLog.WARNING.log("共享原生调用接收失败 " + failure);
        } finally {
            close();
            // Optional local diagnostics for endpoints without a status heartbeat.
            // No logging, formatting or extra messages on the call path.
            if (window!=null && Boolean.getBoolean("nexus.logSyncTiming")) {
                System.out.println("[Epoch Nexus] [Debug] Capability transport " + transport());
                if (Features.DETAILS) System.out.println("[Epoch Nexus] [Debug] Nexus sync (process totals) "+new com.google.gson.Gson().toJson(SyncTiming.snapshot()));
            }
        }
    }

    private void write() {
        try {
            while (open()) {
                var entry=outgoing.take();
                if (entry instanceof Timed frame) {
                    long writing=System.nanoTime();
                    writePacket(frame.packet);
                    long done=System.nanoTime();
                    frame.kind.record(frame.reply ? Stage.replyQueue : Stage.requestQueue,writing-frame.queued);
                    frame.kind.record(frame.reply ? Stage.replyWrite : Stage.requestWrite,done-writing);
                } else {
                    writePacket((byte[])entry);
                }
                if (window!=null) sent++;
            }
        } catch (IOException | InterruptedException failure) {
            if (memory != null && memory.ending()) return; // Reader drains the committed prefix.
            if (memory != null && open())
                com.nobodiiiii.nexus.bridge.NexusLog.WARNING.log("共享原生调用发送失败 " + failure);
            close();
        }
    }

    private void writePacket(byte[] packet) throws IOException {
        if (memory != null) memory.write(packet);
        else {
            writeMessage(output,packet);
            output.flush();
        }
    }

    /** A complete mask of 64 x 24 mixed sections can need two physical frames.
     * Keep fragments off the game queue until the entire ordered message arrived. */
    static void writeMessage(DataOutputStream out,byte[] bytes) throws IOException {
        if (bytes.length < 1 || bytes.length > MAX_MESSAGE) throw new IOException("Box message exceeds byte budget");
        if (bytes.length <= MAX_PACKET) {
            out.writeInt(bytes.length);
            out.write(bytes);
            return;
        }
        out.writeInt(-bytes.length);
        out.write(bytes,0,MAX_PACKET);
        out.writeInt(bytes.length-MAX_PACKET);
        out.write(bytes,MAX_PACKET,bytes.length-MAX_PACKET);
    }

    static byte[] readMessage(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n > 0 && n <= MAX_PACKET) {
            byte[] bytes = new byte[n];
            in.readFully(bytes);
            return bytes;
        }
        if (n >= -MAX_PACKET || n < -MAX_MESSAGE) throw new IOException("Box packet exceeds byte budget");
        byte[] complete = new byte[-n];
        in.readFully(complete,0,MAX_PACKET);
        int rest = in.readInt();
        if (rest != complete.length-MAX_PACKET) throw new IOException("Incomplete box continuation");
        in.readFully(complete,MAX_PACKET,rest);
        return complete;
    }

    private static Thread thread(Runnable work, String name) {
        var thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override public void close() {
        // Every caller must return with the old window fenced, including a
        // concurrent EOF and local disconnect. Native close checks the full
        // generation and releases the mapping only after the last waiter.
        closed = true;
        if (memory != null) memory.close();
        try { socket.close(); } catch (IOException ignored) {}
        if (window!=null) window.fence("Capability channel closed");
        if (motion!=null) motion.close();
        if (control!=null) control.close();
        writer.interrupt();
        incoming.clear();
        outgoing.clear();
    }
}
