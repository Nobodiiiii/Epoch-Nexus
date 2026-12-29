package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxPlayerStore;
import com.nobodiiiii.nexus.bridge.WorldService;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * A common read model and lease boundary for the two existing on-disk formats.
 * Only the native migration and journal transactions know how terrain is moved.
 */
public sealed interface ZoneStorage {
    record Region(UUID id, ZoneBounds bounds, String target, String version, String state, long epoch) {
        public static Region column(JsonObject row) {
            return new Region(UUID.fromString(row.get("zoneId").getAsString()), ZoneBounds.registered(row),
                row.get("targetInstanceId").getAsString(), row.get("targetVersion").getAsString(),
                row.get("state").getAsString(), row.get("scopeEpoch").getAsLong());
        }
        public static Region box(BlockBoxManifest value) {
            return new Region(value.zoneId(), value.bounds(), value.targetInstanceId(), value.targetVersion(),
                value.state().name(), value.scopeEpoch());
        }
        public String scope() { return ZoneProtocol.scope(id); }
    }

    ZoneBounds.Kind kind();
    List<Region> regions() throws IOException;
    ZonePlayerHandoff player(UUID id) throws IOException;
    long epoch(String instance, String scope, String state) throws IOException;
    void bind(ZonePlayerHandoff player, String scope) throws IOException;

    record Columns(WorldService service, String host, UUID session) implements ZoneStorage {
        @Override public ZoneBounds.Kind kind() { return ZoneBounds.Kind.COLUMNS; }

        public JsonObject query(String op, JsonObject args) throws IOException {
            return service.callZone(op, args, UUID.randomUUID()).getAsJsonObject();
        }

        public JsonObject write(String op, JsonObject args, UUID id) throws IOException {
            return service.callZoneAsWriter(host, op, args, id).getAsJsonObject();
        }

        public JsonObject registration(String id) throws IOException {
            for (var value : query("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
                var row = value.getAsJsonObject();
                if (id.equals(row.get("zoneId").getAsString())) return row;
            }
            return null;
        }

        @Override public List<Region> regions() throws IOException {
            var regions = new java.util.ArrayList<Region>();
            for (var value : query("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
                var row = value.getAsJsonObject();
                if (!"ARCHIVED".equals(row.get("state").getAsString())) regions.add(Region.column(row));
            }
            return List.copyOf(regions);
        }

        @Override public ZonePlayerHandoff player(UUID id) throws IOException {
            return new ZonePlayerHandoff(service, id, host, service.requireWriter(host).epoch);
        }

        @Override public long epoch(String instance, String scope, String state) throws IOException {
            var grant = query("zoneScope", AtomicFiles.objectOf("scopeId", ZoneProtocol.requireScope(scope)));
            if (!instance.equals(grant.get("owner").getAsString()) || !state.equals(grant.get("state").getAsString()))
                throw new IOException("本机没有玩家操作所需的时区作用域");
            return grant.get("scopeEpoch").getAsLong();
        }

        @Override public void bind(ZonePlayerHandoff player, String scope) throws IOException {
            player.bindViews(session.toString(), scope);
        }
    }

    /** An archived native save remains an Anvil world. Never attach a stale column writer to it. */
    record Native(Path world, String host, UUID session, BlockBoxManifest manifest) implements ZoneStorage {
        public Native {
            if (manifest != null && !host.equals(manifest.mainInstanceId()))
                throw new IllegalArgumentException("原生时区的主端实例不匹配");
        }

        @Override public ZoneBounds.Kind kind() { return ZoneBounds.Kind.BLOCK_BOX; }
        @Override public List<Region> regions() {
            return manifest == null || manifest.state() == BlockBoxManifest.State.ARCHIVED
                ? List.of() : List.of(Region.box(manifest));
        }

        @Override public ZonePlayerHandoff player(UUID id) throws IOException {
            long epoch = epoch(host, ZoneProtocol.MAIN, "ACTIVE");
            return new ZonePlayerHandoff(new BlockBoxPlayerStore(world, manifest, id, session), id, host, epoch);
        }

        @Override public long epoch(String instance, String scope, String state) throws IOException {
            if (manifest == null || !manifest.state().name().equals(state)
                || !(ZoneProtocol.MAIN.equals(scope) && host.equals(instance)
                    || ZoneProtocol.scope(manifest.zoneId()).equals(scope) && manifest.targetInstanceId().equals(instance)))
                throw new IOException("方块盒原生写权已变化");
            return manifest.scopeEpoch();
        }

        @Override public void bind(ZonePlayerHandoff player, String scope) throws IOException {
            // Native worlds exchange views on the frame stream, without a column-journal view binding.
            if (manifest == null || !ZoneProtocol.scope(manifest.zoneId()).equals(scope) || player.authority() == null)
                throw new IOException("原生时区画面与玩家写权不匹配");
        }
    }
}
