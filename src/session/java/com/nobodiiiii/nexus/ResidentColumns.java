package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/** Load events can precede the session. The index never acquires a chunk ticket.
 * The active queue is selected under the same lock as attachment and registration. */
final class ResidentColumns {
    record Resident(ChunkKey key, WeakReference<Object> chunk, int first, int end) {}
    private static final Map<Object, Map<ChunkKey, Resident>> LOADED = new WeakHashMap<>();
    // The leased integrated server has one resident player. Its native tracking
    // can start before the environment link, and survives a role change. Never
    // attribute a retired player's subscriptions to its replacement.
    private static final Map<Object, Watch> WATCHED = new WeakHashMap<>();
    private static final class Watch {
        final WeakReference<Object> player;
        final Set<ChunkKey> keys = new HashSet<>();
        Set<ChunkKey> snapshot;
        Watch(Object player) { this.player = new WeakReference<>(player); }
        void remove(ChunkKey key) { if (keys.remove(key)) snapshot = null; }
    }
    private final Object level;
    private final Map<ChunkKey, Resident> changes = new LinkedHashMap<>();
    private volatile boolean pending;
    private ChunkKey recentColumn;
    private Resident recentChunk;

    ResidentColumns(Object level) { this.level = level; }

    static void watch(Object world,Object player,int x,int z,boolean add) {
        if (outside(x,z) || !com.nobodiiiii.nexus.bridge.AutoRuntime.managed()) return;
        synchronized (LOADED) {
            var watch = WATCHED.get(world);
            if (watch==null || watch.player.get()!=player) {
                if (!add) return;
                WATCHED.put(world,watch=new Watch(player));
            }
            var key=new ChunkKey(x,z);
            if (!add) watch.remove(key);
            else if (watch.keys.add(key)) watch.snapshot=null;
        }
    }

    Set<ChunkKey> watched(Object player) {
        if (player==null) return Set.of();
        synchronized (LOADED) {
            var watch=WATCHED.get(level);
            if (watch==null || watch.player.get()!=player) return Set.of();
            if (watch.snapshot==null) watch.snapshot=Set.copyOf(watch.keys);
            return watch.snapshot;
        }
    }

    void attach(Runnable publish) {
        synchronized (LOADED) {
            var columns = LOADED.get(level);
            if (columns != null) changes.putAll(columns);
            pending = !changes.isEmpty();
            publish.run();
        }
    }

    private static boolean outside(int x, int z) {
        return x < -ChunkKey.LIMIT || x >= ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z >= ChunkKey.LIMIT;
    }

    static void loaded(Object world, Object chunk, int x, int z, int first, int end, Supplier<ResidentColumns> active) {
        if (world == null || chunk == null || outside(x, z)) return;
        var key = new ChunkKey(x, z);
        var value = new Resident(key, new WeakReference<>(chunk), Math.max(-4, first), Math.min(20, end));
        synchronized (LOADED) {
            var before = LOADED.computeIfAbsent(world, w -> new LinkedHashMap<>()).put(key, value);
            if (before == null || before.chunk.get() != chunk) enqueue(active.get(), world, key, value);
        }
    }

    static void unload(Object world, Object chunk, int x, int z, Supplier<ResidentColumns> active) {
        synchronized (LOADED) {
            var columns = LOADED.get(world);
            if (columns == null || outside(x, z)) return;
            var key = new ChunkKey(x, z);
            var prior = columns.get(key);
            if (prior == null || prior.chunk.get() != chunk) return;
            columns.remove(key);
            var watch=WATCHED.get(world);
            if (watch!=null) watch.remove(key);
            enqueue(active.get(), world, key, null);
        }
    }

    private static void enqueue(ResidentColumns target, Object world, ChunkKey key, Resident value) {
        if (target != null && target.level == world) {
            target.changes.put(key, value);
            target.pending = true;
        }
    }

    boolean pending() { return pending; }

    Map<ChunkKey, Resident> drain() {
        if (!pending) return null;
        Map<ChunkKey, Resident> events = null;
        synchronized (LOADED) {
            if (!changes.isEmpty()) {
                events = new LinkedHashMap<>(changes);
                changes.clear();
            }
            pending = false;
        }
        recentColumn = null;
        recentChunk = null;
        return events;
    }

    Object resident(Section key) {
        synchronized (LOADED) {
            var columns = LOADED.get(level);
            var entry = columns == null ? null : columns.get(new ChunkKey(key.x(), key.z()));
            return entry == null ? null : entry.chunk.get();
        }
    }

    /** The native array can acquire a new section on its first write after load. */
    Resident section(int cx, int sy, int cz) {
        if (outside(cx, cz)) return null;
        if (recentColumn == null || recentColumn.x != cx || recentColumn.z != cz || pending) {
            recentColumn = new ChunkKey(cx, cz);
            synchronized (LOADED) {
                var columns = LOADED.get(level);
                recentChunk = columns == null ? null : columns.get(recentColumn);
            }
        }
        var entry = recentChunk;
        return entry == null || sy < entry.first || sy >= entry.end ? null : entry;
    }
}
