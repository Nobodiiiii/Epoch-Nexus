package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.WorldStore.*;

/** Revisioned scheduled ticks and actors, including dormant actor and frozen read semantics. */
final class WorldPages {
    private static final Set<String> VERSIONS = Set.of("1.7.10", "1.12.2", "1.16.5", "1.18.2", "1.20.1");
    private static final String ACTORS_HERE = """
        FROM actors a WHERE a.dim=? AND a.x=? AND a.z=? AND a.body IS NOT NULL AND a.rev=(
            SELECT max(b.rev) FROM actors b WHERE b.uuid=a.uuid AND b.rev<=?)
        """;
    private static Map<String,byte[]> actorsAt(JournalTables db, ChunkKey key, long through) {
        Map<String,byte[]> actors = new LinkedHashMap<>();
        for (JournalTables.Row row : db.rows("SELECT a.uuid,a.body " + ACTORS_HERE, key.bind(through)))
            actors.put(row.string(0), row.bytes(1));
        return actors;
    }

    static JsonElement get(JournalTables db, ChunkKey key, String kind, long through) {
        JournalTables.Row page = db.row("SELECT body FROM pages WHERE kind=? AND dim=? AND x=? AND z=? AND rev<=? ORDER BY rev DESC LIMIT 1",
            kind, key.dim(), key.x(), key.z(), through);
        if (page == null || page.bytes(0) == null) return JsonNull.INSTANCE;
        if (!kind.equals("actors")) return compressed(page.bytes(0));
        JsonArray result = new JsonArray();
        actorsAt(db, key, through).values().forEach(body -> result.add(compressed(body)));
        return result;
    }

    static JsonElement readRoot(JournalTables db, ChunkKey key, String root, String kind) {
        JournalTables.Row page = db.row("""
            SELECT p.body FROM scope_head_pages h JOIN pages p USING(kind,rev)
            WHERE p.dim=? AND p.x=? AND p.z=? AND h.root_id=? AND h.kind=?
            """, key.bind(root, kind));
        if (page == null || page.bytes(0) == null) return JsonNull.INSTANCE;
        if (!kind.equals("actors")) return compressed(page.bytes(0));
        JsonArray result = new JsonArray();
        for (JournalTables.Row row : db.rows("SELECT a.body FROM scope_head_actors h JOIN actors a USING(uuid,rev) WHERE h.root_id=? ORDER BY a.uuid", root))
            result.add(compressed(row.bytes(0)));
        return result;
    }

    static JsonArray recorded(JournalTables db, String dim, JsonObject args, long through) {
        JsonArray keys = args.getAsJsonArray("keys"), result = new JsonArray();
        if (keys.size() > 16384) throw new IllegalArgumentException("Too many object page keys");
        String kind = string(args, "kind");
        for (JsonElement item : keys) {
            JsonArray at = item.getAsJsonArray();
            if (recorded(db, new ChunkKey(dim, at.get(0).getAsInt(), at.get(1).getAsInt()), kind, through))
                result.add(at);
        }
        return result;
    }

    record Prepared(ChunkKey key, String kind, byte[] body, Map<String,byte[]> actors, Set<String> keep) {}

    static List<Prepared> prepare(String op, JsonObject args) {
        if (op.equals("putPage")) return List.of(prepare(args, false));
        if (!op.equals("putPages") && !op.equals("putPagesWithDormantActors")) return List.of();
        JsonArray pages = args.getAsJsonArray("pages");
        if (pages.isEmpty() || pages.size() > 128) throw new IllegalArgumentException("Invalid object page batch");
        WorldZones.limitBatch(args, pages.size());
        List<Prepared> ready = new ArrayList<>(pages.size());
        for (JsonElement page : pages) ready.add(prepare(page.getAsJsonObject(), op.equals("putPagesWithDormantActors")));
        return ready;
    }

