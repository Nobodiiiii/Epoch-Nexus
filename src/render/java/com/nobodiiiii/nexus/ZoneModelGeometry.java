package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static com.nobodiiiii.nexus.zone.ZoneCameraMath.MODEL_REACH;

/**
 * Local evidence for terrain which protrudes from its source block. Chunk workers see
 * an immutable selection of source positions. They publish only positions of crossing
 * quads, never retain the renderer's buffer, and never read the live client world.
 */
final class ZoneModelGeometry {
    interface Dirty { void section(int x, int y, int z); }
    interface Live { boolean matches(int x, int y, int z, Object state); }
    record Model(int x, int y, int z, Object state, int layer, float[] vertices) {
        boolean translucent() { return layer >= TRANSLUCENT; }
    }
    private record Key(int x, int y, int z, int layer) {}
    static final int TRANSLUCENT = 4;
    private static final int MAX_QUADS = 65536;
    private static final int MAX_BLOCK_QUADS = 1024;
    private static volatile ZoneModelGeometry current;

    private final ZoneBounds bounds;
    private final boolean special;
    private final Map<Section, BitSet> sources = new HashMap<>();
    private final Map<Key, Model> models = new ConcurrentHashMap<>();
    private volatile Model[] snapshot;
    private int quads;

    private ZoneModelGeometry(ZoneBounds bounds, boolean special) {
        this.bounds = bounds;
        this.special = special;
        if (bounds.isBlockBox()) {
            for (var part : bounds.terrain().renderParts()) shell(part);
            // In a mixed section the emitting cell may be on either side of a hole.
            // Gather candidate source cells once per page; crosses() still checks the
            // emitted native vertices, including diagonals and overhanging models.
            for (Section section : bounds.cells().sections()) {
                int x = section.x()*16, y = section.y()*16, z = section.z()*16;
                add(x-MODEL_REACH, y-MODEL_REACH, z-MODEL_REACH,
                    x+16+MODEL_REACH, y+16+MODEL_REACH, z+16+MODEL_REACH);
            }
        } else shell(bounds);
        var index = bounds.spatial();
        sources.entrySet().removeIf(entry -> {
            var slice = index.slice(entry.getKey());
            var cells = entry.getValue();
            if (slice == null) {
                var key=entry.getKey();
                return special != index.owns(key.x()<<4,key.y()<<4,key.z()<<4);
            }
            if (special) cells.and(slice.mask(true));
            else cells.andNot(slice.mask(true));
            return cells.isEmpty();
        });
    }

    // Only request fresh native meshes where a source can have gained a new boundary.
    // Unrelated single-cell edits must not rebuild all the other regions.
    static void configure(ZoneBounds bounds, boolean special, Dirty dirty) {
        var old = current;
        if (bounds == null || bounds.empty()) { current = null; return; }
        if (old != null && old.bounds == bounds && old.special == special) return;
        var next = new ZoneModelGeometry(bounds, special);
        if (old != null && old.special == special) {
            // The immutable mask also identifies an uninterrupted lifetime of this
            // section. Workers that started before an unrelated edit may still finish.
            next.sources.replaceAll((key, cells) -> {
                var previous = old.sources.get(key);
                return cells.equals(previous) && bounds.spatial().unchanged(old.bounds.spatial(), key) ? previous : cells;
            });
            synchronized (old) {
                old.models.forEach((key, model) -> {
                    if (next.watches(model.x, model.y, model.z) && next.crosses(model)) {
                        next.models.put(key, model);
                        next.quads += model.vertices.length / 12;
                    }
                });
                current = next;
            }
        } else current = next;
        for (var key : next.sources.keySet()) {
            if (old != null && next.sources.get(key) == old.sources.get(key)) continue;
            dirty.section(key.x(), key.y(), key.z());
        }
    }

    static void reset() { current = null; }
    static boolean active() { return current != null; }

    private void shell(ZoneBounds b) {
        int r = MODEL_REACH;
        // The existing column perimeter excludes internal edges. Expand both ends
        // to catch diagonal overhangs and corners, including isolated cells.
        for (var edge : b.perimeter())
            add(edge.x0-r,b.minY-r,edge.z0-r,edge.x1+r,b.maxY+r,edge.z1+r);
        if (b.isChunkPart()) return;
        for (var column : b.columns()) {
            int x = column.x * 16, z = column.z * 16;
            int x0 = Math.max(x,b.minX)-r, x1 = Math.min(x+16,b.maxX)+r;
            int z0 = Math.max(z,b.minZ)-r, z1 = Math.min(z+16,b.maxZ)+r;
            add(x0,b.minY-r,z0,x1,b.minY+r,z1);
            add(x0,b.maxY-r,z0,x1,b.maxY+r,z1);
        }
    }

