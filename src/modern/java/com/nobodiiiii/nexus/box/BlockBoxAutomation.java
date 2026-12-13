package com.nobodiiiii.nexus.box;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Entry;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Plans bounded, directed deliveries between a proxy and its real block at the same position. */
final class BlockBoxAutomation {
    private static final int LIMIT = 8, WATCH_LIMIT = LIMIT * 4;
    private static final Kind[] KINDS = Kind.values();

    record Demand(long position, Kind kind) {}
    record Traffic(List<Transfer> transfers, Set<UUID> completed, List<Demand> demands) {
        static final Traffic EMPTY = new Traffic(List.of(), Set.of(), List.of());

        JsonObject json() {
            var jobs = new JsonArray();
            transfers.forEach(t -> jobs.add(t.json()));
            var acknowledgements = new JsonArray();
            completed.forEach(id -> acknowledgements.add(id.toString()));
            var needs = new JsonArray();
            demands.forEach(want -> needs.add(AtomicFiles.objectOf("pos", want.position, "kind", want.kind.name())));
            return AtomicFiles.objectOf("transfers", jobs, "completed", acknowledgements, "demands", needs);
        }

        static Traffic read(JsonObject data, BlockBoxManifest box) {
            if (data == null) return EMPTY;
            var jobs = data.getAsJsonArray("transfers");
            var receipts = data.getAsJsonArray("completed");
            var needs = data.getAsJsonArray("demands");
            if (jobs.size() > LIMIT || receipts.size() > WATCH_LIMIT || needs.size() > LIMIT)
                throw new IllegalArgumentException("方块盒自动转运超出预算");
            var transfers = new ArrayList<Transfer>(jobs.size());
            for (var job : jobs) {
                var tx = Transfer.read(job.getAsJsonObject());
                tx.validateFor(box);
                var a = tx.source();
                var b = tx.target();
                if (a.x() != b.x() || a.y() != b.y() || a.z() != b.z()) throw new IllegalArgumentException("自动转运只能连接对应格");
                transfers.add(tx);
            }
            var completed = new HashSet<UUID>();
            receipts.forEach(id -> completed.add(BoxJson.uuid(id)));
            var demands = new ArrayList<Demand>();
            needs.forEach(item -> {
                var want = item.getAsJsonObject();
                long location = BoxJson.number(want.get("pos"));
                var pos = BlockPos.of(location);
                if (!box.bounds().isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ())) throw new IllegalArgumentException("能力请求不在边界");
                demands.add(new Demand(location, Kind.valueOf(BoxJson.string(want.get("kind")))));
            });
            return new Traffic(List.copyOf(transfers), Set.copyOf(completed), List.copyOf(demands));
        }
    }

    private record Key(long position, Kind kind, boolean nativeSource) {}
    private final BlockBoxWorldStore.Session session;
    private final Set<BlockPos> changed = new LinkedHashSet<>();
    private final Map<Demand, Long> demand = new LinkedHashMap<>();
    private final Map<Key, Transfer> planned = new LinkedHashMap<>();
    private final Map<Key, Long> nextAttempt = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<Entry>> watch = new LinkedHashMap<>();
    private final Set<UUID> completed = new LinkedHashSet<>();

    BlockBoxAutomation(BlockBoxWorldStore.Session session) { this.session = session; }

    void changed(BlockPos pos) { changed.add(pos.immutable()); }

    void demand(BlockPos pos, Kind kind) {
        var key = new Demand(pos.asLong(), kind);
        if (demand.size() < WATCH_LIMIT || demand.containsKey(key)) demand.put(key, session.level().getGameTime() + 20);
    }

    Traffic tick(Traffic other, BlockBoxCapabilityBridge ledger) {
        long now = session.level().getGameTime();
        demand.values().removeIf(until -> until < now);
        nextAttempt.values().removeIf(until -> until < now);
        Set<UUID> acknowledgements = session.special() ? other.completed : completed;
        planned.entrySet().removeIf(job -> {
            if (!acknowledgements.contains(job.getValue().txId())) return false;
            nextAttempt.put(job.getKey(), now + 16);
            if (!job.getKey().nativeSource) changed(BlockPos.of(job.getKey().position));
            return true;
        });
        int scans = LIMIT;
        var cursor = changed.iterator();
        var retry = new ArrayList<BlockPos>();
        while (cursor.hasNext() && scans-- > 0 && planned.size() < LIMIT) {
            var pos = cursor.next();
            cursor.remove();
            if (session.owns(pos) || !session.level().hasChunkAt(pos)
                || !(session.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy)) continue;
            for (Kind kind : KINDS) {
                var key = new Key(pos.asLong(), kind, false);
                Resource resource = proxy.outgoing(kind);
                if (resource == null) continue;
                if (available(key)) plan(pos, key, resource);
                else if (!planned.containsKey(key)) retry.add(pos);
            }
        }
        changed.addAll(retry);
        for (var want : other.demands) {
            var pos = BlockPos.of(want.position);
            var key = new Key(want.position, want.kind, true);
            if (!available(key) || !session.owns(pos) || !session.level().hasChunkAt(pos)) continue;
            Resource stock = BlockBoxNativePort.offer(session.level().getBlockEntity(pos), want.kind);
            if (stock != null) plan(pos, key, stock);
        }
        if (ledger != null) {
            var desired = new LinkedHashMap<UUID, Transfer>();
            planned.values().forEach(tx -> desired.put(tx.txId(), tx));
            other.transfers.forEach(tx -> desired.put(tx.txId(), tx));
            completed.retainAll(desired.keySet());
            watch.entrySet().removeIf(entry -> {
                var future = entry.getValue();
                if (!future.isDone()) return false;
                if (!future.isCompletedExceptionally() && future.join().complete()) completed.add(entry.getKey());
                return true;
            });
            for (var tx : desired.values()) {
                if (watch.size() >= WATCH_LIMIT) break;
                if (!completed.contains(tx.txId())) watch.computeIfAbsent(tx.txId(), ignored -> ledger.submit(tx));
            }
        }
        return new Traffic(List.copyOf(planned.values()), Set.copyOf(completed), demand.keySet().stream().limit(LIMIT).toList());
    }

    private boolean available(Key key) { return planned.size() < LIMIT && !planned.containsKey(key) && !nextAttempt.containsKey(key); }

    private void plan(BlockPos pos, Key key, Resource resource) {
        var box = session.manifest();
        var local = endpoint(session.instance(), pos);
        var other = endpoint(session.special() ? box.mainInstanceId() : box.targetInstanceId(), pos);
        planned.put(key, new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(), local, other, resource));
    }

    private static Endpoint endpoint(String instance, BlockPos pos) {
        return new Endpoint(instance, pos.getX(), pos.getY(), pos.getZ());
    }
}
