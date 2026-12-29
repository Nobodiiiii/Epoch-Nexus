package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.bridge.ChunkKey;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable 16³ masks for the union of the selected regions. Only six face
 * slabs are considered for the exterior. Shared faces, corners and overlaps
 * never turn into extra work for a producer. Local order is y,z,x.
 */
public final class ZoneSpatialIndex {
    public static final int CELLS = 4096;
    private static final int LIMIT = ChunkKey.LIMIT * 16;

    public record Section(int x, int y, int z) {
        public int blockX(int index) { return x * 16 + (index & 15); }
        public int blockZ(int index) { return z * 16 + ((index >>> 4) & 15); }
        public int blockY(int index) { return y * 16 + (index >>> 8); }
        public Section offset(int dx, int dy, int dz) { return new Section(x + dx, y + dy, z + dz); }
    }

    public static int local(int x, int y, int z) { return (x & 15) | ((z & 15) << 4) | ((y & 15) << 8); }

    public static final class Slice {
        public final Section section;
        private final BitSet inside = new BitSet();
        private final BitSet exterior = new BitSet();
        private int volume;
        private int low, high;

        private void freeze() {
            volume = inside.cardinality();
            if (volume == 0) return;
            int first = inside.nextSetBit(0), last = inside.length() - 1;
            int xs = 0, zs = 0;
            if (volume == CELLS) xs = zs = 65535;
            else for (int i = first; i >= 0 && (xs != 65535 || zs != 65535); i = inside.nextSetBit(i+1)) {
                xs |= 1 << (i & 15);
                zs |= 1 << (i >> 4 & 15);
            }
            low = (first & 3840) | Integer.numberOfTrailingZeros(zs) << 4 | Integer.numberOfTrailingZeros(xs);
            high = (last & 3840) | (31 - Integer.numberOfLeadingZeros(zs)) << 4 | (31 - Integer.numberOfLeadingZeros(xs));
        }

        public int minX() { return section.blockX(low); }
        public int minY() { return section.blockY(low); }
        public int minZ() { return section.blockZ(low); }
        public int maxX() { return section.blockX(high) + 1; }
        public int maxY() { return section.blockY(high) + 1; }
        public int maxZ() { return section.blockZ(high) + 1; }

        private Slice(Section section) { this.section = section; }
        private BitSet cells(boolean special) { return special ? inside : exterior; }
        public BitSet mask(boolean special) { return (BitSet) cells(special).clone(); }
        public int count(boolean special) { return special ? volume : exterior.cardinality(); }

        /** A peer may discard only old exterior cells absent from both masks of the new geometry. */
        public BitSet retiredExterior(ZoneSpatialIndex remaining) {
            var retired = mask(false);
            var kept = remaining.slice(section);
            if (kept != null) {
                retired.andNot(kept.inside);
                retired.andNot(kept.exterior);
            }
            return retired;
        }
        public boolean includes(boolean special, int index) { return cells(special).get(index); }
        public int next(boolean special, int index) { return cells(special).nextSetBit(index); }
        public boolean same(Slice other) {
            return other != null && inside.equals(other.inside) && exterior.equals(other.exterior);
        }
        public ZoneBounds.RegionRelation relation() {
            return volume == 0 ? ZoneBounds.RegionRelation.OUTSIDE
                : volume == CELLS ? ZoneBounds.RegionRelation.INSIDE : ZoneBounds.RegionRelation.MIXED;
        }
    }

    final int floor, ceiling;
    private final List<Slice> sections;
    private final Slice[] table;
    private final int[] ranks;
    private final Map<ChunkKey, Integer> volumes;
    private final GeneratedColumns generated;

    ZoneSpatialIndex(ZoneBounds bounds, int floor, int ceiling) {
        this(build(bounds, floor, ceiling));
    }

    private static Builder build(ZoneBounds bounds, int floor, int ceiling) {
        if (floor < ZoneBounds.MIN_BOX_Y || floor >= ceiling || ceiling > ZoneBounds.MAX_BOX_Y)
            throw new IllegalArgumentException("Invalid projection height");
        Builder builder = new Builder(floor, ceiling);
        builder.generated = bounds.generated();
        if (bounds.isBlockBox()) {
            for (var b : bounds.parts()) builder.region(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ, b.isChunkPart());
        } else {
            for (var c : bounds.columns()) builder.region(c.x * 16, bounds.minY, c.z * 16,
                c.x * 16 + 16, bounds.maxY, c.z * 16 + 16, true);
        }
        // Manual exterior faces inside an adjacent generated column already
        // belong to the same server. Do not install a host mirror there.
        if (!builder.generated.isEmpty())
            builder.slices.keySet().removeIf(key -> builder.generated.contains(key.x,key.z));
        for (var slice : builder.slices.values()) {
            slice.exterior.andNot(slice.inside);
            slice.freeze();
        }
        return builder;
    }

