package com.nobodiiiii.nexus;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkSnapshot;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.LoopbackHub;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/** Drives the production coordinator with journal storage and two simulated native command endpoints. */
public final class ZoneTakeoverRecoveryTest {
    public static void main(String[] args) throws Exception {
        ZoneLocalSession.install(ModernSessionPlatform.INSTANCE);
        Path root = Files.createTempDirectory(Path.of("."), "nexus-takeover-recovery-").toRealPath();
        try { retry(root); }
        finally {
            com.nobodiiiii.nexus.bridge.TestFiles.deleteTree(root);
        }
    }

    private static void retry(Path world) throws Exception {
        System.setProperty("nexus.minecraftRoot", Files.createDirectory(world.resolve("fixture-profile")).toString());
        String guestVersion = Nexus.VERSION.equals("1.18.2") ? "1.20.1" : "1.18.2";
        var binding = WorldBinding.open(world, Nexus.VERSION, "host");
        Path authority = Files.createDirectories(Path.of(binding.authority));
        System.setProperty("nexus.ipcAuthority", authority.toString());
        System.setProperty("nexus.worldId", binding.worldId);
        try (var port = new ServerSocket(0)) { System.setProperty("nexus.hubPort", Integer.toString(port.getLocalPort())); }
        var service = WorldService.open(authority, binding.worldId);
        var fixture = Executors.newFixedThreadPool(2);
        UUID player = UUID.randomUUID();
        String zone = UUID.randomUUID().toString();
        var starts = new AtomicInteger();
        var liveLease = new AtomicReference<LoopbackHub.Lease>();
        try {
            service.call("transfer", objectOf("owner", "host", "expected", 0));
            var chunks = new ChunkStore(authority, binding.worldId, "minecraft:overworld", 0, 1);
            var chunk = new Gson().fromJson("""
                {"dimension":"minecraft:overworld","chunkX":0,"chunkZ":0,"sizeY":16,"y0":0,
                 "version":"1.18.2","sourceInstance":"host","palette":["minecraft:stone"],"runs":[0,4096],
                 "biomes":{"palette":["minecraft:plains"],"runs":[0,1024]}}
                """, ChunkSnapshot.class);
            long revision = chunks.commit(chunks.lease(), List.of(new ChunkStore.Write(0, chunk)));
            var args = objectOf("zoneId", zone, "targetInstanceId", "guest", "targetVersion", guestVersion,
                "profileFingerprint", "guest/" + guestVersion, "chunkX", 0, "chunkZ", 0);
            service.callZoneAsWriter("host", "zoneCreate", args, UUID.randomUUID());
            args.addProperty("expectedRevision", revision);
            args.addProperty("scopeEpoch", 1);
            service.callZoneAsWriter("host", "zoneActivate", args, UUID.randomUUID());
            args.addProperty("scopeEpoch", 2);
            service.callZoneAsWriter("host", "zoneArmActivation", args, UUID.randomUUID());
            service.callZoneAsWriter("host", "zoneDegrade", args, UUID.randomUUID());

            try (var host = new ZoneCoordinator(world, "host", "fixture", player)) {
                check(host.storage().regions().size() == 1 && !host.storage().regions().get(0).bounds().isBlockBox(),
                    "A disconnected column journal remains available for release");
                var main = fixture.submit(() -> serveMain(host, service, player));
                var guest = fixture.submit(() -> serveGuest(guestVersion, liveLease, starts));
                await(() -> host.hub.instances().stream().anyMatch(item -> item.id().equals("guest")));
                var choose = objectOf("target", "guest");
                reject(host, choose, "fixture cannot open");
                expectZone(service, 3, "DEGRADED");
                check(!host.online() && host.state().current() == null, "failed open released the lease and session state");
                reject(host, choose, "fixture cannot start");
                expectZone(service, 5, "DEGRADED");
                check(!host.online() && !host.nativePeerReady(), "failed post-commit start was rolled back");
                host.submit("reconnect", choose).get(15, TimeUnit.SECONDS);
                expectZone(service, 6, "ACTIVE");
                await(host::nativePeerReady);
                Thread.sleep(2800);
                check(host.online() && host.nativePeerReady(), "stale peer tick cannot revoke a live relay");
                var lease = liveLease.get();
                LoopbackHub.call(lease, "postStatus", objectOf("status", objectOf("phase", "STOPPED", "zoneLifecycle", "CLOSING")), id());
                await(() -> !host.online());
                expectZone(service, 7, "DEGRADED");
                var oldMotion = objectOf("session", host.id(), "instance", "host", "peerChannel", lease.settings().get("peerChannel"));
                await(() -> {
                    try {
                        service.callZone("zoneMotionAfter", oldMotion, UUID.randomUUID());
                        return false;
                    } catch (WorldService.Unavailable retired) {
                        return true;
                    } catch (IOException failed) {
                        throw new CompletionException(failed);
                    }
                });
                var grant = service.callZone("zonePlayerStatus", objectOf("playerUuid", player.toString()), UUID.randomUUID()).getAsJsonObject();
                check("main".equals(grant.get("ownerScope").getAsString()) && "READY".equals(grant.get("phase").getAsString()),
                    "recovery leaves one ready player authority");
                check(starts.get() == 3 && !main.isDone() && !guest.isDone(), "three retries used fresh command channels");
            }
        } finally {
            fixture.shutdownNow();
            check(fixture.awaitTermination(5, TimeUnit.SECONDS), "offline endpoints stopped");
            WorldService.release(authority);
        }
        System.out.println("PASS 协调器打开失败、提交后启动失败、连续重试、暂停心跳和服务端退出回滚");
    }

