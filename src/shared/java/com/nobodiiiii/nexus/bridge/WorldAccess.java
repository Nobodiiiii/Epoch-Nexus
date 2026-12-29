package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.ZoneProjectionSave;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Native main save and managed special-region projection lifecycle. */
public final class WorldAccess {
    private enum Role { MAIN, STANDBY, ZONE_OPENING, ZONE_READY, ZONE_ACTIVE, CLOSING }
    private static volatile Role role = Role.MAIN;
    private static final long OPEN_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(115);
    private static volatile boolean nativeDraining;
    private static boolean announced, closeRequested;
    private static volatile boolean localExit, leaseLost;
    private static volatile Thread nativeThread;
    private static volatile String failure = "";
    private static String mountId = "", parkId = "";
    private static long openDeadline, closedAt;
    private static volatile ZoneMountSpec projection;
    private static AutoCloseable openingStorage;
    private static volatile Boolean playerOwner;
    private enum Boundary { OPEN, SAVING, BLOCKED }
    private static volatile Boundary boundary = Boundary.OPEN;

    private WorldAccess() {}

    public static void nativeStarted() {
        if (projection != null) nativeThread = Thread.currentThread();
    }
    public static boolean closing() { return role == Role.CLOSING; }
    public static boolean draining() { return projection != null && (closing() || nativeDraining); }
    public static String peerLifecycle() { return role.name(); }
    static String failureDetail() { return failure; }
    public static boolean idle() { return role == Role.STANDBY; }
    public static boolean mayPublish() { return (role == Role.MAIN || role == Role.ZONE_ACTIVE); }
    public static boolean zoneOpening() { return role == Role.ZONE_OPENING; }
    /** Vanilla can block the client tick inside loadLevel until the server leaves prepareLevels. */
    public static boolean abortSpawnWait(BridgeFiles bus) {
        var current = projection;
        if (current == null) return false;
        if (zoneOpening()) {
            if (bus.parkPending(current.scope)) return true;
            checkOpeningTimeout(bus);
        }
        return draining();
    }

    /** Also called by the relay heartbeat, independent of the loading screen and chunk event loop. */
    public static void checkOpeningTimeout(BridgeFiles bus) {
        if (!zoneOpening() || System.nanoTime() < openDeadline) return;
        Thread server;
        synchronized (WorldAccess.class) {
            if (!zoneOpening() || System.nanoTime() < openDeadline) return;
            server = nativeThread;
            fail("后台实例加载时区超时，正在关闭本次挂载");
        }
        if (server != null) {
            var trace = java.util.Arrays.stream(server.getStackTrace()).limit(48).map(StackTraceElement::toString).toList();
            bus.diagnostics.put("zoneOpeningTimeoutStack", trace);
            NexusLog.ERROR.log("后台实例加载时区超时，服务端线程\n" + String.join("\n", trace));
        }
        bus.heartbeat();
    }
    public static ZoneMountSpec zoneProjection() { return projection; }
    public static boolean zoneObserver() {
        Boolean owner = playerOwner;
        return owner == null ? projection != null : !owner;
    }
    public static boolean zonePlayerAttached() { return playerOwner != null; }
    public static void zonePlayerOwner(boolean owner) { playerOwner = owner; }
    public static void clearZonePlayerOwner() { playerOwner = null; }
    public static boolean zoneBoundaryBlocked() { return boundary != Boundary.OPEN; }
    public static boolean zoneRenderBlocked() { return boundary == Boundary.BLOCKED; }
    public static void zoneBoundaryBlocked(boolean blocked) { zoneBoundaryBlocked(blocked, false); }

    // Publish the cause atomically. Only a live save fence permits read-only presentation.
    public static void zoneBoundaryBlocked(boolean blocked, boolean saving) {
        boundary = blocked ? Boundary.BLOCKED : saving ? Boundary.SAVING : Boundary.OPEN;
    }

    public static void requireNative() {
        if (idle() || closing()) throw new IllegalStateException("No active Epoch Nexus zone projection");
    }

    public static synchronized void zoneReady(BridgeFiles bus) {
        if (!zoneOpening() || nativeDraining) return;
        role = Role.ZONE_READY;
        bus.status(mountId, "ZONE_READY", "Native zone observer is ready");
    }

    public static synchronized void activateZone() {
        if (projection == null || (role != Role.ZONE_READY && role != Role.ZONE_ACTIVE))
            throw new IllegalStateException("Native zone observer is unavailable");
        role = Role.ZONE_ACTIVE;
    }

    public static void nativeStopping() {
        if (projection != null) {
            if (role == Role.ZONE_ACTIVE) localExit = true;
            nativeDraining = true;
        }
    }

    public static synchronized void nativeStopped() {
        playerOwner = null;
        boundary = Boundary.OPEN;
        if (projection != null && !closing()) {
            if (localExit) role = Role.CLOSING;
            else fail("原生时区服务端已停止");
        }
    }

    public static synchronized void fail(String detail) {
        if (projection == null || closing()) return;
        failure = detail;
        role = Role.CLOSING;
    }

