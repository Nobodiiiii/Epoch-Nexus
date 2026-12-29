package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** 普通世界和区块列会话的权威日志。 */
public final class WorldStore {
    public static final String DATABASE = "world.nxj";
    static final String OVERWORLD = "minecraft:overworld";
    static final String END = "minecraft:the_end";
    static final String SCHEMA = """
        CREATE TABLE IF NOT EXISTS @world(
            id TEXT PRIMARY KEY, owner TEXT NOT NULL DEFAULT '', epoch INTEGER NOT NULL DEFAULT 0,
            clock INTEGER NOT NULL DEFAULT 0, head INTEGER NOT NULL DEFAULT 0,
            transaction_id TEXT NOT NULL DEFAULT '', selected TEXT, definition BLOB);
        CREATE TABLE IF NOT EXISTS blobs(id BLOB PRIMARY KEY, body BLOB NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS columns_history(
            dim TEXT, x INTEGER, z INTEGER, rev INTEGER, version TEXT, instance TEXT, origin TEXT,
            PRIMARY KEY(dim,x,z,rev)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS sections(
            dim TEXT, x INTEGER, z INTEGER, y INTEGER, rev INTEGER, blocks BLOB, biomes BLOB, entities BLOB,
            PRIMARY KEY(dim,x,z,y,rev)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS generated(dim TEXT,x INTEGER,z INTEGER,PRIMARY KEY(dim,x,z)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS portal_environment(
            dim TEXT PRIMARY KEY, epoch INTEGER NOT NULL, body BLOB NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS pages(
            kind TEXT,dim TEXT,x INTEGER,z INTEGER,rev INTEGER,body BLOB,
            PRIMARY KEY(kind,dim,x,z,rev)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS actors(
            uuid TEXT, rev INTEGER, dim TEXT,x INTEGER,z INTEGER, body BLOB,
            PRIMARY KEY(uuid,rev)) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS actor_locations ON actors(dim,x,z);
        CREATE TABLE IF NOT EXISTS stages(id TEXT PRIMARY KEY, body BLOB NOT NULL);
        CREATE TABLE IF NOT EXISTS checkpoints(
            id TEXT PRIMARY KEY, rev INTEGER NOT NULL, owner TEXT NOT NULL, epoch INTEGER NOT NULL, snapshot BLOB NOT NULL);
        CREATE TABLE IF NOT EXISTS map_counter(
            slot INTEGER PRIMARY KEY CHECK(slot=1), high_water INTEGER NOT NULL CHECK(high_water BETWEEN -1 AND 2147483647));
        CREATE TABLE IF NOT EXISTS handoffs(id TEXT PRIMARY KEY, body BLOB NOT NULL);
        CREATE TABLE IF NOT EXISTS receipts(id TEXT PRIMARY KEY, epoch INTEGER, result BLOB);
        """;
    private static final Set<String> SHADOW_READS = Set.of(
        "state", "snapshot", "inspect", "recordedPages", "getPage", "getObjectPages", "revisions",
        "revisionChanges", "revision", "discarded", "read", "origins", "arrowAnchorState", "dragonFightActors");
    private static final Set<String> WRITES = Set.of("transfer", "commit", "save", "restore", "handoff", "mark",
        "definition", "putPage", "putPages", "putPagesWithDormantActors", "putPortalEnvironment");
    private static final Set<String> WRITES_WITHOUT_RECEIPTS = Set.of("mark", "definition", "putPortalEnvironment");
    private static final Set<String> BULK = Set.of("commit", "mark", "putPage", "putPages", "putPagesWithDormantActors", "putPortalEnvironment");
    private static final Set<String> BULK_ZONE = Set.of("zoneCheckpointPlayer", "zoneCheckpointScope", "zoneRootRead");
    private static final Set<String> UNPINNED_READS = Set.of("state", "snapshot", "inspect");
    private static final Set<String> WORLD_FILE_FIELDS = Set.of("sequence", "mapHighWater", "maps", "scoreboard");