    private ZoneSpatialIndex(Builder builder) {
        generated = builder.generated;
        volumes = new LinkedHashMap<>();
        floor = builder.floor;
        ceiling = builder.ceiling;
        for (var slice : builder.slices.values()) {
            if (slice.volume > 0 || !slice.exterior.isEmpty())
                volumes.merge(new ChunkKey(slice.section.x, slice.section.z), slice.volume, Integer::sum);
        }
        sections = List.copyOf(builder.slices.values());
        table = new Slice[Integer.highestOneBit(Math.max(1, sections.size())) * 4];
        ranks = new int[table.length];
        int rank = 0;
        for (var slice : sections) {
            var key = slice.section;
            int i = index(key.x, key.y, key.z);
            while (table[i] != null) i = (i + 1) & (table.length - 1);
            table[i] = slice;
            ranks[i] = rank++;
        }
    }

    /** The directory and probe chains are immutable for a same-key edit.
     * Clone only references, then replace touched slices and column counts. */
    private ZoneSpatialIndex(ZoneSpatialIndex base,Map<Section,Slice> edits) {
        generated = base.generated;
        floor = base.floor;
        ceiling = base.ceiling;
        table = base.table.clone();
        ranks = base.ranks;
        var rows = base.sections.toArray(new Slice[0]);
        volumes = new LinkedHashMap<>(base.volumes);
        for (var entry : edits.entrySet()) {
            var key = entry.getKey();
            var next = entry.getValue();
            int i = index(key.x,key.y,key.z);
            while (!table[i].section.equals(key)) i = (i+1) & (table.length-1);
            int change = next.volume - table[i].volume;
            if (change != 0) volumes.merge(new ChunkKey(key.x,key.z),change,Integer::sum);
            rows[ranks[i]] = table[i] = next;
        }
        sections = java.util.Collections.unmodifiableList(java.util.Arrays.asList(rows));
    }

    private ZoneSpatialIndex(ZoneSpatialIndex base, GeneratedColumns columns) {
        generated = columns;
        floor = base.floor;
        ceiling = base.ceiling;
        table = base.table;
        ranks = base.ranks;
        sections = base.sections;
        volumes = base.volumes;
    }

    /** Unrelated exploration leaves the finite masks, their ranks and ticket set intact. */
    ZoneSpatialIndex withGenerated(GeneratedColumns columns) {
        if (generated == columns) return this;
        // The intersection is symmetric. For a small append, inspect the changed
        // bitmap paths against the finite index instead of walking every projection.
        int growth = columns.size() - generated.size();
        if (growth > 0 && growth < volumes.size()) {
            var changed = generated.xor(columns);
            int end = ChunkKey.LIMIT;
            boolean touches = changed.intersects(-end,-end,end,end,(x,z) ->
                projects(x,z) || projects(x-1,z) || projects(x+1,z) || projects(x,z-1) || projects(x,z+1));
            return touches ? null : new ZoneSpatialIndex(this,columns);
        }
        for (var key : volumes.keySet()) {
            int x = key.x, z = key.z;
            if (generated.contains(x,z) != columns.contains(x,z)
                || generated.contains(x-1,z) != columns.contains(x-1,z)
                || generated.contains(x+1,z) != columns.contains(x+1,z)
                || generated.contains(x,z-1) != columns.contains(x,z-1)
                || generated.contains(x,z+1) != columns.contains(x,z+1)) return null;
        }
        return new ZoneSpatialIndex(this,columns);
    }

    public Collection<Slice> sections() { return sections; }
    public Collection<ChunkKey> projectionColumns() { return java.util.Collections.unmodifiableSet(volumes.keySet()); }
    /** Only same-directory edits share the immutable rank table. */
    public boolean sameProjectionColumns(ZoneSpatialIndex other) { return other!=null && ranks==other.ranks; }
    public boolean projects(int x, int z) {
        return x >= -ChunkKey.LIMIT && z >= -ChunkKey.LIMIT && x < ChunkKey.LIMIT && z < ChunkKey.LIMIT
            && volumes.containsKey(new ChunkKey(x, z));
    }

