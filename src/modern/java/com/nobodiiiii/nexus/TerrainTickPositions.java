package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.box.MigrationVolume;
import com.nobodiiiii.nexus.box.MigrationImpact;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;

/** Identify work that must stay with the source. The destination keeps its own scheduler. */
public final class TerrainTickPositions {
    private TerrainTickPositions() {}

    public static ZoneCells snapshot(ServerLevel level, MigrationVolume volume,MigrationImpact.Discard discard) throws IOException {
        var result = new ZoneCells.Builder();
        var area = volume.transferable();
        for (var column : volume.area().columns()) {
            var chunk = level.getChunkSource().getChunkNow(column.x,column.z);
            if (chunk == null) throw new BoxMigration.Pending("原生计划刻所在区块尚未加载 " + column);
            for (var tick : NativeTicks.snapshot(level,chunk)) {
                if (area.owns(tick.x,tick.y,tick.z)) result.set(ZoneCells.pack(tick.x,tick.y,tick.z),true);
                else for (var layer : volume.clear()) if (layer.ownsBlock(tick.x,tick.y,tick.z)) {
                    discard.tick("fluid".equals(tick.domain));
                    break;
                }
            }
        }
        return result.build();
    }
}
