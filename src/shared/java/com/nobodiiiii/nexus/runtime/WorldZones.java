package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.GameVersion;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneBounds;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.WorldStore.*;
import static com.nobodiiiii.nexus.zone.ZoneProtocol.MAIN;

/** 区块列会话的写权栅栏和生命周期。 */
final class WorldZones {
    private static final Set<String> WHOLE_WORLD = Set.of("transfer", "restore", "warmTerrain", "handoff");
    private static final Set<String> QUERIES = Set.of("zoneStatus", "zoneScope", "zonePlayerStatus", "zoneRoot", "zoneRootRead");
    private static final Set<String> MUTATIONS = Set.of("zoneCreate", "zoneActivate", "zoneArmActivation", "zoneCancelActivation",
        "zoneBeginUnlock", "zoneArchive", "zoneDegrade", "zoneReopen", "zoneAbortCreate", "zoneAppendColumn", "zoneUndoAppend", "zoneRemoveColumn", "zonePlayerStart", "zonePlayerStep",
        "zoneEvacuate", "zoneRemountPlayer", "zoneRestoreMainPlayer", "zoneCheckpointPlayer", "zoneCheckpointScope", "zoneRollback", ZonePreparedHandoff.COMMIT);
    private static final String CONTAINS = " dimension=? AND min_cx<=? AND max_cx>? AND min_cz<=? AND max_cz>? ";
    private static final String ACTIVE_ZONE = "state IN ('ACTIVE','DEGRADED','UNLOCKING')";
    static final String SCHEMA = """


        CREATE TABLE zones(
            zone_id TEXT PRIMARY KEY,world_id TEXT NOT NULL,dimension TEXT NOT NULL,
            min_cx INTEGER NOT NULL,max_cx INTEGER NOT NULL,min_cz INTEGER NOT NULL,max_cz INTEGER NOT NULL,
            target_instance_id TEXT NOT NULL,target_version TEXT NOT NULL,profile_fingerprint TEXT NOT NULL,
            scope_epoch INTEGER NOT NULL,state TEXT NOT NULL CHECK(state IN ('CREATING','ACTIVE','UNLOCKING','DEGRADED','ARCHIVED')),
            sealed_root TEXT,dormant_height_root TEXT,created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,
            CHECK(min_cx<max_cx AND min_cz<max_cz));
        CREATE UNIQUE INDEX one_live_zone ON zones(world_id) WHERE state<>'ARCHIVED';
        CREATE TABLE scope_heads(
            root_id TEXT PRIMARY KEY,scope_id TEXT NOT NULL,scope_epoch INTEGER NOT NULL,revision INTEGER NOT NULL,
            dimension TEXT,chunk_x INTEGER,chunk_z INTEGER,column_rev INTEGER,created_at INTEGER NOT NULL);
        CREATE TABLE scope_head_sections(root_id TEXT,y INTEGER,rev INTEGER,PRIMARY KEY(root_id,y)) WITHOUT ROWID;
        CREATE TABLE scope_head_pages(root_id TEXT,kind TEXT,rev INTEGER,PRIMARY KEY(root_id,kind)) WITHOUT ROWID;
        CREATE TABLE scope_head_actors(root_id TEXT,uuid TEXT,rev INTEGER,PRIMARY KEY(root_id,uuid)) WITHOUT ROWID;
        CREATE TABLE scope_head_exclusions(root_id TEXT,dimension TEXT,min_cx INTEGER,max_cx INTEGER,min_cz INTEGER,max_cz INTEGER,
            PRIMARY KEY(root_id,dimension,min_cx,min_cz)) WITHOUT ROWID;
        CREATE TABLE section_sources(dim TEXT,x INTEGER,z INTEGER,y INTEGER,rev INTEGER,version TEXT,instance TEXT,
            PRIMARY KEY(dim,x,z,y,rev)) WITHOUT ROWID;
        CREATE TABLE scope_current(scope_id TEXT PRIMARY KEY,scope_epoch INTEGER NOT NULL,root_id TEXT NOT NULL);
        CREATE TABLE player_sessions(
            player_uuid TEXT PRIMARY KEY,owner_scope TEXT NOT NULL,player_epoch INTEGER NOT NULL,last_input_seq INTEGER NOT NULL,
            state_ref BLOB NOT NULL,inflight_tx_id TEXT,last_safe_main_pos BLOB NOT NULL,updated_at INTEGER NOT NULL,
            phase TEXT NOT NULL,target_scope TEXT,target_scope_epoch INTEGER,source_scope_epoch INTEGER,pending_ref BLOB);
        CREATE TABLE entity_ownership(
            world_id TEXT,entity_uuid TEXT,owner_scope TEXT NOT NULL,scope_epoch INTEGER NOT NULL,carrier_root_uuid TEXT NOT NULL,
            PRIMARY KEY(world_id,entity_uuid)) WITHOUT ROWID;
        CREATE TABLE boundary_mailboxes(
            effect_id TEXT PRIMARY KEY,source_scope TEXT NOT NULL,source_epoch INTEGER NOT NULL,target_scope TEXT NOT NULL,
            scope_epoch INTEGER NOT NULL,dim TEXT NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,
            expected_revision INTEGER NOT NULL,effective_tick INTEGER NOT NULL,kind TEXT NOT NULL,body BLOB NOT NULL,
            root_id TEXT NOT NULL,applied_at INTEGER);
        CREATE INDEX mailbox_delivery ON boundary_mailboxes(target_scope,scope_epoch,effective_tick) WHERE applied_at IS NULL;
        CREATE TABLE idempotency_log(id TEXT PRIMARY KEY,operation TEXT NOT NULL,arguments BLOB NOT NULL,result BLOB NOT NULL);

        """;

