package com.nobodiiiii.nexus.bridge;

import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** The selected pair's display data only. Never send file names, native stack data or paths.
 * Each direction has one outstanding read and a separate responder, so both JVMs can
 * fetch simultaneously without occupying a game, frame or world-control thread. */
public final class VisualExchange {
    public static final int ICON = 1, MODEL = 2, INDEX = 3;
    static final int BLOCK = 4, LIVE_BLOCK = 5, IMAGE = 6, ANIMATION = 7;
    private static final int REPLY = 0, RELOAD = 8, ITEM_CHANGED = 9;
    private static final int PART = ZoneBoxLink.MAX_MESSAGE - 5;
    private static volatile VisualExchange active;

    private final String peer;
    private final ZoneBoxLink link;
    private volatile Reply waiting;
    private final ArrayBlockingQueue<String> updates = new ArrayBlockingQueue<>(512);
    private final java.util.Map<String,Boolean> sent = new Appearance.Lru<>(8192);

    private static final class Reply {
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        final int limit;
        ByteBuffer data;
        Reply(int limit) { this.limit = limit; }

        void append(ByteBuffer part) throws IOException {
            if (part.remaining() < 4 || result.isDone()) throw new IOException("Unexpected appearance reply");
            int total = part.getInt();
            if (total < 0 || total > limit) throw new IOException("Invalid appearance length");
            if (data == null) data = ByteBuffer.allocate(total);
            if (data.capacity() != total || part.remaining() != Math.min(PART, data.remaining()))
                throw new IOException("Incomplete appearance fragment");
            data.put(part);
            if (!data.hasRemaining()) result.complete(total == 0 ? null : data.array());
        }
    }

    private VisualExchange(String peer, ZoneBoxLink link) {
        this.peer = peer;
        this.link = link;
    }

    public static synchronized void attach(String peer, ZoneBoxLink link) throws IOException {
        if (!link.open() || peer.isEmpty()) throw new IOException("Invalid appearance session");
        var previous = active;
        if (previous != null) previous.link.close();
        var next = new VisualExchange(peer, link);
        active = next;
        Appearance.peerChanged();
        Thread worker = new Thread(next::serve, "Epoch Nexus appearance exchange");
        worker.setDaemon(true);
        worker.start();
    }

    static void reloaded() {
        var current = active;
        if (current != null && !current.link.send(new byte[]{RELOAD})) current.link.close();
    }

    // A producer only notifies its current peer when replacing an already requested item.
    static void published(String key) {
        var current = active;
        if (current == null) return;
        synchronized (current.sent) {
            if (current.sent.remove(key) == null) return;
        }
        byte[] id = key.getBytes(StandardCharsets.US_ASCII);
        if (!current.link.send(ByteBuffer.allocate(1 + id.length).put((byte)ITEM_CHANGED).put(id).array()))
            current.link.close();
    }

    public static String pollUpdate() {
        var current = active;
        return current == null || current.updates.isEmpty() ? null : current.updates.poll();
    }

    static boolean online(String instance) {
        var current = active;
        return current != null && current.peer.equals(instance) && current.link.open();
    }

    static int limit(int kind) throws IOException {
        switch (kind) {
            case ICON: return 18 * 1024;
            case MODEL: case ANIMATION: return 512 * 1024;
            case INDEX: return 80;
            case BLOCK: case LIVE_BLOCK: return 2 * 1024 * 1024;
            case IMAGE: return 16 * 1024 * 1024;
            default: throw new IOException("Unknown appearance type");
        }
    }

    /** Called only on the icon/model and block export workers. */
    public static byte[] fetch(int kind, String key) throws IOException {
        return fetch(null, kind, key);
    }

    static byte[] fetch(String instance, int kind, String key) throws IOException {
        var current = active;
        if (current == null || instance != null && !current.peer.equals(instance)) return null;
        return current.request(kind, key);
    }

    private synchronized byte[] request(int kind, String key) throws IOException {
        if (active != this || !link.open()) return null;
        byte[] text = key.getBytes(StandardCharsets.UTF_8);
        if (text.length == 0 || text.length > 65536) return null;
        var reply = new Reply(limit(kind));
        waiting = reply;
        try {
            if (!link.send(ByteBuffer.allocate(1 + text.length).put((byte)kind).put(text).array())) return null;
            byte[] result = reply.result.get(2, TimeUnit.SECONDS);
            return active == this && link.open() ? result : null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            link.close();
            return null;
        } catch (TimeoutException | ExecutionException failure) {
            // A late response must never satisfy a subsequent request.
            link.close();
            throw new IOException("Appearance exchange interrupted", failure);
        } finally {
            waiting = null;
        }
    }

    private void serve() {
        try {
            while (link.open()) {
                byte[] packet = link.receiveBulk();
                if (packet == null || active != this || !link.open()) continue;
                int kind = packet[0] & 255;
                if (kind == REPLY) {
                    var reply = waiting;
                    if (reply == null) throw new IOException("Unsolicited appearance reply");
                    reply.append(ByteBuffer.wrap(packet, 1, packet.length - 1));
                } else if (kind == RELOAD) {
                    Appearance.peerChanged();
                } else if (kind == ITEM_CHANGED) {
                    if (packet.length > 81) throw new IOException("Invalid appearance key");
                    String key = new String(packet, 1, packet.length - 1, StandardCharsets.US_ASCII);
                    if (ItemIconStore.version(key).isEmpty()) throw new IOException("Invalid appearance key");
                    if (!updates.offer(key)) {
                        updates.clear();
                        Appearance.peerChanged();
                    }
                } else {
                    int max = limit(kind);
                    if (packet.length < 2 || packet.length > 65537) throw new IOException("Invalid appearance request");
                    String key = new String(packet, 1, packet.length - 1, StandardCharsets.UTF_8);
                    if (kind == ICON || kind == MODEL) {
                        if (ItemIconStore.version(key).isEmpty()) throw new IOException("Invalid appearance key");
                        synchronized (sent) { sent.put(key, true); }
                    }
                    byte[] data = null;
                    try {
                        data = kind <= INDEX ? ItemIconStore.serve(kind, key) : Appearance.serve(kind, key, max);
                    } catch (IOException missing) {
                        // Export is pending, absent or evicted. The renderer can retry on demand.
                    }
                    int length = data == null || data.length > max ? 0 : data.length;
                    int offset = 0;
                    do {
                        int n = Math.min(PART, length - offset);
                        var part = ByteBuffer.allocate(n + 5).put((byte)REPLY).putInt(length);
                        if (n > 0) part.put(data, offset, n);
                        if (!link.sendBulk(part.array())) throw new IOException("Appearance queue full");
                        offset += n;
                    } while (offset < length);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            if (link.open()) NexusLog.WARNING.log("Appearance exchange: " + failure);
        } finally {
            link.close();
            var reply = waiting;
            if (reply != null) reply.result.complete(null);
            synchronized (VisualExchange.class) {
                if (active == this) {
                    active = null;
                    Appearance.peerChanged();
                }
            }
        }
    }
}