    public static boolean discardProjectionRead(Throwable cause) {
        if (projection == null) return false;
        for (Throwable current = cause; current != null; current = current.getCause()) {
            if (current instanceof WorldService.Unavailable) {
                fail(current.toString());
                return true;
            }
        }
        return draining();
    }

    public static synchronized boolean trackOpeningStorage(String name, AutoCloseable storage) {
        if (projection == null || !zoneOpening() || !name.equals(System.getProperty("nexus.world"))) return false;
        openingStorage = storage;
        return true;
    }

    public static synchronized boolean claimOpeningStorage(AutoCloseable storage) {
        if (!zoneOpening() || openingStorage != storage) return false;
        openingStorage = null; // MinecraftServer owns it from this point.
        return true;
    }

    public static void standby() {
        closedAt = 0;
        localExit = leaseLost = false;
        role = Role.STANDBY;
        announced = false;
    }

    public static boolean localExit() { return localExit; }

    /** Initial standby may be long. Only a completed mount waits for the host to revoke its lease. */
    public static boolean awaitingReleaseExpired() {
        return idle() && closedAt != 0 && System.nanoTime() - closedAt >= TimeUnit.SECONDS.toNanos(5);
    }

    public static synchronized void relayLost() {
        leaseLost = true;
        fail("时区中继租约已失效");
    }

    public static void relayEnded() {
        role = Role.MAIN;
        localExit = leaseLost = false;
        closedAt = 0;
    }

    public static void client(BridgeFiles bus, boolean menu, boolean loading, boolean hasWorld,
                              Consumer<String> open, Runnable close, Runnable shutdown, Runnable prepareClient) {
        if (!AutoRuntime.managed() || role == Role.MAIN) return;
        boolean serverAlive = nativeThread != null && nativeThread.isAlive();
        checkOpeningTimeout(bus);
        if (zoneOpening() && !hasWorld && !serverAlive && !loading) {
            fail("原生时区加载未完成，世界已退出加载流程");
        } else if ((role == Role.ZONE_READY || role == Role.ZONE_ACTIVE) && !hasWorld && !serverAlive) {
            if (role == Role.ZONE_ACTIVE) localExit = true;
            fail("原生时区世界已离开");
        }
        if (closing() && !closeRequested && (hasWorld || serverAlive || !menu)) {
            closeRequested = true;
            try {
                close.run();
            } catch (RuntimeException closeFailure) {
                closeRequested = false;
                bus.diagnostics.put("zoneCloseError", closeFailure.toString());
            }
            // Recheck the native thread and level on the next render tick after clearLevel.
            return;
        }
        if (closing()) {
            if (!hasWorld && !serverAlive) finishClose(bus);
            return;
        }
        if (leaseLost || localExit) return;
        if (idle() && menu && bus.windowHandle != 0 && !announced && !bus.managedWorldEnded()) {
            prepareClient.run();
            announced = true;
            Path view = Path.of(System.getProperty("nexus.controlDir", ".")).resolve("standby-view.json");
            WarmTerrain.load(view, System.getProperty("nexus.worldId", ""), bus);
            bus.diagnostics.put("streamingProtocol", StreamingMode.PROTOCOL);
            bus.diagnostics.put("streamingWorldId", System.getProperty("nexus.worldId", ""));
            bus.status("", "STANDBY", "Native client resources are ready");
        }
        BridgeFiles.Command command = bus.pollLifecycle(idle() || !hasWorld);
        if (command == null) return;
        try {
            switch (command.action) {
                case "shutdown" -> shutdown.run();
                case "zonepark" -> park(bus, command);
                case "zoneopen" -> open(bus, menu, hasWorld, serverAlive, command, open);
                default -> throw new IOException("Unsupported Epoch Nexus lifecycle operation");
            }
        } catch (Exception rejected) {
            if ("zoneopen".equals(command.action)) {
                bus.diagnostics.put("zoneProjectionError", rejected.toString());
                if (projection != null && command.id.equals(mountId)) fail(rejected.toString());
            }
            bus.status(command.id, "ERROR", rejected.toString());
        }
    }

    private static synchronized void finishClose(BridgeFiles bus) {
        try {
            if (openingStorage != null) openingStorage.close();
        } catch (Exception error) {
            bus.diagnostics.put("zoneCloseError", error.toString());
        } finally {
            openingStorage = null;
            try { WorldSession.releaseReservation(); }
            catch (IOException error) { bus.diagnostics.put("zoneCloseError", error.toString()); }
        }
        System.setProperty("nexus.saveMounted", "false");
        System.clearProperty("nexus.world");
        projection = null;
        nativeThread = null;
        nativeDraining = false;
        playerOwner = null;
        boundary = Boundary.OPEN;
        closeRequested = false;
        announced = true;
        closedAt = System.nanoTime();
        role = Role.STANDBY;
        bus.clientReady = false;
        String detail = failure, opened = mountId, parked = parkId;
        mountId = parkId = failure = "";
        if (!detail.isEmpty()) {
            bus.diagnostics.put("zoneProjectionError", detail);
            // A retry clears the active failure. Keep the original reason in the game log.
            NexusLog.ERROR.log("原生客端退出世界 mount="+opened+" localExit="+localExit+" "+detail);
            bus.status(opened, "ERROR", detail);
        } else if (localExit) {
            // Publish before restore withdraws the lease, even if the last heartbeat never ran.
            bus.status("", "WORLD_LEFT", "Native zone world closed locally");
        }
        if (!parked.isEmpty()) bus.status(parked, "PARKED", "Native zone projection closed");
    }