    private static void serveMain(ZoneCoordinator host, WorldService service, UUID player) {
        var channel = objectOf("session", host.id(), "instance", "host");
        long sequence = 0;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                channel.addProperty("after", sequence);
                var entry = service.call("nextCommand", channel).getAsJsonObject();
                long next = entry.get("seq").getAsLong();
                if (sequence == next) continue;
                sequence = next;
                var command = entry.getAsJsonObject("command");
                var status = objectOf("commandId", command.get("id"), "detail", "");
                String phase = switch (command.get("action").getAsString()) {
                    case "zoneBorderState" -> "ZONE_BORDER_UPDATED";
                    case "zonePauseSource" -> "ZONE_SOURCE_PAUSED";
                    case "zoneResumeSource" -> "ZONE_SOURCE_RESUMED";
                    case "zonePlayerIdentity", "zonePlayerSnapshot", "zonePlayerRestore" -> "ZONE_PLAYER_ACK";
                    default -> throw new AssertionError(command);
                };
                status.addProperty("phase", phase);
                var safe = objectOf("dimension", "minecraft:overworld", "x", 17, "y", 64, "z", 8);
                status.add("zoneResponse", objectOf("playerUuid", player.toString(), "zoneSafeMainPosition", safe));
                channel.add("status", status);
                service.call("postStatus", channel);
                channel.remove("status");
            }
        } catch (IOException stopped) {
            if (!Thread.currentThread().isInterrupted()) throw new CompletionException(stopped);
        }
    }

    private static void serveGuest(String version, AtomicReference<LoopbackHub.Lease> liveLease, AtomicInteger starts) {
        var endpoint = new LoopbackHub.Instance("guest", version, "fixture", LoopbackHub.Status.MENU);
        byte[] proof = LoopbackHub.secret();
        while (!Thread.currentThread().isInterrupted()) {
            try {
                var lease = LoopbackHub.discover(endpoint, proof);
                if (lease != null) {
                    long sequence = 0;
                    while (!Thread.currentThread().isInterrupted()) {
                        var entry = LoopbackHub.call(lease, "nextCommand", objectOf("after", sequence), id()).getAsJsonObject();
                        long next = entry.get("seq").getAsLong();
                        if (sequence == next) continue;
                        sequence = next;
                        var command = entry.getAsJsonObject("command");
                        String phase = switch (command.get("action").getAsString()) {
                            case "zoneopen" -> starts.incrementAndGet() == 1 ? "ERROR" : "ZONE_READY";
                            case "zoneStageTarget" -> "ZONE_TARGET_STAGED";
                            case "zoneStartTarget" -> starts.get() == 2 ? "ERROR" : "ZONE_TARGET_ACTIVE";
                            case "zonepark" -> "PARKED";
                            default -> throw new AssertionError(command);
                        };
                        String detail = starts.get() == 1 ? "fixture cannot open" : "fixture cannot start";
                        String nativeLifecycle = phase.equals("ZONE_TARGET_ACTIVE") ? "ZONE_ACTIVE" : "ZONE_READY";
                        if (phase.equals("ZONE_TARGET_ACTIVE")) liveLease.set(lease);
                        var status = objectOf("commandId", command.get("id"), "phase", phase, "detail", detail,
                            "zoneLifecycle", nativeLifecycle, "diagnostics", objectOf("zoneServerTickAt", 1));
                        LoopbackHub.call(lease, "postStatus", objectOf("status", status), id());
                    }
                }
            } catch (IOException disconnected) {
                // Explicit revocation ends the previous command stream.
            }
            try { Thread.sleep(20); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }
    }

    private static void reject(ZoneCoordinator host, JsonObject choose, String detail) throws Exception {
        try {
            host.submit("reconnect", choose).get(15, TimeUnit.SECONDS);
            throw new AssertionError("failure was reported as a successful takeover");
        } catch (java.util.concurrent.ExecutionException failure) {
            check(failure.getCause().getMessage().contains(detail), failure.toString());
        }
    }

    private static void expectZone(WorldService service, long epoch, String phase) throws IOException {
        var catalog = service.callZone("zoneStatus", new JsonObject(), UUID.randomUUID()).getAsJsonObject();
        var zone = catalog.getAsJsonArray("zones").get(0).getAsJsonObject();
        check(zone.get("scopeEpoch").getAsLong() == epoch && zone.get("state").getAsString().equals(phase), zone.toString());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() < deadline, "Timed out awaiting coordinator state");
            Thread.sleep(20);
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private static void check(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
