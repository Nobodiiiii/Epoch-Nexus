package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.NexusLog;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;

/** One anonymous mapping per authenticated method connection. TCP orders
 * setup and termination only. A live connection never changes transports. */
public final class CapabilityMemory implements AutoCloseable {
    public interface Backend {
        long open(ByteBuffer offer);
        long join(ByteBuffer offer, int pid, long started);
        int transfer(long id, ByteBuffer data, int size, boolean write);
        void eof(long id);
        void close(long id);
    }

    private static volatile Backend backend;
    public static void install(Backend nativeApi) { backend = nativeApi; }

    private static final int OFFER_BYTES = 56;
    private static final int TCP = 0, MEMORY = 1, UNAVAILABLE = 2, REQUIRED = 3, REJECT = 4;
    private static final int BUSY = 2; // Highest non-handle result from the native bridge.
    private static final String MODE = System.getProperty("nexus.capabilityTransport", "auto");
    private final Backend api;
    private final long id;
    private final ByteBuffer tx = ByteBuffer.allocateDirect(ZoneBoxLink.MAX_MESSAGE);
    private final ByteBuffer rx = ByteBuffer.allocateDirect(ZoneBoxLink.MAX_MESSAGE);
    private volatile boolean eof;

    private CapabilityMemory(Backend api, long id) {
        this.api = api;
        this.id = id;
    }

    static int preference() throws IOException {
        if ("tcp".equals(MODE)) return TCP;
        if (!"auto".equals(MODE) && !"shm".equals(MODE)) throw new IOException("Invalid capability transport");
        if ("shm".equals(MODE)) return REQUIRED;
        return backend != null ? MEMORY : UNAVAILABLE;
    }

    private static CapabilityMemory tcp(String reason) throws IOException {
        if (reason != null) NexusLog.WARNING.log("原生调用通道使用 TCP，" + reason);
        return null;
    }

    private static IOException reject(String reason) {
        NexusLog.WARNING.log("原生调用通道要求共享内存，连接被拒绝 " + reason);
        return new IOException("Required capability SHM unavailable: " + reason);
    }

    static CapabilityMemory offer(Socket socket, DataInputStream in, DataOutputStream out,
                                  long remote, long deadline) throws IOException {
        if (remote < TCP || remote > REQUIRED) throw new IOException("Invalid capability transport request");
        int local = preference();
        boolean required = local == REQUIRED || remote == REQUIRED;
        Backend api = backend;
        long id = 0;
        try {
            if (api != null && local != TCP && (remote == MEMORY || remote == REQUIRED)) {
                var offer = ByteBuffer.allocateDirect(OFFER_BYTES);
                id = api.open(offer);
                if (id > BUSY) {
                    byte[] bytes = new byte[OFFER_BYTES];
                    offer.get(bytes);
                    out.writeByte(required ? REQUIRED : MEMORY);
                    out.write(bytes);
                    out.flush();
                    byte ack = LoopbackHub.readBytes(socket, in, 1, deadline)[0];
                    if (ack != MEMORY && required) throw reject("对端未能映射共享队列");
                    if (ack == TCP) return tcp("对端未能映射共享队列");
                    if (ack != MEMORY) throw new IOException("Invalid capability transport acknowledgement");
                    var channel = new CapabilityMemory(api, id);
                    id = 0;
                    return channel;
                }
            }
            boolean forced = local == TCP || remote == TCP;
            out.writeByte(required ? REJECT : forced ? TCP : UNAVAILABLE);
            out.flush();
            if (required) throw reject(forced ? "传输方式不一致" : "创建共享队列失败 " + id);
            return tcp(forced ? null : local == UNAVAILABLE || remote == UNAVAILABLE
                ? "原生桥未绑定" : "创建共享队列失败 " + id);
        } finally {
            if (id > BUSY) api.close(id);
        }
    }

    static CapabilityMemory join(Socket socket, DataInputStream in, DataOutputStream out,
                                 LoopbackHub.Peer host, long deadline) throws IOException {
        byte mode = LoopbackHub.readBytes(socket, in, 1, deadline)[0];
        if (mode == REJECT || preference() == REQUIRED && mode != REQUIRED)
            throw reject("主端未提供共享队列");
        if (mode == TCP) return tcp(null);
        if (mode == UNAVAILABLE) return tcp("未建立共享队列");
        if (mode != MEMORY && mode != REQUIRED || preference() == TCP)
            throw new IOException("Unexpected method transport offer");
        var offer = ByteBuffer.allocateDirect(OFFER_BYTES);
        offer.put(LoopbackHub.readBytes(socket, in, OFFER_BYTES, deadline)).flip();
        Backend api = backend;
        long id = api == null ? 0 : api.join(offer, host.pid(), host.started());
        try {
            out.writeByte(id > BUSY ? MEMORY : mode == REQUIRED ? REJECT : TCP);
            out.flush();
            if (id <= BUSY && mode == REQUIRED) throw reject("映射共享队列失败 " + id);
            if (id <= BUSY) return tcp("映射共享队列失败 " + id);
            var channel = new CapabilityMemory(api, id);
            id = 0;
            return channel;
        } finally {
            if (id > BUSY) api.close(id);
        }
    }

    void write(byte[] packet) throws IOException {
        tx.clear();
        tx.put(packet);
        int size = api.transfer(id, tx, packet.length, true);
        if (size != packet.length) throw new IOException("Capability SHM write failed " + size);
    }

    byte[] read() throws IOException {
        int size = api.transfer(id, rx, rx.capacity(), false);
        if (size == 0) throw new EOFException();
        if (size < 0 || size > rx.capacity()) throw new IOException("Capability SHM read failed " + size);
        byte[] packet = new byte[size];
        rx.clear();
        rx.get(packet);
        return packet;
    }

    // Drain already published replies on a clean FIN. Revocation and malformed
    // control traffic instead close the connection immediately.
    void finishInput() {
        eof = true;
        api.eof(id);
    }
    boolean ending() { return eof; }
    @Override public void close() { api.close(id); }
}
