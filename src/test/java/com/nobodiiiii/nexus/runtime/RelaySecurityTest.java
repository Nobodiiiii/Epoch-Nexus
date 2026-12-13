package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/** Two standalone JVMs, with no Minecraft runtime, renderer or native library. */
public final class RelaySecurityTest {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) { guest(Long.parseLong(args[0])); return; }
        Path world = Files.createTempDirectory("nexus-authorization-").toRealPath();
        String previous = System.getProperty("nexus.hubPort");
        try (var reserve = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort", Integer.toString(reserve.getLocalPort()));
        }
        try { check(world); }
        finally {
            if (previous == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", previous);
            TestFiles.deleteTree(world);
        }
        System.out.println("PASS independent JVM proofs, process binding, storage permissions, revocation and key cleanup");
    }

    private static void check(Path world) throws Exception {
        var binding = WorldBinding.open(world, "1.20.1", "host");
        Files.createDirectories(Path.of(binding.authority));
        String scope = "zone:" + UUID.randomUUID();
        var request = objectOf("scope", scope, "boxNative", world.toString(), "worldId", binding.worldId,
            "authority", binding.authority);
        ZoneAccess.preflight(request);
        var bad = request.deepCopy();
        bad.addProperty("authority", world.getParent().toString());
        reject(() -> ZoneAccess.preflight(bad));
        var wrong = request.deepCopy();
        wrong.addProperty("boxNative", world.resolve("..").resolve(world.getFileName()).toString());
        reject(() -> ZoneAccess.preflight(wrong));
        Path boxes = world.resolve("nexus/box-zones");
        Files.createFile(boxes);
        reject(() -> ZoneAccess.preflight(request));
        Files.delete(boxes);

        int port = LoopbackHub.port();
        try (var hub = new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, data, id) -> objectOf("ok", true))) {
            try (var socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(3000);
                reject(() -> RelayAuth.client(socket, new DataInputStream(socket.getInputStream()),
                    new DataOutputStream(socket.getOutputStream()), 1, LoopbackHub.secret(), null));
            }
            require(hub.instances().isEmpty(), "Wrong bootstrap key was accepted");
            var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dnexus.hubPort=" + port, "-cp", System.getProperty("java.class.path"),
                RelaySecurityTest.class.getName(), Long.toString(ProcessHandle.current().pid())).inheritIO().start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (hub.instances().isEmpty() && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(15);
                require(!hub.instances().isEmpty(), "No authenticated guest");
                reject(() -> hub.preflight("guest", bad));
                require(!Files.exists(boxes), "Denied preflight modified the world");
                hub.preflight("guest", request);
                var grant = request.deepCopy();
                grant.addProperty("preparedHandoff", ZoneProtocol.PREPARED_HANDOFF);
                var changed = grant.deepCopy();
                changed.addProperty("scope", "zone:" + UUID.randomUUID());
                reject(() -> hub.approve("guest", changed));
                var lease = hub.approve("guest", grant);
                var peer = lease.peer();
                require(peer.pid() == child.pid() && peer.live(), "Grant not bound to the child JVM");
                long fileTime = (peer.started() + 11644473600000L) * 10_000L;
                require(peer.matchesGpu(peer.pid(), fileTime + 9999) && !peer.matchesGpu(peer.pid(), fileTime + 10000)
                    && !peer.matchesGpu(peer.pid() + 1, fileTime), "GPU identity check is incomplete");
                require(child.waitFor(10, TimeUnit.SECONDS) && child.exitValue() == 0, "Guest authentication failed");
                require(!hub.active(lease) && !hub.canResume("guest") && !peer.live(), "Exit did not revoke the lease");
            } finally {
                if (child.isAlive()) child.destroyForcibly().waitFor();
            }
        }
        reject(() -> RelayAuth.readKey(port));
    }

    private static void guest(long host) throws Exception {
        var instance = new LoopbackHub.Instance("guest", "1.18.2", "peer", LoopbackHub.Status.MENU);
        byte[] proof = LoopbackHub.secret();
        var standby = new LoopbackHub.Standby();
        for (int n = 0; n < 500; n++) {
            var lease = LoopbackHub.discover(instance, proof, standby);
            if (lease == null) { Thread.sleep(20); continue; }
            require(lease.peer().pid() == host && lease.peer().live(), "Wrong coordinator process");
            reject(() -> LoopbackHub.discover(instance, proof, standby));
            var fake = new LoopbackHub.Lease(lease.instance(), lease.session(), lease.token(), lease.settings(), LoopbackHub.Peer.LOCAL);
            reject(() -> LoopbackHub.openFrameControl(fake).close());
            require(LoopbackHub.call(lease, "status", new JsonObject(), "1").getAsJsonObject().get("ok").getAsBoolean(),
                "Authenticated RPC failed");
            require(LoopbackHub.withdraw(lease), "Could not revoke the lease");
            return;
        }
        throw new AssertionError("Timed out waiting for grant");
    }

    private interface Operation { void run() throws Exception; }
    private static void reject(Operation action) throws Exception {
        try { action.run(); throw new AssertionError("Expected authorization failure"); }
        catch (IOException expected) { /* rejected before dispatch */ }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
