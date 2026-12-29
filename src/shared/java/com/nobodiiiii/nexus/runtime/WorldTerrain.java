package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.GameVersion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.WorldStore.*;

/** Content-addressed terrain sections and committed portal read views. */
final class WorldTerrain {
    private static final HexFormat HEX = HexFormat.of();
    private static final int[][] WARM_OFFSETS = {{0,0},{-1,0},{1,0},{0,-1},{0,1},{-1,-1},{1,1},{-1,1},{1,-1}};

    private static final class Runs {
        private final JsonArray palette = new JsonArray(), pieces = new JsonArray();
        private final Map<JsonElement,Integer> indices = new HashMap<>();

        private int last = -1, count;

        private JsonArray finish() {
            if (last >= 0) {
                pieces.add(last);
                pieces.add(count);
                last = -1;
                count = 0;
            }
            return pieces;
        }

        void append(JsonElement value, int length) {
            Integer index = indices.get(value);
            if (index == null) {
                index = palette.size();
                indices.put(value, index);
                palette.add(value);
            }
            if (last != index) finish();
            last = index;
            count += length;
        }

        void merge(JsonArray domain) {
            JsonArray values = domain.get(0).getAsJsonArray(), runs = domain.get(1).getAsJsonArray();
            for (int i = 0; i < runs.size(); i += 2) append(values.get(runs.get(i).getAsInt()), runs.get(i + 1).getAsInt());
        }

        JsonArray arrayPair() { return array(palette, finish()); }
        JsonObject objectPair() { return object("palette", palette, "runs", finish()); }
    }

    private static List<JsonArray> splitRuns(JsonObject domain, int cells) {
        JsonArray palette = domain.getAsJsonArray("palette"), runs = domain.getAsJsonArray("runs");
        if (runs.size() % 2 != 0) throw new IllegalArgumentException("Invalid run list");
        List<JsonArray> sections = new ArrayList<>();
        Runs local = new Runs();
        int count = 0;
        for (int i = 0; i < runs.size(); i += 2) {
            int index = runs.get(i).getAsInt(), length = runs.get(i + 1).getAsInt();
            if (index < 0 || index >= palette.size() || length < 1) throw new IllegalArgumentException("Invalid palette run");
            JsonElement value = palette.get(index);
            while (length > 0) {
                int take = Math.min(length, cells - count);
                local.append(value, take);
                count += take;
                length -= take;
                if (count == cells) {
                    sections.add(local.arrayPair());
                    if (sections.size() > 256) throw new IllegalArgumentException("Invalid section range");
                    local = new Runs();
                    count = 0;
                }
            }
        }
        if (count != 0) throw new IllegalArgumentException("Incomplete section");
        return sections;
    }

    private static void splitChunk(JsonObject part, Map<String,byte[]> unique, JsonArray references, Set<Integer> seen) {
        List<JsonArray> blocks = splitRuns(part, 4096), biomes = splitRuns(part.getAsJsonObject("biomes"), 1024);
        int start = Math.toIntExact(number(part, "y0", 0));
        if (start % 16 != 0 || blocks.size() != biomes.size() || blocks.isEmpty())
            throw new IllegalArgumentException("Invalid section range");
        List<JsonArray> entries = new ArrayList<>(blocks.size());
        for (int i = 0; i < blocks.size(); i++) entries.add(array(new JsonObject(), new JsonObject()));
        splitEntries(part, "blockEntities", entries, 0);
        splitEntries(part, "appearanceSources", entries, 1);
        if (part.has("portalLight")) {
            JsonElement light = part.get("portalLight");
            if (!light.isJsonObject() || light.getAsJsonObject().size() > blocks.size())
                throw new IllegalArgumentException("Invalid portal light sections");
            for (var item : light.getAsJsonObject().entrySet()) {
                String key = item.getKey();
                if (key.isEmpty() || !key.codePoints().allMatch(Character::isDigit))
                    throw new IllegalArgumentException("Invalid portal light section");
                int index = Integer.parseInt(key);
                if (index >= blocks.size()) throw new IllegalArgumentException("Invalid portal light section");
                validateLight(item.getValue());
                entries.get(index).add(item.getValue());
            }
        }
        for (int i = 0; i < blocks.size(); i++) {
            int y = start / 16 + i;
            if (!seen.add(y)) throw new IllegalArgumentException("Overlapping terrain sections");
            JsonArray ref = array(y);
            for (JsonElement domain : List.of(blocks.get(i), biomes.get(i), entries.get(i))) {
                byte[] bytes = encode(domain);
                String digest = HEX.formatHex(sha256(bytes));
                unique.put(digest, bytes);
                ref.add(digest);
            }
            references.add(ref);
        }
    }

