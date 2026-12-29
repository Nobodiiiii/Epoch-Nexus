package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.box.BoxWire.Stock;
import com.nobodiiiii.nexus.box.BoxWire.Traffic;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Entry;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import static com.nobodiiiii.nexus.zone.ZoneCells.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Plans bounded, directed deliveries between a proxy and its real block at the same position. */
public final class BlockBoxAutomation {
    public interface Site {
        ResourceScope manifest();
        String instance();
        boolean special();
        boolean owns(long pos);
        long gameTime();
        Proxy proxyAt(long pos);
    }

    public interface Proxy {
        boolean returnDue(Kind kind, long now);
        boolean leased(Kind kind);
        int route(Kind kind, boolean incoming);
        Resource outgoing(Kind kind, boolean returning);
    }

    private static final int LIMIT = BoxWire.JOBS, WATCH_LIMIT = LIMIT * 4;
    private static final Kind[] KINDS = Kind.values();

    private record Key(long position, Kind kind, boolean nativeSource) {}
    private final Site session;
    private final Set<Long> changed = new LinkedHashSet<>();
    public final StockQueries queries = new StockQueries();
    private final Map<Key, Transfer> planned = new LinkedHashMap<>();
    private final Map<Key, Long> nextAttempt = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<Entry>> watch = new LinkedHashMap<>();
    private final Set<UUID> completed = new LinkedHashSet<>();

    public BlockBoxAutomation(Site session) { this.session = session; }

    public void geometry(boolean regional) {
        queries.clear();
        // A single placement changes the projection generation but keeps existing transfer identities.
        if (!regional) {
            planned.keySet().removeIf(key -> session.owns(key.position));
            changed.removeIf(session::owns);
            return;
        }
        // Regional edits require an idle ledger and start a new generation.
        for (var key : planned.keySet()) if (!key.nativeSource) changed(key.position);
        planned.clear();
        nextAttempt.clear();
        watch.clear();
        completed.clear();
        changed.removeIf(session::owns);
    }

    public void changed(long pos) { if (Features.PORTS) changed.add(pos); }

    public Stock read(long pos, Kind kind, int face) {
        if (!Features.port(kind) || session.owns(pos)) return null;
        return queries.read(pos, kind, face, session.gameTime());
    }

    public void pull(long pos, int face, Resource sample) {
        if (!Features.port(sample.kind())) return;
        long position = pos;
        var key = new Key(position, sample.kind(), true);
        if (!available(key) || session.owns(position)) return;
        plan(pos, key, sample, face, false);
    }

    public Traffic tick(Traffic other, BlockBoxCapabilityBridge ledger) {
        if (changed.isEmpty() && planned.isEmpty() && watch.isEmpty() && completed.isEmpty()
            && other.transfers().isEmpty() && nextAttempt.isEmpty()) return Traffic.EMPTY;
        long now = session.gameTime();
        nextAttempt.values().removeIf(until -> until < now);
        Set<UUID> acknowledgements = session.special() ? other.completed() : completed;
        planned.entrySet().removeIf(job -> {
            if (!acknowledgements.contains(job.getValue().txId())) return false;
            var key = job.getKey();
            queries.invalidate(key.position, key.kind);
            nextAttempt.put(key, now + (job.getValue().returning() ? 80 : 0));
            changed(key.position);
            return true;
        });
        int scans = LIMIT;
        var cursor = changed.iterator();
        var retry = new ArrayList<Long>();
        while (cursor.hasNext() && scans-- > 0 && planned.size() < LIMIT) {
            var pos = cursor.next();
            cursor.remove();
            var proxy = session.owns(pos) ? null : session.proxyAt(pos);
            if (proxy == null) continue;
            for (Kind kind : KINDS) {
                if (!Features.port(kind)) continue;
                var key = new Key(pos, kind, false);
                boolean returning = proxy.returnDue(kind, now);
                Resource resource = proxy.outgoing(kind, returning);
                if (resource != null && available(key)) {
                    plan(pos, key, resource, proxy.route(kind, returning), returning);
                } else if (resource != null || proxy.leased(kind)) retry.add(pos);
            }
        }
        changed.addAll(retry);
        if (ledger != null) {
            var desired = new LinkedHashMap<UUID, Transfer>();
            planned.values().forEach(tx -> desired.put(tx.txId(), tx));
            other.transfers().forEach(tx -> desired.put(tx.txId(), tx));
            completed.retainAll(desired.keySet());
            watch.entrySet().removeIf(entry -> {
                var future = entry.getValue();
                if (!future.isDone()) return false;
                if (!future.isCompletedExceptionally() && future.join().complete()) completed.add(entry.getKey());
                return true;
            });
            for (var tx : desired.values()) {
                if (watch.size() >= WATCH_LIMIT) break;
                if (!completed.contains(tx.txId())) watch.computeIfAbsent(tx.txId(), ignored -> ledger.watch(tx));
            }
        }
        return new Traffic(List.copyOf(planned.values()), Set.copyOf(completed));
    }

    private boolean available(Key key) {
        var inverse = new Key(key.position, key.kind, !key.nativeSource);
        return planned.size() < LIMIT && !planned.containsKey(key) && !planned.containsKey(inverse)
            && !nextAttempt.containsKey(key) && !nextAttempt.containsKey(inverse);
    }

    private void plan(long pos, Key key, Resource resource, int face, boolean returning) {
        var box = session.manifest();
        var local = endpoint(session.instance(), pos);
        var other = endpoint(session.special() ? box.mainInstanceId() : box.targetInstanceId(), pos);
        queries.invalidate(key.position, key.kind);
        planned.put(key, new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
            key.nativeSource ? other : local, key.nativeSource ? local : other, resource, face, returning));
    }

    private static Endpoint endpoint(String instance, long pos) {
        return new Endpoint(instance, x(pos), y(pos), z(pos));
    }
}
