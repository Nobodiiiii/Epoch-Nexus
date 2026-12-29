package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.network.play.server.SPacketChunkData;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.world.chunk.Chunk;

import java.util.IdentityHashMap;
import java.util.Map;

/** 1.12 has no separate light packet. Coalesce native section masks until tick end,
 * then send through the existing watcher list without loading an absent column. */
final class LegacyLightUpdates {
    private final Map<Chunk,Integer> dirty=new IdentityHashMap<>();

    void changed(Chunk chunk,int section) {
        if (section>=0 && section<16) dirty.merge(chunk,1<<section,(a,b)->a|b);
    }

    void flush(LegacyBox box) {
        if (dirty.isEmpty()) return;
        Map<Chunk,Integer> batch=new IdentityHashMap<>(dirty);
        dirty.clear();
        for (Map.Entry<Chunk,Integer> entry:batch.entrySet()) {
            Chunk chunk=entry.getKey();
            PlayerChunkMapEntry watch=box.world.getPlayerChunkMap().getEntry(chunk.x,chunk.z);
            if (watch==null || !watch.isSentToPlayers() || watch.getChunk()!=chunk
                    || !LegacyOptics.needsLightBroadcast(box,chunk)) continue;
            Count.WORLD_BOUNDARY_LIGHT_QUERIES.hit();
            int mask=entry.getValue();
            // 65535 means a full replacement, which drops lit air sections.
            if (mask==65535) {
                watch.sendPacket(new SPacketChunkData(chunk,255));
                mask=65280;
            }
            watch.sendPacket(new SPacketChunkData(chunk,mask));
        }
    }
}