    public int volume(int x, int z) {
        if (x < -ChunkKey.LIMIT || z < -ChunkKey.LIMIT || x >= ChunkKey.LIMIT || z >= ChunkKey.LIMIT) return 0;
        return volumes.getOrDefault(new ChunkKey(x, z), 0);
    }

    public Slice slice(Section key) { return slice(key.x, key.y, key.z); }

    public Slice slice(int x, int y, int z) {
        int slot = find(x,y,z);
        return slot < 0 ? null : table[slot];
    }

    private int find(int x,int y,int z) {
        for (int i = index(x, y, z); table[i] != null; i = (i + 1) & (table.length - 1)) {
            Section key = table[i].section;
            if (key.x == x && key.y == y && key.z == z) return i;
        }
        return -1;
    }

    /** Sample an owned layer for each X/Z of one 2D column without materializing
     * any cuboids. Empty positions keep the caller's reference height. Preserve
     * the order of sections used by geometric enumeration for equal distances. */
    public int[] nearestHeights(ChunkKey column,int reference) {
        if (reference < ZoneBounds.MIN_BOX_Y || reference >= ZoneBounds.MAX_BOX_Y)
            throw new IllegalArgumentException("Reference outside the native height range");
        int[] heights = new int[256];
        java.util.Arrays.fill(heights,reference);
        if (volumes.getOrDefault(column,0) == 0) return heights;
        var pending = new BitSet(256);
        pending.set(0,256);
        for (int d=0; !pending.isEmpty() && (reference-d>=floor || reference+d<ceiling); d++) {
            int lo = reference-d, hi = reference+d;
            int a = lo>=floor && lo<ceiling ? find(column.x,lo>>4,column.z) : -1;
            int b = d!=0 && hi>=floor && hi<ceiling ? find(column.x,hi>>4,column.z) : -1;
            if (a>=0 && b>=0 && ranks[b]<ranks[a]) {
                sampleLayer(table[b],hi,pending,heights);
                sampleLayer(table[a],lo,pending,heights);
            } else {
                if (a>=0) sampleLayer(table[a],lo,pending,heights);
                if (b>=0) sampleLayer(table[b],hi,pending,heights);
            }
        }
        return heights;
    }

    private static void sampleLayer(Slice page,int y,BitSet pending,int[] heights) {
        if (page.volume==0) return;
        int start = (y&15)<<8;
        for (int i=page.inside.nextSetBit(start); i>=0 && i<start+256; i=page.inside.nextSetBit(i+1)) {
            int at = i&255;
            if (pending.get(at)) {
                heights[at] = y;
                pending.clear(at);
            }
        }
    }

    private int index(int x, int y, int z) {
        int hash = x * 0x9e3779b9 ^ y * 0x85ebca6b ^ z * 0xc2b2ae35;
        return (hash ^ (hash >>> 16)) & (table.length - 1);
    }

    public boolean owns(int x, int y, int z) {
        var slice = slice(x >> 4, y >> 4, z >> 4);
        return slice != null ? slice.inside.get(local(x, y, z))
            : y >= floor && y < ceiling && generated.stores(x >> 4,y >> 4,z >> 4);
    }

    /** Examine only rows touched by a small pickup volume, even in an inverse section. */
    boolean nearby(boolean guest,int x,int y,int z,int r) {
        int minY = Math.max(floor,y-r), maxY = Math.min(ceiling-1,y+r);
        for (int cz=(z-r)>>4; cz<=(z+r)>>4; cz++) for (int cx=(x-r)>>4; cx<=(x+r)>>4; cx++)
            if (inColumn(guest,cx,cz,x-r,minY,z-r,x+r,maxY,z+r)) return true;
        return false;
    }

