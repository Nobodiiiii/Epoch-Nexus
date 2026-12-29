package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainSection;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.util.*;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

/** Addresses native section and palette objects by identity, only for the resident level and
 * its owner thread. We never install a container or alter any native count or heightmap. */
final class SectionBindings {
    private final ZoneWorld world;
    private final IdentityHashMap<Object,Binding> index = new IdentityHashMap<>();
    private static final int FIRST=com.nobodiiiii.nexus.zone.ZoneBounds.MIN_BOX_Y>>4;
    private static final int HEIGHT=(com.nobodiiiii.nexus.zone.ZoneBounds.MAX_BOX_Y>>4)-FIRST;
    private final Map<ChunkKey,Binding[]> columns = new HashMap<>();

    SectionBindings(ZoneWorld world) { this.world = world; }

    void bind(ChunkKey column,int sy,Object section,Object states) {
        if (sy<FIRST || sy>=FIRST+HEIGHT) return;
        var slots=columns.computeIfAbsent(column,ignored -> new Binding[HEIGHT]);
        int indexY=sy-FIRST;
        var previous=slots[indexY];
        if (previous!=null) {
            if (previous.section==section && previous.states==states) return;
            forget(previous);
            slots[indexY]=null;
        }
        if (section==null) return;
        var key = new Section(column.x,sy,column.z);
        var binding = new Binding(key,section,states);
        index.put(section,binding);
        if (states!=null) index.put(states,binding);
        slots[indexY]=binding;
    }

    private void forget(Binding binding) {
        index.remove(binding.section,binding);
        if (binding.states!=null) index.remove(binding.states,binding);
    }
    void remove(ChunkKey column) {
        var previous = columns.remove(column);
        if (previous!=null) for (var binding : previous) if (binding!=null) forget(binding);
    }

    boolean refresh(ChunkKey column,Object chunk,int sy) {
        var slots=columns.get(column);
        if (slots==null || sy<FIRST || sy>=FIRST+HEIGHT) return false;
        var previous=slots[sy-FIRST];
        world.bindSections(column,chunk,sy,sy+1);
        // Ordinary writes keep the same binding. Their optical deltas follow TerrainView.changed.
        if (previous==slots[sy-FIRST]) return false;
        world.reconcileChunkLight(chunk);
        return true;
    }

    Binding find(Object object) { return index.get(object); }

    static Binding reading(Object object) {
        var state = ZoneWorld.reading();
        return state==null ? null : state.sections.find(object);
    }

    /** Native heightmap arrays are never rewritten. Re-evaluate only a mixed column in a
     * simulation read scope. The lowest returned native value is used for an unavailable surface. */
    int height(int original,int x,int z,int min,int end,IntPredicate local,Predicate<TerrainCell> matches) {
        if (world.view.bounds().classifyColumn(x>>4,z>>4)==(world.view.special()
            ? com.nobodiiiii.nexus.zone.ZoneBounds.RegionRelation.INSIDE
            : com.nobodiiiii.nexus.zone.ZoneBounds.RegionRelation.OUTSIDE)) return original;
        var writes=world.pendingWrites();
        for (int y=end-1; y>=min; y--) {
            if (y>original && world.view.localSection(x>>4,y>>4,z>>4)) {
                y=Math.max(y & ~15,original+1);
                continue;
            }
            if (!world.view.remote(x,y,z) || writes!=null && writes.test(ZoneCells.pack(x,y,z))) {
                if (y>original) continue;
                if (y==original) return original;
                world.raw++;
                try { if (local.test(y)) return y; }
                finally { world.raw--; }
            } else {
                TerrainCell cell = world.query(x,y,z);
                if (cell==TerrainCell.UNKNOWN) return min-1;
                if (!cell.has(TerrainCell.AIR) && matches.test(cell)) return y;
            }
        }
        return min-1;
    }

    final class Binding {
        final Section key;
        final Object section, states;

        Binding(Section key,Object section,Object states) {
            this.key = key;
            this.section = section;
            this.states = states;
        }

        TerrainCell get(int i,boolean detail) {
            if (i<0 || i>=ZoneSpatialIndex.CELLS) return null;
            if (world.readingCollisions()) {
                var page=pin();
                return page==null ? null : page.get(i);
            }
            int x = key.blockX(i), y = key.blockY(i), z = key.blockZ(i);
            return detail ? world.view.detail(x,y,z) : world.query(x,y,z);
        }

        boolean writable(int i) {
            if (i<0 || i>=ZoneSpatialIndex.CELLS) throw new IndexOutOfBoundsException();
            int x=key.blockX(i), y=key.blockY(i), z=key.blockZ(i);
            if (ZoneWorld.reading()!=null && world.view.remote(x,y,z)) {
                var writes=world.pendingWrites();
                if (writes==null || !writes.test(ZoneCells.pack(x,y,z))) return false;
            }
            return world.permitsLocalWrite(x,y,z);
        }

        void changed(int i) {
            world.view.changed(key.blockX(i),key.blockY(i),key.blockZ(i));
        }

        TerrainSection pin() { return world.pin(key); }

        private IntPredicate pendingWrites() {
            var writes=world.pendingWrites();
            return writes==null ? null : i -> writes.test(ZoneCells.pack(key.blockX(i),key.blockY(i),key.blockZ(i)));
        }

        int empty(IntFunction<?> nativeState,Predicate<Object> air) {
            var page = pin();
            if (page==null) return -1;
            world.raw++;
            try { return page.onlyAir(i -> air.test(nativeState.apply(i)),pendingWrites()) ? 1 : 0; }
            finally { world.raw--; }
        }

        /** Complete the raw part before invoking caller predicates or consumers. Reentrant
         * callbacks see the original scoped view and cannot mutate a partly built traversal. */
        <T> Map<T,Integer> counts(IntFunction<T> local,Function<TerrainCell,T> convert) {
            var page = pin();
            if (page==null) return null;
            var writes=pendingWrites();
            world.raw++;
            try {
                var uniform=writes==null ? page.uniform() : null;
                if (uniform!=null) return Collections.singletonMap(convert.apply(uniform),ZoneSpatialIndex.CELLS);
                var counts = new LinkedHashMap<T,Integer>();
                T last=null;
                int run=0;
                for (int i=0;i<ZoneSpatialIndex.CELLS;i++) {
                    var remote=page.get(i);
                    T value = remote==null || writes!=null && writes.test(i) ? local.apply(i) : convert.apply(remote);
                    if (value!=last && run!=0) {
                        counts.merge(last,run,Integer::sum);
                        run=0;
                    }
                    last=value;
                    run++;
                }
                counts.merge(last,run,Integer::sum);
                return counts;
            } finally { world.raw--; }
        }
    }
}