    record Scope(String id, long epoch, String owner, String state) { }

    static boolean enabled(JournalTables db) {
        return db.row("PRAGMA user_version").number(0) == ZoneProtocol.SCHEMA;
    }

    static final String COLUMNS = """
        CREATE TABLE zone_columns(zone_id TEXT NOT NULL,x INTEGER NOT NULL,z INTEGER NOT NULL,PRIMARY KEY(zone_id,x,z));
        CREATE TABLE scope_head_zone_columns(root_id TEXT NOT NULL,x INTEGER NOT NULL,z INTEGER NOT NULL,PRIMARY KEY(root_id,x,z));
        """;

    static void enableColumns(JournalTables db, State current) {
        if (enabled(db)) return;
        db.database.schema = ZoneProtocol.SCHEMA;
        root(db, MAIN, 1, current.head(), null);
    }
    static boolean operation(String op) {
        return op.startsWith("zone");
    }

    static boolean writes(String op) {
        return !QUERIES.contains(op);
    }

    static JsonElement operate(JournalTables db, String op, JsonObject args, String request, State current) {
        requireProtocol(args);
        if (!QUERIES.contains(op) && !MUTATIONS.contains(op)) throw new Conflict("未知时区操作 " + op);
        if (!enabled(db)) {
            // 查询普通世界时不启用时区。
            if (op.equals("zoneStatus")) return object("schema", 3, "protocol", 6, "zones", new JsonArray());
            if (!op.equals("zoneCreate")) throw new Conflict("此世界尚未启用时区");
            WorldStore.writer(current, args);
            enableColumns(db, current);
        }
        if (!writes(op)) return query(db, op, args, current);

        String id = requireUuid(request);
        if (op.equals(ZonePreparedHandoff.COMMIT)) {
            WorldStore.writer(current, args);
            if (number(args, "preparedHandoff", 0) != ZoneProtocol.PREPARED_HANDOFF)
                throw new Conflict("未协商原生快路径");
        }
        byte[] digest = sha256(encode(args));
        JournalTables.Row receipt = db.row("SELECT operation,arguments,result FROM idempotency_log WHERE id=?", id);
        if (receipt != null) {
            if (!op.equals(receipt.string(0)) || !Arrays.equals(digest, receipt.bytes(1)))
                throw new Conflict("时区请求标识已用于不同操作");
            return parse(receipt.bytes(2));
        }
        JsonElement result = switch (op) {
            case "zoneCreate", "zoneActivate", "zoneArmActivation", "zoneCancelActivation", "zoneBeginUnlock", "zoneArchive", "zoneAppendColumn", "zoneUndoAppend", "zoneRemoveColumn",
                 "zoneDegrade", "zoneReopen", "zoneAbortCreate" -> {
                WorldStore.writer(current, args);
                yield lifecycle(db, op, args, current);
            }
            case "zonePlayerStart", "zonePlayerStep", "zoneEvacuate", "zoneRemountPlayer", "zoneRestoreMainPlayer" -> {
                WorldStore.writer(current, args);
                yield WorldZoneActors.player(db, op, args, current);
            }
            case ZonePreparedHandoff.COMMIT -> WorldZoneActors.commitPrepared(db, args, id, current);
            case "zoneCheckpointPlayer" -> {
                Scope lease = writer(db, current, args, true);
                yield WorldZoneActors.checkpoint(db, args, lease);
            }
            case "zoneCheckpointScope" -> {
                Scope lease = writer(db, current, args, true);
                ChunkKey column = null;
                if (!MAIN.equals(lease.id)) {
                    String zone = lease.id.substring(5);
                    column = columns(db, zone, db.row("SELECT dimension FROM zones WHERE zone_id=?", zone).string(0)).get(0);
                }
                yield rootInfo(db, root(db, lease.id, lease.epoch, current.head(), column));
            }
            case "zoneRollback" -> {
                WorldStore.writer(current, args);
                yield rollback(db, args, current);
            }
            default -> throw new IllegalArgumentException("Unknown zone operation");
        };
        db.update("INSERT INTO idempotency_log VALUES (?,?,?,?)", id, op, digest, encode(result));
        return result;
    }