    private void add(int x, int y, int z, int ex, int ey, int ez) {
        y = Math.max(y, ZoneBounds.MIN_BOX_Y);
        ey = Math.min(ey, ZoneBounds.MAX_BOX_Y);
        for (int sy = y >> 4; sy <= (ey-1) >> 4; sy++)
            for (int sz = z >> 4; sz <= (ez-1) >> 4; sz++)
                for (int sx = x >> 4; sx <= (ex-1) >> 4; sx++) {
                    var mask = sources.computeIfAbsent(new Section(sx, sy, sz), k -> new BitSet(4096));
                    int low = Math.max(0, x - 16 * sx), high = Math.min(16, ex - 16 * sx);
                    for (int iy = Math.max(y, 16 * sy); iy < Math.min(ey, 16 * sy + 16); iy++)
                        for (int iz = Math.max(z, 16 * sz); iz < Math.min(ez, 16 * sz + 16); iz++) {
                            int row = ZoneSpatialIndex.local(0, iy, iz);
                            mask.set(row + low, row + high);
                        }
                }
    }

    private boolean watches(int x, int y, int z) {
        if (y < bounds.minY - MODEL_REACH || y >= bounds.maxY + MODEL_REACH) return false;
        var generated=bounds.generated();
        int cx=x>>4, cz=z>>4;
        if (!sources.isEmpty() && (!generated.isEmpty() && !bounds.cells().isEmpty()
                || x >= bounds.minX-MODEL_REACH && x < bounds.maxX+MODEL_REACH
                && z >= bounds.minZ-MODEL_REACH && z < bounds.maxZ+MODEL_REACH)) {
            var mask=sources.get(new Section(cx,y>>4,cz));
            if (mask!=null && mask.get(ZoneSpatialIndex.local(x,y,z))) return true;
        }
        if (generated.isEmpty()) return false;
        // Generated columns have no finite shell in sources. Only a model within
        // reach of a column edge needs a bitmap lookup, including diagonal overhangs.
        int dx=edge(x&15), dz=edge(z&15);
        if ((dx|dz)==0 || generated.contains(cx,cz)!=special || bounds.ownsBlock(x,y,z)!=special) return false;
        return dx!=0 && generated.contains(cx+dx,cz)!=special
            || dz!=0 && generated.contains(cx,cz+dz)!=special
            || dx!=0 && dz!=0 && generated.contains(cx+dx,cz+dz)!=special;
    }

    private static int edge(int i) { return i<MODEL_REACH ? -1 : i>=16-MODEL_REACH ? 1 : 0; }

    static ZoneModelGeometry watch(int x, int y, int z) {
        var layout = current;
        return layout != null && layout.watches(x, y, z) ? layout : null;
    }

    // All native chunk vertex formats used here start with three section-relative floats.
    // No assumption about color, lighting, normals, UVs or padding after that prefix.
    void emitted(int x, int y, int z, Object state, int layer, ByteBuffer data, int from, int to, int stride) {
        if (stride < 12 || stride > 1024 || from < 0 || to < from || to > data.limit()
                || (to - from) % (4 * stride) != 0) {
            replace(x,y,z,state,layer,null);
            return;
        }
        float[] out = null;
        int n = 0;
        for (int at = from; at < to; at += 4 * stride) {
            float x0 = Float.POSITIVE_INFINITY, y0 = x0, z0 = x0;
            float x1 = Float.NEGATIVE_INFINITY, y1 = x1, z1 = x1;
            for (int v = at; v < at + 4 * stride; v += stride) {
                float px = data.getFloat(v) - (x & 15), py = data.getFloat(v+4) - (y & 15), pz = data.getFloat(v+8) - (z & 15);
                x0 = Math.min(x0, px); x1 = Math.max(x1, px);
                y0 = Math.min(y0, py); y1 = Math.max(y1, py);
                z0 = Math.min(z0, pz); z1 = Math.max(z1, pz);
            }
            if (!crosses(x,y,z,x0,y0,z0,x1,y1,z1)) continue;
            if (n == 12 * MAX_BLOCK_QUADS) break;
            if (out == null) out = new float[24];
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            for (int v = at; v < at + 4 * stride; v += stride) {
                out[n++] = data.getFloat(v) - (x & 15);
                out[n++] = data.getFloat(v+4) - (y & 15);
                out[n++] = data.getFloat(v+8) - (z & 15);
            }
        }
        replace(x, y, z, state, layer, n == 0 ? null : Arrays.copyOf(out, n));
    }

