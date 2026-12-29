package com.nobodiiiii.nexus;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.entity.EntityClassification;
import net.minecraft.world.spawner.WorldEntitySpawner.EntityDensityManager;

/** The native density manager owns this table for one cache tick. Its
 * unmodifiable view and category checks see totals, exports stay local. */
public final class ZoneSpawnCounts extends Object2IntOpenHashMap<EntityClassification> {
    public interface Census {
        void nexus$publish();
        boolean nexus$owns(Object table);
    }

    private final Object2IntOpenHashMap<EntityClassification> local;
    private EntityDensityManager source;
    private ZonePlayerIndex world;
    private ZoneSessionState.CountWindow window;
    private Map<String,Integer> imported;
    private boolean published;

    private ZoneSpawnCounts(Object2IntOpenHashMap<EntityClassification> local,EntityDensityManager source,
                            ZonePlayerIndex world,ZoneSessionState.CountWindow window) {
        this.local=local;
        this.source=source;
        this.world=world;
        this.window=window;
        super.putAll(local);
    }

    public static Object2IntOpenHashMap<EntityClassification> bind(Object2IntOpenHashMap<EntityClassification> local,
                                                                    EntityDensityManager source) {
        if (!Features.ENTITY_QUERY) return local;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.thread!=Thread.currentThread()) return local;
        ZonePlayerIndex world=(ZonePlayerIndex)ZoneWorld.of(server.level);
        ZoneSessionState.CountWindow window=world==null ? null : world.currentWindow();
        return window==null ? local : new ZoneSpawnCounts(local,source,world,window);
    }

    private boolean current() {
        return world!=null && world.referencesLive() && window.current() && window.scope.layoutRevision()==world.view.layout()
            && world.indexLevel.getChunkSource().getLastSpawnState()==source;
    }

    private void publish() {
        Map<String,Integer> values=new HashMap<>();
        local.object2IntEntrySet().forEach(e->values.put(e.getKey().getName(),e.getIntValue()));
        window.publish(values);
        published=true;
    }

    public static void register(Object map) {
        if (!(map instanceof ZoneSpawnCounts)) return;
        ZoneSpawnCounts table=(ZoneSpawnCounts)map;
        if (table.published || !table.current() || !((Census)table.source).nexus$owns(table)) return;
        ZoneSpawnCounts prior=table.world.census;
        if (prior!=null) prior.retire();
        table.world.census=table;
        table.publish();
    }

    static void sync(ZonePlayerIndex world,ZoneSessionState.CountWindow window) {
        EntityDensityManager state=world.indexLevel.getChunkSource().getLastSpawnState();
        if (state instanceof Census) ((Census)state).nexus$publish();
        ZoneSpawnCounts table=world.census;
        if (table!=null && (!table.current() || table.window!=window)) withdraw(world);
    }

    static void withdraw(ZonePlayerIndex world) {
        ZoneSpawnCounts table=world.census;
        world.census=null;
        if (table!=null) {
            table.window.publish(null);
            table.retire();
        }
    }

    private void retire() {
        if (imported!=null) {
            imported=null;
            super.clear();
            super.putAll(local);
        }
        source=null;
        world=null;
        window=null;
    }

    private void refresh() {
        if (world==null || !world.indexLevel.getServer().isSameThread()) return;
        if (!published && current()) ((Census)source).nexus$publish();
        Map<String,Integer> peer=world.census==this && current() ? window.peer() : null;
        if (peer==imported) return;
        imported=peer;
        super.clear();
        super.putAll(local);
        if (peer!=null) for (EntityClassification category:EntityClassification.values()) {
            int amount=peer.getOrDefault(category.getName(),0);
            if (amount!=0) super.addTo(category,amount);
        }
    }

    @Override public int getInt(Object category) {
        refresh();
        return super.getInt(category);
    }

    @Override public int addTo(EntityClassification category,int amount) {
        refresh();
        local.addTo(category,amount);
        int previous=super.addTo(category,amount);
        if (current() && world.census==this) publish();
        return previous;
    }
}
