package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;

/** Foreground-only deadlines. The peer receives the exact same render overrides with the camera. */
final class ZoneRenderCells {
    static final long LIFETIME = TimeUnit.SECONDS.toNanos(1);
    // Bound both the per-view projection work and the sparse camera payload during bulk edits.
    static final int LIMIT = 128;
    private final LinkedHashMap<Long, Long> deadlines = new LinkedHashMap<>();
    private Map<Long,Long> pending = Map.of();
    private ZoneCells held = ZoneCells.EMPTY;

    /**
     * Keep an already usable view through a sparse edit. A cold section on
     * startup, normal camera motion, a resize or a handoff must never stall
     * publication. Repeated edits cannot extend the last complete frame's age.
     */
    static final class Continuity {
        private ZoneFrameSync.Config good;
        private long presented;

        void clear() { good = null; }

        void complete(ZoneFrameSync.Config current, long now) {
            good = current;
            presented = now;
        }

        boolean missing(ZoneFrameSync.Config current, long now, long budget) {
            if (good == null) return false;
            if (!good.sameTransport(current) || !current.gpu() || good.epoch() != current.epoch()
                    || good.owner() != current.owner() || now - presented >= budget) {
                clear();
                return false;
            }
            return current.bounds().isBlockBox() && current.layoutRevision() > good.layoutRevision()
                && !current.bounds().cells().equals(good.bounds().cells());
        }
    }

    void clear() {
        deadlines.clear();
        pending = Map.of();
        held = ZoneCells.EMPTY;
    }

    void changed(ZoneBounds before, ZoneBounds after, long now) {
        if (before.cells().exceedsChanges(after.cells(), LIMIT * 2)) {
            clear();
            return;
        }
        for (var change : before.cells().changesTo(after.cells())) {
            long p = change.position();
            if (change.present()) deadlines.remove(p);
            else deadlines.put(p, now + LIFETIME);
        }
        int limit = LIMIT;
        var it = deadlines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (deadlines.size() <= limit && now - entry.getValue() < 0) break;
            it.remove();
        }
        if (!deadlines.isEmpty()) {
            var columns = new HashSet<>(after.terrain().columns());
            columns.addAll(after.columns());
            deadlines.keySet().removeIf(p -> {
                var column = new ChunkKey(ZoneCells.x(p) >> 4, ZoneCells.z(p) >> 4);
                if (columns.size() == ZoneBounds.MAX_COLUMNS) return !columns.contains(column);
                columns.add(column);
                return false;
            });
        }
        pending = new LinkedHashMap<>(deadlines);
        held = null;
    }

    /** Immutable while the render thread checks native replacement state outside the control lock. */
    Map<Long,Long> pending() { return pending; }

    static LongPredicate replaced(Map<Long,Long> pending, long now, LongPredicate test) {
        HashSet<Long> removed = null;
        for (var entry : pending.entrySet()) {
            if (now - entry.getValue() >= 0 || !test.test(entry.getKey())) continue;
            if (removed == null) removed = new HashSet<>();
            removed.add(entry.getKey());
        }
        return removed == null ? p -> false : removed::contains;
    }

    ZoneCells snapshot(long now, LongPredicate replaced) {
        if (deadlines.isEmpty()) return ZoneCells.EMPTY;
        var it = deadlines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (now - entry.getValue() < 0 && !replaced.test(entry.getKey())) continue;
            it.remove();
            held = null;
        }
        if (held == null) {
            if (pending.size() != deadlines.size()) pending = new LinkedHashMap<>(deadlines);
            var edits = new ArrayList<ZoneCells.Change>(deadlines.size());
            for (long p : deadlines.keySet()) edits.add(new ZoneCells.Change(p, true));
            edits.sort(java.util.Comparator.comparingLong(ZoneCells.Change::position));
            held = ZoneCells.EMPTY.apply(edits);
        }
        return held;
    }

    static ZoneBounds scene(ZoneBounds live, ZoneCells held, ZoneFrameSync.Sample previous) {
        if (held.isEmpty()) return live;
        if (previous != null && previous.frame().liveBounds == live && previous.held().equals(held))
            return previous.frame().zoneBounds;
        if (!live.isBlockBox() || held.size() > LIMIT) throw new IllegalArgumentException("Invalid render cells");
        var combined = live.cells().union(held);
        if (combined.size() != live.cells().size() + held.size())
            throw new IllegalArgumentException("Live cell cannot be held");
        return live.withCells(combined);
    }
}
