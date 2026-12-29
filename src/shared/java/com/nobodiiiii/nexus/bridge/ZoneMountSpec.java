package com.nobodiiiii.nexus.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneProjectionSave;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Admission for a dedicated native projection already reserved in the shared scope catalog. */
public final class ZoneMountSpec {
    public final Path save;
    private final WorldBinding binding;
    public final String scope, worldId, dimension, instance;
    public final long scopeEpoch;
    public final int chunkX, chunkZ;
    public final ZoneBounds bounds;

    private ZoneMountSpec(Path save, String scope, WorldBinding binding, String instance,
                          long epoch, String dimension, int x, int z, ZoneBounds bounds) {
        this.save = save;
        this.binding = binding;
        this.scope = scope;
        worldId = binding.worldId;
        this.instance = instance;
        scopeEpoch = epoch;
        this.dimension = dimension;
        chunkX = x;
        chunkZ = z;
        this.bounds = bounds;
    }

    /** Only the leased native peer may replace the empty projection generator. */
    public boolean nativeTerrain(String version) {
        var lease=AutoRuntime.remote();
        if (lease==null) return false;
        var settings=lease.settings();
        return settings.has("boxNative") && settings.has("boxVersion") && settings.has("hostVersion")
            && GameVersion.terrainPair(settings.get("hostVersion").getAsString(),version)
            && version.equals(settings.get("boxVersion").getAsString())
            && scope.equals(settings.get("scope").getAsString())
            && worldId.equals(settings.get("worldId").getAsString());
    }

    public WorldBinding bindingFor(Path world) throws IOException {
        if (!save.equals(world) || !worldId.equals(binding.worldId)
                || AutoRuntime.remote(Path.of(binding.authority), worldId) == null)
            throw new IOException("The mounted projection is outside the authorized session");
        return binding;
    }

    public static ZoneMountSpec verify(Path save, WorldBinding binding, String scope, long epoch, String instance, String version) throws IOException {
        if (ZoneProtocol.MAIN.equals(ZoneProtocol.requireScope(scope)) || epoch < 1) throw new IOException("时区投影作用域无效");
        String id = scope.substring(5);
        if (!save.equals(ZoneProjectionSave.directory(Path.of(binding.sourceWorld), scope)) || !save.equals(save.toRealPath()))
            throw new IOException("时区客户端只能挂载专用投影目录");
        Path marker = save.resolve("nexus").resolve(ZoneProtocol.PROJECTION_MARKER);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || !marker.toRealPath().equals(marker) || Files.size(marker) > 16384)
            throw new IOException("时区投影缺少可信标记");
        try {
            JsonObject identity = AtomicFiles.readObject(marker);
            Path authority = Path.of(binding.authority);

            if (!scope.equals(text(identity, "scopeId")) || !instance.equals(text(identity, "instanceId")) || !version.equals(text(identity, "version"))
                || !binding.worldId.equals(text(identity, "worldId")) || !("Epoch Nexus Zone " + id).equals(text(identity, "world")))
                throw new IOException("时区投影标记与所选世界或实例不一致");
            JsonObject catalog = WorldService.open(authority, binding.worldId).zoneCatalogForMount();
            for (JsonElement element : catalog.getAsJsonArray("zones")) {
                JsonObject zone = element.getAsJsonObject();
                if (!id.equals(text(zone, "zoneId"))) continue;
                String state = text(zone, "state"), dimension = text(zone, "dimension");
                int x = zone.get("minChunkX").getAsInt(), z = zone.get("minChunkZ").getAsInt();
                if (!(state.equals("CREATING") || state.equals("ACTIVE") || state.equals("DEGRADED"))
                    || epoch != zone.get("scopeEpoch").getAsLong() || !instance.equals(text(zone, "targetInstanceId"))
                    || !version.equals(text(zone, "targetVersion")) || !dimension.equals(text(identity, "dimension"))
                    || !text(zone, "profileFingerprint").equals(text(identity, "profileFingerprint"))
                    || (zone.has("mountChunkX") ? zone.get("mountChunkX").getAsInt() : x) != identity.get("chunkX").getAsInt()
                    || (zone.has("mountChunkZ") ? zone.get("mountChunkZ").getAsInt() : z) != identity.get("chunkZ").getAsInt())
                    throw new IOException("时区投影的边界、配置或写权代次已变化");
                return new ZoneMountSpec(save, scope, binding, instance, epoch, dimension, x, z,
                    ZoneBounds.registered(zone));
            }
            throw new IOException("共享存档中没有所选时区");
        } catch (RuntimeException malformed) { throw new IOException("时区投影标记格式无效", malformed); }
    }

    static ZoneMountSpec box(WorldBinding binding, String scope, long epoch, String instance, String version) throws IOException {
        if (ZoneProtocol.MAIN.equals(ZoneProtocol.requireScope(scope))) throw new IOException("客端方块盒范围无效");
        var id = java.util.UUID.fromString(scope.substring(5));
        var main = Path.of(binding.sourceWorld).toRealPath();
        var manifest = BlockBoxManifest.load(main, id);
        if (manifest.state() == BlockBoxManifest.State.ARCHIVED || manifest.scopeEpoch() != epoch
            || !manifest.targetInstanceId().equals(instance) || !manifest.targetVersion().equals(version))
            throw new IOException("方块盒客端身份或写权代次不符");
        Path save = manifest.peerWorld(main);
        if (!save.equals(save.toRealPath()) || !AtomicFiles.inside(save, main)) throw new IOException("方块盒原生目录不符");
        Path marker = save.resolve("nexus/box-native.json");
        if (!marker.equals(marker.toRealPath())) throw new IOException("方块盒原生标记路径不符");
        var identity = AtomicFiles.readObject(marker);
        if (!id.toString().equals(text(identity, "zone")) || !identity.get("peer").getAsBoolean())
            throw new IOException("方块盒原生标记不符");
        var bounds = manifest.bounds();
        return new ZoneMountSpec(save, scope, binding, instance, epoch, "minecraft:overworld",
            Math.floorDiv(bounds.minX, 16), Math.floorDiv(bounds.minZ, 16), bounds);
    }

    private static String text(JsonObject data, String key) { return data.get(key).getAsString(); }
}
