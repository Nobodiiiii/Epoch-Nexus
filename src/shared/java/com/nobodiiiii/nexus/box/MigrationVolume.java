package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;

import java.util.ArrayList;
import java.util.List;

/** A sealed selection in source coordinates. Only shared pages ever reach the state mapper. */
public record MigrationVolume(ZoneBounds area, GameVersion.Height common, List<ZoneBounds> clear) {
    public MigrationVolume {
        clear = List.copyOf(clear);
    }

    public static MigrationVolume plan(BlockBoxManifest manifest, GameVersion.Height source, GameVersion.Height target) {
        boolean returning = manifest.state() == BlockBoxManifest.State.UNLOCKING;
        if (!returning && manifest.state() != BlockBoxManifest.State.CREATING)
            throw new IllegalArgumentException("仅能为迁移事务计算高度");
        int floor = Math.max(source.minY(),target.minY()), ceiling = Math.min(source.maxY(),target.maxY());
        var area = manifest.transferBounds();
        var clear = new ArrayList<ZoneBounds>();
        for (var part : area.parts()) {
            int from = part.isChunkPart() ? source.minY() : returning ? part.minY : part.requestedFloor();
            int through = part.isChunkPart() ? source.maxY() : returning ? part.maxY : part.requestedCeiling();
            int low = Math.max(floor,from), high = Math.min(ceiling,through);
            if (from < source.minY() || through > source.maxY() || low >= high
                    || !part.isChunkPart() && (low != part.minY || high != part.maxY))
                throw new IllegalArgumentException("原生建造范围与请求的迁移选区不符");
            if (from < low) clear.add(layer(part,from,low));
            if (through > high) clear.add(layer(part,high,through));
        }
        return new MigrationVolume(area,new GameVersion.Height(floor,ceiling),clear);
    }

    private static ZoneBounds layer(ZoneBounds part, int floor, int ceiling) {
        return ZoneBounds.blockBox(part.minX,floor,part.minZ,part.maxX-1,ceiling-1,part.maxZ-1);
    }

    public int clearCount() {
        int result = 0;
        for (var b : clear) result = Math.addExact(result,(b.maxX-b.minX)*(b.maxY-b.minY)*(b.maxZ-b.minZ));
        return result;
    }

    public ZoneSpatialIndex transferable() { return area.spatial(common.minY(),common.maxY()); }

    public <P> MigrationGrid.Positions<P> positions(BoxMigration.Position<P> factory) {
        return BoxMigration.positions(area,common.minY(),common.maxY(),factory);
    }

    /** Heights only remove independent claims actually intersecting this selection. */
    public ZoneCells discarded(BlockBoxManifest manifest) {
        if (clear.isEmpty()) return ZoneCells.EMPTY;
        var result = ZoneCells.EMPTY;
        for (var range : clear) {
            result = result.union(manifest.bounds().cells().inside(range));
            result = result.union(manifest.aligned().inside(range));
        }
        return result;
    }
}