    boolean inColumn(boolean guest,int cx,int cz,int x1,int minY,int z1,int x2,int maxY,int z2) {
        int lowerZ = Math.max(cz*16,z1), upperZ = Math.min(cz*16+15,z2);
        int first = Math.max(cx*16,x1), width = Math.min(cx*16+15,x2)-first+1;
        if (width <= 0 || upperZ < lowerZ || minY > maxY) return false;
        for (int cy=minY>>4; cy<=maxY>>4; cy++) {
            Slice slice = slice(cx,cy,cz);
            int n = slice == null ? generated.stores(cx,cy,cz) ? CELLS : 0 : slice.volume;
            if (n == 0 || n == CELLS) {
                if ((n == CELLS) == guest) return true;
                continue;
            }
            for (int h=Math.max(minY,cy*16); h<=Math.min(maxY,cy*16+15); h++)
                for (int row=lowerZ; row<=upperZ; row++) {
                    int start = local(first,h,row);
                    int hit = guest ? slice.inside.nextSetBit(start) : slice.inside.nextClearBit(start);
                    if (hit >= 0 && hit < start + width) return true;
                }
        }
        return false;
    }

    boolean ownsHorizontal(int x, int z) {
        int first = local(x,0,z);
        for (int sy = floor >> 4; sy <= (ceiling - 1) >> 4; sy++) {
            var slice = slice(x >> 4, sy, z >> 4);
            if (slice != null && slice.volume != 0) for (int i = first; i < CELLS; i += 256)
                if (slice.inside.get(i)) return true;
        }
        return false;
    }

    /** Neighbour state can affect boundary capabilities and shape even if this mask stayed identical. */
    public boolean unchanged(ZoneSpatialIndex previous, Section key) {
        int x=key.x, y=key.y, z=key.z;
        return same(previous,x,y,z) && same(previous,x-1,y,z) && same(previous,x+1,y,z)
            && same(previous,x,y-1,z) && same(previous,x,y+1,z)
            && same(previous,x,y,z-1) && same(previous,x,y,z+1);
    }

    private boolean same(ZoneSpatialIndex other,int x,int y,int z) {
        if (generated != other.generated && generated.contains(x,z) != other.generated.contains(x,z)) return false;
        Slice a = slice(x,y,z), b = other.slice(x,y,z);
        return a == b || a != null && a.same(b);
    }

    private static final long WEST = 0x0001000100010001L, EAST = WEST << 15;
    private static final long[] AIR = new long[64];
    private static final long[] SOLID = new long[64];
    static { java.util.Arrays.fill(SOLID,-1L); }

    /**
     * An override changes the owner in one page and the exterior within one
     * Manhattan step. Reuse all other immutable slices, including their masks.
     */
    ZoneSpatialIndex edit(ZoneCells before, ZoneCells after, ZoneBounds terrain) {
        if (before == after) return this;
        var dirty = new LinkedHashSet<Section>();
        var builder = new Builder(floor,ceiling,this);
        var edits = after.modifiedFrom(before);
        for (var key : edits == null ? before.sections() : edits) builder.toggle(key, before, after, dirty);
        if (edits == null) for (var key : after.sections()) if (!before.sections().contains(key))
            builder.toggle(key, before, after, dirty);
        if (dirty.isEmpty()) return this;
        for (Section key : dirty) {
            // No vertical wall at a whole column's native build limit.
            if (terrain.hasWholeColumns() && !generated.contains(key.x,key.z) && terrain.wholeColumnAt(key.x,key.z)
                && terrain.spatial().slice(key) == null) continue;
            builder.recompute(key);
        }
        for (var entry : builder.slices.entrySet()) if (entry.getValue() == null || slice(entry.getKey()) == null) {
            var rebuilt = new Builder(floor,ceiling);
            rebuilt.generated = generated;
            for (var slice : sections) rebuilt.slices.put(slice.section,slice);
            for (var edit : builder.slices.entrySet()) {
                if (edit.getValue() == null) rebuilt.slices.remove(edit.getKey());
                else rebuilt.slices.put(edit.getKey(),edit.getValue());
            }
            return new ZoneSpatialIndex(rebuilt);
        }
        return new ZoneSpatialIndex(this,builder.slices);
    }

