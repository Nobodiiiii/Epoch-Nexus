package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.*;
import java.net.*;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class LoopbackFrameTest {
    public static void main(String[] args) throws Exception {
        relay();
        System.out.println("PASS discovery, approval, token checks and duplex camera and READY pushes on one frame-control socket");
    }

    private static void relay() throws Exception {
        int port;
        try (var reserve = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { port = reserve.getLocalPort(); }
        String old = System.setProperty("nexus.hubPort", Integer.toString(port));
        var calls = new AtomicInteger();
        String session = UUID.randomUUID().toString();
        byte[] proof = LoopbackHub.secret();
        var menu = new LoopbackHub.Instance("special", "1.18.2", "Local Forge", LoopbackHub.Status.MENU);
        var world = new LoopbackHub.Instance("special", "1.18.2", "Local Forge", LoopbackHub.Status.WORLD);
        try (var hub = new LoopbackHub("1.20.1", session, (lease, op, data, id) -> {
            calls.incrementAndGet();
            return AtomicFiles.objectOf("op", op);
        })) {
            try {
                new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, data, id) -> null).close();
                throw new AssertionError("Second relay bound the same port");
            } catch (BindException expected) {}
            check(LoopbackHub.discover(world, proof) == null && hub.instances().get(0).status() == LoopbackHub.Status.WORLD, "world status");
            reject(() -> hub.approve(menu.id(), new JsonObject()));
            check(LoopbackHub.discover(menu, proof) == null, "discovery grants zero authority");
            var fake = new LoopbackHub.Lease(menu.id(), session, LoopbackHub.secret(), new JsonObject());
            reject(() -> LoopbackHub.call(fake, "read", new JsonObject(), UUID.randomUUID().toString()));
            try (var socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(3000);
                var out = new DataOutputStream(socket.getOutputStream());
                RelayAuth.client(socket, new DataInputStream(socket.getInputStream()), out, 1,
                    RelayAuth.readKey(port), null);
                out.writeInt(LoopbackHub.HANDSHAKE_BYTES);
                out.flush();
                check(socket.getInputStream().read() == -1, "oversized handshake rejected");
            }
            var approved = hub.approve(menu.id(), AtomicFiles.objectOf("path", "approved"));
            check(LoopbackHub.discover(menu, LoopbackHub.secret()) == null, "instance identity cannot be replaced");
            var lease = LoopbackHub.discover(menu, proof);
            check(lease != null && Arrays.equals(approved.token(), lease.token()) && lease.token().length == 32, "explicit approval delivers 256-bit token");
            check(calls.get() == 0, "no business request before approval");
            check(LoopbackHub.call(lease, "read", new JsonObject(), UUID.randomUUID().toString()).isJsonObject() && calls.get() == 1, "authorized RPC");
            var frameConnections = new AtomicInteger();
            var serverLink = new AtomicReference<LoopbackHub.FrameControl>();
            var serverState = new AtomicReference<>(AtomicFiles.objectOf("camera", 0));
            var peerState = new AtomicReference<>(AtomicFiles.objectOf("camera", 0));
            var arrivedAtHost = new LinkedBlockingQueue<JsonObject>();
            var arrivedAtPeer = new LinkedBlockingQueue<JsonObject>();
            hub.frameControl((accepted, link) -> {
                check(accepted == approved, "Frame control authenticates once against the selected lease");
                frameConnections.incrementAndGet();
                serverLink.set(link);
                link.read(serverState::get, packet -> {
                    if (hub.active(accepted)) arrivedAtHost.add(packet);
                    else link.close();
                });
            });
            reject(() -> LoopbackHub.openFrameControl(fake).close());
            try (var control = LoopbackHub.openFrameControl(lease)) {
                var reader = new Thread(() -> {
                    try { control.read(peerState::get, arrivedAtPeer::add); }
                    catch (IOException expectedOnClose) {}
                });
                reader.setDaemon(true);
                reader.start();
                await(arrivedAtHost, "camera", 0);
                await(arrivedAtPeer, "camera", 0);
                for (int i = 1; i <= 120; i++) {
                    serverState.set(AtomicFiles.objectOf("camera", i));
                    serverLink.get().signal();
                    await(arrivedAtPeer, "camera", i);
                }
                var dense = largeMap();
                serverState.set(dense);
                serverLink.get().signal();
                var loaded = await(arrivedAtPeer, "camera", 121);
                check(loaded.equals(dense) && ZoneBounds.readGeometry(loaded.getAsJsonObject("boxGeometry")).retained().size() == 393216,
                    "an intact two-map update and its camera arrive together");
                serverState.set(AtomicFiles.objectOf("camera",122));
                serverLink.get().signal();
                await(arrivedAtPeer,"camera",122);
                // The source can reverse and publish both camera and GPU completion without a read request.
                for (int i = 1; i <= 120; i++) {
                    peerState.set(AtomicFiles.objectOf("camera", i, "gpuReady", i - 1));
                    control.signal();
                }
                check(await(arrivedAtHost, "camera", 120).get("gpuReady").getAsInt() == 119,
                    "The latest camera and GPU state survive a burst on the other endpoint");
                check(frameConnections.get() == 1 && calls.get() == 1, "One persistent socket and no RPC");
                hub.revoke();
                peerState.set(AtomicFiles.objectOf("camera", 121));
                control.signal();
                reader.join(2000);
                check(!reader.isAlive() && arrivedAtHost.isEmpty(), "A revoked lease cannot dispatch another frame");
            }
            reject(() -> LoopbackHub.call(lease, "read", new JsonObject(), UUID.randomUUID().toString()));
            check(calls.get() == 1, "revoked token does not dispatch");
            terrainReads(hub, menu, proof, calls);
            check(hub.canResume(menu.id()), "A normal relay reset allows reattachment");
            var next = hub.approve(menu.id(), new JsonObject());
            check(!LoopbackHub.withdraw(lease) && !LoopbackHub.withdraw(fake) && hub.active(next),
                "An obsolete or unknown lease cannot kick a new occupant");
            check(LoopbackHub.withdraw(next) && !hub.active(next) && LoopbackHub.discover(menu, proof) == null
                && !hub.canResume(menu.id()), "Leaving the game prevents automatic takeover at the title screen");
            var explicit = hub.approve(menu.id(), new JsonObject());
            check(hub.active(explicit), "Explicit reconnection still works");
            hub.preventResume(explicit);
            hub.revoke();
            check(!hub.canResume(menu.id()), "A closing heartbeat also prevents reopening when revocation beats LEAVE");
        } finally {
            if (old == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", old);
        }
    }

    @SuppressWarnings("unchecked")
    private static void terrainReads(LoopbackHub hub, LoopbackHub.Instance menu, byte[] proof, AtomicInteger calls) throws Exception {
        LoopbackHub.discover(menu, proof);
        hub.approve(menu.id(), new JsonObject());
        var lease = LoopbackHub.discover(menu, proof);
        var field = LoopbackHub.class.getDeclaredField("connections");
        field.setAccessible(true);
        var sockets = (java.util.Set<Socket>) field.get(hub);
        try (var terrain = new LoopbackHub.TerrainReader(lease)) {
            terrain.call("revision", new JsonObject(), UUID.randomUUID().toString());
            Socket first;
            synchronized (sockets) {
                var open = sockets.stream().filter(socket -> !socket.isClosed()).toList();
                check(open.size() == 1, "a terrain read keeps its authenticated socket");
                first = open.get(0);
            }
            for (int i = 0; i < 512; i++) terrain.call("read", new JsonObject(), UUID.randomUUID().toString());
            synchronized (sockets) {
                check(sockets.contains(first) && !first.isClosed(), "a chunk-loading burst reuses the same socket");
                first.close();
            }
            check(terrain.call("read", new JsonObject(), UUID.randomUUID().toString()).isJsonObject(),
                "a dropped terrain socket reconnects and retries the read");
            try {
                terrain.call("commit", new JsonObject(), UUID.randomUUID().toString());
                throw new AssertionError("the terrain channel accepted a mutation");
            } catch (IllegalArgumentException expected) {}
            hub.revoke();
            long revokedAt = System.nanoTime();
            reject(() -> terrain.call("read", new JsonObject(), UUID.randomUUID().toString()));
            check(System.nanoTime() - revokedAt < TimeUnit.SECONDS.toNanos(3), "Revocation must stop terrain retries promptly");
            check(calls.get() == 515, "closing and revoking cannot replay mutations or dispatch an old lease");
        }
        System.out.println("PASS 权威区块读取连接复用、断线重试、失效租约和写入隔离");
    }

    private static JsonObject largeMap() throws IOException {
        var pins = new ZoneCells.Builder();
        var origins = new ZoneCells.Builder();
        for (int x=-512; x<512; x++) for (int y=-64; y<320; y++) {
            pins.set(ZoneCells.pack(x,y,0),true);
            pins.set(ZoneCells.pack(x,y,1),true);
            origins.set(ZoneCells.pack(x,y,0),true);
        }
        var shape = ZoneBounds.emptyBox(0,64,0).withCells(pins.build(),origins.build());
        var data = AtomicFiles.objectOf("camera",121,"boxGeometry",shape.writeGeometry());
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        FrameControlPacket.write(out,data);
        check(bytes.size() > 2*ZoneCells.MAX_BINARY_BYTES && bytes.size() < 2*ZoneCells.MAX_BINARY_BYTES+1024,
            "binary attachments fit the exact section budget");
        byte[] packet = bytes.toByteArray();
        reject(() -> FrameControlPacket.read(new DataInputStream(new ByteArrayInputStream(packet,0,packet.length-1))));
        int header = -java.nio.ByteBuffer.wrap(packet).getInt();
        java.nio.ByteBuffer.wrap(packet).putInt(4+header,ZoneCells.MAX_BINARY_BYTES+1);
        reject(() -> FrameControlPacket.read(new DataInputStream(new ByteArrayInputStream(packet))));
        reject(() -> FrameControlPacket.write(out,AtomicFiles.objectOf("camera","a".repeat(FrameControlPacket.HEADER_BYTES))));
        bytes.reset();
        var shared = shape.withCells(shape.cells(),shape.cells());
        var same = AtomicFiles.objectOf("boxGeometry",shared.writeGeometry());
        FrameControlPacket.write(out,same);
        check(bytes.size() < ZoneCells.MAX_BINARY_BYTES+1024
            && FrameControlPacket.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))).equals(same),
            "one map when all cells are retained");
        System.out.println("PASS 1536 pages, two bounded frame attachments, " + packet.length + " bytes, truncation and overflow checks");
        return data;
    }

    private static JsonObject await(LinkedBlockingQueue<JsonObject> queue, String key, int value) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0) {
            var packet = queue.poll(remaining, TimeUnit.NANOSECONDS);
            if (packet == null) break;
            if (packet.get(key).getAsInt() == value) return packet;
            check(packet.get(key).getAsInt() < value, "Frame control must preserve increasing camera order");
        }
        throw new AssertionError("Missing pushed frame " + value);
    }

    private interface Io { void run() throws IOException; }

    private static void reject(Io action) throws IOException {
        try { action.run(); throw new AssertionError("Expected relay rejection"); }
        catch (IOException expected) {}
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}
