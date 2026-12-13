package com.nobodiiiii.nexus.box;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZonePlayerHandoff;
import com.nobodiiiii.nexus.zone.ZoneProtocol;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Single player authority and recovery for one native box. Terrain remains in the two Anvil roots. */
public final class BlockBoxPlayerStore implements ZonePlayerHandoff.Journal {
    private final Path state, stateLock, nativeLock;
    private final long scopeEpoch;
    private final String special, coordinator;
    private final UUID player;

    public BlockBoxPlayerStore(Path main, BlockBoxManifest manifest, UUID player) {
        var dir = manifest.directory(main);
        state = dir.resolve("player-state.json");
        stateLock = dir.resolve("player-state.lock");
        nativeLock = dir.resolve("native-player.lock");
        scopeEpoch = manifest.scopeEpoch();
        special = ZoneProtocol.scope(manifest.zoneId());
        coordinator = manifest.mainInstanceId();
        this.player = player;
    }

    public JsonObject read() throws IOException {
        if (!Files.isRegularFile(state)) return null;
        var envelope = AtomicFiles.readObject(state);
        if (!player.toString().equals(str(envelope, "player")) || num(envelope, "scopeEpoch") != scopeEpoch)
            throw new IOException("方块盒玩家文件身份或代次不符");
        return envelope.getAsJsonObject("body");
    }

    /** Kept open by the native simulation owner, and released before permitting the other JVM to promote. */
    public FileChannel claimNative() throws IOException { return lock(nativeLock); }

    @Override public JsonElement call(String operation, JsonObject args, UUID request) throws IOException {
        if (!player.toString().equals(str(args, "playerUuid"))) throw new IOException("方块盒玩家身份不符");
        if (operation.equals("zonePlayerStatus")) {
            var current = read();
            return current == null ? JsonNull.INSTANCE : current;
        }
        if (!coordinator.equals(str(args, "owner")) || num(args, "epoch") != scopeEpoch)
            throw new IOException("方块盒玩家协调写权已变化");
        try (var locked = lock(stateLock)) {
            var old = read();
            if (old != null && request.toString().equals(str(old, "lastRequest"))) return old;
            JsonObject next;
            if (operation.equals("zonePlayerStart")) {
                if (old != null) return old;
                requireSnapshot(args.getAsJsonObject("state"));
                next = AtomicFiles.objectOf("state", args.get("state"), "lastSafeMainPosition", args.get("safePosition"));
                writeAuthority(next, ZoneProtocol.PlayerAuthority.ready(ZoneProtocol.MAIN, 1, -1));
            } else if (operation.equals("zonePlayerStep")) {
                if (old == null) throw new IOException("方块盒玩家尚未登记");
                next = step(old, args);
            } else throw new IOException("未知方块盒玩家操作 " + operation);
            next.addProperty("lastRequest", request.toString());
            save(next);
            return next;
        }
    }

    private JsonObject step(JsonObject old, JsonObject args) throws IOException {
        var current = authority(old);
        if (num(args, "playerEpoch") != current.playerEpoch) throw new IOException("方块盒玩家代次已变化");
        var id = UUID.fromString(str(args, "crossingId"));
        var next = old.deepCopy();
        var progress = str(args, "step");
        if (!progress.equals("fence") && !id.equals(current.crossingId)) throw new IOException("方块盒越界请求已过期");
        var changed = switch (progress) {
            case "fence" -> {
                String target = str(args, "targetScope");
                if (!isScope(target) || num(args, "sourceScopeEpoch") != scopeEpoch || num(args, "targetScopeEpoch") != scopeEpoch)
                    throw new IOException("方块盒源端或目标写权无效");
                requireSnapshot(args.getAsJsonObject("state"));
                next.add("pendingState", args.get("state").deepCopy());
                if (current.scope.equals(ZoneProtocol.MAIN) && args.has("safePosition"))
                    next.add("lastSafeMainPosition", args.get("safePosition").deepCopy());
                yield current.fence(id, target, num(args, "inputSeq"));
            }
            case "prepare" -> current.prepare(id);
            case "commit" -> {
                next.add("state", next.remove("pendingState"));
                yield current.commit(id);
            }
            case "abort" -> {
                next.remove("pendingState");
                yield current.abort(id);
            }
            case "recover" -> current.recover(id);
            case "resume" -> {
                if (num(args, "targetScopeEpoch") != scopeEpoch) throw new IOException("方块盒到达回执已过期");
                yield current.resume(id, num(args, "inputSeq"));
            }
            case "finishArrival" -> {
                current.resume(id, Math.addExact(current.lastInputSeq, 1)); // Validate before opening admission without a new input.
                yield ZoneProtocol.PlayerAuthority.ready(current.scope, current.playerEpoch, current.lastInputSeq);
            }
            case "returnUnfocused" -> {
                current.resume(id, Math.addExact(current.lastInputSeq, 1));
                String source = str(args, "sourceScope");
                if (!isScope(source) || source.equals(current.scope)) throw new IOException("方块盒前台回退目标无效");
                move(next.getAsJsonObject("state"), args.getAsJsonObject("safePosition"));
                yield ZoneProtocol.PlayerAuthority.ready(source, Math.addExact(current.playerEpoch, 1), current.lastInputSeq);
            }
            default -> throw new IOException("未知方块盒交接阶段 " + progress);
        };
        writeAuthority(next, changed);
        return next;
    }