    public static final class Conflict extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        Conflict(String message) { super(message); }
    }

    record ChunkKey(String dim, Integer x, Integer z) {
        Object[] bind(Object... extra) {
            Object[] args = new Object[3 + extra.length];
            args[0] = dim;
            args[1] = x;
            args[2] = z;
            System.arraycopy(extra, 0, args, 3, extra.length);
            return args;
        }
    }

    record State(String world, String owner, long epoch, long head, String transaction, String selected) {
        JsonObject json() {
            return object("worldId", world, "owner", owner, "epoch", epoch, "head", head,
                "transactionId", transaction, "selected", selected);
        }
    }

    record Checkpoint(String id, long revision, String owner, long epoch, byte[] snapshot) {}

    static JournalTables connect(Path root) { return connect(root, null); }

    static JournalTables connect(Path root, WorldWriteLanes writeLanes) {
        var db = new JournalTables(root.resolve(DATABASE), writeLanes);
        try {
            db.schema(SCHEMA, WorldZones.SCHEMA, WorldZones.COLUMNS);
            return db;
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }
    static void initialize(Path root, String world) throws IOException {
        try (var ignored = open(root, world)) { }
    }

    static JournalTables open(Path root, String world) throws IOException {
        if (!canonicalUuid(world).equals(world)) throw new IllegalArgumentException("Invalid world identity");
        Files.createDirectories(root);
        JournalTables db = connect(root);
        try {
            db.transaction(true, () -> {
                JournalTables.Row row = db.row("SELECT id FROM @world");
                if (row != null && !world.equals(row.string(0))) throw new IllegalArgumentException("Mismatched world database");
                if (row == null) db.update("INSERT INTO @world(id) VALUES (?)", world);
                return null;
            });
            return db;
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }

    static String canonicalUuid(String input) {
        String hex = input.replace("urn:", "").replace("uuid:", "").replaceAll("^[{}]+|[{}]+$", "").replace("-", "");
        if (!hex.matches("[0-9a-fA-F]{32}")) throw new IllegalArgumentException("Invalid UUID");
        return (hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-"
            + hex.substring(16, 20) + "-" + hex.substring(20)).toLowerCase(Locale.ROOT);
    }

    static State state(JournalTables db) {
        JournalTables.Row row = db.row("SELECT id,owner,epoch,head,transaction_id,selected FROM @world");
        return new State(row.string(0), row.string(1), row.number(2), row.number(3), row.string(4), row.string(5));
    }

    static void writer(State current, JsonObject args) {
        String owner = string(args, "owner", "");
        if (owner.isEmpty() || !current.owner.equals(owner) || current.epoch != number(args, "epoch", -1))
            throw new Conflict("Writer lease expired");
    }

    static JsonElement operate(JournalTables db, String op, JsonObject args, String request, Predicate<String> coordinatorAlive) {
        if (args.has("shadowCheckpoint") && !SHADOW_READS.contains(op))
            throw new Conflict("A private projection cannot publish to the shared world");
        if (op.equals("stage")) return value(WorldTerrain.stage(db, args.getAsJsonObject("chunk"), args));
        if (WorldZones.operation(op))
            return db.transaction(WorldZones.writes(op), BULK_ZONE.contains(op), () -> WorldZones.operate(db, op, args, request, state(db)));
        boolean writes = WRITES.contains(op);
        List<WorldPages.Prepared> pages = WorldPages.prepare(op, args);
        return db.transaction(writes, writes ? BULK.contains(op) : !op.equals("state"), () -> {
            WorldZones.checkUnscopedAccess(db, op, args);
            State current = state(db);
            long through = boundary(db, op, args, current);
            if (writes) {
                JournalTables.Row receipt = db.row("SELECT result FROM receipts WHERE id=?", request);
                if (receipt != null) return parse(receipt.bytes(0));
            }
            if (op.equals("handoff")) return handoff(db, args.getAsJsonObject("transaction"), request, current.epoch);
            ChunkKey key = new ChunkKey(string(args, "dimension", OVERWORLD), coordinate(args, "x"), coordinate(args, "z"));
            JsonElement result = dispatch(db, op, args, current, through, key, coordinatorAlive, pages);
            if (writes && !WRITES_WITHOUT_RECEIPTS.contains(op))
                db.update("INSERT INTO receipts VALUES (?,?,?)", request, current.epoch, encode(result));
            return result;
        });
    }

    private static Integer coordinate(JsonObject args, String name) {
        return get(args, name).isJsonNull() ? null : integer(args, name);
    }

    private static long boundary(JournalTables db, String op, JsonObject args, State current) {
        if (args.has("shadowRevision") && !args.has("shadowCheckpoint"))
            throw new Conflict("Missing projection identity on read boundary");
        if (UNPINNED_READS.contains(op)) return current.head;
        if (args.has("shadowRevision")) {
            JsonElement bound = args.get("shadowRevision");
            if (!jsonInteger(bound) || bound.getAsLong() < 0 || bound.getAsLong() > current.head
                || number(args, "shadowEpoch", -1) != current.epoch)
                throw new Conflict("Private projection read boundary is stale");
            return bound.getAsLong();
        }
        String checkpoint = string(args, "shadowCheckpoint", "");
        if (checkpoint.isEmpty()) return current.head;
        JournalTables.Row pinned = db.row("SELECT rev FROM checkpoints WHERE id=?", checkpoint);
        if (pinned == null || pinned.number(0) > current.head)
            throw new Conflict("Private projection baseline is no longer available");
        return pinned.number(0);
    }

    private static JsonElement dispatch(JournalTables db, String op, JsonObject args, State current, long through,
                                        ChunkKey key, Predicate<String> coordinatorAlive, List<WorldPages.Prepared> pages) {
        return switch (op) {
            case "state" -> current.json();
            case "definition" -> {
                writer(current, args);
                try {
                    yield WorldDefinition.remember(db, Path.of(string(args, "source")), get(args, "profile"));
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
            case "warmTerrain" -> WorldTerrain.detached(db, string(args, "checkpoint"), string(args, "version"));
            case "portalSections" -> WorldTerrain.portalSections(db, args, current);
            case "putPortalEnvironment" -> {
                WorldTerrain.putEnvironment(db, args, current);
                yield JsonNull.INSTANCE;
            }
            case "recordedPages" -> WorldPages.recorded(db, key.dim, args, through);
            case "getPage" -> WorldPages.get(db, key, string(args, "kind"), through);
            case "arrowAnchorState" -> WorldPages.arrowAnchor(db, key, args, through);
            case "dragonFightActors" -> WorldPages.dragonFight(db, args, current, through);
            case "getObjectPages" -> WorldPages.batch(db, key.dim, args, current, through);
            case "putPages", "putPagesWithDormantActors" -> {
                for (int i = 0; i < pages.size(); i++) {
                    WorldZones.checkBulkBudget(db, args, i);
                    WorldPages.put(db, pages.get(i), args, current);
                }
                yield flag(args, "reportRevision") ? value(state(db).head) : value(true);
            }
            case "putPage" -> value(WorldPages.put(db, pages.get(0), args, current));
            case "revisionChanges" -> WorldTerrain.revisionChanges(db, key.dim, get(args, "keys"), through);
            case "revisions" -> {
                JsonArray keys = args.getAsJsonArray("keys");
                if (keys.size() > 8192) throw new IllegalArgumentException("Too many requested chunk revisions");
                JsonArray revisions = new JsonArray(keys.size());
                for (JsonElement item : keys) {
                    JsonArray at = item.getAsJsonArray();
                    revisions.add(WorldTerrain.revision(db, new ChunkKey(key.dim, at.get(0).getAsInt(), at.get(1).getAsInt()), through));
                }
                yield revisions;
            }
            case "revision" -> value(WorldTerrain.revision(db, key, through));
            case "discarded" -> value(WorldTerrain.column(db, key, through) == null
                && string(args, "shadowCheckpoint", "").isEmpty() && !args.has("shadowRevision")
                && db.row("SELECT 1 FROM generated WHERE dim=? AND x=? AND z=?", key.bind()) != null);
            case "mark" -> {
                WorldZones.columnWriter(db, current, args, key);
                db.update("INSERT OR IGNORE INTO generated VALUES (?,?,?)", key.bind());
                yield value(true);
            }
            case "read" -> WorldTerrain.read(db, key, integer(args, "minSection"), integer(args, "maxSection"), through);
            case "origins" -> {
                JsonArray origins = new JsonArray();
                for (JournalTables.Row row : db.rows("""
                    SELECT x,z,origin FROM columns_history WHERE dim=? AND x BETWEEN ? AND ?
                    AND z BETWEEN ? AND ? AND rev<=? GROUP BY x,z ORDER BY x,z LIMIT 32769
                    """, key.dim, integer(args, "x0"), integer(args, "x1"), integer(args, "z0"), integer(args, "z1"), through))
                    origins.add(array(row.values()));
                yield origins;
            }
            case "transfer" -> transfer(db, args, current, coordinatorAlive).json();
            case "commit" -> value(WorldTerrain.commit(db, args, current));
            case "save" -> value(save(db, args, current));
            case "snapshot", "inspect", "restore" -> checkpointOperation(db, op, args, current);
            case "lastHandoff" -> {
                JournalTables.Row row = db.row("SELECT body FROM handoffs ORDER BY rowid DESC LIMIT 1");
                yield row == null ? JsonNull.INSTANCE : parse(row.bytes(0));
            }
            default -> throw new IllegalArgumentException("Unknown world operation");
        };
    }

    private static State transfer(JournalTables db, JsonObject args, State current, Predicate<String> coordinatorAlive) {
        String checkpointId = string(args, "checkpoint", "");
        Checkpoint checkpoint = checkpointId.isEmpty() ? null : findCheckpoint(db, checkpointId);
        if (!checkpointId.isEmpty() && checkpoint == null) throw new Conflict("Handoff checkpoint is unavailable");
        long old = number(args, "expected");
        String owner = string(args, "owner"), handoff = string(args, "transactionId", "");
        boolean replay = !handoff.isEmpty() && owner.equals(current.owner) && old + 1 == current.epoch
            && handoff.equals(current.transaction);
        JournalTables.Row row = handoff.isEmpty() ? null : db.row("SELECT body FROM handoffs WHERE id=?", handoff);
        JsonObject tx = row == null ? new JsonObject() : parse(row.bytes(0)).getAsJsonObject();
        if (flag(args, "hot")) {
            String source = string(args, "source", "");
            if (checkpoint == null || !current.world.equals(string(tx, "worldId", "")) || !source.equals(string(tx, "source", ""))
                || !owner.equals(string(tx, "target", "")) || owner.equals(source) || !checkpoint.owner.equals(source)
                || checkpoint.epoch != old || number(tx, "sourceEpoch", -1) != old || !checkpointId.equals(string(tx, "checkpoint", "")))
                throw new Conflict("Hot transfer does not match its sealed source transaction");
            if (!replay && (!"PARKING".equals(string(tx, "stage", "")) || !current.owner.equals(source)
                || !checkpointId.equals(current.selected) || current.head != checkpoint.revision))
                throw new Conflict("Hot transfer does not match the sealed source checkpoint");
        }
        if (replay) return current;
        if (current.epoch != old) throw new Conflict("Stale lease transfer");
        if (handoff.isEmpty() && coordinatorAlive != null && coordinatorAlive.test(current.world))
            throw new Conflict("A live coordinator still owns this world session");
        if (checkpoint != null) db.update("UPDATE @world SET selected=?", checkpointId);
        db.update("UPDATE @world SET owner=?,epoch=epoch+1,transaction_id=?", owner, handoff);
        if (row != null) {
            tx.addProperty("stage", owner.equals(string(tx, "target")) ? "MOUNTING" : "RETURNING");
            tx.addProperty("owner", owner);
            db.update("UPDATE handoffs SET body=? WHERE id=?", encode(tx), handoff);
        }
        return state(db);
    }

    static Checkpoint findCheckpoint(JournalTables db, String id) {
        JournalTables.Row row = db.row("SELECT id,rev,owner,epoch,snapshot FROM checkpoints WHERE id=?", id);
        return row == null ? null : new Checkpoint(row.string(0), row.number(1), row.string(2), row.number(3), row.bytes(4));
    }

    private static JsonElement checkpointOperation(JournalTables db, String op, JsonObject args, State current) {
        Checkpoint saved = findCheckpoint(db, string(args, "id"));
        if (saved == null) throw new IllegalArgumentException("Unknown world checkpoint");
        if (op.equals("snapshot")) return checkpointSnapshot(db, saved);
        if (op.equals("inspect")) return object("worldId", current.world, "sourceEpoch", saved.epoch,
            "sourceInstance", saved.owner, "terrainRoot", Long.toString(saved.revision));
        writer(current, args);
        if (!saved.id.equals(current.selected)) throw new Conflict("Restart requires the selected checkpoint");
        checkpointSnapshot(db, saved);
        if (current.head != saved.revision) {
            if (WorldZones.enabled(db) && db.row("SELECT 1 FROM scope_heads WHERE revision>? LIMIT 1", saved.revision) != null)
                throw new Conflict("检查点早于已封存的时区修订，须先保存合并后的世界");
            for (String table : Set.of("sections", "pages", "actors", "columns_history"))
                db.update("DELETE FROM " + table + " WHERE rev>?", saved.revision);
            db.update("UPDATE @world SET head=?", saved.revision);
        }
        return value(true);
    }

    private static JsonObject handoff(JournalTables db, JsonObject transaction, String request, long epoch) {
        String id = string(transaction, "transactionId");
        JournalTables.Row row = db.row("SELECT body FROM handoffs WHERE id=?", id);
        if (row != null) {
            JsonObject previous = parse(row.bytes(0)).getAsJsonObject();
            if (terminal(previous)) return previous;
        }
        byte[] body = encode(transaction);
        db.update("INSERT OR REPLACE INTO handoffs VALUES (?,?)", id, body);
        db.update("INSERT INTO receipts VALUES (?,?,?)", request, epoch, body);
        return transaction;
    }

    static boolean terminal(JsonObject transaction) {
        String stage = string(transaction, "stage");
        return stage.equals("COMMITTED") || stage.equals("ABORTED");
    }

    private static String save(JournalTables db, JsonObject args, State current) {
        writer(current, args);
        long revision = Long.parseLong(string(args, "root"));
        if (revision < 0 || revision > current.head) throw new Conflict("Invalid checkpoint terrain boundary");
        JsonObject snapshot = args.getAsJsonObject("snapshot");
        JsonObject files = checkpointFiles(snapshot);
        validateWorldFiles(files);
        JsonObject extras = snapshot.getAsJsonObject("extras");
        boolean retainFiles = false;
        if (current.selected != null) {
            Checkpoint saved = findCheckpoint(db, current.selected);
            JsonObject previous = checkpointSnapshot(db, saved);
            JsonObject priorSettings = get(previous, "settings").isJsonObject() ? previous.getAsJsonObject("settings").getAsJsonObject("values") : null;
            JsonObject settings = snapshot.getAsJsonObject("settings");
            settings.add("values", merge(priorSettings, settings.getAsJsonObject("values")));
            snapshot.add("playerExtensions", merge(previous.getAsJsonObject("playerExtensions"), snapshot.getAsJsonObject("playerExtensions")));
            JsonObject known = checkpointFiles(previous);
            retainFiles = revision < saved.revision || number(known, "captureEpoch") == current.epoch
                && number(files, "sequence") <= number(known, "sequence");
            if (retainFiles) extras.add("worldFiles", known);
        }
        if (!retainFiles) {
            long high = Math.max(mapHighWater(db), number(files, "mapHighWater"));
            db.update("INSERT OR REPLACE INTO map_counter(slot,high_water) VALUES (1,?)", high);
            JsonObject captured = files.deepCopy();
            captured.addProperty("mapHighWater", high);
            captured.addProperty("captureEpoch", current.epoch);
            extras.add("worldFiles", captured);
        }
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO checkpoints VALUES (?,?,?,?,?)", id, revision, current.owner, current.epoch, compress(encode(snapshot)));
        db.update("UPDATE @world SET selected=?", id);
        return id;
    }

    private static JsonObject merge(JsonObject previous, JsonObject next) {
        JsonObject result = previous == null ? new JsonObject() : previous.deepCopy();
        if (next != null) next.entrySet().forEach(item -> result.add(item.getKey(), item.getValue()));
        return result;
    }

    static JsonObject checkpointSnapshot(JournalTables db, Checkpoint checkpoint) {
        JsonObject snapshot = compressed(checkpoint.snapshot).getAsJsonObject();
        JsonObject files = checkpointFiles(snapshot);
        if (!jsonInteger(get(files, "captureEpoch")) || !jsonInteger(get(files, "mapHighWater")))
            throw new IllegalArgumentException("Invalid persisted world file dataset");
        files.addProperty("mapHighWater", Math.max(number(files, "mapHighWater"), mapHighWater(db)));
        return snapshot;
    }

    private static JsonObject checkpointFiles(JsonObject snapshot) {
        JsonElement schema = get(snapshot, "schema");
        if (!jsonInteger(schema) || schema.getAsLong() != 3)
            throw new IllegalArgumentException("Unsupported Epoch Nexus checkpoint schema");
        JsonElement extras = get(snapshot, "extras");
        JsonElement files = extras.isJsonObject() ? get(extras.getAsJsonObject(), "worldFiles") : JsonNull.INSTANCE;
        if (!files.isJsonObject()) throw new IllegalArgumentException("Checkpoint requires a world file dataset");
        return files.getAsJsonObject();
    }

    private static long mapHighWater(JournalTables db) {
        JournalTables.Row row = db.row("SELECT high_water FROM map_counter WHERE slot=1");
        return row == null ? -1 : row.number(0);
    }

    private static void validateWorldFiles(JsonObject files) {
        if (!files.keySet().equals(WORLD_FILE_FIELDS)) throw new IllegalArgumentException("Invalid world file checkpoint");
        JsonElement sequence = files.get("sequence"), high = files.get("mapHighWater"), board = files.get("scoreboard"), maps = files.get("maps");
        if (!jsonInteger(sequence) || sequence.getAsLong() <= 0 || !jsonInteger(high) || high.getAsLong() < -1
            || high.getAsLong() > Integer.MAX_VALUE || !maps.isJsonObject() || !jsonString(board))
            throw new IllegalArgumentException("Invalid map counter or scoreboard checkpoint");
        String scoreboard = board.getAsString();
        int size = scoreboard.codePointCount(0, scoreboard.length());
        if (size > 4 * 1024 * 1024 || !scoreboard.startsWith("{") || !scoreboard.endsWith("}"))
            throw new IllegalArgumentException("Invalid map counter or scoreboard checkpoint");
        for (var entry : maps.getAsJsonObject().entrySet()) {
            String id = entry.getKey();
            if (!id.matches("0|[1-9][0-9]{0,9}") || Long.parseLong(id) > high.getAsLong() || !jsonString(entry.getValue()))
                throw new IllegalArgumentException("Invalid world map checkpoint entry");
            String packed = entry.getValue().getAsString();
            if (packed.isEmpty() || packed.length() > 256 * 1024 || packed.length() % 4 != 0 || !packed.matches("[A-Za-z0-9+/]+={0,2}"))
                throw new IllegalArgumentException("Invalid world map checkpoint entry");
            size += packed.length();
            if (size > 36 * 1024 * 1024) throw new IllegalArgumentException("World file checkpoint is too large");
        }
    }

    private WorldStore() {}
}
