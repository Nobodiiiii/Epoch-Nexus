package com.nobodiiiii.nexus;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneStorage;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Immutable panel and tuner actions are bound to the current player lease on capture. */
class ZonePanelService {
    static boolean managesAsPeer() {
        var projection = WorldAccess.zoneProjection();
        return AutoRuntime.managed() && projection != null && ZoneLocalSession.ownsNativePlayer();
    }

    record Endpoint(ZoneCoordinator coordinator, UUID player, LoopbackHub.Lease peer, long epoch, long revision) {
        Endpoint(ZoneCoordinator coordinator, UUID player, LoopbackHub.Lease peer) { this(coordinator, player, peer, 0, 0); }
        static Endpoint capture(Path game, UUID player) {
            var lease = managesAsPeer() ? AutoRuntime.remote() : null;
            if (lease == null) return new Endpoint(ZoneLocalSession.main(), player, null);
            var session = ZoneLocalSession.state();
            var current = session == null ? null : session.current();
            return new Endpoint(null, UUID.fromString(lease.settings().get("player").getAsString()), lease,
                current == null ? -1 : current.epoch(), current == null ? -1 : current.layoutRevision());
        }
        String session() { return coordinator == null ? peer == null ? "" : peer.session() : coordinator.id(); }
        String instance() { return System.getProperty("nexus.instanceId", ""); }
    }

    static ZonePanelState.View view(Path game, Endpoint endpoint) throws IOException {
        if (endpoint.peer() != null) {
            var data = remote(endpoint, "zonePanelView", AtomicFiles.objectOf("playerUuid", endpoint.player().toString())).getAsJsonObject();
            // The host authenticated this exact player and layout. Reuse the session snapshot
            // instead of transferring the whole explored world on every panel refresh.
            var session = ZoneLocalSession.state();
            var current = session == null ? null : session.current();
            if (current == null || !current.specialOwns() || current.epoch() != endpoint.epoch()
                    || current.layoutRevision() != endpoint.revision() || endpoint.peer() != AutoRuntime.remote())
                throw new IOException("时区菜单绑定已变化");
            var bounds = current.bounds();
            String id = endpoint.peer().instance();
            var targets = new ArrayList<ZonePanelState.Target>();
            for (var element : data.getAsJsonArray("targets")) {
                var t = element.getAsJsonObject();
                targets.add(new ZonePanelState.Target(t.get("id").getAsString(),t.get("label").getAsString(),
                    t.get("version").getAsString(),t.get("loader").getAsString(),t.get("source").getAsString(),
                    t.get("ready").getAsBoolean(),t.get("current").getAsBoolean(),t.get("reason").getAsString()));
            }
            var zone = UUID.fromString(endpoint.peer().settings().get("scope").getAsString().substring(5));
            var box = bounds.isBlockBox() ? new ZonePanelState.Box(zone, bounds, data.get("phase").getAsString(), endpoint.revision()) : null;
            var options = new ZonePanelState.Options(data.get("border").getAsBoolean(),data.get("smooth").getAsBoolean(),
                data.get("autoSwitch").getAsBoolean(),data.get("waitForZones").getAsBoolean(),
                data.get("debug").getAsBoolean(),NexusLog.valueOf(data.get("logLevel").getAsString()),
                data.get("terrainMode").getAsString(),data.get("terrainReady").getAsBoolean());
            return new ZonePanelState.View(targets, box == null ? bounds.columns() : Set.of(), id,
                data.get("transport").getAsString(),data.get("problem").getAsString(),options,true,box,bounds.kind(),
                data.get("online").getAsBoolean(),data.get("playerOnPeer").getAsBoolean());
        }
        return hostView(endpoint.coordinator());
    }

    /** The peer uses its existing session geometry. The menu only sends settings and pairing metadata. */
    static JsonObject peerView(ZoneCoordinator host, String target, ZoneSessionState.State current) throws IOException {
        var view=hostView(host);
        if (!target.equals(view.boundTarget()) || current!=host.state().current() || !view.online())
            throw new IOException("时区菜单绑定已变化");
        var targets=new JsonArray();
        for (var t:view.targets()) targets.add(AtomicFiles.objectOf("id",t.id(),"label",t.label(),
            "version",t.version(),"loader",t.loader(),"source",t.source(),"ready",t.ready(),
            "current",t.current(),"reason",t.reason()));
        var options=view.options();
        return AtomicFiles.objectOf("targets",targets,
            "phase",view.box()==null ? "ACTIVE" : view.box().phase(),"transport",view.transport(),
            "problem",view.problem(),"online",view.online(),"playerOnPeer",view.playerOnPeer(),
            "border",options.border(),"smooth",options.smooth(),"autoSwitch",options.autoSwitch(),
            "terrainMode",options.terrainMode(),"terrainReady",options.terrainReady(),
            "waitForZones",options.waitForZones(),"debug",options.debug(),"logLevel",options.logLevel().name());
    }