    private static JsonElement query(JournalTables db, String op, JsonObject args, State current) {
        return switch (op) {
            case "zoneStatus" -> status(db, current);
            case "zoneScope" -> {
                Scope scope = scope(db, current, string(args, "scopeId"));
                yield object("scopeId", scope.id, "scopeEpoch", scope.epoch, "owner", scope.owner,
                    "epoch", current.epoch(), "state", scope.state);
            }
            case "zoneRoot" -> rootInfo(db, string(args, "rootId"));
            case "zoneRootRead" -> readRoot(db, args);
            case "zonePlayerStatus" -> WorldZoneActors.playerStatus(db, args);





            default -> throw new IllegalArgumentException("Unknown zone query");
        };
    }

    static void requireProtocol(JsonObject args) {
        if (!jsonInteger(get(args, "zoneProtocol")) || number(args, "zoneProtocol") != ZoneProtocol.VERSION)
            throw new Conflict("此世界的时区需要 Epoch Nexus 协议 " + ZoneProtocol.VERSION);
    }

    static String requireUuid(String candidate) {
        String id = canonicalUuid(candidate);
        if (!id.equals(candidate)) throw new IllegalArgumentException("Invalid zone UUID");
        return id;
    }

    static void checkUnscopedAccess(JournalTables db, String op, JsonObject args) {
        if (!enabled(db) || db.row("SELECT 1 FROM zones WHERE state<>'ARCHIVED'") == null) return;
        requireProtocol(args);
        if (WHOLE_WORLD.contains(op)) throw new Conflict("运行中的时区占用世界写权，无法交接或还原整世界");
    }

    static Scope scope(JournalTables db, State world, String id) {
        ZoneProtocol.requireScope(id);
        if (MAIN.equals(id)) {
            JournalTables.Row main = db.row("SELECT scope_epoch FROM scope_current WHERE scope_id=?", MAIN);
            return new Scope(MAIN, main.number(0), world.owner(), "ACTIVE");
        }
        JournalTables.Row row = db.row("""
            SELECT z.scope_epoch,z.target_instance_id,z.state,z.sealed_root,s.root_id
            FROM zones z LEFT JOIN scope_current s ON s.scope_id=('zone:' || z.zone_id) WHERE z.zone_id=?
            """, id.substring(5));
        if (row == null) throw new Conflict("时区作用域不存在");
        String state = row.string(2);
        if (state.equals("ACTIVE") && row.number(0) == 2 && row.string(4) != null && row.string(4).equals(row.string(3)))
            state = "ACTIVATING";
        return new Scope(id, row.number(0), row.string(1), state);
    }

    static Scope writer(JournalTables db, State world, JsonObject args, boolean allowUnlocking) {
        requireProtocol(args);
        Scope lease = scope(db, world, string(args, "scopeId"));
        if (lease.epoch != number(args, "scopeEpoch", -1) || lease.owner.isEmpty() || !lease.owner.equals(string(args, "owner", "")))
            throw new Conflict("时区写权代次已失效");
        if (MAIN.equals(lease.id)) WorldStore.writer(world, args);
        if (!lease.state.equals("ACTIVE") && !(allowUnlocking && lease.state.equals("UNLOCKING")))
            throw new Conflict("时区当前不可写");
        return lease;
    }

    static String columnScope(JournalTables db, ChunkKey key) {
        JournalTables.Row row = db.row("SELECT z.zone_id FROM zones z JOIN zone_columns c USING(zone_id) WHERE " + ACTIVE_ZONE
            + " AND dimension=? AND c.x=? AND c.z=?", key.dim(), key.x(), key.z());
        return row == null ? MAIN : "zone:" + row.string(0);
    }

    static Scope columnWriter(JournalTables db, State world, JsonObject args, ChunkKey key) {
        boolean scoped = enabled(db) && (args.has("scopeId") || db.row("SELECT 1 FROM zones WHERE state<>'ARCHIVED'") != null);
        if (!scoped) {
            WorldStore.writer(world, args);
            return null;
        }
        Scope lease = writer(db, world, args, true);
        if (!lease.id.equals(columnScope(db, key))) throw new Conflict("只读邻列不可写入权威库");
        return lease;
    }

    static void limitBatch(JsonObject args, int count) {
        if (args.has("scopeId") && count > WorldWriteLanes.MAX_BULK_COLUMNS)
            throw new IllegalArgumentException("时区后台写入每个事务最多 4 列");
    }

    static void checkBulkBudget(JournalTables db, JsonObject args, int completed) {
        if (completed > 0 && args.has("scopeId") && db.bulkBudgetUsed())
            throw new Conflict("后台批写用完事务预算，请缩小分片后重试");
    }

    static void updated(JournalTables db, Scope lease, ChunkKey key, long revision) {
        if (lease != null) root(db, lease.id, lease.epoch, revision, MAIN.equals(lease.id) ? null : key);
    }

    static void terrainVersion(JournalTables db, Scope scope, JsonObject manifest) {
        if (scope == null || MAIN.equals(scope.id)) return;
        String version = db.row("SELECT target_version FROM zones WHERE zone_id=?", scope.id.substring(5)).string(0);
        if (!version.equals(string(manifest, "version")) || !scope.owner.equals(string(manifest, "instance")))
            throw new Conflict("时区地形来源与目标实例不一致");
        for (JsonElement ref : manifest.getAsJsonArray("refs")) {
            int y = ref.getAsJsonArray().get(0).getAsInt();
            if (!nativeSection(version, y)) throw new Conflict("时区版本不能覆盖休眠高度区段");
        }
    }

