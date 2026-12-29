package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxMounts;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.hooks.LegacyTransformer;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.SaveHandler;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.common.ForgeChunkManager;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Forge's loadChunk can return null for pending async I/O. Only the provider's
 * actual call into its native generator constitutes a generation request. */
final class LegacyGeneration {
    private static volatile LegacyGeneration active;
    private static volatile ZoneMountSpec prepared;
    private final WorldServer world;
    private final boolean guest;
    private final LegacyHooks.Generation scope;
    private final Map<Long,BitSet> started=new HashMap<>();
    private volatile LegacyBox session;
    private volatile LiveMount mount;
    private LegacyCarriers storage;

    static void settings(WorldInfo info,SaveHandler handler) {
        if (info==null || LegacyRuntime.current==null) return;
        ZoneMountSpec spec=WorldAccess.zoneProjection();
        if (spec==null || !spec.nativeTerrain(LegacyBindings.VERSION)
                || !spec.save.equals(handler.getWorldDirectory().toPath().toAbsolutePath().normalize())) return;
        if (info.getTerrainType()==WorldType.FLAT) {
            if (!LegacyAnvil.EMPTY_OPTIONS.equals(info.getGeneratorOptions()) || info.isMapFeaturesEnabled())
                throw new IllegalStateException("客端存档不是 Nexus 空白投影基底");
            Field options=NativeField.find("terrain generator options",WorldInfo.class,"generatorOptions","field_82576_c");
            if (options==null) throw new IllegalStateException("无法清除旧版投影生成器参数");
            try { options.set(info,""); }
            catch (IllegalAccessException error) { throw new IllegalStateException(error); }
            info.setTerrainType(WorldType.DEFAULT);
            LegacyAnvil.enableFeatures(info);
        }
        prepared=spec;
    }

    private LegacyGeneration(WorldServer world) throws IOException {
        this.world=world;
        Path root=world.getSaveHandler().getWorldDirectory().toPath().toRealPath();
        ZoneMountSpec spec=WorldAccess.zoneProjection();
        guest=AutoRuntime.managed();
        ZoneBounds opening;
        if (guest) {
            if (spec==null || spec!=prepared || !spec.save.equals(root)
                    || LegacyAnvil.flat(world))
                throw new IOException("旧版客端原生地形生成器未通过挂载校验");
            opening=spec.bounds;
        } else {
            BlockBoxManifest manifest=BlockBoxMounts.checkMain(root,LegacyBindings.VERSION,System.getProperty("nexus.instanceId"));
            opening=manifest==null || manifest.state()==BlockBoxManifest.State.ARCHIVED ? null : manifest.bounds();
        }
        if (opening!=null) validate();
        scope=new LegacyHooks.Generation(world,opening,guest);
        LegacyHooks.generation=scope;
    }

    private void validate() {
        if (storage!=null) return;
        try {
            // Both classes are lazy on a brand-new save.
            Class.forName("net.minecraft.world.chunk.Chunk",false,LegacyNative.class.getClassLoader());
            Class.forName("net.minecraftforge.common.chunkio.ChunkIOProvider",false,LegacyNative.class.getClassLoader());
            Class.forName("net.minecraft.world.chunk.storage.AnvilChunkLoader",false,LegacyNative.class.getClassLoader());
        } catch (ClassNotFoundException failure) { throw new IllegalStateException(failure); }
        for (String name:new String[]{"generate","settings","skipPopulation","endPopulation","recreate.ChunkIOProvider",
                "recreate.ChunkProviderServer","loadCarrier","dormantCarrier","removeCarrier","beforeCarrierSave","saveCarrier",
                "cacheBiome"})
            if (!LegacyTransformer.injected("LegacyNative."+name))
                throw new IllegalStateException("缺少旧版原生地形挂接 "+name);
        if (!(LegacyAnvil.loader(world) instanceof AnvilChunkLoader))
            throw new IllegalStateException("旧版地形授权需要可独立查询索引的 Anvil 区块存储");
        LegacyAnvil.requireHooks();
        storage=new LegacyCarriers((AnvilChunkLoader)LegacyAnvil.loader(world));
    }

    private static LegacyGeneration state(World level) {
        LegacyGeneration current=active;
        if (current!=null && current.world==level) return current;
        if (LegacyRuntime.current==null || !(level instanceof WorldServer) || LegacyBindings.dimension((WorldServer)level)!=0
                || !LegacyAnvil.integrated((WorldServer)level)) return null;
        try { return active=new LegacyGeneration((WorldServer)level); }
        catch (IOException failure) { throw new IllegalStateException("旧版原生地形挂载校验失败",failure); }
    }

    static void close(World level) {
        LegacyTerrainIndex.close(level);
        if (active!=null && active.world==level) {
            active=null;
            prepared=null;
            LegacyHooks.generation=null;
        }
    }

    // A disk miss cannot disprove unsaved generation, including initial spawn
    // and chunks admitted before a main world acquired its first mount.
    private synchronized boolean started(int x,int z,boolean mark) {
        long key=((long)(x>>5)<<32) | ((z>>5)&0xffffffffL);
        BitSet bits=started.get(key);
        if (bits==null) {
            if (!mark) return false;
            started.put(key,bits=new BitSet(1024));
        }
        int bit=(x&31)+((z&31)<<5);
        boolean prior=bits.get(bit);
        if (mark) bits.set(bit);
        return prior;
    }

