package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.IChunkLoader;
import net.minecraft.world.chunk.storage.RegionFile;
import net.minecraft.world.chunk.storage.RegionFileCache;
import net.minecraft.world.gen.ChunkGeneratorFlat;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.WorldInfo;

import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;

/** Forge 14 tracks active writes separately from the pending chunk map. */
final class LegacyAnvil {
    static final String EMPTY_OPTIONS="3;minecraft:air;1;", EXTRA_TAG="ForgeCaps";
    private final AnvilChunkLoader loader;
    private final Map<?,?> pending;
    private final Set<?> writing;

    LegacyAnvil(AnvilChunkLoader loader) {
        this.loader=loader;
        Field queued=NativeField.find("Anvil queued chunks",AnvilChunkLoader.class,"chunksToSave","field_75828_a");
        Field active=NativeField.find("Anvil writing chunks",AnvilChunkLoader.class,"chunksBeingSaved","field_193415_c");
        if (queued==null || active==null) throw new IllegalStateException("无法核对旧版区块的原生写入队列");
        try {
            pending=(Map<?,?>)queued.get(loader);
            writing=(Set<?>)active.get(loader);
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    boolean busy(int x,int z) {
        ChunkPos pos=new ChunkPos(x,z);
        return pending.containsKey(pos) || writing.contains(pos);
    }
    boolean present(int x,int z) { return loader.isChunkGeneratedAt(x,z); }
    DataInputStream open(int x,int z) {
        synchronized (RegionFileCache.class) {
            RegionFile file=RegionFileCache.getRegionFileIfExists(loader.chunkSaveLocation,x,z);
            if (file==null || !file.isChunkSaved(x&31,z&31)) return null;
            return file.getChunkDataInputStream(x&31,z&31);
        }
    }

    static void requireHooks() {}
    static boolean integrated(WorldServer world) { return world.getMinecraftServer() instanceof IntegratedServer; }
    static boolean flat(WorldServer world) { return world.getChunkProvider().chunkGenerator instanceof ChunkGeneratorFlat; }
    static void enableFeatures(WorldInfo info) { info.setMapFeaturesEnabled(true); }
    static IChunkLoader loader(WorldServer world) { return world.getChunkProvider().chunkLoader; }
    static Iterable<Chunk> loaded(WorldServer world) { return world.getChunkProvider().getLoadedChunks(); }
    static WorldServer world(ChunkProviderServer provider) { return provider.world; }
    static World world(Chunk chunk) { return chunk.getWorld(); }
    static int x(Chunk chunk) { return chunk.x; }
    static int z(Chunk chunk) { return chunk.z; }
    static boolean loaded(Chunk chunk) { return chunk.isLoaded(); }
    static void light(Chunk chunk) { if (!chunk.isTerrainPopulated()) chunk.checkLight(); }
    static Chunk generate(ChunkProviderServer provider,int x,int z) { return provider.chunkGenerator.generateChunk(x,z); }
    static void replaced(Chunk prior,Chunk chunk) {
        chunk.setInhabitedTime(prior.getInhabitedTime());
        chunk.markDirty();
    }
    static boolean empty(Chunk chunk,NBTTagCompound level) {
        if (!chunk.getTileEntityMap().isEmpty()) return false;
        // If an attachment serializer failed, Anvil omits ForgeCaps entirely.
        if (chunk.getCapabilities()!=null && (!level.hasKey("ForgeCaps",10)
                || !level.getCompoundTag("ForgeCaps").isEmpty())) return false;
        for (java.util.Collection<?> entities:chunk.getEntityLists()) if (!entities.isEmpty()) return false;
        return true;
    }
}