    /** Materialize exact disjoint cuboids only for consumers that still need a geometric enumeration. */
    List<ZoneBounds> cuboids(ZoneBounds layout) {
        var boxes = new ArrayList<ZoneBounds>();
        for (var part : layout.terrain().parts()) if (part.isChunkPart()
                && layout.solidColumnAt(part.minChunkX,part.minChunkZ)) boxes.add(part);
        for (Slice slice : sections) {
            if (slice.volume == 0 || generated.contains(slice.section.x,slice.section.z)
                    || layout.solidColumnAt(slice.section.x,slice.section.z)) continue;
            BitSet left = slice.mask(true);
            var k = slice.section;
            for (int start = left.nextSetBit(0); start >= 0; start = left.nextSetBit(start)) {
                int width = Math.min(16 - (start & 15), left.nextClearBit(start) - start);
                int depth = 1;
                while ((start >> 4 & 15) + depth < 16 && left.nextClearBit(start + 16*depth) >= start + 16*depth + width) depth++;
                int height = 1;
                grow: while ((start >>> 8) + height < 16) {
                    for (int z = 0; z < depth; z++) {
                        int row = start + height*256 + z*16;
                        if (left.nextClearBit(row) < row + width) break grow;
                    }
                    height++;
                }
                for (int y = 0; y < height; y++) for (int z = 0; z < depth; z++) {
                    int row = start + y*256 + z*16;
                    left.clear(row, row + width);
                }
                int x = k.blockX(start), y = k.blockY(start), z = k.blockZ(start);
                boxes.add(ZoneBounds.blockBox(x, y, z, x + width - 1, y + height - 1, z + depth - 1));
            }
        }
        return List.copyOf(boxes);
    }

    private static final class Builder {
        final Map<Section, Slice> slices = new LinkedHashMap<>();
        final int floor, ceiling;
        final ZoneSpatialIndex base;
        GeneratedColumns generated;
        Builder(int floor,int ceiling) { this(floor,ceiling,null); }
        Builder(int floor, int ceiling,ZoneSpatialIndex base) {
            this.floor = floor; this.ceiling = ceiling; this.base = base;
            generated = base == null ? GeneratedColumns.EMPTY : base.generated;
        }

        private Slice lookup(Section key) {
            return base == null || slices.containsKey(key) ? slices.get(key) : base.slice(key);
        }

        void toggle(Section key, ZoneCells before, ZoneCells after, LinkedHashSet<Section> dirty) {
            if (key.y * 16 >= ceiling || key.y * 16 + 16 <= floor) return;
            var a = before.page(key);
            var b = after.page(key);
            if (a.equals(b)) return;
            var changed = a.mask(1);
            changed.xor(b.mask(1));
            clip(key,changed);
            if (changed.isEmpty()) return;
            var next = new Slice(key);
            var previous = lookup(key);
            slices.put(key,next);
            if (previous != null) next.inside.or(previous.inside);
            else if (generated.stores(key.x,key.y,key.z)) next.inside.set(0,CELLS);
            next.inside.xor(changed);
            dirty.add(key);
            int faces = 0;
            for (int i = changed.nextSetBit(0); i >= 0 && faces != 63; i = changed.nextSetBit(i+1)) {
                if ((i & 15) == 0) faces |= 1;
                if ((i & 15) == 15) faces |= 2;
                if ((i & 240) == 0) faces |= 4;
                if ((i & 240) == 240) faces |= 8;
                if (i < 256) faces |= 16;
                if (i >= 3840) faces |= 32;
            }
            if ((faces & 1) != 0) dirty.add(key.offset(-1,0,0));
            if ((faces & 2) != 0) dirty.add(key.offset(1,0,0));
            if ((faces & 4) != 0) dirty.add(key.offset(0,0,-1));
            if ((faces & 8) != 0) dirty.add(key.offset(0,0,1));
            if ((faces & 16) != 0) dirty.add(key.offset(0,-1,0));
            if ((faces & 32) != 0) dirty.add(key.offset(0,1,0));
        }

        private void clip(Section k, BitSet bits) {
            int start = k.y * 16;
            if (floor > start) bits.clear(0, (floor - start) * 256);
            if (ceiling < start + 16) bits.clear((ceiling - start) * 256, CELLS);
        }

        private long[] words(Section key, boolean implicit) {
            Slice s = lookup(key);
            if (s == null && implicit && generated.stores(key.x,key.y,key.z)) return SOLID;
            if (s == null || s.inside.isEmpty()) return AIR;
            long[] words = s.inside.toLongArray();
            return words.length == 64 ? words : java.util.Arrays.copyOf(words, 64);
        }