    private static Prepared prepare(JsonObject args, boolean preserveDormant) {
        ChunkKey key = new ChunkKey(string(args, "dimension"), integer(args, "x"), integer(args, "z"));
        String kind = string(args, "kind");
        if (!Set.of("actors", "ticks").contains(kind)) throw new IllegalArgumentException("Unsupported object domain");
        JsonArray records = args.getAsJsonArray("records");
        if (records.size() > 100000) throw new IllegalArgumentException("Oversized object page");
        JsonElement supplied = args.has("keepActors") ? args.get("keepActors") : new JsonArray();
        if (args.has("keepActors") && (!kind.equals("actors") || !preserveDormant)
            || !supplied.isJsonArray() || supplied.getAsJsonArray().size() > 100000)
            throw new IllegalArgumentException("Invalid dormant actor list");
        Set<String> keep = new LinkedHashSet<>();
        for (JsonElement uid : supplied.getAsJsonArray()) {
            if (!jsonString(uid)) throw new IllegalArgumentException("Invalid dormant actor list");
            keep.add(canonicalUuid(uid.getAsString()));
        }
        Map<String,byte[]> actors = new LinkedHashMap<>();
        if (kind.equals("actors")) {
            for (JsonElement record : records) {
                String uid = canonicalUuid(string(record.getAsJsonObject(), "uuid"));
                if (actors.put(uid, compress(encode(record))) != null) throw new IllegalArgumentException("Duplicate entity UUID");
            }
        }
        return new Prepared(key, kind, kind.equals("actors") ? new byte[0] : compress(encode(records)), actors, keep);
    }

    static long put(JournalTables db, Prepared page, JsonObject lease, State current) {
        ChunkKey key = page.key;
        WorldZones.Scope scope = WorldZones.columnWriter(db, current, lease, key);
        long revision = db.row("SELECT clock+1 FROM @world").number(0);
        if (page.kind.equals("actors")) {
            if (!putActors(db, page, revision, scope, current)) return current.head();
        } else {
            JournalTables.Row old = db.row("SELECT body FROM pages WHERE kind=? AND dim=? AND x=? AND z=? ORDER BY rev DESC LIMIT 1",
                page.kind, key.dim(), key.x(), key.z());
            if (old != null && sameCompressed(old.bytes(0), page.body)) return current.head();
        }
        db.update("INSERT INTO pages VALUES (?,?,?,?,?,?)", page.kind, key.dim(), key.x(), key.z(), revision, page.body);
        db.update("UPDATE @world SET clock=?,head=?", revision, revision);
        WorldZones.updated(db, scope, key, revision);
        return revision;
    }

    static long moveActor(JournalTables db, String uuid, byte[] actor, ChunkKey origin, ChunkKey destination,
                          WorldZones.Scope source, WorldZones.Scope target) {
        long revision = db.row("SELECT clock+1 FROM @world").number(0);
        db.update("INSERT INTO actors VALUES (?,?,?,?,?,?)", uuid, revision, destination.dim(), destination.x(), destination.z(), actor);
        for (ChunkKey column : List.of(origin, destination)) recordActorPage(db, column, revision);
        db.update("UPDATE @world SET clock=?,head=?", revision, revision);
        WorldZones.updated(db, source, origin, revision);
        WorldZones.updated(db, target, destination, revision);
        return revision;
    }

    static long checkpointActor(JournalTables db, ChunkKey key, String uuid, byte[] actor, WorldZones.Scope scope) {
        var previous = db.row("SELECT dim,x,z,rev,body FROM actors WHERE uuid=? ORDER BY rev DESC LIMIT 1", uuid);
        long revision = db.row("SELECT clock+1 FROM @world").number(0);
        db.update("INSERT INTO actors VALUES (?,?,?,?,?,?)", uuid, revision, key.dim(), key.x(), key.z(), actor);
        if (previous != null && previous.bytes(4) != null) {
            var origin = new ChunkKey(previous.string(0), previous.integer(1), previous.integer(2));
            if (!origin.equals(key)) {
                recordActorPage(db, origin, revision);
            }
        }
        recordActorPage(db, key, revision);
        db.update("UPDATE @world SET clock=?,head=?", revision, revision);
        WorldZones.updated(db, scope, key, revision);
        return revision;
    }