    static boolean nativeSection(String version, int section) {
        return GameVersion.height(version).includes(section);
    }

    private static JsonObject lifecycle(JournalTables db, String op, JsonObject args, State current) {
        String id = requireUuid(string(args, "zoneId")), scope = "zone:" + id;
        long now = System.currentTimeMillis();
        if (op.equals("zoneCreate")) {
            int x = integer(args, "chunkX"), z = integer(args, "chunkZ");
            String target = string(args, "targetInstanceId"), version = string(args, "targetVersion"), fingerprint = string(args, "profileFingerprint");
            if (target.isBlank() || target.equals(current.owner()) || !GameVersion.supports(version, GameVersion.Feature.COLUMNS) || fingerprint.isBlank()
                || !OVERWORLD.equals(string(args, "dimension", OVERWORLD)))
                throw new IllegalArgumentException("时区只支持主世界单列，且目标实例与配置指纹必须有效");
            if (db.row("SELECT 1 FROM zones WHERE state<>'ARCHIVED'") != null)
                throw new Conflict("当前世界已有一个未归档的时区");
            db.update("INSERT INTO zones VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", id, current.world(), OVERWORLD,
                x, Math.addExact(x, 1), z, Math.addExact(z, 1), target, version, fingerprint, 1, "CREATING", null, null, now, now);
            db.update("INSERT INTO zone_columns VALUES (?,?,?)", id, x, z);
            return status(db, current);
        }

        JournalTables.Row row = db.row("SELECT state,scope_epoch,dimension,min_cx,min_cz,target_version,profile_fingerprint FROM zones WHERE zone_id=?", id);
        if (row == null || row.number(1) != number(args, "scopeEpoch", -1)) throw new Conflict("时区创建或切换操作的代次已失效");
        String from = row.string(0);
        var members = columns(db, id, row.string(2));
        ChunkKey key = members.get(0);
        if (op.equals("zoneAppendColumn") || op.equals("zoneUndoAppend") || op.equals("zoneRemoveColumn"))
            return changeColumns(db, op, args, current, scope(db, current, scope), key.dim(), row.string(5), row.string(6));
        if (op.equals("zoneArmActivation") || op.equals("zoneCancelActivation")) {
            if (!scope(db, current, scope).state.equals("ACTIVATING")
                    || WorldTerrain.revision(db, key, current.head()) != number(args, "expectedRevision", -1))
                throw new Conflict("时区列修订已变化或已获准开始模拟");
            if (op.equals("zoneArmActivation")) {
                root(db, scope, row.number(1), current.head(), key);
                return status(db, current);
            }
        }
        if (op.equals("zoneBeginUnlock") && scope(db, current, scope).state.equals("ACTIVATING"))
            throw new Conflict("正在安装原生时区列，须完成或取消激活");
        String next = switch (op) {
            case "zoneActivate" -> transition(from, "CREATING", "ACTIVE");
            case "zoneBeginUnlock" -> transition(from, "ACTIVE", "UNLOCKING");
            case "zoneArchive" -> transition(from, "UNLOCKING", "ARCHIVED");
            case "zoneAbortCreate" -> transition(from, "CREATING", "ARCHIVED");
            case "zoneCancelActivation" -> transition(from, "ACTIVE", "ARCHIVED");
            case "zoneDegrade" -> {
                if (!from.equals("ACTIVE") && !from.equals("UNLOCKING")) throw new Conflict("不能降级当前状态的时区");
                yield "DEGRADED";
            }
            case "zoneReopen" -> transition(from, "DEGRADED", "ACTIVE");
            default -> throw new AssertionError(op);
        };
        long epoch = op.equals("zoneBeginUnlock") ? row.number(1) : Math.addExact(row.number(1), 1);
        if (op.equals("zoneActivate") || op.equals("zoneReopen")) {
            if (!row.string(6).equals(string(args, "profileFingerprint", ""))
                || WorldTerrain.revision(db, key, current.head()) != number(args, "expectedRevision", -1))
                throw new Conflict("时区预热期间配置或区块修订已变化");
            if (op.equals("zoneActivate") && number(args, "expectedRevision", -1) == 0)
                throw new Conflict("激活时区前必须先封存原生区块");
        }
        if (op.equals("zoneArchive") && db.row("SELECT 1 FROM player_sessions WHERE owner_scope=? OR target_scope=?", scope, scope) != null)
            throw new Conflict("时区仍有玩家");
        if (op.equals("zoneArchive") && members.size() != 1) throw new Conflict("请先逐列释放其余区块");
        if (op.equals("zoneArchive") && WorldTerrain.revision(db, key, current.head()) != number(args, "expectedRevision", -1))
            throw new Conflict("封存后的时区修订已变化，请重新验收最终状态");

        db.update("UPDATE zones SET state=?,scope_epoch=?,updated_at=? WHERE zone_id=?", next, epoch, now, id);
        if (!op.equals("zoneAbortCreate")) {
            String saved = root(db, scope, epoch, current.head(), key);
            if (op.equals("zoneActivate")) {
                var height = GameVersion.height(row.string(5));
                String dormant = height.minY() <= ZoneBounds.MIN_BOX_Y && height.maxY() >= ZoneBounds.MAX_BOX_Y ? null : saved;
                db.update("UPDATE zones SET sealed_root=?,dormant_height_root=? WHERE zone_id=?", saved, dormant, id);
            }
            if (!op.equals("zoneBeginUnlock")) {
                Scope main = scope(db, current, MAIN);
                long mainEpoch = Math.addExact(main.epoch, 1);
                String mainRoot = root(db, MAIN, mainEpoch, current.head(), null);
                db.update("UPDATE entity_ownership SET scope_epoch=? WHERE owner_scope=?", mainEpoch, MAIN);

            }
            Scope recipient = next.equals("ARCHIVED") ? scope(db, current, MAIN) : new Scope(scope, epoch, "", next);
            for (ChunkKey column : columns(db, id, key.dim())) reassignColumnActors(db, column, recipient, current);
        }
        return status(db, current);
    }

