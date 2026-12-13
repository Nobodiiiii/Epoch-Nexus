package com.nobodiiiii.nexus.box;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Per-position updates, scoped to one geometry and lease. A later update replaces an earlier one at the same position. */
public record ProxyDeltaBatch(UUID zoneId, long geometryRevision, long scopeEpoch, long sequence, List<Change> changes) {
    public static final int MAX_CHANGES = 4096;

    public record Change(int x, int y, int z, int packedFlags) {
        public Change {
            validatePosition(x, y, z);
            ProxyBlockFlags.validatePacked(packedFlags);
        }

        public Change(int x, int y, int z, ProxyBlockFlags flags) { this(x, y, z, flags.pack()); }
        public ProxyBlockFlags flags() { return ProxyBlockFlags.unpack(packedFlags); }
    }

    private record Position(int x, int y, int z) {}

    public ProxyDeltaBatch {
        Objects.requireNonNull(zoneId);
        if (geometryRevision < 0 || scopeEpoch < 1 || sequence < 0 || changes.size() > MAX_CHANGES)
            throw new IllegalArgumentException("无效占位方块批次代次或数量");
        var latest = new LinkedHashMap<Position, Change>();
        for (var change : changes) latest.put(new Position(change.x, change.y, change.z), change);
        changes = List.copyOf(latest.values());
    }

    static void validatePosition(int x, int y, int z) {
        int limit = ChunkKey.LIMIT * 16;
        if (x < -limit || x >= limit || z < -limit || z >= limit || y < ZoneBounds.MIN_BOX_Y || y >= ZoneBounds.MAX_BOX_Y)
            throw new IllegalArgumentException("方块盒更新位置超出世界范围");
    }

    public void validateFor(BlockBoxManifest manifest) {
        if (!zoneId.equals(manifest.zoneId()) || geometryRevision != manifest.geometryRevision() || scopeEpoch != manifest.scopeEpoch())
            throw new IllegalArgumentException("占位方块批次已过期");
        for (var change : changes) {
            if (change.packedFlags >>> 9 != 0 && !manifest.bounds().isBoundaryBlock(change.x, change.y, change.z))
                throw new IllegalArgumentException("代理能力只能用于贴界方块");
        }
    }

    public JsonObject json() {
        var rows = new JsonArray();
        for (var change : changes) {
            var row = new JsonArray(4);
            row.add(change.x);
            row.add(change.y);
            row.add(change.z);
            row.add(change.packedFlags);
            rows.add(row);
        }
        return AtomicFiles.objectOf("zoneId", zoneId, "geometryRevision", geometryRevision, "scopeEpoch", scopeEpoch,
            "sequence", sequence, "changes", rows);
    }

    public static ProxyDeltaBatch read(JsonObject data) {
        var rows = data.get("changes");
        if (rows == null || !rows.isJsonArray() || rows.getAsJsonArray().size() > MAX_CHANGES)
            throw new IllegalArgumentException("无效占位方块批次行数");
        var changes = new ArrayList<Change>();
        for (var row : rows.getAsJsonArray()) {
            if (!row.isJsonArray() || row.getAsJsonArray().size() != 4) throw new IllegalArgumentException("无效占位方块增量");
            var fields = row.getAsJsonArray();
            changes.add(new Change(BoxJson.integer(fields.get(0)), BoxJson.integer(fields.get(1)),
                BoxJson.integer(fields.get(2)), BoxJson.integer(fields.get(3))));
        }
        return new ProxyDeltaBatch(BoxJson.uuid(data.get("zoneId")), BoxJson.number(data.get("geometryRevision")),
            BoxJson.number(data.get("scopeEpoch")), BoxJson.number(data.get("sequence")), changes);
    }
}