    static void recordActorPage(JournalTables db, ChunkKey key, long revision) {
        db.update("INSERT INTO pages VALUES (?,?,?,?,?,?)", "actors", key.dim(), key.x(), key.z(), revision, new byte[0]);
    }

    private static boolean putActors(JournalTables db, Prepared page, long revision, WorldZones.Scope scope, State current) {
        ChunkKey key = page.key;
        Map<String,byte[]> incoming = new LinkedHashMap<>(page.actors);
        Map<String,byte[]> previous = actorsAt(db, key, Long.MAX_VALUE);
        // A dormant projection may keep the current record at this location across a sparse save.
        for (String uid : page.keep) {
            if (previous.containsKey(uid)) incoming.putIfAbsent(uid, previous.get(uid));
        }
        Set<String> ids = new LinkedHashSet<>(previous.keySet());
        ids.addAll(incoming.keySet());
        boolean changed = false;
        for (String uid : ids) {
            byte[] next = incoming.get(uid);
            if (scope != null) updateOwnership(db, key, uid, next != null, scope, current);
            if (sameCompressed(previous.get(uid), next)) continue;
            db.update("INSERT INTO actors VALUES (?,?,?,?,?,?)", uid, revision, key.dim(), key.x(), key.z(), next);
            changed = true;
        }
        return changed || !recorded(db, key, "actors", Long.MAX_VALUE);
    }

    private static boolean recorded(JournalTables db, ChunkKey key, String kind, long through) {
        JournalTables.Row row = db.row("SELECT body IS NOT NULL FROM pages WHERE dim=? AND x=? AND z=? AND kind=? AND rev<=? ORDER BY rev DESC LIMIT 1",
            key.bind(kind, through));
        return row != null && row.number(0) != 0;
    }

    static void restoreRoot(JournalTables db, ChunkKey key, String root, long revision, long through) {
        if (db.row("""
            SELECT 1 FROM scope_head_actors h JOIN actors a USING(uuid) WHERE h.root_id=? AND a.body IS NOT NULL
            AND a.rev=(SELECT max(b.rev) FROM actors b WHERE b.uuid=a.uuid AND b.rev<=?)
            AND (a.dim<>? OR a.x<>? OR a.z<>?) LIMIT 1
            """, root, through, key.dim(), key.x(), key.z()) != null)
            throw new Conflict("检查点实体已迁出该时区，不能恢复出同 UUID 的副本");
        db.update("""
            INSERT INTO pages SELECT p.kind,p.dim,p.x,p.z,?,p.body FROM scope_head_pages h JOIN pages p USING(kind,rev)
            WHERE h.root_id=? AND p.dim=? AND p.x=? AND p.z=?
            """, revision, root, key.dim(), key.x(), key.z());
        db.update("""
            INSERT INTO pages SELECT kind,dim,x,z,?,NULL FROM pages p
            WHERE p.dim=? AND p.x=? AND p.z=? AND p.rev=(SELECT max(b.rev) FROM pages b
                WHERE b.kind=p.kind AND b.dim=p.dim AND b.x=p.x AND b.z=p.z AND b.rev<=?)
            AND NOT EXISTS(SELECT 1 FROM scope_head_pages h WHERE h.root_id=? AND h.kind=p.kind)
            """, revision, key.dim(), key.x(), key.z(), through, root);
        db.update("""
            INSERT INTO actors SELECT a.uuid,?,a.dim,a.x,a.z,a.body FROM scope_head_actors h JOIN actors a USING(uuid,rev)
            WHERE h.root_id=?
            """, revision, root);
        db.update("""
            INSERT INTO actors SELECT a.uuid,?,a.dim,a.x,a.z,NULL
            """ + ACTORS_HERE + """
            AND NOT EXISTS(SELECT 1 FROM scope_head_actors h WHERE h.root_id=? AND h.uuid=a.uuid)
            """, revision, key.dim(), key.x(), key.z(), through, root);
    }