    private static JsonObject changeColumns(JournalTables db, String op, JsonObject args, State world, Scope scope,
                                            String dimension, String version, String fingerprint) {
        boolean append = op.equals("zoneAppendColumn");
        boolean undo = op.equals("zoneUndoAppend");
        if (!(append || undo ? "ACTIVE" : "UNLOCKING").equals(scope.state)
            || !GameVersion.supports(version, GameVersion.Feature.COLUMNS)
            || !fingerprint.equals(string(args, "profileFingerprint", "")))
            throw new Conflict("时区状态、目标版本或配置已变化");
        if (db.row("SELECT 1 FROM player_sessions WHERE phase<>'READY' LIMIT 1") != null)
            throw new Conflict("玩家越界事务尚未完成");
        String id = scope.id.substring(5);
        int x = integer(args, "chunkX"), z = integer(args, "chunkZ");
        new com.nobodiiiii.nexus.bridge.ChunkKey(x, z);
        ChunkKey column = new ChunkKey(dimension, x, z);
        List<ChunkKey> existing = columns(db, id, dimension);
        if (append && existing.contains(column)) throw new Conflict("区块 (" + x + ", " + z + ") 已在当前时区中");
        if (!append && (!existing.contains(column) || existing.size() == 1)) throw new Conflict("指定列无法单独移出当前时区");
        if (append && existing.size() >= ZoneBounds.MAX_COLUMNS) throw new Conflict("时区列数已达上限 " + ZoneBounds.MAX_COLUMNS);
        long expected = number(args, "expectedRevision", -1);
        long revision = WorldTerrain.revision(db, column, world.head());
        if (revision < 1 || !undo && revision != expected)
            throw new Conflict("封存后的时区列修订已变化");
        JsonObject addition = null;
        if (undo) {
            var receipt = db.row("SELECT result FROM idempotency_log WHERE id=? AND operation='zoneAppendColumn'",
                requireUuid(string(args, "appendRequest")));
            if (receipt != null) addition = parse(receipt.bytes(0)).getAsJsonObject().getAsJsonObject("addition");
            if (addition == null || !id.equals(string(addition, "zoneId")) || number(addition, "scopeEpoch", -1) != scope.epoch
                || integer(addition, "chunkX") != x || integer(addition, "chunkZ") != z)
                throw new Conflict("撤销操作与本次新增列回执不符");
        }
        if (append) db.update("INSERT INTO zone_columns VALUES (?,?,?)", id, x, z);
        else db.update("DELETE FROM zone_columns WHERE zone_id=? AND x=? AND z=?", id, x, z);
        long epoch = Math.addExact(scope.epoch, 1), mainEpoch = Math.addExact(scope(db, world, MAIN).epoch, 1);
        if (append) addition = object("zoneId", id, "scopeEpoch", epoch, "chunkX", x, "chunkZ", z);
        if (append && args.has("safePosition")) {
            var safe = args.getAsJsonObject("safePosition");
            if (!dimension.equals(string(safe, "dimension")) || columns(db, id, dimension).contains(new ChunkKey(dimension,
                ZoneBounds.chunk(get(safe, "x").getAsDouble()), ZoneBounds.chunk(get(safe, "z").getAsDouble()))))
                throw new Conflict("新增列的紧急撤离落点仍在时区内");
            String player = requireUuid(string(args, "playerUuid"));
            var saved = db.row("SELECT last_safe_main_pos FROM player_sessions WHERE player_uuid=?", player);
            if (saved == null) throw new Conflict("未找到新增列的玩家安全位置");
            addition.addProperty("playerUuid", player);
            addition.add("previousSafe", parse(saved.bytes(0)));
            db.update("UPDATE player_sessions SET last_safe_main_pos=? WHERE player_uuid=?", WorldZoneActors.safePosition(args), player);
        } else if (undo && addition.has("previousSafe")) {
            db.update("UPDATE player_sessions SET last_safe_main_pos=? WHERE player_uuid=?",
                encode(addition.get("previousSafe")), string(addition, "playerUuid"));
        }
        var anchor = columns(db, id, dimension).get(0);
        db.update("UPDATE zones SET state='ACTIVE',scope_epoch=?,updated_at=? WHERE zone_id=?", epoch, System.currentTimeMillis(), id);
        root(db, MAIN, mainEpoch, world.head(), null);
        root(db, scope.id, epoch, world.head(), anchor);
        db.update("UPDATE entity_ownership SET scope_epoch=? WHERE owner_scope=?", mainEpoch, MAIN);
        db.update("UPDATE entity_ownership SET scope_epoch=? WHERE owner_scope=?", epoch, scope.id);
        reassignColumnActors(db, column, append ? new Scope(scope.id, epoch, scope.owner, "ACTIVE") : scope(db, world, MAIN), world);
        var result = status(db, world);
        if (append) result.add("addition", addition);
        if (undo) result.addProperty("restoredRevision", revision);
        return result;
    }

