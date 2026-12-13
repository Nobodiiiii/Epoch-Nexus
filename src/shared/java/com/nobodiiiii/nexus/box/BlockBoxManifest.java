package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.ArrayList;
import java.util.UUID;
import java.util.regex.Pattern;

/** One shared peer save. During a partial migration bounds fences the union of the old and new parts. */
public record BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                               String targetVersion, State state, long geometryRevision, long scopeEpoch, ZoneBounds change) {
    public BlockBoxManifest(UUID zoneId, ZoneBounds bounds, String mainInstanceId, String targetInstanceId,
                            String targetVersion, State state, long geometryRevision, long scopeEpoch) {
        this(zoneId, bounds, mainInstanceId, targetInstanceId, targetVersion, state, geometryRevision, scopeEpoch, null);
    }
    public enum State { CREATING, ACTIVE, DEGRADED, UNLOCKING, ARCHIVED }
    private static final int SCHEMA = 1;
    private static final Pattern INSTANCE = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    public BlockBoxManifest {
        Objects.requireNonNull(zoneId);
        Objects.requireNonNull(state);
        if (bounds == null || !bounds.isBlockBox() || geometryRevision < 0 || scopeEpoch < 1)
            throw new IllegalArgumentException("无效方块盒几何或写权代次");
        if (change != null) {
            if (bounds.parts().size() < 2 || state != State.CREATING && state != State.UNLOCKING)
                throw new IllegalArgumentException("无效的局部迁移阶段");
            change = member(bounds, change);
        }
        requireInstance(mainInstanceId);
        requireInstance(targetInstanceId);
        if (mainInstanceId.equals(targetInstanceId) || !("1.18.2".equals(targetVersion) || "1.20.1".equals(targetVersion)))
            throw new IllegalArgumentException("方块盒需要独立的受支持目标实例");
    }

    public ZoneBounds transferBounds() { return change == null ? bounds : change; }

    public static ZoneBounds member(ZoneBounds bounds, ZoneBounds part) {
        var key = part.writeGeometry();
        for (var candidate : bounds.parts()) if (candidate.writeGeometry().equals(key)) return candidate;
        throw new IllegalArgumentException("指定时区已经变化，请重新选择");
    }

    public BlockBoxManifest edit(ZoneBounds part, boolean adding) {
        if (state != State.ACTIVE || part.parts().size() != 1) throw new IllegalArgumentException("请等待当前时区变更完成");
        var parts = new ArrayList<>(bounds.parts());
        if (adding) parts.add(part);
        else member(bounds, part);
        return new BlockBoxManifest(zoneId, ZoneBounds.union(parts), mainInstanceId, targetInstanceId, targetVersion,
            adding ? State.CREATING : State.UNLOCKING, Math.incrementExact(geometryRevision), scopeEpoch, part);
    }

    public BlockBoxManifest transition(State next) {
        ZoneBounds result = bounds;
        long revision = geometryRevision;
        if (change != null) {
            if (next != State.ACTIVE && next != State.ARCHIVED) throw new IllegalArgumentException("无效的局部迁移结果");
            if (next == State.ARCHIVED) {
                var remaining = new ArrayList<>(bounds.parts());
                remaining.remove(change);
                result = ZoneBounds.union(remaining);
                next = State.ACTIVE;
            }
            revision = Math.incrementExact(revision);
        }
        return new BlockBoxManifest(zoneId, result, mainInstanceId, targetInstanceId, targetVersion, next, revision, scopeEpoch);
    }

    static void requireInstance(String value) {
        if (value == null || !INSTANCE.matcher(value).matches()) throw new IllegalArgumentException("无效实例标识");
    }

    private static Path directory(Path mainWorld, UUID zoneId) {
        return mainWorld.resolve("nexus").resolve("box-zones").resolve(zoneId.toString());
    }

    public Path directory(Path mainWorld) { return directory(mainWorld, zoneId); }
    public Path peerWorld(Path mainWorld) { return directory(mainWorld).resolve("peer-world"); }
    public Path ledgerPath(Path mainWorld) { return directory(mainWorld).resolve("transfer-ledger.jsonl"); }
    public Path manifestPath(Path mainWorld) { return directory(mainWorld).resolve("manifest.json"); }

    public void save(Path mainWorld) throws IOException {
        Path manifest = manifestPath(mainWorld);
        Path peer = peerWorld(mainWorld);
        if (!AtomicFiles.inside(manifest, mainWorld) || !AtomicFiles.inside(peer, mainWorld))
            throw new IOException("方块盒存档路径在主世界目录之外");
        Files.createDirectories(peer);
        AtomicFiles.atomicJson(manifest, json());
    }

    public static BlockBoxManifest load(Path mainWorld, UUID zoneId) throws IOException {
        Path manifest = directory(mainWorld, zoneId).resolve("manifest.json");
        if (!AtomicFiles.inside(manifest, mainWorld)) throw new IOException("方块盒清单路径在主世界目录之外");
        try {
            var parsed = read(AtomicFiles.readObject(manifest));
            if (!zoneId.equals(parsed.zoneId)) throw new IOException("方块盒清单与目录 ID 不符");
            return parsed;
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException("无效方块盒清单 " + manifest, invalid);
        }
    }

    public JsonObject json() {
        var data = AtomicFiles.objectOf("schema", SCHEMA, "zoneId", zoneId, "geometry", bounds.writeGeometry(),
            "mainInstanceId", mainInstanceId, "targetInstanceId", targetInstanceId, "targetVersion", targetVersion,
            "state", state, "geometryRevision", geometryRevision, "scopeEpoch", scopeEpoch);
        if (change != null) data.add("change", change.writeGeometry());
        return data;
    }

    public static BlockBoxManifest read(JsonObject data) {
        if (BoxJson.integer(data.get("schema")) != SCHEMA || !data.has("geometry") || !data.get("geometry").isJsonObject())
            throw new IllegalArgumentException("不支持的方块盒清单格式");
        return new BlockBoxManifest(BoxJson.uuid(data.get("zoneId")), ZoneBounds.readGeometry(data.getAsJsonObject("geometry")),
            BoxJson.string(data.get("mainInstanceId")), BoxJson.string(data.get("targetInstanceId")),
            BoxJson.string(data.get("targetVersion")), State.valueOf(BoxJson.string(data.get("state"))),
            BoxJson.number(data.get("geometryRevision")), BoxJson.number(data.get("scopeEpoch")),
            data.has("change") ? ZoneBounds.readGeometry(data.getAsJsonObject("change")) : null);
    }
}