    private static void updateOwnership(JournalTables db, ChunkKey key, String uid, boolean present, WorldZones.Scope scope, State current) {
        JournalTables.Row owner = db.row("SELECT owner_scope,scope_epoch FROM entity_ownership WHERE world_id=? AND entity_uuid=?", current.world(), uid);
        if (owner != null && (!scope.id().equals(owner.string(0)) || scope.epoch() != owner.number(1)))
            throw new Conflict("实体 UUID 由另一作用域或代次持有");
        if (present && owner == null) {
            JournalTables.Row location = db.row("SELECT dim,x,z FROM actors WHERE uuid=? AND body IS NOT NULL AND rev=(SELECT max(rev) FROM actors WHERE uuid=?)", uid, uid);
            if (location != null && !scope.id().equals(WorldZones.columnScope(db, new ChunkKey(location.string(0), location.integer(1), location.integer(2)))))
                throw new Conflict("实体仍位于另一权威列");
            db.update("INSERT INTO entity_ownership VALUES (?,?,?,?,?)", current.world(), uid, scope.id(), scope.epoch(), uid);
        }
        if (present && owner != null)
            db.update("UPDATE entity_ownership SET carrier_root_uuid=? WHERE world_id=? AND entity_uuid=? AND carrier_root_uuid<>?",
                uid, current.world(), uid, uid);
        if (!present)
            db.update("DELETE FROM entity_ownership WHERE world_id=? AND owner_scope=? AND scope_epoch=? AND (entity_uuid=? OR carrier_root_uuid=?)",
                current.world(), scope.id(), scope.epoch(), uid, uid);
    }

    static JsonObject dragonFight(JournalTables db, JsonObject args, State current, long through) {
        JsonElement ids = WorldJson.get(args, "ids"), head = WorldJson.get(args, "expectedHead"), epoch = WorldJson.get(args, "expectedEpoch");
        if (!END.equals(string(args, "dim", "")) || !ids.isJsonArray() || ids.getAsJsonArray().size() > 65
            || !jsonInteger(head) || head.getAsLong() < 0 || !jsonInteger(epoch) || epoch.getAsLong() < 0)
            throw new IllegalArgumentException("Invalid End dragon fight actor request");
        if (head.getAsLong() != through || epoch.getAsLong() != current.epoch())
            throw new Conflict("World changed while reading dragon fight actors");
        JsonObject result = new JsonObject();
        for (JsonElement item : ids.getAsJsonArray()) {
            if (!jsonString(item)) throw new IllegalArgumentException("Invalid End dragon fight actor identity");
            String uid = item.getAsString();
            if (uid.length() != 36 || !canonicalUuid(uid).equals(uid) || result.has(uid))
                throw new IllegalArgumentException("Invalid End dragon fight actor identity");
            JournalTables.Row row = db.row("SELECT rev,dim,x,z,body FROM actors WHERE uuid=? AND rev<=? ORDER BY rev DESC LIMIT 1", uid, through);
            JsonElement actor;
            if (row == null) actor = JsonNull.INSTANCE;
            else if (row.bytes(4) == null) actor = object("gone", true);
            else if (!END.equals(row.string(1))) actor = object("gone", true, "moved", true);
            else {
                JsonElement type = WorldJson.get(compressed(row.bytes(4)).getAsJsonObject(), "type");
                if (!jsonString(type) || type.getAsString().isEmpty()) throw new IllegalArgumentException("Invalid authoritative End actor type");
                actor = object("gone", false, "type", type, "x", row.integer(2), "z", row.integer(3), "revision", row.number(0));
            }
            result.add(uid, actor);
        }
        return result;
    }