    private void bind(LegacyBox box) {
        LiveMount memory=box==null || box.archived() ? null : LiveMount.find(box.mainWorld(),box.manifest().zoneId());
        if (session==box && mount==memory) return;
        if (box!=null) {
            validate();
            // Once attached, even a later release must never revive the startup snapshot.
            scope.opening=null;
        }
        session=box;
        mount=memory;
        scope.mount=memory;
        if (memory==null) return;
        // Never construct or inspect a live chunk on the storage worker.
        memory.terrain.bind(key->CompletableFuture.supplyAsync(()->{
            try {
                requireMount(memory,box);
                boolean available=!started(key.x,key.z,false) && storage.available(key.x,key.z,guest)
                    && !started(key.x,key.z,false);
                requireMount(memory,box);
                return available;
            } catch (IOException failed) { throw new CompletionException(failed); }
        }),key->started(key.x,key.z,true));
        LegacyTerrainIndex.bind(world,memory);
    }

    private void requireMount(LiveMount memory,LegacyBox box) throws IOException {
        if (active!=this || mount!=memory || session!=box || !memory.online() || WorldAccess.draining())
            throw new IOException("旧版地形探测所属挂载已关闭");
    }

    static void tick() {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null) return;
        LegacyGeneration state=state(server.level);
        if (state==null) return;
        LegacyBox box=server.box;
        state.bind(box);
        if (state.mount!=null) state.refresh(box);
    }

    private void refresh(LegacyBox box) {
        BlockBoxManifest latest=mount.terrain.current();
        BlockBoxManifest local=box.manifest();
        if (latest.layoutRevision()>local.layoutRevision() && latest.geometryRevision()==local.geometryRevision()
                && latest.bounds().generated()!=local.bounds().generated()) box.generationLayout(latest);
    }

    private ZoneBounds bounds(LegacyBox box) {
        if (box==null) return scope.opening;
        if (box.archived()) return null;
        return box==session && mount!=null ? mount.terrain.current().bounds() : box.manifest().bounds();
    }

    private boolean admit(int x,int z,boolean carrier) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=session) bind(box);
        ZoneBounds shape=bounds(box);
        if (shape==null) {
            started(x,z,true);
            return !guest;
        }
        if (!carrier && (storage.anvil.present(x,z)
                || storage.anvil.busy(x,z)
                || storage.cached(LegacyCarriers.key(x,z))))
            throw new IllegalStateException("已有旧版区块读取失败，拒绝重新生成 "+x+","+z);
        LiveMount memory=mount;
        boolean allocated=memory!=null ? memory.terrain.assigned(x,z)
            : box!=null ? box.generated(x,z) : shape.generated().contains(x,z);
        if (!allocated && box!=null && box.storageColumn(memory,x,z)) {
            started(x,z,true);
            return false;
        }
        long start=0;
        if (!allocated && memory!=null && memory.online() && !WorldAccess.closing()
                && memory.terrain.current().state()==BlockBoxManifest.State.ACTIVE
                && x>=-ChunkKey.LIMIT && z>=-ChunkKey.LIMIT && x<ChunkKey.LIMIT && z<ChunkKey.LIMIT
                && !started(x,z,false)) {
            box.requireThread();
            start=TerrainMetrics.start();
            allocated=memory.terrain.synchronous(new ChunkKey(x,z),box.projection);
            if (active!=this || memory!=mount || box!=session)
                throw new IllegalStateException("旧版区块生成授权所属世界已关闭");
            if (memory.terrain.assigned(x,z)!=allocated)
                throw new IllegalStateException("旧版区块生成归属回执已过期 "+x+","+z);
        } else if (!allocated) {
            if (memory!=null && (!memory.online() || WorldAccess.closing()))
                allocated=memory.terrain.offline(x,z);
            if (!allocated) started(x,z,true);
        }
        if (allocated && memory!=null && !box.manifest().bounds().generated().contains(x,z)) {
            if (memory.terrain.pending(x,z)) box.localGrant(x,z);
            else refresh(box);
            if (!box.generated(x,z))
                throw new IllegalStateException("旧版区块生成归属尚未生效 "+x+","+z);
        }
        if (guest==allocated && start!=0) TerrainMetrics.finish("generationLegacyToNative",start);
        return guest==allocated;
    }

    static Chunk generate(java.util.function.Supplier<Chunk> generator,int x,int z,ChunkProviderServer provider) {
        LegacyGeneration state=state(LegacyAnvil.world(provider));
        if (state==null) return generator.get();
        if (state.admit(x,z,false)) return state.nativeChunk(generator,x,z);
        Chunk carrier=new Chunk(LegacyAnvil.world(provider),x,z);
        carrier.generateSkylightMap();
        if (state.guest && state.storage!=null) state.storage.created(carrier);
        return carrier;
    }

    private Chunk nativeChunk(java.util.function.Supplier<Chunk> generator,int x,int z) {
        LegacyTerrainIndex.occupied(world,x,z);
        scope.depth++;
        long start=TerrainMetrics.start();
        try { return generator.get(); }
        finally {
            scope.depth--;
            TerrainMetrics.finish("generationLegacyNative",start);
        }
    }

    private static LegacyGeneration guest(Chunk chunk) {
        LegacyGeneration state=active;
        return state!=null && state.guest && state.world==LegacyAnvil.world(chunk) && state.storage!=null ? state : null;
    }

    static void cacheBiome(Chunk chunk,int index,int value) {
        LegacyGeneration state=guest(chunk);
        if (state!=null && state.scope.thread==Thread.currentThread())
            state.storage.cache(chunk,index,value);
    }

    static void beforeSave(Chunk chunk,NBTTagCompound level) {
        LegacyGeneration state=guest(chunk);
        if (state!=null) state.storage.beforeSave(chunk,level);
    }

    static void save(Chunk chunk,NBTTagCompound root) {
        LegacyGeneration state=guest(chunk);
        if (state!=null) state.storage.saving(chunk,root);
    }

    // The normal Unload event precedes both Forge's dormant cache and Anvil's
    // final save. Release the reservation only after the provider removed it.
    static void removed(Chunk chunk) {
        LegacyGeneration state=guest(chunk);
        if (state==null || !state.storage.removed(chunk)) return;
        int x=LegacyAnvil.x(chunk),z=LegacyAnvil.z(chunk);
        synchronized (state) {
            long key=((long)(x>>5)<<32) | ((z>>5)&0xffffffffL);
            BitSet bits=state.started.get(key);
            if (bits==null) return;
            bits.clear((x&31)+((z&31)<<5));
            if (bits.isEmpty()) state.started.remove(key);
        }
    }

    static Chunk dormant(long key,World world) {
        LegacyGeneration state=active;
        // Reserve before fetch: some Forge versions invalidate the entry on access.
        if (state!=null && state.world==world && state.guest && state.storage!=null && state.storage.cached(key))
            state.started((int)key,(int)(key>>>32),true);
        return ForgeChunkManager.fetchDormantChunk(key,world);
    }

    /** Forge has finished I/O and is about to load entities and post ChunkDataEvent.Load.
     * Keep that entire callback, including the original root and its additional metadata. */
    static Chunk loaded(ChunkProviderServer provider,Chunk chunk,NBTTagCompound root) {
        if (chunk==null || !root.getBoolean(LegacyCarriers.MARKER)) return chunk;
        LegacyGeneration state=state(LegacyAnvil.world(provider));
        if (state==null || !state.guest || state.storage==null) return chunk;
        if (state.scope.thread!=Thread.currentThread())
            throw new IllegalStateException("旧版投影列必须在原生服务端线程恢复");
        int x=LegacyAnvil.x(chunk),z=LegacyAnvil.z(chunk);
        if (!state.storage.candidate(chunk,root)) {
            state.started(x,z,true);
            return chunk;
        }
        if (WorldAccess.draining() || state.storage.anvil.busy(x,z)
                || state.storage.cached(LegacyCarriers.key(x,z))
                || !state.admit(x,z,true)) {
            state.started(x,z,true);
            state.storage.loaded(chunk);
            return chunk;
        }
        Chunk nativeChunk=state.nativeChunk(()->LegacyAnvil.generate(provider,x,z),x,z);
        LegacyAnvil.replaced(chunk,nativeChunk);
        state.storage.generated(nativeChunk);
        return nativeChunk;
    }

    static boolean recreate(Chunk chunk) {
        LegacyGeneration state=guest(chunk);
        return (state==null || !state.storage.fresh(chunk)) && nativeTerrain(chunk);
    }

    static boolean nativeTerrain(Chunk chunk) {
        LegacyGeneration state=state(LegacyAnvil.world(chunk));
        if (state==null) return true;
        if (state.guest && state.storage!=null && state.storage.carrier(chunk)) return false;
        int x=LegacyAnvil.x(chunk),z=LegacyAnvil.z(chunk);
        LegacyBox box=LegacyHooks.box(state.world);
        LiveMount memory=state.mount;
        if (box!=null && !box.archived()) {
            boolean assigned=memory!=null && box==state.session ? memory.terrain.assigned(x,z)
                : box.generated(x,z);
            if (!assigned && box.storageColumn(memory,x,z)) return false;
            return state.guest==assigned;
        }
        ZoneBounds shape=state.bounds(box);
        return state.guest==(shape!=null && shape.generated().contains(x,z));
    }

    static boolean skipPopulation(Chunk chunk) {
        if (nativeTerrain(chunk)) {
            LegacyHooks.Generation scope=LegacyHooks.generation;
            if (scope!=null && scope.world==LegacyAnvil.world(chunk)) scope.depth++;
            return false;
        }
        LegacyAnvil.light(chunk);
        return true;
    }

    static void endPopulation(Chunk chunk) {
        LegacyHooks.Generation scope=LegacyHooks.generation;
        if (scope!=null && scope.world==LegacyAnvil.world(chunk)) scope.depth--;
    }
}
