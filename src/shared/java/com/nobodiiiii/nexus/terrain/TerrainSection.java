package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.util.BitSet;
import java.util.Arrays;
import java.util.function.IntPredicate;

import static com.nobodiiiii.nexus.zone.ZoneSpatialIndex.CELLS;

/** Pinned, immutable section for read-only traversals. Null cells always delegate to native
 * storage at the same position. No world, palette, mutable cache or network references escape. */
public final class TerrainSection {
    @FunctionalInterface public interface Visitor {
        void accept(int index,TerrainCell remote);
    }

    private final ZoneBounds bounds;
    private final Section key;
    private final boolean special, mixed;
    private final TerrainPage base;
    private final Detail detail;

    /** The owner detaches a pinned directory before editing it. Untouched Y
     * layers stay shared, even across several generations of pinned readers. */
    static final class Detail {
        static final long BYTES=384L+4L*CELLS;
        final TerrainCell[][] layers;
        private int writable,unknown,occupied;
        private TerrainCell uniform;

        Detail(TerrainCell[] cells) {
            layers=new TerrainCell[16][];
            for (int y=0;y<16;y++) layers[y]=Arrays.copyOfRange(cells,y<<8,(y+1)<<8);
            writable=0xffff;
            uniform=cells[0];
            for (var cell:cells) {
                if (cell!=uniform) uniform=null;
                count(cell,1);
            }
        }
        Detail(Detail source) {
            layers=source.layers.clone();
            unknown=source.unknown;
            occupied=source.occupied;
            uniform=source.uniform;
        }
        private void count(TerrainCell cell,int delta) {
            if (cell==TerrainCell.UNKNOWN) unknown+=delta;
            else if (!cell.has(TerrainCell.AIR)) occupied+=delta;
        }
        TerrainCell get(int i) { return layers[i>>>8][i&255]; }
        void set(int i,TerrainCell cell) {
            var old=get(i);
            if (old==cell) return;
            int layer=i>>>8;
            if ((writable & (1<<layer))==0) {
                layers[layer]=layers[layer].clone();
                writable|=1<<layer;
            }
            count(old,-1);
            count(cell,1);
            uniform=null;
            layers[layer][i&255]=cell;
        }
    }
    private final Object basePin,detailPin;
    private final long revision, generation;
    private final long colliderBase;
    private final BitSet candidates;
    private final BitSet pendingBase;

    TerrainSection(ZoneBounds bounds,Section key,boolean special,TerrainPage base,Detail detail,
                   long revision,long generation,TerrainRetention retention) {
        this(bounds,key,special,base,detail,revision,generation,retention,0,null);
    }

    TerrainSection(ZoneBounds bounds,Section key,boolean special,TerrainPage base,Detail detail,
                   long revision,long generation,TerrainRetention retention,long colliderBase,BitSet candidates) {
        this(bounds,key,special,base,detail,revision,generation,retention,colliderBase,candidates,null);
    }

    TerrainSection(ZoneBounds bounds,Section key,boolean special,TerrainPage base,Detail detail,
                   long revision,long generation,TerrainRetention retention,long colliderBase,BitSet candidates,BitSet pendingBase) {
        this.colliderBase=colliderBase;
        this.candidates=candidates;
        this.pendingBase=pendingBase==null ? null : (BitSet)pendingBase.clone();
        this.bounds = bounds;
        this.key = key;
        this.special = special;
        this.mixed = bounds.classifySection(key.x(),key.y(),key.z())==ZoneBounds.RegionRelation.MIXED;
        this.base = base;
        this.detail = detail;
        basePin=retention.pin(base);
        detailPin=retention.pin(detail);
        this.revision = revision;
        this.generation = generation;
    }

    public Section address() { return key; }
    public long revision() { return revision; }
    public long generation() { return generation; }

    /** One identity for every cell, without a pending write or native override. */
    public TerrainCell uniform() {
        if (mixed || pendingBase!=null) return null;
        if (detail!=null && detail.uniform!=TerrainCell.UNKNOWN) return detail.uniform;
        return base==null ? TerrainCell.UNKNOWN : base.paletteSize()==1 ? base.get(0) : null;
    }