    static JsonElement arrowAnchor(JournalTables db, ChunkKey key, JsonObject args, long through) {
        for (String field : List.of("blockX", "blockY", "blockZ", "revision"))
            if (!jsonInteger(WorldJson.get(args, field))) throw new IllegalArgumentException("Invalid embedded arrow proof request");
        int x = integer(args, "blockX"), y = integer(args, "blockY"), z = integer(args, "blockZ");
        long revision = number(args, "revision");
        JsonElement supplied = WorldJson.get(args, "actor");
        if (revision <= 0 || y < 0 || y >= 256 || !Objects.equals(Math.floorDiv(x, 16), key.x())
            || !Objects.equals(Math.floorDiv(z, 16), key.z()) || !supplied.isJsonObject())
            throw new IllegalArgumentException("Invalid embedded arrow proof request");
        JsonObject actor = supplied.getAsJsonObject();
        if (!"minecraft:arrow".equals(string(actor, "type", "")) || !VERSIONS.contains(string(actor, "version", ""))
            || !jsonString(WorldJson.get(actor, "arrowAnchor")))
            throw new IllegalArgumentException("Invalid embedded arrow proof request");
        if (WorldTerrain.revision(db, key, through) != revision) return JsonNull.INSTANCE;
        JournalTables.Row current = db.row("SELECT dim,x,z,body FROM actors WHERE uuid=? AND rev<=? ORDER BY rev DESC LIMIT 1",
            canonicalUuid(string(actor, "uuid")), through);
        if (current == null || current.bytes(3) == null || !key.dim().equals(current.string(0))
            || key.x() != current.integer(1) || key.z() != current.integer(2)
            || !compressed(current.bytes(3)).equals(actor))
            return JsonNull.INSTANCE;
        JournalTables.Row section = db.row("""
            SELECT b.body,e.body FROM sections s
            LEFT JOIN blobs b ON b.id=s.blocks LEFT JOIN blobs e ON e.id=s.entities
            WHERE s.dim=? AND s.x=? AND s.z=? AND s.y=? AND s.rev<=? ORDER BY s.rev DESC LIMIT 1
            """, key.bind(y / 16, revision));
        if (section == null || section.bytes(0) == null || section.bytes(1) == null) return JsonNull.INSTANCE;
        int index = (y % 16 * 16 + Math.floorMod(z, 16)) * 16 + Math.floorMod(x, 16);
        if (compressed(section.bytes(1)).getAsJsonArray().get(0).getAsJsonObject().has(Integer.toString(index)))
            return JsonNull.INSTANCE;
        JsonArray blocks = compressed(section.bytes(0)).getAsJsonArray();
        JsonArray palette = blocks.get(0).getAsJsonArray(), runs = blocks.get(1).getAsJsonArray();
        for (int i = 0; i + 1 < runs.size(); i += 2) {
            int count = runs.get(i + 1).getAsInt();
            if (index < count) return palette.get(runs.get(i).getAsInt());
            index -= count;
        }
        throw new IllegalArgumentException("Missing embedded arrow terrain cell");
    }

