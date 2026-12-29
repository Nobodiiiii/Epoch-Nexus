package com.nobodiiiii.nexus.zone;

import java.util.*;

/** A camera-local cover of generated columns. Adjacent identical runs share a rectangle.
 * Mixed columns retain their own footprint for the per-section holes in ZonePartTree. */
public final class ColumnWindow {
    public record Rect(int x,int z,int endX,int endZ,boolean mixed) {}
    public static final ColumnWindow EMPTY = new ColumnWindow();
    public final List<Rect> rectangles;
    private final ZoneBounds shape;
    private final int cx,cz,reach;
    private ColumnWindow() { shape=null; cx=cz=reach=0; rectangles=List.of(); }

    private static final ThreadLocal<ColumnWindow> cache=new ThreadLocal<>();
    public static ColumnWindow at(ZoneBounds shape,int x,int z,int radius) {
        if (shape.generated().isEmpty()) return EMPTY;
        var old=cache.get();
        if (old!=null && old.shape==shape && Math.abs(x-old.cx)+radius<=old.reach
                && Math.abs(z-old.cz)+radius<=old.reach) return old;
        var next=new ColumnWindow(shape,x,z,radius+8);
        cache.set(next);
        return next;
    }

    private ColumnWindow(ZoneBounds shape,int cx,int cz,int reach) {
        this.shape=shape;
        this.cx=cx;
        this.cz=cz;
        this.reach=reach;
        var result=new ArrayList<Rect>();
        var rows=new TreeMap<Integer,BitSet>();
        int west=cx-reach;
        shape.generated().forEach(west,cz-reach,cx+reach+1,cz+reach+1,(x,z)->{
            if (!shape.cells().isEmpty() && !shape.solidColumnAt(x,z))
                result.add(new Rect(x,z,x+1,z+1,true));
            else rows.computeIfAbsent(z,k->new BitSet()).set(x-west);
        });
        var runs=new HashMap<Long,Integer>();
        for (var row:rows.entrySet()) {
            var bits=row.getValue();
            int z=row.getKey();
            for (int start=bits.nextSetBit(0);start>=0;) {
                int end=bits.nextClearBit(start);
                long key=((long)start<<32)|end;
                var index=runs.get(key);
                if (index!=null && result.get(index).endZ==z)
                    result.set(index,new Rect(west+start,result.get(index).z,west+end,z+1,false));
                else {
                    runs.put(key,result.size());
                    result.add(new Rect(west+start,z,west+end,z+1,false));
                }
                start=bits.nextSetBit(end);
            }
        }
        rectangles=List.copyOf(result);
    }
}