    public void checkpoint(String scope, long epoch, JsonObject snapshot, JsonObject safe) throws IOException {
        requireSnapshot(snapshot);
        try (var locked = lock(stateLock)) {
            var current = read();
            if (current == null) return;
            var grant = authority(current);
            if (!grant.scope.equals(scope) || grant.playerEpoch != epoch || grant.phase != ZoneProtocol.Phase.READY) return;
            current.add("state", snapshot);
            if (scope.equals(ZoneProtocol.MAIN) && safe != null) current.add("lastSafeMainPosition", safe);
            save(current);
        }
    }

    /** The caller holds the native player lock and has rechecked the physical main landing. */
    public JsonObject recoverMain(JsonObject safe) throws IOException {
        try (var locked = lock(stateLock)) {
            var old = read();
            if (old == null) return null;
            var grant = authority(old);
            JsonObject snapshot = old.getAsJsonObject("state");
            move(snapshot, safe);
            old.add("lastSafeMainPosition", safe);
            old.remove("pendingState");
            old.remove("lastRequest");
            writeAuthority(old, ZoneProtocol.PlayerAuthority.ready(ZoneProtocol.MAIN, Math.addExact(grant.playerEpoch, 1), grant.lastInputSeq));
            save(old);
            return old;
        }
    }

    private void writeAuthority(JsonObject data, ZoneProtocol.PlayerAuthority grant) {
        data.addProperty("ownerScope", grant.scope);
        data.addProperty("playerEpoch", grant.playerEpoch);
        data.addProperty("lastInputSeq", grant.lastInputSeq);
        data.addProperty("phase", grant.phase.name());
        data.addProperty("crossingId", grant.crossingId == null ? "" : grant.crossingId.toString());
        data.addProperty("targetScope", grant.target == null ? "" : grant.target);
        data.addProperty("targetScopeEpoch", scopeEpoch);
    }

    private static ZoneProtocol.PlayerAuthority authority(JsonObject data) {
        String id = str(data, "crossingId"), target = str(data, "targetScope");
        return new ZoneProtocol.PlayerAuthority(str(data, "ownerScope"), num(data, "playerEpoch"), num(data, "lastInputSeq"),
            id.isEmpty() ? null : UUID.fromString(id), target.isEmpty() ? null : target, ZoneProtocol.Phase.valueOf(str(data, "phase")));
    }

    private static void move(JsonObject snapshot, JsonObject position) throws IOException {
        if (position == null) throw new IOException("未确认撤离落脚点");
        for (String key : new String[]{"dimension", "x", "y", "z"}) snapshot.add(key, position.get(key));
        snapshot.remove("zoneRemainder");
        snapshot.remove("riding");
        snapshot.remove("ridingTransfer");
        for (String axis : new String[]{"vx", "vy", "vz", "fall"}) snapshot.addProperty(axis, 0);
        snapshot.addProperty("pose", "STANDING");
        snapshot.addProperty("movementFlags", com.nobodiiiii.nexus.zone.ZonePlayerMotion.ON_GROUND);
    }

    private void requireSnapshot(JsonObject snapshot) throws IOException {
        if (snapshot == null || !player.toString().equals(str(snapshot, "playerUuid"))) throw new IOException("方块盒快照玩家不符");
    }

    private boolean isScope(String scope) { return ZoneProtocol.MAIN.equals(scope) || special.equals(scope); }
    private void save(JsonObject next) throws IOException {
        AtomicFiles.atomicJson(state, AtomicFiles.objectOf("player", player.toString(), "scopeEpoch", scopeEpoch, "body", next));
    }

    private static FileChannel lock(Path path) throws IOException {
        var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() != null) return channel;
        } catch (OverlappingFileLockException busy) {
            // The other native player or writer has not released its authority.
        } catch (IOException | RuntimeException failed) {
            channel.close();
            throw failed;
        }
        channel.close();
        throw new IOException("方块盒玩家写权仍被占用");
    }

    private static String str(JsonObject data, String name) { return data.has(name) ? data.get(name).getAsString() : ""; }
    private static long num(JsonObject data, String name) { return data.get(name).getAsLong(); }
}