    static List<ChunkKey> columns(JournalTables db, String id, String dimension) {
        return db.rows("SELECT x,z FROM zone_columns WHERE zone_id=? ORDER BY x,z", id)
            .stream().map(row -> new ChunkKey(dimension, row.integer(0), row.integer(1))).toList();
    }

    static void initialPlayerActivation(JournalTables db, State world, Scope target, long epoch, long revision, boolean commit) {
        if (!target.state.equals("ACTIVATING") || target.epoch != epoch || revision < 1)
            throw new Conflict("时区首位玩家的激活代次已失效");
        JournalTables.Row row = db.row("SELECT dimension,min_cx,min_cz FROM zones WHERE zone_id=?", target.id.substring(5));
        if (row == null) throw new Conflict("时区首位玩家没有已登记的区块");
        ChunkKey column = new ChunkKey(row.string(0), row.integer(1), row.integer(2));
        if (WorldTerrain.revision(db, column, world.head()) != revision) throw new Conflict("时区首位玩家的原生封存修订已改变");
        if (commit) root(db, target.id, epoch, world.head(), column);
    }

    private static void reassignColumnActors(JournalTables db, ChunkKey key, Scope scope, State world) {
        db.update("""
            UPDATE entity_ownership SET owner_scope=?,scope_epoch=? WHERE world_id=? AND carrier_root_uuid IN (
                SELECT a.uuid FROM actors a WHERE a.dim=? AND a.x=? AND a.z=? AND a.body IS NOT NULL
                AND a.rev=(SELECT max(b.rev) FROM actors b WHERE b.uuid=a.uuid AND b.rev<=?)
            )
            """, scope.id, scope.epoch, world.world(), key.dim(), key.x(), key.z(), world.head());
        db.update("""
            INSERT INTO entity_ownership(world_id,entity_uuid,owner_scope,scope_epoch,carrier_root_uuid)
            SELECT ?,a.uuid,?,?,a.uuid FROM actors a WHERE a.dim=? AND a.x=? AND a.z=? AND a.body IS NOT NULL
            AND a.rev=(SELECT max(b.rev) FROM actors b WHERE b.uuid=a.uuid AND b.rev<=?)
            ON CONFLICT(world_id,entity_uuid) DO UPDATE SET owner_scope=excluded.owner_scope,scope_epoch=excluded.scope_epoch
            """, world.world(), scope.id, scope.epoch, key.dim(), key.x(), key.z(), world.head());
    }

    private static String transition(String current, String expected, String next) {
        if (!expected.equals(current)) throw new Conflict("时区状态已变化，无法执行该操作");
        return next;
    }

