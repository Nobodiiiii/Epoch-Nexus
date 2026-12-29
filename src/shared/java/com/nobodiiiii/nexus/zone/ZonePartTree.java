package com.nobodiiiii.nexus.zone;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Depth-first AABB tree for large sparse layouts. Each node is two RGBA32I texels. */
public final class ZonePartTree {
    public static final int DIRECT_LIMIT = 64;
    private static final int STRIDE = 8;
    private static final int MIN_PAGE = ZoneBounds.MIN_BOX_Y >> 4, MAX_PAGE = ZoneBounds.MAX_BOX_Y >> 4;
    private final int[] nodes;
    private final Planes planes = new Planes();
    private final boolean indexed;
    private int size, written;
    private record Leaf(int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                        int openEnds, ZoneSpatialIndex.Slice mask) {}

    public ZonePartTree(List<ZoneBounds> parts) {
        this(parts.stream().map(ZonePartTree::box).toArray(Leaf[]::new), null);
    }

    private static Leaf box(ZoneBounds b) {
        return new Leaf(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ,b.isChunkPart() ? 1 : 0,null);
    }

    /** One leaf per actual section. A tight solid box needs no bit plane. */
    public static ZonePartTree pages(ZoneBounds layout) {
        return pages(layout,ColumnWindow.EMPTY);
    }

    public static ZonePartTree pages(ZoneBounds layout,ColumnWindow window) {
        var leaves = new ArrayList<Leaf>();
        for (var rect:window.rectangles) {
            int x=rect.x()*16,z=rect.z()*16,endX=rect.endX()*16,endZ=rect.endZ()*16;
            if (!rect.mixed()) {
                leaves.add(new Leaf(x,ZoneBounds.MIN_BOX_Y,z,endX,ZoneBounds.MAX_BOX_Y,endZ,1,null));
                continue;
            }
            int bottom=ZoneBounds.MIN_BOX_Y-1;
            for (int sy=MIN_PAGE;sy<MAX_PAGE;sy++) {
                if (layout.spatial().slice(rect.x(),sy,rect.z())==null) continue;
                if (bottom<sy*16) leaves.add(new Leaf(x,bottom,z,endX,sy*16,endZ,
                    bottom<ZoneBounds.MIN_BOX_Y ? 2 : 0,null));
                bottom=sy*16+16;
            }
            leaves.add(new Leaf(x,bottom,z,endX,ZoneBounds.MAX_BOX_Y+1,endZ,4,null));
        }
        for (var part : layout.terrain().parts()) if (part.isChunkPart()) {
            if (layout.solidColumnAt(part.minChunkX,part.minChunkZ)) leaves.add(box(part));
            else {
                // Only the native pages have holes. Outside both storage limits the
                // lease is still unbounded, including for a camera above the world.
                leaves.add(new Leaf(part.minX,part.minY-1,part.minZ,part.maxX,part.minY,part.maxZ,2,null));
                leaves.add(new Leaf(part.minX,part.maxY,part.minZ,part.maxX,part.maxY+1,part.maxZ,4,null));
            }
        }
        for (var slice : layout.spatial().sections()) {
            if (slice.count(true) == 0 || layout.solidColumnAt(slice.section.x(),slice.section.z())) continue;
            int volume = (slice.maxX()-slice.minX()) * (slice.maxY()-slice.minY()) * (slice.maxZ()-slice.minZ());
            leaves.add(new Leaf(slice.minX(),slice.minY(),slice.minZ(),slice.maxX(),slice.maxY(),slice.maxZ(),
                0, volume == slice.count(true) ? null : slice));
        }
        if (leaves.isEmpty() && !layout.generated().isEmpty()) return new ZonePartTree();
        return new ZonePartTree(leaves.toArray(new Leaf[leaves.size()]),layout.generated().isEmpty() ? layout : null);
    }

    // The camera may be far from every generated region. Keep a valid texture with zero live nodes.
    private ZonePartTree() { nodes=new int[4]; written=4; indexed=false; }

    private ZonePartTree(Leaf[] leaves,ZoneBounds layout) {
        if (leaves.length == 0) throw new IllegalArgumentException("Empty part tree");
        int masks = 0;
        for (var leaf : leaves) if (leaf.mask != null) masks++;
        // Even a two-leaf tree needs an internal node. With <= 64*24 occupied sections
        // and 32 RGBA32I texels per mixed leaf this stays below 65536 texels.
        written = Math.multiplyExact(STRIDE, leaves.length + leaves.length / 2);
        int capacity = Math.addExact(written, masks * 128);
        long columns = layout == null ? 0 : (long)(layout.maxChunkX-layout.minChunkX)*(layout.maxChunkZ-layout.minChunkZ);
        int entries = columns <= 4*ZoneBounds.MAX_COLUMNS ? (int)columns*(MAX_PAGE-MIN_PAGE) : 0;
        indexed = leaves.length >= 24 && entries != 0 && capacity+entries <= 65536*4;
        nodes = new int[capacity + (indexed ? entries : 0)];
        build(leaves, 0, leaves.length);
        if (masks == 0) written = size*STRIDE;
        if (indexed) index(layout,entries);
    }