    public TerrainCell get(int index) {
        if (index<0 || index>=CELLS) throw new IndexOutOfBoundsException();
        if (mixed && bounds.ownsBlock(key.blockX(index),key.blockY(index),key.blockZ(index))==special) return null;
        if (detail!=null) {
            var cell=detail.get(index);
            if (cell!=TerrainCell.UNKNOWN) return cell;
        }
        return base==null || pendingBase!=null && pendingBase.get(index) ? TerrainCell.UNKNOWN : base.get(index);
    }

    /** Native values are obtained by the caller. An incomplete traversal cannot certify a structure. */
    public boolean visit(Visitor visitor) {
        boolean complete = true;
        for (int i=0; i<CELLS; i++) {
            var remote = get(i);
            if (remote==TerrainCell.UNKNOWN) complete = false;
            visitor.accept(i,remote);
        }
        return complete;
    }

    /** A previously certified page can only acquire holes at patched indices. */
    boolean completeCollider() {
        if (candidates==null) return nonAir(i -> false)>=0;
        for (int i=candidates.nextSetBit(0);i>=0;i=candidates.nextSetBit(i+1))
            if (get(i)==TerrainCell.UNKNOWN) return false;
        return true;
    }

    /** Compare two complete collider snapshots. Null requires a native rebuild after an
     * ownership change. Light and capability traffic must not wake a sleeping body. */
    public BitSet collisionChanges(TerrainSection previous) {
        if (!key.equals(previous.key) || revision==0 || previous.revision==0) throw new IllegalArgumentException();
        var changed = new BitSet();
        if (previous == this) return changed;
        // The consumer may have skipped a revision while a different ticket
        // was waiting. Only the exact predecessor can use this sparse mask.
        var bits=colliderBase==previous.revision ? candidates : null;
        for (int i=bits==null ? 0 : bits.nextSetBit(0);i>=0 && i<CELLS;
                i=bits==null ? i+1 : bits.nextSetBit(i+1)) {
            var before = previous.get(i);
            var after = get(i);
            if (before==after) continue;
            if (before==null || after==null) return null;
            if (!before.state().equals(after.state()) || before.fluid()!=after.fluid()
                    || before.flags()!=after.flags() || !before.collision().equals(after.collision())) changed.set(i);
        }
        return changed;
    }

    /** Match the native section fast path. A single occupied or unresolved cell rules it out. */
    public boolean onlyAir(IntPredicate nativeAir,IntPredicate pendingWrites) {
        if (pendingWrites==null && !mixed && detail!=null && detail.unknown==0) return detail.occupied==0;
        if (pendingWrites==null && pendingBase==null && !mixed && detail==null) return base!=null && base.unknown()==0 && base.nonAir()==0;
        for (int i=0; i<CELLS; i++) {
            var cell=pendingWrites!=null && pendingWrites.test(i) ? null : get(i);
            if (cell==null ? !nativeAir.test(i) : cell==TerrainCell.UNKNOWN || !cell.has(TerrainCell.AIR)) return false;
        }
        return true;
    }

    /** -1 means at least one cell is unresolved. A caller must not take an empty fast path then. */
    public int nonAir(IntPredicate nativeNonAir) {
        if (!mixed && detail!=null && detail.unknown==0) return detail.occupied;
        if (pendingBase==null && !mixed && detail==null) return base==null || base.unknown()!=0 ? -1 : base.nonAir();
        int count = 0;
        for (int i=0; i<CELLS; i++) {
            TerrainCell cell = get(i);
            if (cell==TerrainCell.UNKNOWN) return -1;
            if (cell==null ? nativeNonAir.test(i) : !cell.has(TerrainCell.AIR)) count++;
        }
        return count;
    }

    /** Highest non-air local Y, -1 if empty or -2 if a higher unresolved cell may hide the surface. */
    public int surface(int x,int z,IntPredicate nativeNonAir) {
        int column = (x & 15) | (z & 15)<<4;
        for (int y=15; y>=0; y--) {
            int index = y<<8 | column;
            TerrainCell cell = get(index);
            if (cell==TerrainCell.UNKNOWN) return -2;
            if (cell==null ? nativeNonAir.test(index) : !cell.has(TerrainCell.AIR)) return y;
        }
        return -1;
    }
}
