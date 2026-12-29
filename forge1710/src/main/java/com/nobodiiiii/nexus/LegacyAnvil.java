package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.IChunkLoader;
import net.minecraft.world.chunk.storage.RegionFile;
import net.minecraft.world.chunk.storage.RegionFileCache;
import net.minecraft.world.gen.ChunkProviderFlat;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.WorldInfo;

import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Forge 10 removes the pending coordinate before starting region I/O. Keep it
 * reserved through the corresponding successful stream close, including startup. */
final class LegacyAnvil {
    static final String EMPTY_OPTIONS="2;0;1;", EXTRA_TAG="V";
    private static final Map<AnvilChunkLoader,Set<ChunkCoordIntPair>> writing=new WeakHashMap<>();
    // Stage 2 can also complete an asynchronous read. Such a read has no
    // synchronous return to consume the marker, so never retain the old chunk.
    private static final Set<Chunk> replaced=java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(new WeakHashMap<Chunk,Boolean>()));
    private final AnvilChunkLoader loader;
    private final Object lock;
    private final Set<?> pending;

    LegacyAnvil(AnvilChunkLoader loader) {
        this.loader=loader;
        Field queued=NativeField.find("Anvil pending coordinates",AnvilChunkLoader.class,"pendingAnvilChunksCoordinates","field_75826_b");
        Field mutex=NativeField.find("Anvil queue lock",AnvilChunkLoader.class,"syncLockObject","field_75827_c");
        if (queued==null || mutex==null) throw new IllegalStateException("无法核对 1.7 区块写入队列");
        try {
            pending=(Set<?>)queued.get(loader);
            lock=mutex.get(loader);
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    static void writing(AnvilChunkLoader loader,ChunkCoordIntPair pos,boolean begin) {
        if (LegacyRuntime.current==null) return;
        synchronized (writing) {
            if (begin) writing.computeIfAbsent(loader,k->new HashSet<>()).add(pos);
            else {
                Set<ChunkCoordIntPair> active=writing.get(loader);
                if (active!=null) active.remove(pos);
            }
        }
    }

    boolean busy(int x,int z) {
        ChunkCoordIntPair pos=new ChunkCoordIntPair(x,z);
        synchronized (lock) {
            if (pending.contains(pos)) return true;
            synchronized (writing) {
                Set<ChunkCoordIntPair> active=writing.get(loader);
                return active!=null && active.contains(pos);
            }
        }
    }

    // createOrLoadRegionFile creates a directory and an empty file even on reads.
    private RegionFile region(int x,int z) {
        if (Files.notExists(loader.chunkSaveLocation.toPath().resolve("region/r."+(x>>5)+"."+(z>>5)+".mca"))) return null;
        return RegionFileCache.createOrLoadRegionFile(loader.chunkSaveLocation,x,z);
    }
    boolean present(int x,int z) {
        synchronized (RegionFileCache.class) {
            RegionFile region=region(x,z);
            return region!=null && region.chunkExists(x&31,z&31);
        }
    }
    DataInputStream open(int x,int z) {
        synchronized (RegionFileCache.class) {
            RegionFile file=region(x,z);
            return file==null ? null : file.getChunkDataInputStream(x&31,z&31);
        }
    }

    static void requireHooks() {
        for (String hook:new String[]{"startAnvilWrite","endAnvilWrite","syncCarrier"})
            if (!LegacyTransformer.injected("LegacyNative."+hook))
                throw new IllegalStateException("缺少 1.7 原生区块挂接 "+hook);
    }
    // World constructs its provider before WorldServer assigns mcServer.
    static boolean integrated(WorldServer world) { return MinecraftServer.getServer() instanceof IntegratedServer; }
    static boolean flat(WorldServer world) { return world.theChunkProviderServer.currentChunkProvider instanceof ChunkProviderFlat; }
    static void enableFeatures(WorldInfo info) {
        Field features=NativeField.find("map features",WorldInfo.class,"mapFeaturesEnabled","field_76112_r");
        if (features==null) throw new IllegalStateException("无法恢复原生结构生成");
        try { features.setBoolean(info,true); }
        catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }
    static IChunkLoader loader(WorldServer world) { return world.theChunkProviderServer.currentChunkLoader; }
    @SuppressWarnings("unchecked")
    static Iterable<Chunk> loaded(WorldServer world) { return world.theChunkProviderServer.loadedChunks; }
    static WorldServer world(ChunkProviderServer provider) { return provider.worldObj; }
    static World world(Chunk chunk) { return chunk.worldObj; }
    static int x(Chunk chunk) { return chunk.xPosition; }
    static int z(Chunk chunk) { return chunk.zPosition; }
    static boolean loaded(Chunk chunk) { return chunk.isChunkLoaded; }
    static void light(Chunk chunk) { if (!chunk.isTerrainPopulated) chunk.func_150809_p(); }
    static Chunk generate(ChunkProviderServer provider,int x,int z) { return provider.currentChunkProvider.provideChunk(x,z); }
    static void replaced(Chunk prior,Chunk chunk) {
        chunk.inhabitedTime=prior.inhabitedTime;
        chunk.setChunkModified();
        replaced.add(prior);
    }
    static boolean wasReplaced(Chunk read) { return replaced.remove(read); }
    static boolean empty(Chunk chunk,NBTTagCompound level) {
        if (!chunk.chunkTileEntityMap.isEmpty()) return false;
        for (java.util.Collection<?> entities:chunk.entityLists) if (!entities.isEmpty()) return false;
        return true;
    }
}
