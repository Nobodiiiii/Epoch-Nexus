package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Verifies headless cross-world logic sync (SESSION_CONTROL) and logical border state without LWJGL or any renderer. */
public final class ZoneSessionStateTest {
    public static void main(String[] args) throws Exception {
        verifyBorderState();
        verifyHeadlessSessionControl();
        System.out.println("PASS ZoneSessionState headless SESSION_CONTROL, pose, pause, audio, climate, cell patches and ZoneBorderState");
    }

    private static void verifyBorderState() {
        var bounds = ZoneBounds.blockBox(1, 64, 1, 4, 68, 4);
        var manifest = new BlockBoxManifest(UUID.randomUUID(), bounds, "main", "peer", "1.18.2",
            BlockBoxManifest.State.ACTIVE, 1, 2);
        ZoneBorderState.setBox("auto", manifest);
        check(ZoneBorderState.box() != null && "auto".equals(ZoneBorderState.boxMode()), "auto mode publishes box border");
        ZoneBorderState.setBox("off", manifest);
        check(ZoneBorderState.box() == null && "off".equals(ZoneBorderState.boxMode()), "off hides box while remembering mode");
        ZoneBorderState.setBox("on", manifest);
        check(ZoneBorderState.box() != null && "on".equals(ZoneBorderState.boxMode()), "on restores box border");
        ZoneBorderState.clear();
        check(ZoneBorderState.box() == null && ZoneBorderState.columns() == null && "auto".equals(ZoneBorderState.boxMode()),
            "clear resets both column and box border state");
    }

    private static void verifyHeadlessSessionControl() throws Exception {
        int port;
        try (var reserve = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = reserve.getLocalPort(); }
        var previous = System.setProperty("nexus.hubPort", Integer.toString(port));
        var box = ZoneBounds.blockBox(-4, 63, 1, 1, 65, 4);
        try (var host = new ZoneSessionState(null);
             var hub = new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, data, id) -> {
                 throw new AssertionError("Session control must never invoke one-shot RPC");
             })) {
            hub.sessionControl((lease, link) -> host.connect(link, () -> hub.active(lease)));
            var instance = new LoopbackHub.Instance("logic-fixture", "1.18.2", "Headless logic", LoopbackHub.Status.MENU);
            byte[] proof = LoopbackHub.secret();
            LoopbackHub.discover(instance, proof);
            check(host.connectedLease() == null, "Discovery must not open session control");
            hub.approve(instance.id(), new JsonObject());
            host.configure(box, 1, false, 10, 10);
            var lease = LoopbackHub.discover(instance, proof);
            try (var guest = new ZoneSessionState(lease)) {
                await(() -> host.interactionPeer() && guest.current() != null);
                check(host.ownsAuthority(host.current()) && !guest.ownsAuthority(guest.current()), "Main owns epoch 1");
                check(guest.current().bounds().writeGeometry().equals(box.writeGeometry()), "Full box bounds synced");

                // Pause sync + owner fence
                host.localPaused(true);
                await(guest::pausedByPeer);
                host.localPaused(false);
                await(() -> !guest.pausedByPeer());

                // Logical player pose sync + observer focus chunk (no renderer camera)
                host.publishPose(host.current(), 32.5, 70.62, -17.25, 45f, -10f, 4.3);
                await(() -> guest.peerPose(guest.current()) != null);
                var pose = guest.peerPose(guest.current());
                check(Math.abs(pose.x() - 32.5) < 1e-6 && Math.abs(pose.y() - 70.62) < 1e-6
                    && pose.yaw() == 45f && pose.pitch() == -10f, "Pose values preserved");
                check(new ChunkKey(2, -2).equals(guest.focusChunk()), "Observer focus chunk derived from logical pose");

                // Warm landing overrides focus chunk
                host.prewarmLanding(new ZoneMotionSignal.Point(-18, 65, 34));
                await(() -> new ChunkKey(-2, 2).equals(guest.warmLanding()));
                check(new ChunkKey(-2, 2).equals(guest.focusChunk()), "Warm landing overrides focus chunk");

                // One-way environment delivery
                var env = new ZoneBoxEnvironment(new ZoneEnvironmentWire.Environment(100, 6000, 0.5f, 0.1f, true, false),
                    10, 20, 0, 1, true, 5, 9);
                guest.publishEnvironment(guest.current(), env);
                host.publishEnvironment(host.current(), env);
                await(() -> {
                    var taken = guest.takeEnvironment(guest.current());
                    if (taken == null) return false;
                    check(taken.json().equals(env.json()), "Environment values preserved");
                    return true;
                });
                check(guest.takeEnvironment(guest.current()) == null && host.takeEnvironment(host.current()) == null,
                    "Environment is delivered one-way from main and consumed once");

                // Incremental single-cell patch (cellChanges)
                var base = host.current();
                long cell = ZoneCells.pack(20, 66, -12);
                var edited = box.withCells(ZoneCells.EMPTY.with(cell, true));
                host.configure(edited, 1, false, 11, 10);
                var patch = new JsonObject();
                ZoneSessionState.writeBox(patch, base, host.current());
                check(!patch.has("boxGeometry") && patch.has("cellChanges")
                    && ZoneSessionState.readBounds(patch, base, 10, 11).cells().contains(cell),
                    "Incremental single-cell edit uses compact cellChanges patch");
                await(() -> guest.current().layoutRevision() == 11 && guest.current().bounds().cells().contains(cell));

                // Ownership reversal on the same duplex link fences old pause/pose
                host.localPaused(true);
                await(guest::pausedByPeer);
                host.configure(edited, 2, true, 11, 10);
                await(() -> guest.current().epoch() == 2 && guest.ownsAuthority(guest.current()));
                check(!guest.pausedByPeer() && guest.peerPose(guest.current()) == null,
                    "Owner reversal fences previous pause and pose");
                guest.publishPose(guest.current(), -2.5, 65.62, 2.5, 180f, 5f, 1.0);
                guest.localPaused(true);
                await(() -> host.peerPose(host.current()) != null && Math.abs(host.peerPose(host.current()).x() + 2.5) < 1e-6
                    && host.pausedByPeer());
            }
            await(() -> !host.interactionPeer());
            try (var reconnected = new ZoneSessionState(lease)) {
                await(() -> host.interactionPeer() && reconnected.current() != null);
                check(reconnected.current().layoutRevision() == 11 && reconnected.ownsAuthority(reconnected.current())
                    && reconnected.current().bounds().cells().equals(host.current().bounds().cells()),
                    "Reconnecting without a renderer restores full ownership and geometry");
                check(host.peerPose(host.current()) == null && !host.pausedByPeer(),
                    "A new peer on the same epoch cannot inherit the old pose or pause");
                reconnected.publishPose(reconnected.current(), 16, 65, -32, 0, 0, 0);
                await(() -> new ChunkKey(1, -2).equals(host.focusChunk()));
            }
        } finally {
            if (previous == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", previous);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        do {
            if (condition.getAsBoolean()) return;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Timed out awaiting ZoneSessionState condition");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
