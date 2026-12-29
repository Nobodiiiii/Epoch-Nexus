package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/** An independently computed address book for both native ends. Coordinates
 * are never inferred from the sender's page lengths or selection order. */
public final class MigrationGrid {
    public static final class Page {
        private final Section section;
        private final int offset;
        private final short[] indices;
        private final byte[] mask;

        private Page(ZoneSpatialIndex.Slice slice,int offset) {
            this.section = slice.section;
            this.offset = offset;
            int count = slice.count(true);
            if (count == ZoneSpatialIndex.CELLS) {
                indices = null;
                mask = new byte[0];
            } else {
                indices = new short[count];
                var bits = slice.mask(true);
                mask = bits.toByteArray();
                int n = 0;
                for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i+1)) indices[n++] = (short)i;
            }
        }

        public Section section() { return section; }
        public long address() { return ZoneCells.pack(section.x()*16,section.y()*16,section.z()*16); }
        public int offset() { return offset; }
        public int size() { return indices == null ? ZoneSpatialIndex.CELLS : indices.length; }
        public byte[] selection() { return mask.clone(); }
        public void verify(long address,byte[] selected) throws IOException {
            if (address != address() || !Arrays.equals(selected,mask))
                throw new IOException("原生搬迁区段坐标或选区位图不符 " + section);
        }
        private int local(int index) { return indices == null ? index-offset : indices[index-offset]; }
    }

    private final List<Page> pages;
    private final int[] ends;
    private final int size;
    private final boolean full;

    private MigrationGrid(ZoneBounds area,int floor,int ceiling) {
        if (!area.isBlockBox() || !area.cells().isEmpty()) throw new IllegalArgumentException("原生搬迁需要可编辑的区域");
        for (var part : area.parts()) {
            if (Math.min(part.maxY,ceiling) <= Math.max(part.minY,floor)
                    || !part.isChunkPart() && (floor > part.minY || ceiling < part.maxY))
                throw new IllegalArgumentException("三维区域超出两端共同高度");
        }
        var slices = new ArrayList<ZoneSpatialIndex.Slice>();
        for (var slice : area.spatial(floor,ceiling).sections()) if (slice.count(true) > 0) slices.add(slice);
        var order = Comparator.comparingInt(Section::x).thenComparingInt(Section::z).thenComparingInt(Section::y);
        slices.sort(Comparator.comparing(s -> s.section,order));
        ends = new int[slices.size()];
        var entries = new ArrayList<Page>(slices.size());
        int total = 0;
        for (var slice : slices) {
            var page = new Page(slice,total);
            ends[entries.size()] = total = Math.addExact(total,page.size());
            entries.add(page);
        }
        pages = List.copyOf(entries);
        size = total;
        full = size == pages.size()*ZoneSpatialIndex.CELLS;
    }

    public static MigrationGrid of(ZoneBounds area) {
        return new MigrationGrid(area,ZoneBounds.MIN_BOX_Y,ZoneBounds.MAX_BOX_Y);
    }

    public static MigrationGrid of(ZoneBounds area,int floor,int ceiling) {
        return new MigrationGrid(area,floor,ceiling);
    }

    public int size() { return size; }
    public List<Page> pages() { return pages; }

    public int number(int index) {
        Objects.checkIndex(index,size);
        if (full) return index / ZoneSpatialIndex.CELLS;
        if (ends.length == 1) return 0;
        int i = Arrays.binarySearch(ends,index+1);
        return i < 0 ? ~i : i;
    }

    public <P> Positions<P> positions(BoxMigration.Position<P> factory) {
        return new Positions<>(this,factory);
    }

    /** No position array or per-cell key is retained for full sections. */
    public static final class Positions<P> extends AbstractList<P> implements RandomAccess {
        private final MigrationGrid grid;
        private final BoxMigration.Position<P> factory;
        private Positions(MigrationGrid grid,BoxMigration.Position<P> factory) {
            this.grid = grid;
            this.factory = factory;
        }
        public MigrationGrid grid() { return grid; }
        @Override public int size() { return grid.size; }
        @Override public P get(int index) {
            var page = grid.pages.get(grid.number(index));
            int local = page.local(index);
            var key = page.section;
            return factory.create(key.blockX(local),key.blockY(local),key.blockZ(local));
        }
    }
}
