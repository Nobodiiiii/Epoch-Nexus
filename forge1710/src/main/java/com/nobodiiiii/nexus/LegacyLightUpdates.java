package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S21PacketChunkData;
import net.minecraft.server.management.PlayerManager;
import net.minecraft.util.LongHashMap;
import net.minecraft.world.chunk.Chunk;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 1.7.10 has no separate light packet. Coalesce native section masks until tick end,
 * then send through the existing watcher list without loading an absent column. */
final class LegacyLightUpdates {
    private final Map<Chunk,Integer> dirty=new IdentityHashMap<>();

    private static final class Access {
        static final Field INSTANCES=NativeField.find("chunk watchers",PlayerManager.class,"playerInstances","field_72700_c");
        static final Field WATCHERS;
        static final Method SEND;
        static {
            Field watchers=null;
            Method send=null;
            try {
                Class<?> entry=Class.forName("net.minecraft.server.management.PlayerManager$PlayerInstance");
                watchers=NativeField.find("chunk watcher players",entry,"playersWatchingChunk","field_73263_b");
                for (String name:new String[]{"sendToAllPlayersWatchingChunk","func_151251_a"}) {
                    try {
                        send=entry.getDeclaredMethod(name,Packet.class);
                        send.setAccessible(true);
                        break;
                    } catch (NoSuchMethodException ignored) {}
                }
            } catch (ClassNotFoundException ignored) {}
            WATCHERS=watchers;
            SEND=send;
        }
    }

    void changed(Chunk chunk,int section) {
        if (section>=0 && section<16) dirty.merge(chunk,1<<section,(a,b)->a|b);
    }

    void flush(LegacyBox box) {
        if (dirty.isEmpty() || Access.INSTANCES==null || Access.SEND==null) return;
        Map<Chunk,Integer> batch=new IdentityHashMap<>(dirty);
        dirty.clear();
        LongHashMap instances;
        try { instances=(LongHashMap)Access.INSTANCES.get(box.world.getPlayerManager()); }
        catch (IllegalAccessException failed) { NativeField.warn("chunk watchers",failed); return; }
        if (instances==null) return;
        for (Map.Entry<Chunk,Integer> entry:batch.entrySet()) {
            Chunk chunk=entry.getKey();
            long key=(long)chunk.xPosition+2147483647L|(long)chunk.zPosition+2147483647L<<32;
            Object watch=instances.getValueByKey(key);
            if (watch==null || !LegacyBlocks.loaded(box.world,chunk.xPosition,chunk.zPosition)
                    || LegacyBlocks.chunk(box.world,chunk.xPosition,chunk.zPosition)!=chunk
                    || !LegacyOptics.needsLightBroadcast(box,chunk)) continue;
            try {
                if (Access.WATCHERS!=null) {
                    List<?> players=(List<?>)Access.WATCHERS.get(watch);
                    if (players==null || players.isEmpty()) continue;
                }
                Count.WORLD_BOUNDARY_LIGHT_QUERIES.hit();
                int mask=entry.getValue();
                // 65535 means a full replacement, which drops lit air sections.
                if (mask==65535) {
                    Access.SEND.invoke(watch,new S21PacketChunkData(chunk,false,255));
                    mask=65280;
                }
                Access.SEND.invoke(watch,new S21PacketChunkData(chunk,false,mask));
            } catch (ReflectiveOperationException failed) {
                NativeField.warn("chunk light update",failed);
            }
        }
    }
}
