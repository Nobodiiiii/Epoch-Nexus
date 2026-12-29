package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.WorldAuthority;
import com.nobodiiiii.nexus.zone.ZonePeerHealth;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

public final class ZoneProjectionLifecycleTest {
    public static void main(String[] args) throws Exception {
        for (String version : List.of("1.18.2", "1.20.1")) {
            Path root = Files.createTempDirectory("nexus-projection-retry-").toRealPath();
            try { exercise(root, version); }
            finally { TestFiles.deleteTree(root); }
        }
        System.out.println("PASS 双版本投影打开失败、超时和断连释放锁，新租约隔离信箱和地形连接");
    }

    private static void exercise(Path root, String version) throws Exception {
        Path game = Files.createDirectory(root.resolve("client"));
        Path main = Files.createDirectory(root.resolve("host")).toRealPath();
        var binding = WorldBinding.open(main, version.equals("1.18.2") ? "1.20.1" : "1.18.2", "host");
        Path authority = Files.createDirectories(Path.of(binding.authority));
        String session = id(), zone = id(), scope = "zone:" + zone, name = "Epoch Nexus Zone " + zone;
        System.setProperty("nexus.instanceId", "guest");
        System.setProperty("nexus.adapterVersion", version);
        var marker = objectOf("world", name, "worldId", binding.worldId, "scopeId", scope, "instanceId", "guest",
            "version", version, "profileFingerprint", "guest/" + version,
            "dimension", "minecraft:overworld", "chunkX", 0, "chunkZ", 0);
        var settings = objectOf("worldId", binding.worldId, "authority", binding.authority, "scope", scope,
            "columnNative", main.toString(), "marker", marker, "username", "guest", "player", id());
        var registration = objectOf("zoneId", zone, "scopeEpoch", 3, "state", "DEGRADED", "targetInstanceId", "guest",
            "targetVersion", version, "profileFingerprint", "guest/" + version, "dimension", "minecraft:overworld",
            "minChunkX", 0, "maxChunkX", 1, "minChunkZ", 0, "maxChunkZ", 1);
        var zones = new JsonArray();
        zones.add(registration);
        var endpoint = new LoopbackHub.Instance("guest", version, "guest", LoopbackHub.Status.MENU);
        byte[] proof = LoopbackHub.secret();
        try (var port = new ServerSocket(0)) { System.setProperty("nexus.hubPort", Integer.toString(port.getLocalPort())); }
        var bus = new BridgeFiles(game.resolve("control"), version);
        try (var host = new WorldAuthority(authority, binding.worldId);
             var hub = new LoopbackHub(binding.sourceVersion, session, (lease, op, data, request) -> {
                 if (op.equals("projectionDefinition")) return objectOf("seed", 17, "fields", new JsonObject());
                 if (op.equals("zoneStatus")) return objectOf("zones", zones);
                 if (op.equals("revision")) return lease.settings().get("fixtureRevision");
                 data.add("peerChannel", lease.settings().get("peerChannel"));
                 return host.call(op, data, request);
             })) {
            Path save = com.nobodiiiii.nexus.runtime.ZoneProjectionSave.directory(main, scope);
            String channel = attach(host, hub, bus, endpoint, proof, session, settings, 1);
            String mount = sendOpen(host, session, binding.worldId, channel, scope, name);
            final FileChannel[] pending = new FileChannel[1];
            waitUntil(() -> WorldAccess.zoneOpening(), () -> tick(bus, true, false, ignored -> {
                try {
                    pending[0] = FileChannel.open(save.resolve("session.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    check(pending[0].tryLock() != null, "pending loader acquired session.lock");
                    check(WorldAccess.trackOpeningStorage(save.toString(), pending[0]), "accepted current pending native access");
                } catch (IOException failure) { throw new AssertionError(failure); }
            }));
            check(WorldAccess.zoneProjection().bindingFor(save).authority.equals(binding.authority), "authorized native mount");
            check(!Files.exists(game.resolve("saves")) && !Files.exists(save.resolve("nexus/authority.json"))
                && !Files.readString(save.resolve("nexus/zone-projection.json")).contains("authority"), "no profile or absolute binding");
            tick(bus, true, false, ignored -> {});
            check(WorldAccess.idle() && WorldAccess.zoneProjection() == null && !pending[0].isOpen(), "title return rolls back pending locks");
            check(!WorldAccess.claimOpeningStorage(pending[0]), "late asynchronous loader cannot start after rollback");
            expectPhase(host, session, channel, mount, "ERROR");
            detach(host, hub, bus, session, channel);

            channel = attach(host, hub, bus, endpoint, proof, session, settings, 2);
            mount = sendOpen(host, session, binding.worldId, channel, scope, name);
            try (var file = FileChannel.open(save.resolve("session.lock"), StandardOpenOption.WRITE);
                 var lock = file.lock()) {
                final String current = channel, request = mount;
                waitUntil(() -> hasPhase(host, session, current, request, "ERROR"),
                    () -> tick(bus, true, false, ignored -> { throw new AssertionError("loader called with a locked projection"); }));
                check(status(host, session, channel).get("detail").getAsString().contains("session.lock"), "explicit lock diagnosis");
            }
            check(WorldAccess.idle(), "preflight failure leaves standby");
            detach(host, hub, bus, session, channel);

            channel = attach(host, hub, bus, endpoint, proof, session, settings, 3);
            mount = sendOpen(host, session, binding.worldId, channel, scope, name);
            Files.writeString(save.resolve("level.dat"), "damaged projection metadata");
            final String damagedChannel = channel, damagedMount = mount;
            waitUntil(() -> {
                check(!hasPhase(host, session, damagedChannel, damagedMount, "ERROR"),
                    "repair rejected: " + status(host, session, damagedChannel));
                return WorldAccess.zoneOpening();
            }, () -> tick(bus, true, false, ignored -> {}));
            check(com.nobodiiiii.nexus.runtime.LevelNbt.seed(save.resolve("level.dat")) == 17, "repaired metadata from the authority definition");
            try (var files = Files.list(save)) {
                check(files.anyMatch(p -> p.getFileName().toString().startsWith("level.dat.nexus-invalid-")), "retained damaged data");
            }
            var deadline = WorldAccess.class.getDeclaredField("openDeadline");
            deadline.setAccessible(true);
            deadline.setLong(null, System.nanoTime() - 1);
            check(WorldAccess.abortSpawnWait(bus) && WorldAccess.closing(), "server preload can time out without a client tick");
            tick(bus, true, true, ignored -> {});
            expectPhase(host, session, channel, mount, "ERROR");
            check(WorldAccess.idle(), "loader timeout leaves standby");
            detach(host, hub, bus, session, channel);

            channel = attach(host, hub, bus, endpoint, proof, session, settings, 4);
            mount = sendOpen(host, session, binding.worldId, channel, scope, name);
            waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
            WorldAccess.zoneReady(bus);
            WorldAccess.activateZone();
            var oldRoute = AutoRuntime.remote();
            var oldService = WorldService.open(authority, binding.worldId);
            check(oldService.call("revision", new JsonObject()).getAsInt() == 4, "warmed terrain reader");
            var stale = objectOf("zoneLifecycle", "ZONE_ACTIVE", "diagnostics", objectOf("zoneServerTickAt", 1));
            check(ZonePeerHealth.failure(true, true, stale).isEmpty(), "paused or delayed native tick does not revoke a live peer");
            check(ZonePeerHealth.failure(true, false, objectOf("zoneLifecycle", "ZONE_OPENING")).isEmpty()
                && !ZonePeerHealth.failure(true, true, objectOf("zoneLifecycle", "CLOSING")).isEmpty()
                && !ZonePeerHealth.failure(false, true, stale).isEmpty(), "loading, stopped and disconnected are distinct states");
            try (var membership = WorldSession.open(authority, "guest", true);
                 var nativeStorage = FileChannel.open(save.resolve("session.lock"), StandardOpenOption.WRITE);
                 var nativeLock = nativeStorage.lock()) {
                hub.revoke();
                try {
                    oldService.call("revision", new JsonObject());
                    throw new AssertionError("revoked terrain reader was reused");
                } catch (WorldService.Unavailable broken) {
                    check(WorldAccess.discardProjectionRead(broken), "transport loss enters the projection drain");
                }
                WorldAccess.nativeStopping();
                check(WorldAccess.draining() && WorldAccess.discardProjectionRead(new IOException("late chunk callback")),
                    "vanilla can drain late chunk callbacks");
            }
            WorldAccess.nativeStopped();
            tick(bus, true, false, ignored -> {});
            check(WorldAccess.idle() && WorldAccess.zoneProjection() == null, "native stop completes the rollback");
            detach(host, hub, bus, session, channel);

            channel = attach(host, hub, bus, endpoint, proof, session, settings, 5);
            WorldService fresh = WorldService.open(authority, binding.worldId);
            WorldService.releaseRemote(oldRoute);
            check(fresh != oldService && fresh.call("revision", new JsonObject()).getAsInt() == 5,
                "new lease on same world has independent terrain pool");
            mount = sendOpen(host, session, binding.worldId, channel, scope, name);
            waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
            WorldAccess.zoneReady(bus);
            expectPhase(host, session, channel, mount, "ZONE_READY");
            WorldAccess.relayLost();
            tick(bus, true, false, ignored -> {});
            detach(host, hub, bus, session, channel);

            var box = new com.nobodiiiii.nexus.box.BlockBoxManifest(UUID.fromString(zone),
                com.nobodiiiii.nexus.zone.ZoneBounds.blockBox(89, 150, 15, 97, 151, 18), "host", "guest", version,
                com.nobodiiiii.nexus.box.BlockBoxManifest.State.CREATING, 24, 3);
            box.save(main);
            com.nobodiiiii.nexus.runtime.AtomicFiles.atomicJson(box.peerWorld(main).resolve("nexus/box-native.json"),
                objectOf("zone", zone, "peer", true));
            settings.remove("columnNative");
            settings.addProperty("boxNative", main.toString());
            try (var memory=com.nobodiiiii.nexus.box.LiveMount.host(main,box)) {
                channel = attach(host, hub, bus, endpoint, proof, session, settings, 6);
                sendOpen(host, session, binding.worldId, channel, scope, name);
                waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
                check(WorldAccess.zoneProjection().bounds.isBlockBox() && !WorldAccess.abortSpawnWait(bus), "box preload waits for native chunks");
                String park = id();
                var stop = address(session, channel);
                stop.add("command", objectOf("id", park, "action", "zonepark", "sessionId", session, "worldId", binding.worldId, "zoneScope", scope));
                host.call("sendCommand", stop, id());
                waitUntil(() -> WorldAccess.abortSpawnWait(bus), () -> {});
                tick(bus, true, true, ignored -> {});
                tick(bus, true, false, ignored -> {});
                expectPhase(host, session, channel, park, "PARKED");
                check(WorldAccess.idle() && !WorldAccess.abortSpawnWait(bus), "park ends the interrupted box mount");
                detach(host, hub, bus, session, channel);

                channel = attach(host, hub, bus, endpoint, proof, session, settings, 7);
                sendOpen(host, session, binding.worldId, channel, scope, name);
                waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
                var started = new java.util.concurrent.CountDownLatch(1);
                var release = new java.util.concurrent.CountDownLatch(1);
                var server = new Thread(() -> {
                    WorldAccess.nativeStarted();
                    started.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                });
                server.start();
                try {
                    check(started.await(2, TimeUnit.SECONDS), "fixture server started");
                    deadline.setLong(null, System.nanoTime() - 1);
                    WorldAccess.checkOpeningTimeout(bus);
                    check(WorldAccess.closing() && bus.diagnostics.get("zoneOpeningTimeoutStack") instanceof List<?> trace
                        && !trace.isEmpty(), "heartbeat detects a stuck server without render or server ticks");
                } finally {
                    release.countDown();
                    server.join();
                }
                tick(bus, true, false, ignored -> {});
                check(WorldAccess.idle() && WorldAccess.zoneProjection() == null, "timed out box closes after server shutdown");
                detach(host, hub, bus, session, channel);

                channel = attach(host, hub, bus, endpoint, proof, session, settings, 8);
                sendOpen(host, session, binding.worldId, channel, scope, name);
                waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
                WorldAccess.zoneReady(bus);
                WorldAccess.activateZone();
                WorldAccess.relayLost();
                int[] attempts = {0};
                Runnable close = () -> {
                    if (++attempts[0] == 1) throw new IllegalStateException("fixture close failure");
                };
                for (int i = 0; i < 3; i++)
                    WorldAccess.client(bus, false, false, true, ignored -> {}, close, () -> {}, () -> {});
                check(attempts[0] == 2 && WorldAccess.closing(), "Retry a failed close without duplicating a successful request");
                WorldAccess.nativeStopping();
                WorldAccess.nativeStopped();
                tick(bus, true, false, ignored -> {});
                check(WorldAccess.idle() && !WorldAccess.localExit(), "A host disconnect drains without a voluntary exit");
                var closedAt = WorldAccess.class.getDeclaredField("closedAt");
                closedAt.setAccessible(true);
                closedAt.setLong(null, System.nanoTime() - TimeUnit.SECONDS.toNanos(6));
                check(WorldAccess.awaitingReleaseExpired(), "A stopped projection cannot remain attached to an unresponsive host forever");
                detach(host, hub, bus, session, channel);

                channel = attach(host, hub, bus, endpoint, proof, session, settings, 9);
                check(!WorldAccess.awaitingReleaseExpired(), "An old teardown deadline cannot cancel the next standby");
                sendOpen(host, session, binding.worldId, channel, scope, name);
                waitUntil(WorldAccess::zoneOpening, () -> tick(bus, true, false, ignored -> {}));
                WorldAccess.zoneReady(bus);
                WorldAccess.activateZone();
                WorldAccess.nativeStopping();
                WorldAccess.nativeStopped();
                tick(bus, true, false, ignored -> {});
                check(WorldAccess.localExit() && WorldAccess.idle() && WorldAccess.zoneProjection() == null,
                    "A voluntary exit returns to the menu even while the host is still alive");
                check(status(host, session, channel).get("zoneLocalExit").getAsBoolean(),
                    "The host can distinguish a voluntary exit before revoking the lease");
                detach(host, hub, bus, session, channel);
            }
        }
    }

    private static String attach(WorldAuthority host, LoopbackHub hub, BridgeFiles bus, LoopbackHub.Instance endpoint,
                                 byte[] proof, String session, JsonObject settings, int revision) throws Exception {
        String channel = id();
        var grant = settings.deepCopy();
        grant.addProperty("peerChannel", channel);
        grant.addProperty("fixtureRevision", revision);
        check(LoopbackHub.discover(endpoint, proof) == null, "title can register after the prior lease was revoked");
        host.call("openPeerChannel", address(session, channel), id());
        hub.approve(endpoint.id(), grant);
        AutoRuntime.adopt(LoopbackHub.discover(endpoint, proof));
        WorldAccess.standby();
        bus.beginRelay();
        return channel;
    }

    private static void detach(WorldAuthority host, LoopbackHub hub, BridgeFiles bus, String session, String channel) throws Exception {
        hub.revoke();
        host.call("closePeerChannel", address(session, channel), id());
        try {
            host.call("postStatus", objectOf("session", session, "instance", "guest", "peerChannel", channel,
                "status", objectOf("phase", "STALE")), id());
            throw new AssertionError("retired mailbox accepted stale status");
        } catch (WorldService.Unavailable expected) {}
        var previous = AutoRuntime.remote();
        AutoRuntime.endRemote();
        WorldService.releaseRemote(previous);
        WorldAccess.relayEnded();
        bus.endRelay();
    }

    private static String sendOpen(WorldAuthority host, String session, String world, String channel, String scope, String name) throws Exception {
        String id = id();
        var args = address(session, channel);
        args.add("command", objectOf("id", id, "action", "zoneopen", "sessionId", session, "worldId", world,
            "zoneScope", scope, "scopeEpoch", 3, "path", name));
        host.call("sendCommand", args, id());
        return id;
    }

    private static JsonObject address(String session, String channel) {
        return objectOf("session", session, "instance", "guest", "peerChannel", channel);
    }

    private static JsonObject status(WorldAuthority host, String session, String channel) throws Exception {
        return host.call("getStatus", address(session, channel), id()).getAsJsonObject();
    }

    private static boolean hasPhase(WorldAuthority host, String session, String channel, String command, String phase) throws Exception {
        var current = status(host, session, channel);
        return phase.equals(current.get("phase").getAsString()) && command.equals(current.get("commandId").getAsString());
    }

    private static void expectPhase(WorldAuthority host, String session, String channel, String command, String phase) throws Exception {
        check(hasPhase(host, session, channel, command, phase), "expected " + phase + ": " + status(host, session, channel));
    }

    private static void tick(BridgeFiles bus, boolean menu, boolean loading, Consumer<String> open) {
        WorldAccess.client(bus, menu, loading, false, open, () -> {}, () -> {}, () -> {});
    }

    private static void waitUntil(Checked condition, Runnable tick) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.test()) {
            check(System.nanoTime() < deadline, "timed out driving lifecycle");
            tick.run();
            Thread.sleep(10);
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private static void check(boolean predicate, String message) { if (!predicate) throw new AssertionError(message); }
    @FunctionalInterface private interface Checked { boolean test() throws Exception; }
}