    private static ZonePanelState.View hostView(ZoneCoordinator host) throws IOException {
        var session=host==null ? null : host.state();
        var options=new ZonePanelState.Options(host==null || !"off".equals(host.borderMode()),
            ZoneLocalSession.smoothFrames(),ZoneLocalSession.autoSwitchPlayer(),ZoneLocalSession.waitForZones(),
            session!=null && session.debugging(),session==null ? NexusLog.DEFAULT : session.logLevel(),
            host == null ? "main" : host.terrainMode(), host != null && host.terrainReady());
        List<ZonePanelState.Target> targets = new ArrayList<>();
        if (host == null) return new ZonePanelState.View(targets,Set.of(),"","offline",ZoneLocalSession.issue(),
            options,false,null,ZoneBounds.Kind.BLOCK_BOX,false,false);
        boolean online=host.online();
        for (var item : host.hub.instances()) {
            if (!GameVersion.active(item.version(), item.loader())) continue;
            targets.add(new ZonePanelState.Target(item.id(), item.label(), item.version(), item.loader(), item.status().name().toLowerCase(java.util.Locale.ROOT),
                item.status() == LoopbackHub.Status.MENU || item.status() == LoopbackHub.Status.HIDDEN && online, false, ""));
        }
        var storage = host.storage();
        var current = host.state().current();
        String transport = !online ? "connected" : current == null ? "warming"
            : host.state().presentation.transportName(host.state()).toLowerCase(java.util.Locale.ROOT);
        Set<ChunkKey> columns = new LinkedHashSet<>();
        String selected = "";
        ZonePanelState.Box box = null;
        for (var region : storage.regions()) {
            selected = region.target();
            if (storage instanceof ZoneStorage.Native nativeStore) {
                if (targets.stream().noneMatch(t -> t.id().equals(region.target())))
                    targets.add(new ZonePanelState.Target(region.target(), region.version(), region.version(),
                        "", "offline", false, true, ""));
                box = new ZonePanelState.Box(region.id(), region.bounds(), region.state(),
                    nativeStore.manifest().layoutRevision());
            } else columns.addAll(region.bounds().columns());
        }
        return new ZonePanelState.View(targets,columns,selected,transport,host.error(),options,true,box,storage.kind(),
            online,current!=null && current.specialOwns());
    }

    @FunctionalInterface interface Label {
        String text(String key, Object... args);
    }