    private static void splitEntries(JsonObject part, String field, List<JsonArray> entries, int offset) {
        if (!part.has(field)) return;
        for (var item : part.getAsJsonObject(field).entrySet()) {
            int position = Integer.parseInt(item.getKey());
            int section = Math.floorDiv(position, 4096);
            if (section < 0 || section >= entries.size()) throw new IllegalArgumentException("Invalid section entry");
            entries.get(section).get(offset).getAsJsonObject().add(Integer.toString(position % 4096), item.getValue());
        }
    }

    private static void validateLight(JsonElement value) {
        if (!jsonString(value)) throw new IllegalArgumentException("Invalid portal light");
        String data = value.getAsString();
        try {
            if (data.length() != 5464 || Base64.getDecoder().decode(data).length != 4096)
                throw new IllegalArgumentException("Invalid portal light");
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid portal light", failure);
        }
    }

    static String stage(JournalTables db, JsonObject chunk, JsonObject lease) {
        Map<String,byte[]> unique = new HashMap<>();
        JsonArray refs = new JsonArray();
        JsonElement parts = get(chunk, "parts");
        Set<Integer> seen = new HashSet<>();
        if (parts.isJsonNull()) splitChunk(chunk, unique, refs, seen);
        else {
            JsonArray selected = parts.getAsJsonArray();
            if (selected.size() > 256) throw new IllegalArgumentException("Too many terrain sections");
            for (JsonElement part : selected) splitChunk(part.getAsJsonObject(), unique, refs, seen);
        }
        JsonObject manifest = object("dim", string(chunk, "dimension", OVERWORLD), "x", integer(chunk, "chunkX"),
            "z", integer(chunk, "chunkZ"), "version", string(chunk, "version"),
            "instance", string(chunk, "sourceInstance", ""), "refs", refs);
        if (lease.has("scopeId")) {
            manifest.addProperty("scopeId", string(lease, "scopeId"));
            manifest.addProperty("scopeEpoch", number(lease, "scopeEpoch"));
        }
        byte[] body = encode(manifest);
        String id = HEX.formatHex(sha256(body));
        Map<String,byte[]> missing = new HashMap<>();
        for (var item : unique.entrySet()) {
            if (db.row("SELECT 1 FROM blobs WHERE id=?", HEX.parseHex(item.getKey())) == null)
                missing.put(item.getKey(), compress(item.getValue()));
        }
        if (lease.has("scopeId")) {
            var remaining = missing.entrySet().iterator();
            while (remaining.hasNext()) db.transaction(true, true, () -> {
                stageWriter(db, lease, manifest);
                do {
                    var item = remaining.next();
                    db.update("INSERT OR IGNORE INTO blobs VALUES (?,?)", HEX.parseHex(item.getKey()), item.getValue());
                } while (remaining.hasNext() && !db.bulkBudgetUsed());
                return null;
            });
            return db.transaction(true, true, () -> {
                stageWriter(db, lease, manifest);
                db.update("INSERT OR IGNORE INTO stages VALUES (?,?)", id, body);
                return id;
            });
        }
        return db.transaction(true, true, () -> {
            stageWriter(db, lease, manifest);
            for (var item : missing.entrySet()) db.update("INSERT OR IGNORE INTO blobs VALUES (?,?)", HEX.parseHex(item.getKey()), item.getValue());
            db.update("INSERT OR IGNORE INTO stages VALUES (?,?)", id, body);
            return id;
        });
    }

