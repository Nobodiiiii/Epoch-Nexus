package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZonePanelState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class ZoneUiRuntime {
    private ZoneUiRuntime() {}

    static String eligibility(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || server.isPublished() || client.player == null || client.level == null
            || AutoRuntime.managed() && !managesBoxAsPeer()) return "epoch_nexus.gui.singleplayer";
        return client.level.dimension().equals(Level.OVERWORLD) ? "" : "epoch_nexus.gui.overworld";
    }

    static boolean managesBoxAsPeer() {
        var projection = WorldAccess.zoneProjection();
        return AutoRuntime.managed() && projection != null && projection.bounds.isBlockBox() && ZoneLocalSession.ownsNativePlayer();
    }

    record Endpoint(ZoneCoordinator coordinator, UUID player, LoopbackHub.Lease peer) {
        static Endpoint capture(Path game, UUID player) {
            var lease = managesBoxAsPeer() ? AutoRuntime.remote() : null;
            return new Endpoint(ZoneLocalSession.main(), lease == null ? player : UUID.fromString(lease.settings().get("player").getAsString()), lease);
        }
        String session() { return coordinator == null ? peer == null ? "" : peer.session() : coordinator.id(); }
        String instance() { return System.getProperty("nexus.instanceId", ""); }
    }

    static ZonePanelState.View view(Path game, Endpoint endpoint) throws IOException {
        if (endpoint.peer() != null) {
            var data = remote(endpoint, "boxPanelView", AtomicFiles.objectOf("playerUuid", endpoint.player().toString())).getAsJsonObject();
            var box = BlockBoxManifest.read(data.getAsJsonObject("manifest"));
            var target = new ZonePanelState.Target(box.targetInstanceId(), "Forge " + box.targetVersion(), box.targetVersion(),
                "", "hidden", true, true, "");
            return new ZonePanelState.View(List.of(target), Set.of(), box.targetInstanceId(), data.get("transport").getAsString(),
                data.get("problem").getAsString(), data.get("border").getAsBoolean(), true, new ZonePanelState.Box(box.zoneId(), box.bounds(), box.state().name()));
        }
        var host = endpoint.coordinator();
        List<ZonePanelState.Target> targets = new ArrayList<>();
        if (host == null) return new ZonePanelState.View(targets, Set.of(), "", "offline", ZoneLocalSession.issue(), true, false);
        for (var item : host.hub.instances()) {
            targets.add(new ZonePanelState.Target(item.id(), item.label(), item.version(), "", item.status().name().toLowerCase(java.util.Locale.ROOT),
                item.status() == LoopbackHub.Status.MENU || item.status() == LoopbackHub.Status.HIDDEN && host.online(), false, ""));
        }
        var box = host.box();
        if (box != null) {
            var config = host.frames().config();
            String transport = !host.online() ? "connected" : config == null ? "warming" : config.backendName().toLowerCase(java.util.Locale.ROOT);
            if (targets.stream().noneMatch(t -> t.id().equals(box.targetInstanceId())))
                targets.add(new ZonePanelState.Target(box.targetInstanceId(), "Forge " + box.targetVersion(), box.targetVersion(),
                    "", "offline", false, true, ""));
            return new ZonePanelState.View(targets, Set.of(), box.targetInstanceId(), transport, host.error(),
                !"off".equals(host.borderMode()), true, new ZonePanelState.Box(box.zoneId(), box.bounds(), box.state().name()));
        }
        Set<ChunkKey> columns = new LinkedHashSet<>();
        String selected = "";
        var status = host.service().callZone("zoneStatus", new JsonObject(), UUID.randomUUID()).getAsJsonObject();
        for (var value : status.getAsJsonArray("zones")) {
            var zone = value.getAsJsonObject();
            if ("ARCHIVED".equals(zone.get("state").getAsString())) continue;
            columns.addAll(ZoneBounds.registered(zone, -64, 320).columns());
            selected = zone.get("targetInstanceId").getAsString();
        }
        var config = host.frames().config();
        String transport = !host.online() ? "connected" : config == null ? "warming" : config.backendName().toLowerCase(java.util.Locale.ROOT);
        return new ZonePanelState.View(targets, columns, selected, transport, host.error(), !"off".equals(host.borderMode()), true);
    }

    static CompletableFuture<String> submit(Endpoint endpoint, ZonePanelState.Action action) {
        var host = endpoint.coordinator();
        if (host == null && endpoint.peer() == null) return CompletableFuture.failedFuture(new IOException("Epoch Nexus relay is unavailable"));
        var args = AtomicFiles.objectOf("playerUuid", endpoint.player().toString());
        if (action.chunk() != null) {
            args.addProperty("chunkX", action.chunk().x);
            args.addProperty("chunkZ", action.chunk().z);
        }
        if (action.createsZone() || action.name().equals("reconnect"))
            args.addProperty("target", action.value());
        if (action.bounds() != null) {
            args.add("geometry", action.bounds().writeGeometry());
            args.addProperty("requestId", action.request().toString());
        }
        if (action.name().equals("border") && !action.value().isEmpty()) args.addProperty("mode", action.value());
        if (action.name().equals("cancelBox") || action.name().equals("releasePart")) args.addProperty("zoneId", action.value());
        if (endpoint.peer() != null) return CompletableFuture.supplyAsync(() -> {
            try {
                args.addProperty("action", action.name());
                args.addProperty("requestId", UUID.randomUUID().toString());
                remote(endpoint, "boxPanelAction", args);
                return NexusScreen.text("epoch_nexus.gui.pending").getString();
            } catch (IOException failed) { throw new java.util.concurrent.CompletionException(failed); }
        });
        return host.submit(action.name(), args);
    }

    private static com.google.gson.JsonElement remote(Endpoint endpoint, String operation, JsonObject args) throws IOException {
        if (endpoint.peer() != AutoRuntime.remote()) throw new IOException("时区中继已断开");
        var settings = endpoint.peer().settings();
        return WorldService.open(Path.of(settings.get("authority").getAsString()), settings.get("worldId").getAsString()).call(operation, args);
    }

    static List<String> stored(Minecraft client) {
        var host = ZoneLocalSession.main();
        if (host != null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) return host.storedItems();
        if (client.player == null) return List.of();
        var list = new ArrayList<String>();
        var player = client.player;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            var item = player.getInventory().getItem(slot);
            if (!item.is(Nexus.UNAVAILABLE_ITEM.get())) continue;
            CompoundTag saved = item.save(new CompoundTag());
            String id = saved.getCompound("tag").getString("NexusOriginalId");
            list.add((id.isBlank() ? ItemTransfer.ID : id) + " × " + item.getCount());
        }
        return list;
    }
}