    static CompletableFuture<String> status(Path game, Endpoint endpoint, boolean details, Label label) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                var view = view(game, endpoint);
                var lines = new ArrayList<String>();
                var box = view.box();
                if (box != null) {
                    var shape = box.bounds();
                    var parts = shape.terrain().parts();
                    int generated = shape.generated().size();
                    String header = shape.empty() ? label.text("epoch_nexus.gui.inventory_only")
                        : label.text("epoch_nexus.gui.parts", parts.size() + generated);
                    if (generated > 0) header += " · " + label.text("epoch_nexus.gui.generated_count", generated);
                    if (!shape.retained().isEmpty()) header += " · " + label.text("epoch_nexus.gui.retained_count", shape.retained().size());
                    if (shape.hasPlacements()) header += " · " + label.text("epoch_nexus.gui.single_count",
                        shape.cells().size() - shape.retained().size());
                    lines.add(header + " · " + label.text("epoch_nexus.gui.box_phase." + box.phase()) + " · " + view.boundTarget());
                    if (details && view.options().terrainReady())
                        lines.add(label.text("epoch_nexus.gui.terrain_" + view.options().terrainMode()));
                    for (var b : parts) lines.add(b.isChunkPart()
                        ? label.text("epoch_nexus.gui.coordinates", b.minChunkX, b.minChunkZ)
                        : label.text(b.takesMaterials() ? "epoch_nexus.tuner.materials"
                            : b.isWorkArea() ? "epoch_nexus.tuner.work" : "epoch_nexus.tuner.area",
                            b.minX,b.minY,b.minZ,b.maxX-1,b.maxY-1,b.maxZ-1));
                } else {
                    var columns = view.columns().stream().map(chunk -> "(" + chunk.x + ", " + chunk.z + ")")
                        .sorted().toList();
                    String name = view.targets().stream().filter(t -> t.id().equals(view.boundTarget()))
                        .map(ZonePanelState.Target::label).findFirst().orElse(view.boundTarget());
                    lines.add(columns.isEmpty() ? label.text("epoch_nexus.gui.no_zones") : name + " · " + String.join(", ", columns));
                }
                if (details) {
                    lines.add(label.text("epoch_nexus.gui.transport." + view.transport()));
                    if (!view.problem().isBlank()) lines.add(view.problem());
                }
                return String.join("\n", lines);
            } catch (IOException failed) { throw new java.util.concurrent.CompletionException(failed); }
        });
    }

    static CompletableFuture<String> submit(Endpoint endpoint, ZonePanelState.Action action) {
        if (action.createsZone() && !ZonePanelState.creationEnabled(action.bounds())
                || action.name().equals("reconnect") && !Features.RECONNECT
                || action.name().equals("autoSwitch") && !Features.HANDOFF_AUTO)
            return CompletableFuture.failedFuture(new IOException(ZoneLocalSession.platform().translate("epoch_nexus.gui.disabled")));
        var host = endpoint.coordinator();
        if ((action.name().equals("frameSync") || action.name().equals("autoSwitch") || action.name().equals("waitForZones"))
                && host == null && endpoint.peer() == null && !AutoRuntime.managed()) {
            try {
                if (action.name().equals("frameSync")) ZoneLocalSession.smoothFrames(null, action.value().equals("smooth"));
                else if (action.name().equals("waitForZones")) ZoneLocalSession.waitForZones(null, action.value().equals("on"));
                else ZoneLocalSession.autoSwitchPlayer(null, action.value().equals("on"));
                return CompletableFuture.completedFuture("");
            } catch (IllegalStateException changed) { return CompletableFuture.failedFuture(changed); }
        }
        if (host == null && endpoint.peer() == null) return CompletableFuture.failedFuture(new IOException("Epoch Nexus relay is unavailable"));
        var args = AtomicFiles.objectOf("playerUuid", endpoint.player().toString());
        if (action.name().equals("mapping")) args.addProperty("mapping",action.value());
        if (action.chunk() != null) {
            args.addProperty("chunkX", action.chunk().x);
            args.addProperty("chunkZ", action.chunk().z);
        }
        if (endpoint.peer() != null && action.createsZone()) {
            if (!endpoint.peer().instance().equals(action.value()) && !ZoneLocalSession.platform().version().equals(action.value()))
                return CompletableFuture.failedFuture(new IOException("当前会话只能扩展已绑定实例的区域"));
        } else if (action.createsZone() || action.name().equals("reconnect"))
            args.addProperty("target", action.value());
        if (action.bounds() != null) {
            args.add("geometry", action.bounds().writeGeometry());
            args.addProperty("requestId", action.request().toString());
        }
        if (action.name().equals("border") && !action.value().isEmpty()) args.addProperty("mode", action.value());
        if (action.name().equals("frameSync")) args.addProperty("smooth", action.value().equals("smooth"));
        if (action.name().equals("logLevel") || action.name().equals("terrainMode"))
            args.addProperty(action.name(),action.value());
        if (action.basis() != null) {
            args.addProperty("zoneId",action.basis().id().toString());
            if (action.name().equals("unlockBox")) args.addProperty("confirmedRevision",action.basis().revision());
        }
        if (action.name().equals("autoSwitch") || action.name().equals("debug") || action.name().equals("waitForZones"))
            args.addProperty(action.name(), action.value().equals("on"));
        if (action.name().equals("cancelBox") || action.name().equals("releasePart")) args.addProperty("zoneId", action.value());
        if (endpoint.peer() != null) return CompletableFuture.supplyAsync(() -> {
            try {
                args.addProperty("action", action.name());
                if (!args.has("requestId")) args.addProperty("requestId", UUID.randomUUID().toString());
                var result = remote(endpoint, "zonePanelAction", args);
                if (result.isJsonPrimitive() && result.getAsJsonPrimitive().isString()) return result.getAsString();
                return ZoneLocalSession.platform().translate("epoch_nexus.gui.pending");
            } catch (IOException failed) { throw new java.util.concurrent.CompletionException(failed); }
        });
        return host.submit(action.name(), args);
    }

    private static com.google.gson.JsonElement remote(Endpoint endpoint, String operation, JsonObject args) throws IOException {
        if (endpoint.peer() != AutoRuntime.remote()) throw new IOException("时区中继已断开");
        args.addProperty("playerEpoch", endpoint.epoch());
        args.addProperty("borderRevision", endpoint.revision());
        var settings = endpoint.peer().settings();
        return WorldService.open(Path.of(settings.get("authority").getAsString()), settings.get("worldId").getAsString()).call(operation, args);
    }

}
