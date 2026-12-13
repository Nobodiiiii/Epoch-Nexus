package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.util.List;
import java.util.UUID;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;
import static com.nobodiiiii.nexus.runtime.WorldStore.*;
import static com.nobodiiiii.nexus.runtime.WorldZones.requireUuid;
import static com.nobodiiiii.nexus.zone.ZoneProtocol.MAIN;

/** 跨界事务日志中的玩家状态与持久边界邮箱。 */
final class WorldZoneActors {
    private record Player(ZoneProtocol.PlayerAuthority authority, byte[] state, byte[] safe, Long targetEpoch, Long sourceEpoch, byte[] pending) {}

    static JsonObject checkpoint(JournalTables db, JsonObject args, WorldZones.Scope lease) {

        String id = requireUuid(string(args, "playerUuid"));
        Player existing = load(db, id);
        if (existing == null || existing.authority.playerEpoch != number(args, "playerEpoch", -1)
            || !existing.authority.scope.equals(lease.id())
            || existing.authority.phase != ZoneProtocol.Phase.READY && existing.authority.phase != ZoneProtocol.Phase.COMMITTED)
            throw new Conflict("玩家封存的写权或阶段已失效");
        var custody = string(parse(existing.state).getAsJsonObject(), "inventoryLoan", "");
        var request = string(args, "inventoryLoan", "");
        var nextCustody = string(args.getAsJsonObject("state"), "inventoryLoan", "");
        if (!custody.isEmpty() && !custody.equals(request) || !nextCustody.isEmpty() && !nextCustody.equals(request))
            throw new Conflict("玩家背包的远程借用尚未归还");
        byte[] state = payload(args, "state");
        return store(db, id, new Player(existing.authority, state, existing.safe, existing.targetEpoch,
            existing.sourceEpoch, existing.pending));
    }

    static JsonObject player(JournalTables db, String op, JsonObject args, State world) {
        String id = requireUuid(string(args, "playerUuid"));
        Player old = load(db, id);
        if (op.equals("zonePlayerStart")) {
            if (old != null) throw new Conflict("玩家权威会话已经存在");

            Player initial = new Player(ZoneProtocol.PlayerAuthority.ready(MAIN, 1, -1), payload(args, "state"), safePosition(args), null, null, null);
            return store(db, id, initial);
        }
        if (old == null || old.authority.playerEpoch != number(args, "playerEpoch", -1)) throw new Conflict("玩家写权代次已失效");
        if (op.equals("zoneRestoreMainPlayer")) {
            if (db.row("SELECT 1 FROM zones WHERE state IN ('ACTIVE','UNLOCKING') LIMIT 1") != null)
                throw new Conflict("恢复主区玩家之前必须封闭上次会话的时区租约");
            if (old.authority.scope.equals(MAIN) && old.authority.phase == ZoneProtocol.Phase.READY)
                return playerResult(old);
            byte[] latest = old.pending == null ? old.state : old.pending;
            var saved = parse(latest).getAsJsonObject();
            if (saved.has("inventoryLoan")) saved.addProperty("inventoryLoanEpoch", old.authority.playerEpoch);
            byte[] restored = stationaryAt(saved, parse(old.safe).getAsJsonObject());
            return store(db, id, new Player(ZoneProtocol.PlayerAuthority.ready(MAIN,
                Math.addExact(old.authority.playerEpoch, 1), old.authority.lastInputSeq), restored, old.safe, null, null, null));
        }
        if (parse(old.state).getAsJsonObject().has("inventoryLoan")) throw new Conflict("玩家背包的远程借用尚未归还");
        if (op.equals("zoneRemountPlayer")) {
            if (old.authority.phase == ZoneProtocol.Phase.FENCED || old.authority.phase == ZoneProtocol.Phase.PREPARED)
                throw new Conflict("重开前需撤销尚未提交的玩家交接");
            WorldZones.Scope lease = WorldZones.scope(db, world, old.authority.scope);
            requireLive(lease, number(args, "targetScopeEpoch", -1), false);
            UUID crossing = UUID.fromString(requireUuid(string(args, "crossingId")));
            var opened = new ZoneProtocol.PlayerAuthority(old.authority.scope, Math.addExact(old.authority.playerEpoch, 1),
                old.authority.lastInputSeq, crossing, old.authority.scope, ZoneProtocol.Phase.RECOVERING);
            return store(db, id, new Player(opened, old.state, old.safe, lease.epoch(), lease.epoch(), null));
        }
        if (op.equals("zoneEvacuate")) {
            if (MAIN.equals(old.authority.scope) || !WorldZones.scope(db, world, old.authority.scope).state().equals("DEGRADED"))
                throw new Conflict("只有故障时区内的玩家可以紧急撤离");
            JsonObject safe = parse(old.safe).getAsJsonObject(), recovered = parse(old.state).getAsJsonObject();
            for (String field : List.of("dimension", "x", "y", "z")) recovered.add(field, safe.get(field));
            recovered.remove("zoneRemainder");

            UUID evacuation = UUID.fromString(requireUuid(string(args, "crossingId")));
            var pending = new ZoneProtocol.PlayerAuthority(MAIN, Math.addExact(old.authority.playerEpoch, 1),
                old.authority.lastInputSeq, evacuation, MAIN, ZoneProtocol.Phase.RECOVERING);
            return store(db, id, new Player(pending, encode(recovered), old.safe, WorldZones.scope(db, world, MAIN).epoch(), null, null));
        }
        UUID crossing = UUID.fromString(requireUuid(string(args, "crossingId")));
        try { return store(db, id, step(db, args, world, old, crossing)); }
        catch (IllegalStateException failure) { throw new Conflict(failure.getMessage()); }
    }