    private boolean crosses(Model model) {
        float[] p = model.vertices;
        for (int v = 0; v < p.length; v += 12) {
            if (crosses(model.x,model.y,model.z,min(p,v),min(p,v+1),min(p,v+2),max(p,v),max(p,v+1),max(p,v+2))) return true;
        }
        return false;
    }

    private static float min(float[] p, int v) { return Math.min(Math.min(p[v], p[v+3]), Math.min(p[v+6], p[v+9])); }
    private static float max(float[] p, int v) { return Math.max(Math.max(p[v], p[v+3]), Math.max(p[v+6], p[v+9])); }

    private boolean crosses(int x, int y, int z, float x0, float y0, float z0, float x1, float y1, float z1) {
        if (x0 >= 0 && y0 >= 0 && z0 >= 0 && x1 <= 1 && y1 <= 1 && z1 <= 1) return false;
        if (!(x0 >= -64 && y0 >= -64 && z0 >= -64 && x1 <= 65 && y1 <= 65 && z1 <= 65)) return false;
        // A vertex exactly on a face still belongs to the closed source cube.
        for (int dy = low(y0); dy <= high(y1); dy++)
            for (int dz = low(z0); dz <= high(z1); dz++)
                for (int dx = low(x0); dx <= high(x1); dx++)
                    if (bounds.ownsBlock(x+dx,y+dy,z+dz) != special) return true;
        return false;
    }

    private static int low(float p) { return Math.max(-MODEL_REACH, Math.min(0, (int)Math.floor(p))); }
    private static int high(float p) { return Math.min(MODEL_REACH, Math.max(0, (int)Math.ceil(p)-1)); }

    private void replace(int x, int y, int z, Object state, int layer, float[] vertices) {
        // Ordinary cubes dominate native rebuilds. Never serialize those workers on the render thread.
        var target = current;
        if (target == null || vertices == null && target.models.isEmpty()) return;
        var key = new Key(x, y, z, layer);
        if (vertices == null && !target.models.containsKey(key)) return;
        var section = new Section(x >> 4, y >> 4, z >> 4);
        var mask = sources.get(section);
        boolean indexed=mask!=null && mask.get(ZoneSpatialIndex.local(x,y,z));
        while (target!=null && (target==this || target.special==special && (indexed
                ? target.sources.get(section)==mask
                : target.bounds.spatial().unchanged(bounds.spatial(),section) && target.watches(x,y,z)))) {
            synchronized (target) {
                if (target == current) {
                    target.publish(key,state,vertices);
                    return;
                }
            }
            target = current;
        }
    }

    private void publish(Key key, Object state, float[] vertices) {
        var previous = models.get(key);
        if (previous != null) {
            if (previous.state == state && Arrays.equals(previous.vertices, vertices)) return;
            models.remove(key);
            quads -= previous.vertices.length / 12;
        }
        snapshot = null;
        if (vertices == null || quads + vertices.length / 12 > MAX_QUADS) return;
        models.put(key, new Model(key.x,key.y,key.z,state,key.layer,vertices));
        quads += vertices.length / 12;
    }

    private synchronized Model[] collect() {
        if (snapshot == null) snapshot = models.values().toArray(EMPTY);
        return snapshot;
    }

    private synchronized void remove(Model stale) {
        // Do not evict a newer mesh submitted while the client checked the old block.
        var key = new Key(stale.x, stale.y, stale.z, stale.layer);
        if (models.get(key) == stale) {
            models.remove(key);
            quads -= stale.vertices.length / 12;
            snapshot = null;
        }
    }

    // Snapshot on the render thread. A rebuild can finish after a removal, or be
    // cancelled before upload. State identity and the native depth test are both required.
    static Model[] snapshot(ZoneBounds bounds, boolean special, Live live) {
        var layout = current;
        if (layout == null || layout.special != special || layout.bounds != bounds) return EMPTY;
        Model[] entries = layout.snapshot;
        if (entries == null) entries = layout.collect();
        int valid = 0;
        Model[] filtered = null;
        for (var model : entries) {
            if (!live.matches(model.x,model.y,model.z,model.state)) {
                if (filtered == null) filtered = entries.clone();
                layout.remove(model);
                continue;
            }
            if (filtered != null) filtered[valid] = model;
            valid++;
        }
        return filtered == null ? entries : Arrays.copyOf(filtered,valid);
    }

    private static final Model[] EMPTY = new Model[0];
}