    private static void stageWriter(JournalTables db, JsonObject lease, JsonObject manifest) {
        WorldZones.Scope scope = WorldZones.columnWriter(db, state(db), lease,
            new ChunkKey(string(manifest, "dim"), integer(manifest, "x"), integer(manifest, "z")));
        WorldZones.terrainVersion(db, scope, manifest);
    }

    static JournalTables.Row column(JournalTables db, ChunkKey key, long through) {
        return db.row("""
            SELECT rev,version,instance,origin FROM columns_history
            WHERE dim=? AND x=? AND z=? AND rev<=? ORDER BY rev DESC LIMIT 1
            """, key.bind(through));
    }

    static long revision(JournalTables db, ChunkKey key, long through) {
        JournalTables.Row row = column(db, key, through);
        return row == null ? 0 : row.number(0);
    }

    static JsonArray revisionChanges(JournalTables db, String dim, JsonElement keys, long through) {
        if (!keys.isJsonArray() || keys.getAsJsonArray().size() > 8192)
            throw new IllegalArgumentException("Too many resident chunk revisions");
        JsonArray result = new JsonArray();
        for (JsonElement item : keys.getAsJsonArray()) {
            JsonArray at = item.getAsJsonArray();
            if (at.size() != 3 || !jsonInteger(at.get(0)) || !jsonInteger(at.get(1)) || !jsonInteger(at.get(2))
                || at.get(2).getAsLong() < 0) throw new IllegalArgumentException("Invalid resident chunk revision");
            ChunkKey key = new ChunkKey(dim, at.get(0).getAsInt(), at.get(1).getAsInt());
            long previous = at.get(2).getAsLong();
            JournalTables.Row latest = column(db, key, through);
            if (latest == null) {
                boolean discarded = db.row("SELECT 1 FROM generated WHERE dim=? AND x=? AND z=?", key.bind()) != null;
                result.add(array(0, previous != 0, discarded));
                continue;
            }
            long revision = latest.number(0);
            boolean changed = previous != revision;
            if (previous > 0 && previous < revision) {
                JournalTables.Row base = db.row("SELECT origin FROM columns_history WHERE dim=? AND x=? AND z=? AND rev=?", key.bind(previous));
                if (base != null && Objects.equals(base.string(0), latest.string(3))) {
                    // The column header supplies the submitter; section revisions preserve encoding provenance.
                    changed = db.row("SELECT 1 FROM sections WHERE dim=? AND x=? AND z=? AND rev>? AND rev<=? LIMIT 1",
                        key.bind(previous, revision)) != null;
                }
            }
            result.add(array(revision, changed, false));
        }
        return result;
    }