    static JsonObject commitPrepared(JournalTables db, JsonObject args, String request, State world) {
        var seal = ZonePreparedHandoff.SourceSealed.read(args.getAsJsonObject("seal"));
        var prepared = ZonePreparedHandoff.TargetPrepared.read(args.getAsJsonObject("prepared"));
        var ticket = seal.ticket();
        String id = requireUuid(string(args, "playerUuid"));
        if (!prepared.matches(seal) || !ticket.crossing().toString().equals(request) || !ticket.player().toString().equals(id))
            throw new Conflict("封存凭据与目标准备回执不匹配");
        var source = WorldZones.scope(db, world, ticket.source().scope());
        var target = WorldZones.scope(db, world, ticket.target().scope());
        requireLive(source, ticket.source().scopeEpoch(), false);
        requireLive(target, ticket.target().scopeEpoch(), false);
        if (!source.owner().equals(ticket.source().instance()) || !target.owner().equals(ticket.target().instance()))
            throw new Conflict("准备票据的实例已失去作用域写权");
        Player old = load(db, id);
        if (old == null || old.authority.playerEpoch != ticket.playerEpoch() || !old.authority.scope.equals(source.id())
            || old.authority.phase != ZoneProtocol.Phase.READY || seal.finalInputSeq() < old.authority.lastInputSeq
            || parse(old.state).getAsJsonObject().has("inventoryLoan"))
            throw new Conflict("准备票据的源玩家写权已变化");
        JsonObject snapshot = seal.snapshot();
        if (!id.equals(string(snapshot, "playerUuid", "")) || !snapshot.equals(playerState(snapshot)))
            throw new Conflict("封存快照缺少可恢复的玩家状态");
        byte[] state = encode(snapshot);
        byte[] safe = MAIN.equals(source.id()) && args.has("safePosition") ? safePosition(args) : old.safe;
        var next = old.authority.commitPrepared(ticket.crossing(), target.id(), seal.finalInputSeq());
        writePlayer(db, id, new Player(next, state, safe, target.epoch(), source.epoch(), null));
        return new ZonePreparedHandoff.Receipt(ticket.crossing(), next.playerEpoch, next.lastInputSeq, seal.snapshotHash()).json();
    }