    static JsonObject batch(JournalTables db, String dim, JsonObject args, State current, long through) {
        JsonArray keys = args.getAsJsonArray("keys");
        long budget = number(args, "budget");
        if (keys.isEmpty() || keys.size() > 128 || budget <= 0 || budget > 8 * 1024 * 1024)
            throw new IllegalArgumentException("Invalid frozen object page batch");
        if (number(args, "expectedHead", through) != through || number(args, "expectedEpoch", current.epoch()) != current.epoch())
            throw new Conflict("World changed while reading frozen object pages");
        JsonArray domains = null, known = null;
        if (args.has("domains")) {
            JsonElement supplied = args.get("domains");
            if (!supplied.isJsonArray() || supplied.getAsJsonArray().size() != keys.size())
                throw new IllegalArgumentException("Invalid frozen object page domains");
            domains = supplied.getAsJsonArray();
            for (JsonElement mask : domains)
                if (!jsonInteger(mask) || mask.getAsLong() < 1 || mask.getAsLong() > 3)
                    throw new IllegalArgumentException("Invalid frozen object page domains");
            supplied = WorldJson.get(args, "knownActors");
            if (!supplied.isJsonNull()) {
                if (!supplied.isJsonArray() || supplied.getAsJsonArray().size() != keys.size())
                    throw new IllegalArgumentException("Invalid frozen actor views");
                known = supplied.getAsJsonArray();
            }
        }
        JsonArray rows = new JsonArray(), views = new JsonArray();
        long used = 0;
        for (int i = 0; i < keys.size(); i++) {
            JsonArray at = keys.get(i).getAsJsonArray();
            ChunkKey key = new ChunkKey(dim, at.get(0).getAsInt(), at.get(1).getAsInt());
            int mask = domains == null ? 3 : domains.get(i).getAsInt();
            JsonElement view = known != null && (mask & 1) != 0 ? actorView(db, key, through) : JsonNull.INSTANCE;
            views.add(view);
            // False denotes an unread domain, null a verified absence, and [] a recorded empty page.
            JsonElement actors = value(false), ticks = value(false);
            if ((mask & 1) != 0) {
                JsonElement old = known == null ? JsonNull.INSTANCE : known.get(i);
                if (!view.isJsonNull() && old.equals(view)) actors = value("reuse");
                else {
                    JsonElement delta = flag(args, "actorDelta") ? actorDelta(db, key, old, view) : JsonNull.INSTANCE;
                    actors = delta.isJsonNull() ? get(db, key, "actors", through) : delta;
                }
            }
            if ((mask & 2) != 0) ticks = get(db, key, "ticks", through);
            JsonArray pages = array(actors, ticks);
            int size = encode(pages).length;
            if (used + size <= budget) {
                rows.add(pages);
                used += size;
            } else rows.add(JsonNull.INSTANCE);
        }
        JsonObject result = object("rows", rows, "bytes", used, "head", through, "epoch", current.epoch());
        if (known != null) result.add("actorViews", views);
        return result;
    }

    private static JsonElement actorView(JournalTables db, ChunkKey key, long through) {
        if (!recorded(db, key, "actors", through))
            return value(-1);
        List<JournalTables.Row> rows = db.rows("SELECT a.uuid,a.rev " + ACTORS_HERE + " ORDER BY a.uuid LIMIT 1025", key.bind(through));
        if (rows.size() > 1024) return JsonNull.INSTANCE;
        JsonArray view = new JsonArray(rows.size());
        for (JournalTables.Row row : rows) view.add(array(row.string(0), row.number(1)));
        return view;
    }

    private static JsonElement actorDelta(JournalTables db, ChunkKey key, JsonElement old, JsonElement current) {
        if (!current.isJsonArray() || current.getAsJsonArray().isEmpty() || !old.isJsonArray()
            || old.getAsJsonArray().size() > 1024) return JsonNull.INSTANCE;
        Map<String,Long> before = new HashMap<>();
        for (JsonElement row : old.getAsJsonArray()) {
            if (!row.isJsonArray()) return JsonNull.INSTANCE;
            JsonArray at = row.getAsJsonArray();
            if (at.size() != 2 || !jsonString(at.get(0)) || !jsonInteger(at.get(1))
                || before.put(at.get(0).getAsString(), at.get(1).getAsLong()) != null) return JsonNull.INSTANCE;
        }
        JsonArray view = current.getAsJsonArray(), delta = new JsonArray();
        for (JsonElement row : view) {
            JsonArray at = row.getAsJsonArray();
            String uid = at.get(0).getAsString();
            long revision = at.get(1).getAsLong();
            if (Objects.equals(before.get(uid), revision)) continue;
            JournalTables.Row actor = db.row("SELECT body FROM actors WHERE uuid=? AND rev=? AND dim=? AND x=? AND z=?",
                uid, revision, key.dim(), key.x(), key.z());
            delta.add(compressed(actor.bytes(0)));
        }
        return delta.size() < view.size() ? object("delta", delta) : JsonNull.INSTANCE;
    }

    private WorldPages() {}
}
