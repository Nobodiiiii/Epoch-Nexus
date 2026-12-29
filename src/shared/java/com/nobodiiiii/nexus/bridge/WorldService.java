package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.WorldAuthority;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.io.EOFException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.*;

public final class WorldService {
    private static final Map<Path, WorldService> SERVICES = new HashMap<>();
    private static WorldService remoteService;
    private final Path root;
    private final String world;
    private final LoopbackHub.Lease route;
    private final LoopbackHub.TerrainReader terrain;
    private WorldAuthority authority;
    private int calls, legacyCalls;
    private boolean zoneReads, sealed;

    private WorldService(Path root, String world, LoopbackHub.Lease route) {
        this.root = root;
        this.world = world;
        this.route = route;
        this.terrain = route == null ? null : new LoopbackHub.TerrainReader(route);
    }

    // Windows launchers can supply an 8.3 path for an instance opened through its long path.
    // A single native world must have a single journal, including during first mount and reopen.
    private static Path localKey(Path root) {
        Path key = root.toAbsolutePath().normalize();
        if (SERVICES.containsKey(key)) return key;
        try { return key.toRealPath(); }
        catch (IOException missing) { return key; }
    }

    public static synchronized WorldService open(Path root, String world) {
        Path key = root.toAbsolutePath().normalize();
        var route = AutoRuntime.remote(key, world);
        if (route != null) {
            // Remote callers keep the service they opened. Never retarget their outstanding work.
            if (remoteService != null && remoteService.route != route) remoteService.retireRemote();
            if (remoteService == null || remoteService.route != route) remoteService = new WorldService(key, world, route);
            return remoteService;
        }
        WorldService service = SERVICES.computeIfAbsent(localKey(key), local -> new WorldService(local, world, null));
        if (!service.world.equals(world)) throw new IllegalArgumentException("Mismatched world identity");
        return service;
    }

    public static synchronized void releaseRemote(LoopbackHub.Lease lease) {
        if (remoteService != null && remoteService.route == lease) {
            remoteService.retireRemote();
            remoteService = null;
        }
    }

    public static synchronized void closeRemoteTerrain(LoopbackHub.Lease lease) {
        if (remoteService != null && remoteService.route == lease) remoteService.terrain.close();
    }

    private synchronized void retireRemote() {
        sealed = true;
        terrain.close();
        notifyAll();
    }

    public static void release(Path root) {
        WorldService service;
        synchronized (WorldService.class) { service = SERVICES.remove(localKey(root)); }
        if (service == null) return;
        synchronized (service) {
            service.sealed = true;
            boolean interrupted = false;
            while (service.calls != 0) try { service.wait(); }
            catch (InterruptedException stop) { interrupted = true; }
            if (service.authority != null) service.authority.close();
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public JsonElement call(String operation, JsonObject arguments) throws IOException {
        return call(operation, arguments, UUID.randomUUID().toString());
    }

    public JsonElement callZone(String operation, JsonObject arguments, UUID requestId) throws IOException {
        JsonObject request = arguments.deepCopy();
        request.addProperty("zoneProtocol", ZoneProtocol.VERSION);
        return call(operation, request, requestId.toString());
    }

    JsonObject zoneCatalogForMount() throws IOException {
        return callZone("zoneStatus", new JsonObject(), UUID.randomUUID()).getAsJsonObject();
    }

    public ChunkStore.Lease requireWriter(String instance) throws IOException {
        var grant = new ChunkStore.Lease(callZone("state", new JsonObject(), UUID.randomUUID()).getAsJsonObject());
        if (grant.owner.isEmpty() || !grant.owner.equals(instance)) throw new Conflict("当前实例已失去主区写权");
        return grant;
    }

    public JsonElement callZoneAsWriter(String instance, String operation, JsonObject arguments, UUID requestId) throws IOException {
        JsonObject request = arguments.deepCopy();
        for (var field : requireWriter(instance).args().entrySet()) request.add(field.getKey(), field.getValue());
        return callZone(operation, request, requestId);
    }

    public synchronized void enableZoneReads() throws IOException {
        if (sealed) throw new IOException("World authority was released");
        zoneReads = true;
        while (legacyCalls != 0 && !sealed) try { wait(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while draining legacy access", interrupted);
        }
        if (sealed) throw new IOException("World authority was released");
    }

    public JsonElement call(String operation, JsonObject arguments, String requestId) throws IOException {
        boolean legacy = false;
        LoopbackHub.Lease remote;
        WorldAuthority local;
        synchronized (this) {
            if (sealed) throw new Unavailable("World authority was released");
            remote = route;
            if (remote != AutoRuntime.remote() && (remote != null || AutoRuntime.managed()))
                throw new Unavailable("Epoch Nexus relay is disconnected");
            if (remote == null && authority == null) authority = new WorldAuthority(root, world);
            local = authority;
            if (!WorldAuthority.control(operation) && !arguments.has("zoneProtocol")) {
                if (zoneReads || remote != null) {
                    arguments = arguments.deepCopy();
                    arguments.addProperty("zoneProtocol", ZoneProtocol.VERSION);
                } else {
                    legacy = true;
                    legacyCalls++;
                }
            }
            calls++;
        }
        try {
            if (remote == null) return local.call(operation, arguments, requestId);
            return LoopbackHub.TerrainReader.supports(operation) ? terrain.call(operation, arguments, requestId)
                : LoopbackHub.call(remote, operation, arguments, requestId);
        } catch (EOFException | SocketException | SocketTimeoutException disconnected) {
            if (remote == null) throw disconnected;
            throw new Unavailable("Epoch Nexus relay transport failed", disconnected);
        } finally {
            synchronized (this) {
                calls--;
                if (legacy) legacyCalls--;
                notifyAll();
            }
        }
    }

    public JsonObject state() throws IOException { return call("state", new JsonObject()).getAsJsonObject(); }
    public static final class Unavailable extends IOException {
        public Unavailable(String message) { super(message); }
        public Unavailable(String message, Throwable cause) { super(message + ": " + cause, cause); }
    }
    public static final class Conflict extends IOException { public Conflict(String message) { super(message); } }
    public static final class Rejected extends IOException { public Rejected(String message) { super(message); } }
}
