package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.SectionPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.server.ServerChunkProvider;
import net.minecraft.world.server.ServerWorldLightManager;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.Map;

/** Forge 36 queues light checks on its own worker and broadcasts separate light packets. */
final class LegacyLightUpdates {
    private final Map<Section,BitSet> dirty=new LinkedHashMap<>();

    void check(Section key,int index) {
        dirty.computeIfAbsent(key,k->new BitSet()).set(index);
    }

    void flush(LegacyBox box) {
        if (dirty.isEmpty()) return;
        ServerChunkProvider source=box.world.getChunkSource();
        ServerWorldLightManager engine=source.getLightEngine();
        OpticalSnapshot view=ZoneWorld.opticalSnapshot(box.world);
        for (Map.Entry<Section,BitSet> entry:dirty.entrySet()) {
            Section key=entry.getKey();
            Chunk chunk=source.getChunkNow(key.x(),key.z());
            if (chunk==null) continue;
            SectionPos section=SectionPos.of(key.x(),key.y(),key.z());
            ChunkSection storage=chunk.getSections()[key.y()];
            boolean empty=(storage==null || storage.isEmpty()) && (view==null || !view.active()
                || !view.sectionHasLight(key.x(),key.y(),key.z(),view.bounds().storageSpace(key.x(),key.z())));
            if (!empty) engine.updateSectionStatus(section,false);
            BitSet cells=entry.getValue();
            for (int i=cells.nextSetBit(0);i>=0;i=cells.nextSetBit(i+1))
                engine.checkBlock(new BlockPos(key.blockX(i),key.blockY(i),key.blockZ(i)));
            if (empty) engine.updateSectionStatus(section,true);
        }
        dirty.clear();
    }
}