    private static JsonObject rollback(JournalTables db, JsonObject args, State current) {
        String scopeId = string(args, "scopeId"), id = string(args, "rootId");
        Scope scope = scope(db, current, scopeId);
        if (!scope.state.equals("DEGRADED") || scope.epoch != number(args, "scopeEpoch", -1))
            throw new Conflict("只能复原当前代次的故障时区");
        if (db.row("SELECT 1 FROM player_sessions WHERE owner_scope=? OR target_scope=?", scopeId, scopeId) != null)
            throw new Conflict("时区回滚之前须完成玩家撤离和在途恢复");
        JournalTables.Row pinned = db.row("SELECT dimension,chunk_x,chunk_z,column_rev,revision FROM scope_heads WHERE root_id=? AND scope_id=?", id, scopeId);
        if (pinned == null) throw new Conflict("时区检查点根不可用");
        var currentColumns = columns(db, scopeId.substring(5), OVERWORLD);
        long revision = db.row("SELECT clock+1 FROM @world").number(0);
        if (pinned.string(0) != null) {
            ChunkKey key = new ChunkKey(pinned.string(0), pinned.integer(1), pinned.integer(2));
            if (!currentColumns.contains(key) || pinned.number(3) == 0) throw new Conflict("该检查点区块已不属于当前时区");
            restoreColumn(db, key, id, pinned.number(3), revision, current.head());
        } else {
            var members = db.rows("SELECT x,z FROM scope_head_zone_columns WHERE root_id=? ORDER BY x,z", id).stream()
                .map(row -> new ChunkKey(OVERWORLD, row.integer(0), row.integer(1))).toList();
            if (!members.equals(currentColumns)) throw new Conflict("时区检查点的成员列已变化");
            for (var member : members) {
                String exact = root(db, scopeId, scope.epoch, pinned.number(4), member, false);
                long columnRevision = WorldTerrain.revision(db, member, pinned.number(4));
                if (columnRevision == 0) throw new Conflict("时区检查点缺少封存列");
                restoreColumn(db, member, exact, columnRevision, revision, current.head());
            }
        }
        db.update("UPDATE @world SET clock=?,head=?", revision, revision);
        long epoch = Math.addExact(scope.epoch, 1);
        db.update("UPDATE zones SET scope_epoch=?,updated_at=? WHERE zone_id=?", epoch, System.currentTimeMillis(), scopeId.substring(5));
        db.update("DELETE FROM entity_ownership WHERE owner_scope=?", scopeId);
        var restored = state(db);
        for (var member : currentColumns) reassignColumnActors(db, member, new Scope(scopeId, epoch, scope.owner, scope.state), restored);
        return rootInfo(db, root(db, scopeId, epoch, revision, currentColumns.get(0)));
    }

    private static void restoreColumn(JournalTables db, ChunkKey key, String root, long columnRevision, long revision, long head) {
        WorldTerrain.restoreRoot(db, key, root, columnRevision, revision, head);
        WorldPages.restoreRoot(db, key, root, revision, head);
    }

    private static String root(JournalTables db, String scope, long epoch, long revision, ChunkKey key) {
        return root(db, scope, epoch, revision, key, true);
    }

    private static String root(JournalTables db, String scope, long epoch, long revision, ChunkKey key, boolean latest) {
        List<ChunkKey> group = !latest || key == null || MAIN.equals(scope) ? List.of() : columns(db, scope.substring(5), key.dim());
        if (group.size() > 1) key = null;
        String id = UUID.randomUUID().toString();
        long column = key == null ? 0 : WorldTerrain.revision(db, key, revision);
        db.update("INSERT INTO scope_heads VALUES (?,?,?,?,?,?,?,?,?)", id, scope, epoch, revision,
            key == null ? null : key.dim(), key == null ? null : key.x(), key == null ? null : key.z(), column, System.currentTimeMillis());
        if (key != null) {
            db.update("""
                INSERT INTO scope_head_sections SELECT ?,y,max(rev) FROM sections
                WHERE dim=? AND x=? AND z=? AND rev<=? GROUP BY y
                """, id, key.dim(), key.x(), key.z(), revision);
            db.update("""
                INSERT INTO scope_head_pages SELECT ?,kind,max(rev) FROM pages
                WHERE dim=? AND x=? AND z=? AND rev<=? GROUP BY kind
                """, id, key.dim(), key.x(), key.z(), revision);
            db.update("""
                INSERT INTO scope_head_actors SELECT ?,a.uuid,a.rev FROM actors a WHERE a.dim=? AND a.x=? AND a.z=?
                AND a.body IS NOT NULL AND a.rev=(SELECT max(b.rev) FROM actors b WHERE b.uuid=a.uuid AND b.rev<=?)
                """, id, key.dim(), key.x(), key.z(), revision);
        } else if (MAIN.equals(scope)) {
            db.update("INSERT INTO scope_head_exclusions SELECT ?,dimension,c.x,c.x+1,c.z,c.z+1 FROM zones JOIN zone_columns c USING(zone_id) WHERE " + ACTIVE_ZONE, id);
        } else {
            for (ChunkKey columnKey : group)
                db.update("INSERT INTO scope_head_zone_columns VALUES (?,?,?)", id, columnKey.x(), columnKey.z());
        }
        if (latest) db.update("INSERT OR REPLACE INTO scope_current VALUES (?,?,?)", scope, epoch, id);
        return id;
    }

    private static JsonObject rootInfo(JournalTables db, String id) {
        JournalTables.Row row = db.row("SELECT scope_id,scope_epoch,revision,dimension,chunk_x,chunk_z,column_rev FROM scope_heads WHERE root_id=?", id);
        if (row == null) throw new Conflict("时区检查点根不可用");
        JsonArray sections = new JsonArray(), pages = new JsonArray(), actors = new JsonArray();
        db.rows("SELECT y,rev FROM scope_head_sections WHERE root_id=? ORDER BY y", id).forEach(r -> sections.add(array(r.values())));
        db.rows("SELECT kind,rev FROM scope_head_pages WHERE root_id=? ORDER BY kind", id).forEach(r -> pages.add(array(r.values())));
        db.rows("SELECT uuid,rev FROM scope_head_actors WHERE root_id=? ORDER BY uuid", id).forEach(r -> actors.add(array(r.values())));
        JsonArray excluded = new JsonArray();
        db.rows("SELECT dimension,min_cx,max_cx,min_cz,max_cz FROM scope_head_exclusions WHERE root_id=? ORDER BY dimension,min_cx,min_cz", id)
            .forEach(r -> excluded.add(array(r.values())));
        return object("rootId", id, "scopeId", row.string(0), "scopeEpoch", row.number(1), "revision", row.number(2),
            "dimension", row.string(3), "chunkX", row.values()[4], "chunkZ", row.values()[5], "columnRevision", row.number(6),
            "sections", sections, "pages", pages, "actors", actors, "excludedColumns", excluded,
            "columns", rootColumns(db, id));
    }