    static long commit(JournalTables db, JsonObject args, State current) {
        JsonArray writes = args.getAsJsonArray("writes");
        if (writes.isEmpty() || writes.size() > 128) throw new IllegalArgumentException("Invalid batch size");
        WorldZones.limitBatch(args, writes.size());
        long revision = db.row("SELECT clock+1 FROM @world").number(0);
        Set<ChunkKey> seen = new HashSet<>();
        WorldZones.Scope scope = null;
        ChunkKey lastKey = null;
        for (JsonElement writeValue : writes) {
            WorldZones.checkBulkBudget(db, args, seen.size());
            JsonObject write = writeValue.getAsJsonObject();
            JournalTables.Row staged = db.row("SELECT body FROM stages WHERE id=?", string(write, "stage"));
            if (staged == null) throw new IllegalArgumentException("Missing staged terrain");
            JsonObject item = parse(staged.bytes(0)).getAsJsonObject();
            ChunkKey key = new ChunkKey(string(item, "dim"), integer(item, "x"), integer(item, "z"));
            scope = WorldZones.columnWriter(db, current, args, key);
            if (scope != null && (!scope.id().equals(string(item, "scopeId", "")) || scope.epoch() != number(item, "scopeEpoch", -1)))
                throw new Conflict("暂存地形的作用域代次已失效");
            lastKey = key;
            JournalTables.Row previous = column(db, key, Long.MAX_VALUE);
            if (!seen.add(key) || (previous == null ? 0 : previous.number(0)) != number(write, "expected"))
                throw new Conflict("Stale chunk revision for ('" + key.dim() + "', " + key.x() + ", " + key.z() + ")");
            String version = string(item, "version"), origin = previous == null ? version : previous.string(3);
            db.update("INSERT INTO columns_history VALUES (?,?,?,?,?,?,?)", key.bind(revision, version, string(item, "instance"), origin));
            db.update("INSERT OR IGNORE INTO generated VALUES (?,?,?)", key.bind());
            for (JsonElement reference : item.getAsJsonArray("refs")) {
                JsonArray ref = reference.getAsJsonArray();
                int y = ref.get(0).getAsInt();
                byte[] blocks = HEX.parseHex(ref.get(1).getAsString()), biomes = HEX.parseHex(ref.get(2).getAsString()),
                    entities = HEX.parseHex(ref.get(3).getAsString());
                JournalTables.Row prior = db.row("""
                    SELECT blocks,biomes,entities FROM sections WHERE dim=? AND x=? AND z=? AND y=? ORDER BY rev DESC LIMIT 1
                    """, key.bind(y));
                if (prior == null || !Arrays.equals(prior.bytes(0), blocks) || !Arrays.equals(prior.bytes(1), biomes)
                    || !Arrays.equals(prior.bytes(2), entities))
                    db.update("INSERT INTO sections VALUES (?,?,?,?,?,?,?,?)", key.bind(y, revision, blocks, biomes, entities));
            }
        }
        db.update("UPDATE @world SET clock=?,head=?", revision, revision);
        WorldZones.updated(db, scope, lastKey, revision);
        return revision;
    }

    static JsonElement read(JournalTables db, ChunkKey key, int low, int high, long through) {
        return read(db, key, low, high, through, null);
    }

    static JsonElement readRoot(JournalTables db, ChunkKey key, int low, int high, long column, String root) {
        return read(db, key, low, high, column, root);
    }

