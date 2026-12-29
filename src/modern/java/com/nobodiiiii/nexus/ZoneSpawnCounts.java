package com.nobodiiiii.nexus;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner.SpawnState;

/** One native census per cache tick. Only its issuing world can publish local contributions. */
public final class ZoneSpawnCounts extends Object2IntOpenHashMap<MobCategory> {
    /** Implemented by SpawnState. The backing map never becomes a public return value. */
    public interface Census {
        void nexus$publish();
        boolean nexus$owns(Object table);
    }

    private final Object2IntOpenHashMap<MobCategory> local;
    private SpawnState source;
    private ServerLevel level;
    private ModernTerrain world;
    private ZoneSessionState.CountWindow window;
    private Map<String,Integer> imported;
    private boolean published;

    private ZoneSpawnCounts(Object2IntOpenHashMap<MobCategory> local, SpawnState source,
                               ServerLevel level, ModernTerrain world, ZoneSessionState.CountWindow window) {
        this.local = local;
        this.source = source;
        this.level = level;
        this.world = world;
        this.window = window;
        super.putAll(local);
    }

    public static Object2IntOpenHashMap<MobCategory> bind(Object2IntOpenHashMap<MobCategory> local, SpawnState source) {
        if (!Features.ENTITY_QUERY) return local;
        var server = ModernPlatform.server();
        if (server == null || !server.isSameThread()) return local;
        var level = server.overworld();
        if (!(ZoneWorld.of(level) instanceof ModernTerrain world)) return local;
        var window = ZonePlayerIndex.window(world,level);
        return window == null ? local : new ZoneSpawnCounts(local,source,level,world,window);
    }

    private boolean current() {
        return level != null && level.getServer().isSameThread() && level.getChunkSource().getLastSpawnState() == source
            && window.current() && world.referencesLive() && window.scope.layoutRevision() == world.view.layout();
    }

    private void publish() {
        var values = new HashMap<String,Integer>();
        local.object2IntEntrySet().forEach(e -> values.put(e.getKey().getName(), e.getIntValue()));
        window.publish(values);
        published = true;
    }

    // Called directly from the native state, including when no category was queried this tick.
    public static void register(Object map) {
        if (map instanceof ZoneSpawnCounts table && !table.published && table.current()
                && ((Census)table.source).nexus$owns(table)) {
            var prior = table.world.census;
            if (prior != null) prior.retire();
            table.world.census = table;
            table.publish();
        }
    }

    static void sync(ModernTerrain world, ServerLevel level) {
        var state = level.getChunkSource().getLastSpawnState();
        if (state instanceof Census census) census.nexus$publish();
        var table = world.census;
        if (table != null && (!table.current() || ZonePlayerIndex.window(world,level) != table.window))
            withdraw(world);
    }

    static void withdraw(ModernTerrain world) {
        var table = world.census;
        world.census = null;
        if (table != null) {
            table.window.publish(null);
            table.retire();
        }
    }

    // A mod can retain the unmodifiable native map beyond its tick. Release the
    // owning cache and session, and never resurrect that map on a subsequent join.
    private void retire() {
        if (imported != null) {
            imported = null;
            super.clear();
            super.putAll(local);
        }
        level = null;
        source = null;
        world = null;
        window = null;
    }

    private void refresh() {
        if (level == null || !level.getServer().isSameThread()) return;
        if (!published && current()) ((Census)source).nexus$publish();
        var peer = world.census == this && current() ? window.peer() : null;
        if (peer == imported) return;
        imported = peer;
        super.clear();
        super.putAll(local);
        if (peer != null) {
            for (var category : MobCategory.values()) {
                int amount = peer.getOrDefault(category.getName(), 0);
                if (amount != 0) super.addTo(category, amount);
            }
        }
    }

    @Override public int getInt(Object category) {
        refresh();
        return super.getInt(category);
    }

    @Override public int addTo(MobCategory category, int amount) {
        refresh();
        local.addTo(category, amount);
        int previous = super.addTo(category, amount);
        if (current() && world.census == this) publish();
        return previous;
    }
}