    /** A point inside one section can go straight to its leaf. Keep the original
     * traversal for rays, boundary footprints and very distant sparse columns.
     * Zero denotes an empty page, -1 an ambiguous page, otherwise leaf index + 1. */
    private void index(ZoneBounds layout,int entries) {
        int width = layout.maxChunkX-layout.minChunkX;
        for (int i=0; i<size; i++) {
            int p = i*STRIDE;
            if (nodes[p+3]>0) continue;
            int ends = nodes[p+7];
            int start = (ends&3)!=0 ? MIN_PAGE : Math.max(MIN_PAGE,nodes[p+1]>>4);
            int end = (ends&5)!=0 ? MAX_PAGE : Math.min(MAX_PAGE,((nodes[p+5]-1)>>4)+1);
            int x = (nodes[p]>>4)-layout.minChunkX, z = (nodes[p+2]>>4)-layout.minChunkZ;
            int offset = written + (x+width*z)*(MAX_PAGE-MIN_PAGE);
            for (int y=start; y<end; y++) {
                int at = offset+y-MIN_PAGE;
                nodes[at] = nodes[at]==0 ? i+1 : -1;
            }
        }
        written += entries;
    }

    public Planes planes() { return planes; }

    /** Kept next to one uploaded tree. Interior edits leave both the tight
     * boxes and the page lookup grid valid. Validate the whole patch before
     * touching the CPU copy, then upload just the affected RGBA32I texels. */
    public static final class Planes {
        private final java.util.Map<ZoneSpatialIndex.Section,Integer> offsets = new java.util.HashMap<>();
        private Planes() {}

        public boolean patch(ZoneBounds before, ZoneBounds after, int[] data, java.util.function.IntConsumer upload) {
            if (before == null || before.terrain() != after.terrain() || before.cells().isEmpty()
                    || after.cells().isEmpty() || before.cells().exceedsChanges(after.cells(),32)) return false;
            var edits = before.cells().changesTo(after.cells());
            if (edits.isEmpty()) return true;
            int[] words = new int[edits.size()];
            int[] values = new int[edits.size()];
            int count = 0;
            for (var change : edits) {
                long p = change.position();
                int x = ZoneCells.x(p), y = ZoneCells.y(p), z = ZoneCells.z(p);
                var key = new ZoneSpatialIndex.Section(x>>4,y>>4,z>>4);
                Integer offset = offsets.get(key);
                if (offset == null || after.solidColumnAt(key.x(),key.z())) return false;
                var old = before.spatial().slice(key);
                var next = after.spatial().slice(key);
                if (old == null || next == null || next.count(true)==0
                        || old.minX()!=next.minX() || old.maxX()!=next.maxX()
                        || old.minY()!=next.minY() || old.maxY()!=next.maxY()
                        || old.minZ()!=next.minZ() || old.maxZ()!=next.maxZ()) return false;
                int bit = ZoneSpatialIndex.local(x,y,z);
                words[count] = offset + (bit>>5);
                values[count++] = 1 << (bit & 31);
            }
            for (int i=0;i<count;i++) {
                data[words[i]] ^= values[i]; // overrides flip ownership in both directions
                words[i] &= ~3;
            }
            Arrays.sort(words);
            for (int i=0;i<count;i++) if (i==0 || words[i]!=words[i-1]) upload.accept(words[i]);
            return true;
        }
    }

    public boolean indexed() { return indexed; }
    public int size() { return size; }
    public int[] data() { return Arrays.copyOf(nodes,written); }

    private void build(Leaf[] boxes, int from, int end) {
        var first = boxes[from];
        int ends = first.openEnds;
        int x = first.minX, y = first.minY, z = first.minZ, east = first.maxX, top = first.maxY, south = first.maxZ;
        for (int i = from + 1; i < end; i++) {
            var b = boxes[i];
            ends |= b.openEnds;
            x = Math.min(x, b.minX); y = Math.min(y, b.minY); z = Math.min(z, b.minZ);
            east = Math.max(east, b.maxX); top = Math.max(top, b.maxY); south = Math.max(south, b.maxZ);
        }
        int at = size++ * STRIDE;
        nodes[at] = x; nodes[at + 1] = y; nodes[at + 2] = z;
        nodes[at + 4] = east; nodes[at + 5] = top; nodes[at + 6] = south;
        nodes[at + 7] = (ends & 1) != 0 || ends == 6 ? 1 : ends;
        if (end - from == 1) {
            if (first.mask != null) {
                // Negative leaf tag is the absolute RGBA texel offset of its 4096 bits.
                nodes[at + 3] = -(written / 4);
                planes.offsets.put(first.mask.section,written);
                for (long word : first.mask.mask(true).toLongArray()) {
                    nodes[written++] = (int)word;
                    nodes[written++] = (int)(word >>> 32);
                }
                written = -nodes[at+3]*4 + 128;
            }
            return;
        }
        if (end - from <= 8) {
            for (int i = from; i < end; i++) build(boxes, i, i + 1);
        } else {
            int dx = east - x, dy = top - y, dz = south - z;
            Arrays.sort(boxes, from, end, Comparator.comparingInt(b -> dx >= dy && dx >= dz ? b.minX + b.maxX
                : dy >= dz ? b.minY + b.maxY : b.minZ + b.maxZ));
            int mid = (from + end) >>> 1;
            build(boxes, from, mid);
            build(boxes, mid, end);
        }
        nodes[at + 3] = size; // zero on leaves, otherwise the next node after the whole subtree
    }
}
