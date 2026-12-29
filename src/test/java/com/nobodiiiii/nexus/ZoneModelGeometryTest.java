package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.List;

/** Original block coordinates, lifetime and worker publication, without any GL or game classes. */
public final class ZoneModelGeometryTest {
    private static final Object STATE = new Object();
    private static final ZoneModelGeometry.Live LIVE = (x,y,z,state) -> state == STATE;

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }

    private static ByteBuffer quad(int x, int y, int z, float dx, float dy, float dz) {
        // Padding on both sides stands in for other blocks in the same native buffer.
        var data = ByteBuffer.allocate(6*32).order(ByteOrder.nativeOrder());
        for (int i=0; i<4; i++) {
            data.position(32 + i*32);
            data.putFloat((x&15) + dx + (i==1 || i==2 ? 1 : 0));
            data.putFloat((y&15) + dy + (i>=2 ? 1 : 0));
            data.putFloat((z&15) + dz + (i==1 || i==2 ? 1 : 0));
        }
        return data;
    }

    private static void sample(ZoneModelGeometry model, int x, int y, int z, float dx, float dy, float dz, int layer) {
        var data = quad(x,y,z,dx,dy,dz);
        int position = data.position();
        model.emitted(x,y,z,STATE,layer,data,32,160,32);
        check(data.position()==position && data.limit()==192,"Native buffer cursor was modified");
    }

    private static void edges() {
        for (int x : new int[]{-17,0,29999982}) for (int y : new int[]{-32,63,255}) {
            int z = -16;
            var bounds = ZoneBounds.blockBox(x,y,z,x,y,z);
            ZoneModelGeometry.configure(bounds,true,(a,b,c) -> {});
            var model = ZoneModelGeometry.watch(x,y,z);
            check(model!=null && ZoneModelGeometry.watch(x-1,y,z)==null,"Only the selected cell owns its geometry");
            for (int axis=0; axis<3; axis++) for (float d : new float[]{-.1875f,.25f}) {
                sample(model,x,y,z,axis==0 ? d : 0,axis==1 ? d : 0,axis==2 ? d : 0,0);
                var list = ZoneModelGeometry.snapshot(bounds,true,LIVE);
                check(list.length==1 && list[0].vertices()[axis]==d,"Offset lost at large or negative coordinates");
                check(list==ZoneModelGeometry.snapshot(bounds,true,LIVE),"Unchanged scene must share its VBO inputs");
            }
            sample(model,x,y,z,0,0,0,0);
            check(ZoneModelGeometry.snapshot(bounds,true,LIVE).length==0,"Ordinary flush faces stay on the seam path");
            sample(model,x,y,z,-.2f,-.1f,.2f,ZoneModelGeometry.TRANSLUCENT);
            sample(model,x,y,z,-.2f,-.1f,.2f,1);
            check(ZoneModelGeometry.snapshot(bounds,true,LIVE).length==2,"Independent native layers");
            check(ZoneModelGeometry.snapshot(bounds,false,LIVE).length==0,"Wrong role must not consume evidence");
            check(ZoneModelGeometry.snapshot(bounds,true,(a,b,c,state)->false).length==0
                && ZoneModelGeometry.snapshot(bounds,true,LIVE).length==0,"Replacement and unload invalidate the old model");
            ZoneModelGeometry.configure(bounds,false,(a,b,c)->{});
            var corner = ZoneModelGeometry.watch(x-1,y-1,z-1);
            check(corner!=null && ZoneModelGeometry.watch(x,y,z)==null,"Exterior diagonal at a section corner");
            sample(corner,x-1,y-1,z-1,.2f,.2f,.2f,1);
            check(ZoneModelGeometry.snapshot(bounds,false,LIVE).length==1,"Crossing a corner should be admitted");
            model.emitted(x,y,z,STATE,0,quad(x,y,z,-.25f,0,0),32,160,32);
            check(ZoneModelGeometry.snapshot(bounds,false,LIVE).length==1,"Retired worker wrote to the opposite owner");
        }
    }

    private static void edits() {
        var dirty = new HashSet<Section>();
        ZoneModelGeometry.Dirty mark = (x,y,z) -> dirty.add(new Section(x,y,z));
        var empty = ZoneBounds.emptyBox(0,64,0);
        long pos = ZoneCells.pack(0,64,0);
        var cell = empty.withCells(ZoneCells.EMPTY.with(pos,true));
        ZoneModelGeometry.configure(cell,true,mark);
        check(dirty.equals(new HashSet<>(List.of(new Section(0,4,0)))),"Only one guest section should rebuild");
        var layout = ZoneModelGeometry.watch(0,64,0);
        sample(layout,0,64,0,-.25f,0,0,0);
        dirty.clear();
        var next = cell.withCells(cell.cells().with(ZoneCells.pack(1024,64,32),true));
        ZoneModelGeometry.configure(next,true,mark);
        check(!dirty.contains(new Section(0,4,0)) && dirty.contains(new Section(64,4,2)),
            "A distant placement invalidated an unrelated mesh");
        check(ZoneModelGeometry.snapshot(next,true,LIVE).length==1,"Distant edits must preserve the valid source");
        // The worker began before the unrelated edit, but the native upload finishes afterwards.
        sample(layout,0,64,0,-.125f,0,0,1);
        check(ZoneModelGeometry.snapshot(next,true,LIVE).length==2,"Lost an in-flight mesh on a distant edit");
        var enlarged = next.withCells(next.cells().with(ZoneCells.pack(-1,64,0),true));
        ZoneModelGeometry.configure(enlarged,true,mark);
        check(ZoneModelGeometry.snapshot(enlarged,true,LIVE).length==0,"An internal same-version seam needs no override");
        ZoneModelGeometry.configure(empty,true,mark);
        check(ZoneModelGeometry.watch(0,64,0)==null && ZoneModelGeometry.snapshot(cell,true,LIVE).length==0,
            "Retired cells must not keep old mesh data");
        ZoneModelGeometry.configure(cell,true,mark);
        sample(layout,0,64,0,-.25f,0,0,0);
        check(ZoneModelGeometry.snapshot(cell,true,LIVE).length==0,"Late worker crossed a detached session");
        var column = new ZoneBounds(-1,0,0,1,-64,320);
        ZoneModelGeometry.configure(column,true,mark);
        check(ZoneModelGeometry.watch(-8,64,8)==null && ZoneModelGeometry.watch(-1,64,8)!=null,
            "Interior column blocks must stay off the observation path");
        dirty.clear();
        ZoneModelGeometry.configure(new ZoneBounds(0,8,0,8,-64,320),true,mark);
        check(!dirty.contains(new Section(3,4,4)) && ZoneModelGeometry.watch(63,64,64)==null
            && ZoneModelGeometry.watch(127,64,64)!=null,"Adjacent columns must not create internal model boundaries");
    }

    public static void main(String[] args) {
        try {
            edges();
            ZoneModelGeometry.reset();
            edits();
        } finally { ZoneModelGeometry.reset(); }
        System.out.println("PASS block origin, all six faces, diagonal, negative and distant coordinates, edits and worker lifetime");
    }
}