    private static Player step(JournalTables db, JsonObject args, State world, Player old, UUID crossing) {
        ZoneProtocol.PlayerAuthority authority = old.authority;
        return switch (string(args, "step")) {
            case "fence" -> {

                WorldZones.Scope source = WorldZones.scope(db, world, authority.scope);
                WorldZones.Scope target = WorldZones.scope(db, world, string(args, "targetScope"));
                requireLive(source, number(args, "sourceScopeEpoch"), true);
                long targetEpoch = number(args, "targetScopeEpoch");
                if (flag(args, "initialActivation") && MAIN.equals(source.id()) && !MAIN.equals(target.id()))
                    WorldZones.initialPlayerActivation(db, world, target, targetEpoch, number(args, "expectedRevision"), false);
                else requireLive(target, targetEpoch, false);
                if (MAIN.equals(source.id()) == MAIN.equals(target.id())) throw new Conflict("越界两端必须分别属于主区和时区");
                byte[] safe = MAIN.equals(source.id()) && args.has("safePosition") ? safePosition(args) : old.safe;
                var fenced = authority.fence(crossing, target.id(), number(args, "inputSeq"));
                yield new Player(fenced, old.state, safe, targetEpoch, source.epoch(), payload(args, "state"));
            }
            case "prepare" -> {
                var prepared = authority.prepare(crossing);

                yield new Player(prepared, old.state, old.safe, old.targetEpoch, old.sourceEpoch, old.pending);
            }
            case "commit" -> {
                ZoneProtocol.PlayerAuthority next = authority.commit(crossing);
                requireLive(WorldZones.scope(db, world, authority.scope), old.sourceEpoch, true);
                WorldZones.Scope target = WorldZones.scope(db, world, authority.target);
                if (flag(args, "initialActivation") && MAIN.equals(authority.scope) && !MAIN.equals(target.id()))
                    WorldZones.initialPlayerActivation(db, world, target, old.targetEpoch, number(args, "expectedRevision"), true);
                else requireLive(target, old.targetEpoch, false);
                yield new Player(next, old.pending,
                    old.safe, old.targetEpoch, old.sourceEpoch, null);
            }
            case "recover" -> new Player(authority.recover(crossing), old.state, old.safe, old.targetEpoch, old.sourceEpoch, null);
            case "resume" -> {
                var target = WorldZones.scope(db, world, authority.scope);
                requireLive(target, number(args, "targetScopeEpoch"), true);
                var ready = authority.resume(crossing, number(args, "inputSeq"));
                yield new Player(ready, old.state, old.safe, null, null, null);
            }
            case "abort" -> {
                var restored = authority.abort(crossing);

                yield new Player(restored, old.state, old.safe, null, null, null);
            }
            case "finishArrival", "returnUnfocused" -> {
                if (old.sourceEpoch == null || !crossing.equals(authority.crossingId)
                    || authority.phase != ZoneProtocol.Phase.COMMITTED && authority.phase != ZoneProtocol.Phase.RECOVERING)
                    throw new Conflict("玩家交接已结算，不能更改前台接续");
                requireLive(WorldZones.scope(db, world, authority.scope), old.targetEpoch, false);
                if (string(args, "step").equals("finishArrival"))
                    yield new Player(ZoneProtocol.PlayerAuthority.ready(authority.scope, authority.playerEpoch, authority.lastInputSeq),
                        old.state, old.safe, null, null, null);
                String sourceScope = string(args, "sourceScope");
                var source = WorldZones.scope(db, world, sourceScope);
                if (sourceScope.equals(authority.scope)) throw new Conflict("回退必须回到越界前的作用域");
                requireLive(source, old.sourceEpoch, false);
                byte[] from = safePosition(args);
                yield new Player(ZoneProtocol.PlayerAuthority.ready(sourceScope, Math.addExact(authority.playerEpoch, 1),
                    authority.lastInputSeq), stationaryAt(parse(old.state).getAsJsonObject(), parse(from).getAsJsonObject()),
                    MAIN.equals(sourceScope) ? from : old.safe, null, null, null);
            }
            case "finishEvacuation" -> {
                if (!MAIN.equals(authority.scope) || authority.phase != ZoneProtocol.Phase.RECOVERING
                    || !crossing.equals(authority.crossingId) || old.sourceEpoch != null)
                    throw new Conflict("没有等待确认的时区撤离");
                requireLive(WorldZones.scope(db, world, MAIN), old.targetEpoch, false);
                yield new Player(ZoneProtocol.PlayerAuthority.ready(MAIN, authority.playerEpoch, authority.lastInputSeq),
                    old.state, old.safe, null, null, null);
            }
            case "finishUnlockReturn" -> {
                WorldZones.Scope source = WorldZones.scope(db, world, string(args, "sourceScope"));
                if (!source.state().equals("UNLOCKING") || old.sourceEpoch == null || old.sourceEpoch != source.epoch()
                    || !MAIN.equals(authority.scope) || authority.phase != ZoneProtocol.Phase.COMMITTED || !crossing.equals(authority.crossingId))
                    throw new Conflict("没有匹配的时区解锁迁回事务");
                var target = WorldZones.scope(db, world, MAIN);
                requireLive(target, old.targetEpoch, false);
                yield new Player(ZoneProtocol.PlayerAuthority.ready(MAIN, authority.playerEpoch, authority.lastInputSeq),
                    old.state, old.safe, null, null, null);
            }
            default -> throw new IllegalArgumentException("Unknown player crossing step");
        };
    }