    private static void park(BridgeFiles bus, BridgeFiles.Command command) throws IOException {
        if (idle()) {
            bus.status(command.id, "PARKED", "No open zone projection");
            return;
        }
        if (projection == null || !projection.scope.equals(command.zoneScope))
            throw new IOException("Mismatched Epoch Nexus projection");
        if (role == Role.ZONE_ACTIVE) {
            if (projection.bounds.isBlockBox()) {
                var saved = com.nobodiiiii.nexus.box.BlockBoxManifest.load(projection.save.getParent().getParent().getParent().getParent(),
                    UUID.fromString(command.zoneScope.substring(5)));
                if (saved.state() != com.nobodiiiii.nexus.box.BlockBoxManifest.State.DEGRADED && saved.state() != com.nobodiiiii.nexus.box.BlockBoxManifest.State.ARCHIVED)
                    throw new IOException("须先撤销方块盒写权再关闭客端");
            } else {
                var args = new JsonObject();
                args.addProperty("scopeId", command.zoneScope);
                var service = WorldService.open(Path.of(System.getProperty("nexus.ipcAuthority")), projection.worldId);
                String scope = service.callZone("zoneScope", args, UUID.randomUUID()).getAsJsonObject().get("state").getAsString();
                if (!scope.equals("DEGRADED") && !scope.equals("ARCHIVED"))
                    throw new IOException("Revoke the special-region writer before parking");
            }
        }
        parkId = command.id;
        role = Role.CLOSING;
    }

    private static void open(BridgeFiles bus, boolean menu, boolean hasWorld, boolean serverAlive,
                             BridgeFiles.Command command, Consumer<String> open) throws IOException {
        if (!idle() || hasWorld || serverAlive || (!menu && !announced))
            throw new IOException("Epoch Nexus target client is not at standby");
        String name = command.path;
        if (name == null || !name.matches("Epoch Nexus Zone [0-9a-f-]{36}")) throw new IOException("Invalid projection name");
        var grant = AutoRuntime.remote();
        if (grant == null || command.zoneScope == null || !command.zoneScope.equals(grant.settings().get("scope").getAsString())
                || !name.equals("Epoch Nexus Zone " + command.zoneScope.substring(5)))
            throw new IOException("时区打开指令与当前中继租约不匹配");
        String world = System.getProperty("nexus.worldId", "");
        String version = System.getProperty("nexus.adapterVersion", "");
        Path authority = Path.of(System.getProperty("nexus.ipcAuthority")).toAbsolutePath().normalize();
        if (grant.settings().has("boxNative")) {
            var local = com.nobodiiiii.nexus.runtime.ZoneAccess.mainBinding(grant.settings().get("boxNative").getAsString(), world, authority.toString());
            if (com.nobodiiiii.nexus.box.LiveMount.find(Path.of(local.sourceWorld),
                    java.util.UUID.fromString(command.zoneScope.substring(5)))==null)
                throw new IOException("客端尚未确认原生挂载的内存修订");
            var spec = ZoneMountSpec.box(local, command.zoneScope, command.scopeEpoch, System.getProperty("nexus.instanceId", ""), version);
            startOpening(bus, command, spec, spec.save.toString(), open);
            return;
        }
        var service = WorldService.open(authority, world);
        var definition = service.call("projectionDefinition", new JsonObject()).getAsJsonObject();
        var local = com.nobodiiiii.nexus.runtime.ZoneAccess.mainBinding(grant.settings().get("columnNative").getAsString(),
            world, authority.toString());
        Path save = ZoneProjectionSave.prepare(Path.of(local.sourceWorld), version, grant.settings(), definition);
        ZoneMountSpec spec = ZoneMountSpec.verify(save, local, command.zoneScope, command.scopeEpoch,
            System.getProperty("nexus.instanceId", ""), version);
        WorldSession.reserveZone(authority, spec);
        startOpening(bus, command, spec, spec.save.toString(), open);
    }

    private static void startOpening(BridgeFiles bus, BridgeFiles.Command command, ZoneMountSpec spec, String name,
                                     Consumer<String> open) {
        System.setProperty("nexus.world", name);
        System.setProperty("nexus.saveMounted", "true");
        closedAt = 0;
        projection = spec;
        failure = "";
        nativeThread = null;
        closeRequested = false;
        nativeDraining = false;
        mountId = command.id;
        bus.diagnostics.remove("zoneOpeningTimeoutStack");
        openDeadline = System.nanoTime() + OPEN_TIMEOUT_NS;
        role = Role.ZONE_OPENING;
        announced = false;
        bus.clientReady = false;
        if (leaseLost) {
            relayLost();
            return;
        }
        bus.status(command.id, "ZONE_OPENING", "Loading native zone projection");
        open.accept(name);
    }

}