    private static JsonArray rootColumns(JournalTables db, String id) {
        JsonArray result = new JsonArray();
        db.rows("SELECT x,z FROM scope_head_zone_columns WHERE root_id=? ORDER BY x,z", id).forEach(row -> result.add(array(row.values())));
        return result;
    }

    private static JsonObject readRoot(JournalTables db, JsonObject args) {
        String id = string(args, "rootId");
        JournalTables.Row row = db.row("SELECT dimension,chunk_x,chunk_z,column_rev,revision,scope_id FROM scope_heads WHERE root_id=?", id);
        if (row == null) throw new Conflict("作用域检查点根不可用");
        int low = integer(args, "minSection"), high = integer(args, "maxSection");
        if (row.string(0) == null) {
            ChunkKey key = new ChunkKey(string(args, "dimension"), integer(args, "x"), integer(args, "z"));
            if (!MAIN.equals(row.string(5)) && (!OVERWORLD.equals(key.dim())
                || db.row("SELECT 1 FROM scope_head_zone_columns WHERE root_id=? AND x=? AND z=?", id, key.x(), key.z()) == null))
                throw new Conflict("该区块列未包含在此时区检查点中");
            if (db.row("SELECT 1 FROM scope_head_exclusions WHERE root_id=? AND " + CONTAINS,
                id, key.dim(), key.x(), key.x(), key.z(), key.z()) != null)
                throw new Conflict("该区块列属于此检查点的时区作用域");
            long revision = row.number(4);
            return object("terrain", WorldTerrain.read(db, key, low, high, revision),
                "ticks", WorldPages.get(db, key, "ticks", revision), "actors", WorldPages.get(db, key, "actors", revision));
        }
        if (row.number(3) == 0) throw new Conflict("此时区列的检查点根不可用");
        ChunkKey key = new ChunkKey(row.string(0), row.integer(1), row.integer(2));
        return object("terrain", WorldTerrain.readRoot(db, key, low, high, row.number(3), id),
            "ticks", WorldPages.readRoot(db, key, id, "ticks"), "actors", WorldPages.readRoot(db, key, id, "actors"));
    }

    private static JsonObject status(JournalTables db, State world) {
        JsonArray zones = new JsonArray();
        for (JournalTables.Row row : db.rows("""
            SELECT zone_id,dimension,min_cx,max_cx,min_cz,max_cz,target_instance_id,target_version,profile_fingerprint,
            scope_epoch,state,sealed_root,dormant_height_root FROM zones ORDER BY created_at,zone_id
            """)) {
            JsonArray listed = new JsonArray();
            var members = columns(db, row.string(0), row.string(1));
            for (ChunkKey column : members) listed.add(array(column.x(), column.z()));
            var first = members.get(0);
            zones.add(object("zoneId", row.string(0), "dimension", row.string(1), "minChunkX", first.x(), "maxChunkX", first.x() + 1,
                "minChunkZ", first.z(), "maxChunkZ", first.z() + 1, "targetInstanceId", row.string(6), "targetVersion", row.string(7),
                "mountChunkX", row.integer(2), "mountChunkZ", row.integer(4),
                "profileFingerprint", row.string(8), "scopeEpoch", row.number(9), "state", row.string(10),
                "sealedRoot", row.string(11), "dormantHeightRoot", row.string(12), "columns", listed));
        }
        JsonObject roots = new JsonObject();
        for (JournalTables.Row row : db.rows("SELECT scope_id,scope_epoch,root_id FROM scope_current ORDER BY scope_id"))
            roots.add(row.string(0), object("scopeEpoch", row.number(1), "rootId", row.string(2)));
        WorldWriteLanes.Metrics metrics = db.writeMetrics();
        JsonElement queues = metrics == null ? JsonNull.INSTANCE : object("controlDepth", metrics.controlDepth(), "bulkDepth", metrics.bulkDepth(),
            "peakControlDepth", metrics.peakControlDepth(), "peakBulkDepth", metrics.peakBulkDepth(), "maxControlWaitNanos", metrics.maxControlWaitNanos(),
            "maxControlSlotNanos", metrics.maxControlSlotNanos(), "maxBulkSlotNanos", metrics.maxBulkSlotNanos(), "slowBulkSlots", metrics.slowBulkSlots());
        return object("schema", ZoneProtocol.SCHEMA, "protocol", ZoneProtocol.VERSION, "worldId", world.world(),
            "zones", zones, "scopeHeads", roots, "writeQueues", queues);
    }

    private WorldZones() {}
}