        // Four consecutive X rows per word, four words per Y. Carry only the face
        // bits when an X, Z or Y shift crosses a row, word or section boundary.
        void recompute(Section k) {
            if (k.x < -ChunkKey.LIMIT || k.z < -ChunkKey.LIMIT || k.x >= ChunkKey.LIMIT || k.z >= ChunkKey.LIMIT
                || k.y*16 >= ceiling || k.y*16+16 <= floor) return;
            // Only mixed generated pages carry explicit masks. A solid page
            // is implicit and has no projection ticket of its own.
            boolean implicit = generated.contains(k.x,k.z);
            if (implicit) {
                if (!generated.includes(k.y)) return;
                var page = lookup(k);
                if (page == null || page.inside.cardinality() == CELLS) {
                    if (base != null && base.slice(k) != null) slices.put(k,null);
                    else slices.remove(k);
                    return;
                }
            }
            long[] own = words(k,implicit), west = words(k.offset(-1,0,0),implicit), east = words(k.offset(1,0,0),implicit),
                north = words(k.offset(0,0,-1),implicit), south = words(k.offset(0,0,1),implicit),
                below = words(k.offset(0,-1,0),implicit), above = words(k.offset(0,1,0),implicit);
            long[] outer = new long[64];
            for (int i = 0; i < 64; i++) {
                long here = own[i];
                long x = ((here & ~EAST) << 1) | ((here & ~WEST) >>> 1)
                    | ((west[i] & EAST) >>> 15) | ((east[i] & WEST) << 15);
                long z = (here << 16) | (here >>> 16)
                    | (((i & 3) == 0 ? north[i+3] : own[i-1]) >>> 48)
                    | (((i & 3) == 3 ? south[i-3] : own[i+1]) << 48);
                long y = (i < 4 ? below[i+60] : own[i-4]) | (i >= 60 ? above[i-60] : own[i+4]);
                outer[i] = (x | y | z) & ~here;
            }
            var updated = new Slice(k);
            updated.inside.or(BitSet.valueOf(own));
            updated.exterior.or(BitSet.valueOf(outer));
            clip(k,updated.exterior);
            if (!implicit && updated.inside.isEmpty() && updated.exterior.isEmpty()) {
                if (base != null && base.slice(k) != null) slices.put(k,null);
                else slices.remove(k);
            }
            else {
                updated.freeze();
                slices.put(k,updated);
            }
        }

        void region(int x, int y, int z, int endX, int endY, int endZ, boolean wholeColumn) {
            fill(true, x, y, z, endX, endY, endZ);
            fill(false, x - 1, y, z, x, endY, endZ);
            fill(false, endX, y, z, endX + 1, endY, endZ);
            fill(false, x, y, z - 1, endX, endY, z);
            fill(false, x, y, endZ, endX, endY, endZ + 1);
            if (!wholeColumn) {
                fill(false, x, y - 1, z, endX, y, endZ);
                fill(false, x, endY, z, endX, endY + 1, endZ);
            }
        }

        void fill(boolean inside, int x, int y, int z, int endX, int endY, int endZ) {
            x = Math.max(x, -LIMIT); z = Math.max(z, -LIMIT); y = Math.max(y, floor);
            endX = Math.min(endX, LIMIT); endZ = Math.min(endZ, LIMIT); endY = Math.min(endY, ceiling);
            if (x >= endX || y >= endY || z >= endZ) return;
            for (int cy = y >> 4; cy <= (endY - 1) >> 4; cy++)
                for (int cz = z >> 4; cz <= (endZ - 1) >> 4; cz++)
                    for (int cx = x >> 4; cx <= (endX - 1) >> 4; cx++) {
                        var key = new Section(cx, cy, cz);
                        BitSet mask = slices.computeIfAbsent(key, Slice::new).cells(inside);
                        int x0 = Math.max(0, x - cx * 16), x1 = Math.min(16, endX - cx * 16);
                        int y0 = Math.max(0, y - cy * 16), y1 = Math.min(16, endY - cy * 16);
                        int z0 = Math.max(0, z - cz * 16), z1 = Math.min(16, endZ - cz * 16);
                        if (x0 == 0 && x1 == 16 && z0 == 0 && z1 == 16) mask.set(y0 * 256, y1 * 256);
                        else for (int ly = y0; ly < y1; ly++) for (int lz = z0; lz < z1; lz++) {
                            int start = (ly << 8) + (lz << 4);
                            mask.set(start + x0, start + x1);
                        }
                    }
        }
    }
}