    private static void requireLive(WorldZones.Scope scope, Long epoch, boolean allowUnlocking) {
        if (epoch == null || scope.epoch() != epoch || !scope.state().equals("ACTIVE") && !(allowUnlocking && scope.state().equals("UNLOCKING")))
            throw new Conflict("玩家交接端的作用域代次已失效或不可用");
    }

    private static byte[] stationaryAt(JsonObject state, JsonObject position) {
        for (String field : List.of("dimension", "x", "y", "z"))
            if (position.has(field)) state.add(field, position.get(field));
        for (String field : List.of("vx", "vy", "vz", "fall")) state.addProperty(field, 0);
        state.remove("zoneRemainder");
        return encode(state);
    }

    static byte[] safePosition(JsonObject args) {
        JsonObject pos = args.getAsJsonObject("safePosition");
        for (String field : List.of("x", "y", "z")) {
            JsonElement coordinate = get(pos, field);
            if (!jsonNumber(coordinate) || !Double.isFinite(coordinate.getAsDouble())) throw new IllegalArgumentException("Invalid main safe position");
        }
        if (!jsonString(get(pos, "dimension")) || string(pos, "dimension").isBlank()) throw new IllegalArgumentException("Invalid main safe dimension");
        return encode(pos);
    }

    static byte[] payload(JsonObject args, String field) {
        JsonElement body = get(args, field);
        if (!body.isJsonObject()) throw new IllegalArgumentException("Missing zone state payload");
        byte[] packed = encode(playerState(body));
        if (packed.length > 4 * 1024 * 1024) throw new IllegalArgumentException("Zone state payload exceeds 4 MiB");
        return packed;
    }

    private static Player load(JournalTables db, String id) {
        JournalTables.Row row = db.row("""
            SELECT owner_scope,player_epoch,last_input_seq,inflight_tx_id,target_scope,phase,state_ref,last_safe_main_pos,
                target_scope_epoch,source_scope_epoch,pending_ref
            FROM player_sessions WHERE player_uuid=?
            """, id);
        if (row == null) return null;
        UUID crossing = row.string(3) == null ? null : UUID.fromString(row.string(3));
        return new Player(new ZoneProtocol.PlayerAuthority(row.string(0), row.number(1), row.number(2), crossing,
            row.string(4), ZoneProtocol.Phase.valueOf(row.string(5))), row.bytes(6), row.bytes(7),
            (Long) row.values()[8], (Long) row.values()[9], row.bytes(10));
    }

    private static JsonObject store(JournalTables db, String id, Player player) {
        writePlayer(db, id, player);
        return playerResult(player);
    }

    private static void writePlayer(JournalTables db, String id, Player player) {
        ZoneProtocol.PlayerAuthority a = player.authority;
        db.update("""
            INSERT OR REPLACE INTO player_sessions(player_uuid,owner_scope,player_epoch,last_input_seq,state_ref,inflight_tx_id,last_safe_main_pos,
                updated_at,phase,target_scope,target_scope_epoch,source_scope_epoch,pending_ref) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """, id, a.scope, a.playerEpoch, a.lastInputSeq,
            player.state, a.crossingId == null ? null : a.crossingId.toString(), player.safe, System.currentTimeMillis(),
            a.phase.name(), a.target, player.targetEpoch, player.sourceEpoch, player.pending);
    }

    static JsonElement playerStatus(JournalTables db, JsonObject args) {
        Player player = load(db, requireUuid(string(args, "playerUuid")));
        return player == null ? value(null) : playerResult(player);
    }

    private static JsonObject playerResult(Player player) {
        ZoneProtocol.PlayerAuthority a = player.authority;
        return object("ownerScope", a.scope, "playerEpoch", a.playerEpoch, "lastInputSeq", a.lastInputSeq,
            "crossingId", a.crossingId == null ? null : a.crossingId.toString(), "phase", a.phase.name(), "targetScope", a.target,
            "targetScopeEpoch", player.targetEpoch, "sourceScopeEpoch", player.sourceEpoch,
            "lastSafeMainPosition", parse(player.safe), "state", playerState(parse(player.state)),
            "pendingState", player.pending == null ? null : playerState(parse(player.pending)));
    }

    private static JsonObject playerState(JsonElement state) {
        JsonObject snapshot = state.getAsJsonObject().deepCopy();
        for (String field : List.of("riding", "ridingTransfer", "itemUse", "mining")) snapshot.remove(field);
        return snapshot;
    }

    private WorldZoneActors() {}
}
