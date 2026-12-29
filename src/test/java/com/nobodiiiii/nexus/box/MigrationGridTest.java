package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** Compare section-addressed transfers with an independent coordinate set, including
 * disconnected selections in one page, negative coordinates and partial pages. */
public final class MigrationGridTest {
    private record Packet(long address,byte[] mask,List<Long> palette,int[] words) {}

    public static void main(String[] args) throws IOException {
        var selections = new ArrayList<>(List.of(
            ZoneBounds.blockBox(-17,-17,-17,-2,-2,-2),
            ZoneBounds.blockBox(-1,-13,-1,0,0,16),
            ZoneBounds.blockBox(-11,-1,-11,-1,-1,-3),
            ZoneBounds.blockBox(0,16,0,15,31,15),
            ZoneBounds.blockBox(14,32,14,17,40,17)));
        var expected = new HashSet<Long>();
        for (var region : selections) for (int y=region.minY; y<region.maxY; y++)
            for (int z=region.minZ; z<region.maxZ; z++) for (int x=region.minX; x<region.maxX; x++)
                check(expected.add(ZoneCells.pack(x,y,z)));
        var source = BoxMigration.positions(ZoneBounds.union(selections),ZoneCells::pack);
        Collections.reverse(selections);
        var target = MigrationGrid.of(ZoneBounds.union(selections));
        var positions = target.positions(ZoneCells::pack);
        check(source.equals(positions) && positions.size() == expected.size() && expected.equals(new HashSet<>(positions)));
        check(target.pages().size() > (target.size()+4095)/4096);
        var stream = new ArrayList<Packet>();
        var writer = new TerrainPages.Writer<Long>(source.grid(),(page,palette,words) ->
            stream.add(new Packet(page.address(),page.selection(),palette,words)));
        for (long p : source) writer.add(p,(p & 1) == 0 ? 19 : 0);
        writer.finish();
        check(stream.size() == target.pages().size());
        int offset = 0;
        for (var page : target.pages()) {
            var mask = BitSet.valueOf(page.selection());
            if (mask.isEmpty()) mask.set(0,4096);
            check(mask.cardinality() == page.size() && offset == page.offset());
            for (int i=mask.nextSetBit(0); i >= 0; i=mask.nextSetBit(i+1)) {
                long p = source.get(offset++);
                check(ZoneSpatialIndex.local(ZoneCells.x(p),ZoneCells.y(p),ZoneCells.z(p)) == i);
                check(page.address() == ZoneCells.pack(ZoneCells.x(p)&~15,ZoneCells.y(p)&~15,ZoneCells.z(p)&~15));
            }
        }
        var restored = read(target,stream,TerrainPages.FORMAT);
        for (int i=0; i<target.size(); i++) {
            long p = positions.get(i);
            check(restored.state(i) == p && restored.proxy(i) == ((p&1) == 0 ? 19 : 0));
        }
        Collections.swap(stream,0,1);
        reject(target,stream,TerrainPages.FORMAT);
        Collections.swap(stream,0,1);
        stream.get(0).mask[0] ^= 1;
        reject(target,stream,TerrainPages.FORMAT);
        stream.get(0).mask[0] ^= 1;
        reject(target,stream,TerrainPages.FORMAT-1);
        reject(target,stream.subList(1,stream.size()),TerrainPages.FORMAT);
        System.out.println("PASS " + target.size() + " selected cells, " + target.pages().size()
            + " addressed pages, selection order, wrong locations, masks and missing pages");
    }

    private static TerrainPages<Long> read(MigrationGrid grid,List<Packet> stream,int format) throws IOException {
        return TerrainPages.read(grid,format,stream.size(),(n,page) -> {
            var input = stream.get(n);
            page.verify(input.address,input.mask);
            return new TerrainPages.Input<>(input.words,input.palette.size(),input.palette::get);
        });
    }
    private static void reject(MigrationGrid grid,List<Packet> stream,int format) {
        try { read(grid,stream,format); throw new AssertionError("Accepted invalid address"); } catch (IOException expected) {}
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
