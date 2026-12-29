package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.List;
import java.util.UUID;

public final class MovingPlotTest {
    private static void reject(Runnable work) {
        try { work.run(); throw new AssertionError("Invalid plot geometry accepted"); }
        catch (IllegalArgumentException expected) { }
    }

    public static void main(String[] args) {
        var id = UUID.randomUUID();
        int x = 20_481_025, z = 20_555_001;
        var plot = ZoneBounds.blockBox(x,-5,z,x+3,90,z+4).onPlot(id)
            .identified(UUID.randomUUID(),false).forNativePair("1.21.1","1.12.2");
        assert id.equals(plot.plotId()) && plot.minY == 0 && plot.requestedFloor() == -5;
        assert plot.playerSpace().empty();
        var other = ZoneBounds.blockBox(x+2048,64,z,x+2049,66,z+1).onPlot(UUID.randomUUID());
        var ground = ZoneBounds.blockBox(-2,63,-2,1,66,1);
        var shape = ZoneBounds.union(List.of(plot, ground, other));
        var manifest = new BlockBoxManifest(UUID.randomUUID(),shape,"main","peer","1.12.2",
            BlockBoxManifest.State.ACTIVE,1,1);
        long single = ZoneCells.pack(x+6,64,z), home = ZoneCells.pack(x,64,z);
        var next = manifest.single(single,true).single(home,true);
        var loaded = BlockBoxManifest.read(next.json());
        var b = loaded.bounds();
        assert b.terrain().parts().get(0).plotId().equals(id) && b.terrain().parts().get(2).plotId().equals(other.plotId());
        assert b.playerSpace().contains(0,64,0) && !b.playerSpace().contains(x+2,64,z);
        assert b.ownsBlock(x+6,64,z) && !b.ownsBlock(x,64,z) && b.ownsBlock(x+1,64,z);
        assert b.ownsBlock(x+2048,64,z) && !b.ownsBlock(x+1024,64,z);
        assert loaded.single(single,false).bounds().ownsBlock(x+2048,64,z);
        assert ZoneInteractionRules.reachesPeer(b,false,x+1.5,64,z-2,0,0,1,5,5);
        assert !ZoneInteractionRules.reachesPeer(b,false,x+1.5,64,z-2,0,0,1,5,1);
        reject(() -> plot.onPlot(UUID.randomUUID()));
        var column = ZoneBounds.fullColumn(new ChunkKey(4,4),0,256);
        reject(() -> column.onPlot(id));
        for (var invalid : List.of(column,shape,ZoneBounds.emptyBox(0,0,0))) {
            var data = invalid.writeGeometry();
            data.addProperty("plotId",id.toString());
            reject(() -> ZoneBounds.readGeometry(data));
        }
        System.out.println("PASS moving plot ownership, sparse edits and reload");
    }
}