    private static JsonElement read(JournalTables db, ChunkKey key, int low, int high, long through, String root) {
        JournalTables.Row meta = root == null ? column(db, key, through) : db.row("""
            SELECT rev,version,instance,origin FROM columns_history WHERE dim=? AND x=? AND z=? AND rev=?
            """, key.bind(through));
        if (meta == null) return JsonNull.INSTANCE;
        boolean scoped = WorldZones.enabled(db);
        String selector = root == null ? """
            s.rev=(SELECT max(h.rev) FROM sections h WHERE h.dim=s.dim AND h.x=s.x AND h.z=s.z AND h.y=s.y AND h.rev<=?)
            """ : "EXISTS(SELECT 1 FROM scope_head_sections h WHERE h.y=s.y AND h.rev=s.rev AND h.root_id=?)";
        List<JournalTables.Row> rows = db.rows("""
            SELECT s.y,s.blocks,s.biomes,s.entities,%s FROM sections s
            JOIN columns_history c ON c.dim=s.dim AND c.x=s.x AND c.z=s.z AND c.rev=s.rev
            %s
            WHERE s.dim=? AND s.x=? AND s.z=? AND s.y>=? AND s.y<? AND %s
            AND s.blocks IS NOT NULL
            ORDER BY s.y
            """.formatted(scoped ? "coalesce(p.version,c.version),coalesce(p.instance,c.instance)" : "c.version,c.instance",
            scoped ? "LEFT JOIN section_sources p ON p.dim=s.dim AND p.x=s.x AND p.z=s.z AND p.y=s.y AND p.rev=s.rev" : "", selector),
            key.bind(low, high, root == null ? through : root));
        if (rows.isEmpty()) throw new IllegalArgumentException("Stored terrain is outside the requested height range");
        int start = rows.get(0).integer(0);
        Runs blocks = new Runs(), biomes = new Runs();
        JsonObject entities = new JsonObject(), origins = new JsonObject(), light = new JsonObject();
        JsonArray versions = new JsonArray(), instances = new JsonArray();
        Map<String,JsonArray> cache = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            JournalTables.Row row = rows.get(i);
            if (row.integer(0) != start + i) throw new IllegalArgumentException("Discontinuous terrain sections");
            blocks.merge(blob(db, row.bytes(1), cache, "Missing terrain object"));
            biomes.merge(blob(db, row.bytes(2), cache, "Missing terrain object"));
            JsonArray entries = blob(db, row.bytes(3), cache, "Missing terrain object");
            joinEntries(entities, entries.get(0).getAsJsonObject(), i);
            joinEntries(origins, entries.get(1).getAsJsonObject(), i);
            if (entries.size() > 2) light.add(Integer.toString(i), entries.get(2));
            versions.add(row.string(4));
            instances.add(row.string(5));
        }
        JsonObject chunk = object("schema", 3, "dimension", key.dim(), "chunkX", key.x(), "chunkZ", key.z(),
            "version", meta.string(1), "sourceInstance", meta.string(2), "y0", start * 16, "sizeY", rows.size() * 16,
            "palette", blocks.palette, "runs", blocks.finish(), "biomes", biomes.objectPair(), "blockEntities", entities,
            "appearanceSources", origins, "sectionVersions", versions, "sectionInstances", instances);
        if (light.size() != 0) chunk.add("portalLight", light);
        return object("revision", meta.number(0), "chunk", chunk);
    }

    static void restoreRoot(JournalTables db, ChunkKey key, String root, long column, long next, long through) {
        db.update("""
            INSERT INTO columns_history SELECT dim,x,z,?,version,instance,origin FROM columns_history
            WHERE dim=? AND x=? AND z=? AND rev=?
            """, next, key.dim(), key.x(), key.z(), column);
        db.update("""
            INSERT INTO sections SELECT s.dim,s.x,s.z,s.y,?,s.blocks,s.biomes,s.entities
            FROM scope_head_sections h JOIN sections s ON s.y=h.y AND s.rev=h.rev
            WHERE h.root_id=? AND s.dim=? AND s.x=? AND s.z=?
            """, next, root, key.dim(), key.x(), key.z());
        db.update("""
            INSERT INTO section_sources SELECT s.dim,s.x,s.z,s.y,?,coalesce(p.version,c.version),coalesce(p.instance,c.instance)
            FROM scope_head_sections h JOIN sections s ON s.y=h.y AND s.rev=h.rev
            JOIN columns_history c ON c.dim=s.dim AND c.x=s.x AND c.z=s.z AND c.rev=s.rev
            LEFT JOIN section_sources p ON p.dim=s.dim AND p.x=s.x AND p.z=s.z AND p.y=s.y AND p.rev=s.rev
            WHERE h.root_id=? AND s.dim=? AND s.x=? AND s.z=? AND s.blocks IS NOT NULL
            """, next, root, key.dim(), key.x(), key.z());
        db.update("""
            INSERT INTO sections SELECT dim,x,z,y,?,NULL,NULL,NULL FROM sections s
            WHERE dim=? AND x=? AND z=? AND s.rev=(SELECT max(h.rev) FROM sections h
                WHERE h.dim=s.dim AND h.x=s.x AND h.z=s.z AND h.y=s.y AND h.rev<=?)
            AND NOT EXISTS(SELECT 1 FROM scope_head_sections h WHERE h.root_id=? AND h.y=s.y)
            """, next, key.dim(), key.x(), key.z(), through, root);
    }

    private static void joinEntries(JsonObject combined, JsonObject entries, int index) {
        for (var item : entries.entrySet())
            combined.add(Integer.toString(index * 4096 + Integer.parseInt(item.getKey())), item.getValue());
    }

    private static JsonArray blob(JournalTables db, byte[] digest, Map<String,JsonArray> cache, String error) {
        return cache.computeIfAbsent(HEX.formatHex(digest), ignored -> {
            JournalTables.Row row = db.row("SELECT body FROM blobs WHERE id=?", digest);
            if (row == null) throw new IllegalArgumentException(error);
            return compressed(row.bytes(0)).getAsJsonArray();
        });
    }

    static JsonElement detached(JournalTables db, String id, String version) {
        Checkpoint checkpoint = findCheckpoint(db, id);
        if (checkpoint == null) return JsonNull.INSTANCE;
        JsonObject snapshot = checkpointSnapshot(db, checkpoint);
        String dim = string(snapshot, "dimension", OVERWORLD);
        int x = (int) Math.floor(snapshot.get("x").getAsDouble() / 16), z = (int) Math.floor(snapshot.get("z").getAsDouble() / 16);
        var height = GameVersion.height(OVERWORLD.equals(dim) ? version : null);
        int low = height.firstSection(), high = height.endSection();
        JsonArray columns = new JsonArray();
        int budget = 3 * 1024 * 1024;
        for (int[] offset : WARM_OFFSETS) {
            ChunkKey key = new ChunkKey(dim, x + offset[0], z + offset[1]);
            if (db.row("""
                SELECT 1 FROM sections s WHERE dim=? AND x=? AND z=? AND y>=? AND y<? AND blocks IS NOT NULL AND rev=(
                    SELECT max(h.rev) FROM sections h WHERE h.dim=s.dim AND h.x=s.x AND h.z=s.z AND h.y=s.y AND h.rev<=?) LIMIT 1
                """,
                key.bind(low, high, checkpoint.revision())) == null) continue;
            JsonElement row = read(db, key, low, high, checkpoint.revision());
            int size = encode(row).length;
            if (size <= budget) {
                columns.add(row);
                budget -= size;
            }
        }
        return object("checkpoint", id, "dimension", dim, "minSection", low, "maxSection", high, "columns", columns);
    }

    private record Bounds(int x, int y, int z, int width, int height, int depth) {
        int x1() { return Math.addExact(x, width); }
        int y1() { return Math.addExact(y, height); }
        int z1() { return Math.addExact(z, depth); }
        int cx() { return Math.floorDiv(x, 16); }
        int sy() { return Math.floorDiv(y, 16); }
        int cz() { return Math.floorDiv(z, 16); }
        int cx1() { return Math.floorDiv(x1() - 1, 16); }
        int sy1() { return Math.floorDiv(y1() - 1, 16); }
        int cz1() { return Math.floorDiv(z1() - 1, 16); }
    }

    static JsonObject portalSections(JournalTables db, JsonObject args, State current) {
        if (string(args, "owner", "").isEmpty() || !current.owner().equals(string(args, "owner"))
            || !current.world().equals(string(args, "worldId", "")))
            throw new Conflict("Portal preview is no longer attached to the active world");
        for (String field : List.of("x", "y", "z", "width", "height", "depth"))
            if (!jsonInteger(get(args, field))) throw new IllegalArgumentException("Invalid portal preview bounds");
        int width = integer(args, "width"), height = integer(args, "height"), depth = integer(args, "depth");
        if (width < 1 || width > 96 || height < 1 || height > 96 || depth < 1 || depth > 96 || width * height * depth > 262144)
            throw new IllegalArgumentException("Invalid portal preview bounds");
        Bounds bounds = new Bounds(integer(args, "x"), integer(args, "y"), integer(args, "z"), width, height, depth);
        return args.has("revisions") ? portalChanges(db, args, current.head(), bounds)
            : portalBlocks(db, string(args, "dimension"), current.head(), bounds);
    }

    private static JsonObject portalBlocks(JournalTables db, String dim, long head, Bounds box) {
        JsonElement[] cells = new JsonElement[box.width * box.height * box.depth];
        Arrays.fill(cells, JsonNull.INSTANCE);
        Map<String,JsonElement[]> decoded = lru(8);
        for (int cx = box.cx(); cx <= box.cx1(); cx++) {
            int left = Math.max(box.x, cx * 16), right = Math.min(box.x1(), (cx + 1) * 16);
            for (int cz = box.cz(); cz <= box.cz1(); cz++) {
                for (int sy = box.sy(); sy <= box.sy1(); sy++) {
                    JournalTables.Row row = db.row("""
                        SELECT blocks FROM sections WHERE dim=? AND x=? AND z=? AND y=? AND rev<=? ORDER BY rev DESC LIMIT 1
                        """, dim, cx, cz, sy, head);
                    if (row == null || row.bytes(0) == null) continue;
                    byte[] digest = row.bytes(0);
                    JsonElement[] section = decoded.computeIfAbsent(HEX.formatHex(digest), ignored ->
                        decodeBlocks(blob(db, digest, new HashMap<>(), "Missing terrain block palette")));
                    for (int y = Math.max(box.y, sy * 16); y < Math.min(box.y1(), (sy + 1) * 16); y++) {
                        for (int z = Math.max(box.z, cz * 16); z < Math.min(box.z1(), (cz + 1) * 16); z++) {
                            int src = ((Math.floorMod(y, 16) * 16 + Math.floorMod(z, 16)) * 16) + Math.floorMod(left, 16);
                            int dest = ((y - box.y) * box.depth + z - box.z) * box.width + left - box.x;
                            System.arraycopy(section, src, cells, dest, right - left);
                        }
                    }
                }
            }
        }
        Runs runs = new Runs();
        int paletteChars = 0;
        for (JsonElement cell : cells) {
            if (!cell.isJsonNull() && !runs.indices.containsKey(cell)) {
                String block = cell.getAsString();
                paletteChars += block.codePointCount(0, block.length());
                if (paletteChars > 4 * 1024 * 1024) throw new IllegalArgumentException("Oversized portal block palette");
            }
            runs.append(cell, 1);
        }
        return runs.objectPair();
    }

    private static JsonElement[] decodeBlocks(JsonArray domain) {
        JsonArray palette = domain.get(0).getAsJsonArray(), runs = domain.get(1).getAsJsonArray();
        JsonElement[] section = new JsonElement[4096];
        int offset = 0;
        if (runs.size() % 2 != 0) throw new IllegalArgumentException("Incomplete terrain block section");
        for (int i = 0; i < runs.size(); i += 2) {
            int index = runs.get(i).getAsInt(), count = runs.get(i + 1).getAsInt();
            if (index < 0 || index >= palette.size() || count <= 0 || count > section.length - offset)
                throw new IllegalArgumentException("Invalid stored block run");
            Arrays.fill(section, offset, offset + count, palette.get(index));
            offset += count;
        }
        if (offset != section.length) throw new IllegalArgumentException("Incomplete terrain block section");
        return section;
    }

    private static JsonObject portalChanges(JournalTables db, JsonObject args, long head, Bounds box) {
        String dim = string(args, "dimension");
        JsonElement supplied = get(args, "revisions");
        int width = box.cx1() - box.cx() + 1, height = box.sy1() - box.sy() + 1, depth = box.cz1() - box.cz() + 1;
        if (!supplied.isJsonArray() || supplied.getAsJsonArray().size() != width * height * depth)
            throw new IllegalArgumentException("Invalid portal section revisions");
        JsonArray revisions = supplied.getAsJsonArray();
        for (JsonElement revision : revisions)
            if (!jsonInteger(revision) || revision.getAsLong() < 0) throw new IllegalArgumentException("Invalid portal section revisions");
        JournalTables.Row environment = db.row("SELECT body FROM portal_environment WHERE dim=? AND epoch=(SELECT epoch FROM @world)", dim);
        JsonArray changes = new JsonArray();
        JsonObject view = object("head", head, "changes", changes, "environment", environment == null ? null : parse(environment.bytes(0)));
        if (flag(args, "targetProjection")) {
            JsonArray columns = new JsonArray();
            for (int cz = box.cz(); cz <= box.cz1(); cz++)
                for (int cx = box.cx(); cx <= box.cx1(); cx++) columns.add(revision(db, new ChunkKey(dim, cx, cz), head));
            view.add("columns", columns);
        }
        if (number(args, "head", -1) == head) return view;
        Map<String,JsonArray> cache = lru(24);
        int remaining = 6 * 1024 * 1024, index = 0;
        boolean scoped = WorldZones.enabled(db);
        for (int sy = box.sy(); sy <= box.sy1(); sy++) {
            for (int cz = box.cz(); cz <= box.cz1(); cz++) {
                for (int cx = box.cx(); cx <= box.cx1(); cx++, index++) {
                    JournalTables.Row row = db.row("""
                        SELECT s.rev,s.blocks,s.biomes,s.entities,%s
                        FROM sections s JOIN columns_history c USING (dim,x,z,rev)
                        %s
                        WHERE s.dim=? AND s.x=? AND s.z=? AND s.y=? AND s.rev<=? ORDER BY s.rev DESC LIMIT 1
                        """.formatted(scoped ? "coalesce(p.instance,c.instance),coalesce(p.version,c.version)" : "c.instance,c.version",
                        scoped ? "LEFT JOIN section_sources p ON p.dim=s.dim AND p.x=s.x AND p.z=s.z AND p.y=s.y AND p.rev=s.rev" : ""),
                        dim, cx, cz, sy, head);
                    long revision = row == null || row.bytes(1) == null ? 0 : row.number(0);
                    if (revisions.get(index).getAsLong() == revision) continue;
                    JsonObject change = object("index", index, "revision", revision);
                    if (revision != 0) {
                        addPortalSection(db, row, cache, change);
                        remaining -= encode(change).length;
                        if (!changes.isEmpty() && remaining < 0) {
                            // Leave the head unacknowledged until every changed section fits across replies.
                            view.addProperty("head", -1);
                            return view;
                        }
                    }
                    changes.add(change);
                }
            }
        }
        return view;
    }

    private static void addPortalSection(JournalTables db, JournalTables.Row row, Map<String,JsonArray> cache, JsonObject change) {
        String error = "Missing published portal section";
        JsonArray block = blob(db, row.bytes(1), cache, error);
        JsonArray biome = row.bytes(2) == null ? array(array("minecraft:plains"), array(0, 1024)) : blob(db, row.bytes(2), cache, error);
        JsonArray entries = blob(db, row.bytes(3), cache, error);
        change.add("palette", block.get(0));
        change.add("runs", block.get(1));
        change.addProperty("instance", row.string(4));
        change.addProperty("version", row.string(5));
        change.add("origins", entries.get(1));
        change.add("biomes", object("palette", biome.get(0), "runs", biome.get(1)));
        if (entries.size() > 2) change.add("light", entries.get(2));
    }

    private static <T> Map<String,T> lru(int size) {
        return new LinkedHashMap<>(size, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String,T> eldest) { return size() > size; }
        };
    }

    static void putEnvironment(JournalTables db, JsonObject args, State current) {
        writer(current, args);
        String dim = string(args, "dimension");
        JsonElement supplied = get(args, "environment");
        if (dim.length() > 128 || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || !supplied.isJsonObject())
            throw new IllegalArgumentException("Invalid portal environment");
        JsonObject values = supplied.getAsJsonObject();
        for (String name : List.of("day", "rain", "thunder")) {
            JsonElement item = get(values, name);
            if (!jsonNumber(item) || !(item.getAsDouble() >= 0 && item.getAsDouble() <= 1))
                throw new IllegalArgumentException("Invalid portal environment " + name);
        }
        JsonElement distance = get(values, "distance");
        if (!jsonInteger(distance) || distance.getAsLong() < 16 || distance.getAsLong() > 1024)
            throw new IllegalArgumentException("Invalid portal fog distance");
        if (!Set.of("overworld", "the_nether", "the_end").contains(string(values, "effects", "")))
            throw new IllegalArgumentException("Invalid portal dimension effects");
        db.update("INSERT OR REPLACE INTO portal_environment VALUES (?,?,?)", dim, current.epoch(), encode(values));
    }

    private WorldTerrain() {}
}
