package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxMounts;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.box.TerrainOccupancy;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.entity.Entity;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.nbt.INBT;
import net.minecraft.nbt.ListNBT;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.registry.Registry;
import net.minecraft.village.PointOfInterestManager;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeContainer;
import net.minecraft.world.chunk.*;
import net.minecraft.world.chunk.storage.ChunkLoader;
import net.minecraft.world.chunk.storage.ChunkSerializer;
import net.minecraft.world.chunk.storage.IOWorker;
import net.minecraft.world.gen.FlatChunkGenerator;
import net.minecraft.world.gen.WorldGenRegion;
import net.minecraft.world.gen.feature.template.TemplateManager;
import net.minecraft.world.server.ChunkManager;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.storage.SaveFormat;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Forge 36 reads synchronously on the chunk executor. Only its actual load
 * request may start terrain. Other ChunkLoader reads are storage probes. */
public final class LegacyGeneration {
    @Retention(RetentionPolicy.RUNTIME) public @interface Bound {}
    private static final String CARRIER="NexusTerrainCarrier", GENERATED="NexusTerrainGenerated";
    private static volatile ZoneMountSpec prepared;
    private static volatile LegacyGeneration active;
    private final ChunkManager manager;
    private final ServerWorld world;
    private final boolean guest;
    private final IOWorker worker;
    private final TerrainOccupancy index;
    private final Map<Long,BitSet> started=new HashMap<>();
    private final Set<Chunk> carriers=Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final java.util.concurrent.atomic.AtomicLong blocked=new java.util.concurrent.atomic.AtomicLong();
    private volatile ZoneBounds opening;
    private volatile LegacyBox session;
    private volatile LiveMount mount;

    public static CompoundNBT settings(CompoundNBT root,File file) {
        ZoneMountSpec spec=WorldAccess.zoneProjection();
        if (spec==null || !spec.nativeTerrain(LegacyBindings.VERSION)
                || !spec.save.equals(file.toPath().toAbsolutePath().normalize().getParent())) return root;
        CompoundNBT settings=root.getCompound("Data").getCompound("WorldGenSettings");
        CompoundNBT overworld=settings.getCompound("dimensions").getCompound("minecraft:overworld");
        CompoundNBT generator=overworld.getCompound("generator");
        if ("minecraft:flat".equals(generator.getString("type"))) {
            CompoundNBT flat=generator.getCompound("settings");
            ListNBT layers=flat.getList("layers",10);
            if (!"minecraft:the_void".equals(flat.getString("biome")) || layers.size()!=1
                    || !"minecraft:air".equals(layers.getCompound(0).getString("block")))
                throw new IllegalStateException("客端存档不是 Nexus 空白投影基底");
            if (!settings.contains("seed",4)) throw new IllegalStateException("原生噪声生成器缺少世界种子");
            long seed=settings.getLong("seed");
            CompoundNBT source=new CompoundNBT();
            source.putString("type","minecraft:vanilla_layered");
            source.putLong("seed",seed);
            source.putBoolean("large_biomes",false);
            source.putBoolean("legacy_biome_init_layer",false);
            CompoundNBT noise=new CompoundNBT();
            noise.putString("type","minecraft:noise");
            noise.putString("settings","minecraft:overworld");
            noise.putLong("seed",seed);
            noise.put("biome_source",source);
            overworld.put("generator",noise);
            settings.putBoolean("generate_features",true);
        }
        prepared=spec;
        return root;
    }

    private LegacyGeneration(ChunkManager manager,ServerWorld world) throws IOException,IllegalAccessException {
        this.manager=manager;
        this.world=world;
        Path root=LegacyPlatform.savePath(world.getServer(),world).toRealPath();
        guest=AutoRuntime.managed();
        if (guest) {
            ZoneMountSpec spec=WorldAccess.zoneProjection();
            if (spec==null || spec!=prepared || !spec.save.equals(root))
                throw new IOException("客端地形生成器未通过挂载校验");
            opening=spec.bounds;
        } else {
            BlockBoxManifest initial=BlockBoxMounts.checkMain(root,LegacyBindings.VERSION,System.getProperty("nexus.instanceId"));
            if (initial!=null && initial.state()!=BlockBoxManifest.State.ARCHIVED) opening=initial.bounds();
        }
        Field field=NativeField.find("Anvil worker",ChunkLoader.class,"worker","field_227077_a_");
        worker=field==null ? null : (IOWorker)field.get(manager);
        index=TerrainOccupancy.scan(root.resolve("region"));
        if (worker==null) index.disable();
        if (opening!=null) requireHooks();
    }

    private static void requireHooks() {
        for (Class<?> type:new Class<?>[]{SaveFormat.class,ChunkManager.class,IOWorker.class,WorldGenRegion.class}) {
            int expected=type==ChunkManager.class || type==WorldGenRegion.class ? 2 : 1;
            long actual=Arrays.stream(type.getDeclaredMethods()).filter(m->m.isAnnotationPresent(Bound.class)).count();
            if (actual!=expected) throw new IllegalStateException("缺少 1.16.5 区块挂接 "+type.getName()+" "+actual+"/"+expected);
        }
    }

    public static void open(ChunkManager manager,ServerWorld world) {
        if (LegacyRuntime.current==null || world.dimension()!=World.OVERWORLD || world.getServer().isDedicatedServer()) return;
        try { active=new LegacyGeneration(manager,world); }
        catch (IOException | IllegalAccessException failure) { throw new IllegalStateException("无法绑定原生区块存储",failure); }
    }

    static void close(Object level) {
        LegacyGeneration state=active;
        if (state!=null && state.world==level) {
            state.index.disable();
            active=null;
            prepared=null;
        }
    }

    public static void storing(IOWorker worker,ChunkPos pos) {
        LegacyGeneration state=active;
        if (state!=null && state.worker==worker) state.index.occupy(pos.x,pos.z);
    }

    static void tick() {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null) return;
        LegacyGeneration state=active;
        if (state==null || state.world!=server.level) throw new IllegalStateException("未观测到主世界区块存储初始化");
        state.bind(server.box);
        if (state.mount!=null) state.refresh();
    }

    private void bind(LegacyBox box) {
        LiveMount memory=box==null || box.archived() ? null : LiveMount.find(box.mainWorld(),box.manifest().zoneId());
        if (session==box && mount==memory) return;
        if (box!=null) {
            requireHooks();
            if (guest && world.getChunkSource().getGenerator() instanceof FlatChunkGenerator)
                throw new IllegalStateException("客端存档仍在使用空白生成器");
            opening=null;
        }
        session=box;
        mount=memory;
        if (memory==null) return;
        memory.terrain.bind(key->CompletableFuture.supplyAsync(()->{
            try {
                requireMount(memory,box);
                ChunkPos pos=new ChunkPos(key.x,key.z);
                if (known(pos)) return false;
                CompoundNBT data=manager.read(pos);
                requireMount(memory,box);
                return !known(pos) && (data==null || guest && pristine(data,pos));
            } catch (IOException failure) { throw new CompletionException(failure); }
        }),key->remember(new ChunkPos(key.x,key.z)));
        memory.terrain.occupancy(index);
    }

    private void requireMount(LiveMount memory,LegacyBox box) {
        if (active!=this || mount!=memory || session!=box || !memory.online() || WorldAccess.draining())
            throw new IllegalStateException("地形授权所属挂载已关闭");
    }

    private void refresh() {
        BlockBoxManifest current=mount.terrain.current(), prior=session.manifest();
        if (current.layoutRevision()>prior.layoutRevision() && current.geometryRevision()==prior.geometryRevision()
                && current.bounds().generated()!=prior.bounds().generated()) session.generationLayout(current);
    }

    private static long region(ChunkPos pos) { return ChunkPos.asLong(pos.x>>5,pos.z>>5); }
    private static int bit(ChunkPos pos) { return (pos.x&31)+((pos.z&31)<<5); }
    private synchronized boolean known(ChunkPos pos) {
        BitSet bits=started.get(region(pos));
        return bits!=null && bits.get(bit(pos));
    }
    private synchronized void remember(ChunkPos pos) {
        index.occupy(pos.x,pos.z);
        started.computeIfAbsent(region(pos),ignored->new BitSet(1024)).set(bit(pos));
    }
    private synchronized void forget(ChunkPos pos) {
        long key=region(pos);
        BitSet bits=started.get(key);
        if (bits!=null) {
            bits.clear(bit(pos));
            if (bits.isEmpty()) started.remove(key);
        }
    }

    public static void reject(Throwable failure,ChunkManager manager,ChunkPos pos) {
        LegacyGeneration state=active;
        if (state!=null && state.manager==manager && state.bounds()!=null)
            throw new IllegalStateException("区块读取失败，拒绝跨端重新生成 "+pos,failure);
    }

    private ZoneBounds bounds() {
        LegacyBox box=session;
        if (box==null) return opening;
        if (box.archived()) return null;
        LiveMount memory=mount;
        return memory==null ? box.manifest().bounds() : memory.terrain.current().bounds();
    }

    public static CompoundNBT loading(CompoundNBT raw,ChunkManager manager,ChunkPos pos) {
        LegacyGeneration state=active;
        if (state==null || state.manager!=manager) return raw;
        return state.admit(raw,pos);
    }

    private CompoundNBT admit(CompoundNBT raw,ChunkPos pos) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=session) bind(box);
        ZoneBounds bounds=bounds();
        if (bounds==null) {
            remember(pos);
            return raw;
        }
        LiveMount memory=mount;
        int x=pos.x,z=pos.z;
        boolean assigned=memory!=null ? memory.terrain.assigned(x,z) : bounds.generated().contains(x,z);
        boolean offline=memory!=null && (!memory.online() || WorldAccess.closing());
        boolean selecting=!assigned && memory!=null && !offline
            && memory.terrain.current().state()==BlockBoxManifest.State.ACTIVE;
        if (raw!=null) {
            CompoundNBT level=raw.getCompound("Level");
            if (!level.contains("Status",8)) throw new IllegalStateException("原生区块缺少生成状态 "+pos);
            boolean candidate=guest && (assigned || selecting) && pristine(raw,pos);
            if (!candidate) {
                if (guest && assigned && raw.getBoolean(CARRIER))
                    throw new IllegalStateException("已授权列的承载数据已变化，拒绝覆盖 "+pos);
                if (guest!=assigned && !ChunkStatus.FULL.getName().equals(level.getString("Status")))
                    throw new IllegalStateException("异属未完成列含原生数据，拒绝重新生成 "+pos);
                if (guest && !assigned) remember(pos);
                return raw;
            }
        }
        if (!assigned && box!=null && box.storageColumn(memory,x,z)) {
            remember(pos);
            return raw==null ? new Request() : raw;
        }
        if (!assigned && offline) assigned=memory.terrain.offline(x,z);
        if (selecting && !known(pos) && x>=-ChunkKey.LIMIT && z>=-ChunkKey.LIMIT && x<ChunkKey.LIMIT && z<ChunkKey.LIMIT) {
            box.requireThread();
            assigned=memory.terrain.synchronous(new ChunkKey(x,z),box.projection);
            requireMount(memory,box);
            if (assigned!=memory.terrain.assigned(x,z)) throw new IllegalStateException("生成回执已过期 "+pos);
        }
        if (assigned && memory!=null && !box.generated(x,z)) {
            if (memory.terrain.pending(x,z)) box.localGrant(x,z);
            else refresh();
            if (!box.generated(x,z)) throw new IllegalStateException("区块生成归属尚未生效 "+pos);
        }
        if (!assigned) remember(pos);
        if (guest!=assigned) return raw==null ? new Request() : raw;
        index.occupy(x,z);
        return raw==null ? null : restart(raw);
    }

    private static final class Request extends CompoundNBT {
        Request() {
            CompoundNBT level=new CompoundNBT();
            level.putString("Status",ChunkStatus.EMPTY.getName());
            put("Level",level);
        }
    }

    public static ChunkPrimer decode(ServerWorld world,TemplateManager templates,PointOfInterestManager poi,
                                     ChunkPos pos,CompoundNBT tag) {
        LegacyGeneration state=active;
        ChunkPrimer result;
        if (tag instanceof Request) {
            BiomeContainer biomes=new BiomeContainer(world.registryAccess().registryOrThrow(Registry.BIOME_REGISTRY),
                pos,world.getChunkSource().getGenerator().getBiomeSource());
            result=new ChunkPrimerWrapper(new Chunk(world,pos,biomes));
        } else result=ChunkSerializer.read(world,templates,poi,pos,tag);
        if (state!=null && state.world==world && result instanceof ChunkPrimerWrapper && (tag instanceof Request || tag.getBoolean(CARRIER)))
            state.carriers.add(((ChunkPrimerWrapper)result).getWrapped());
        return result;
    }

    private static Chunk unwrap(IChunk chunk) {
        if (chunk instanceof ChunkPrimerWrapper) return ((ChunkPrimerWrapper)chunk).getWrapped();
        return chunk instanceof Chunk ? (Chunk)chunk : null;
    }

    public static CompoundNBT serialize(ServerWorld world,IChunk chunk) {
        CompoundNBT root=ChunkSerializer.write(world,chunk);
        LegacyGeneration state=active;
        if (state==null || state.world!=world) return root;
        Chunk full=unwrap(chunk);
        if (full!=null && state.carriers.contains(full)) {
            // Failed native serialization must not turn live data into evidence of an empty column.
            if (!full.getBlockEntitiesPos().isEmpty()) return root;
            for (Collection<Entity> entities:full.getEntitySections()) if (!entities.isEmpty()) return root;
            root.putBoolean(CARRIER,true);
        }
        else if (state.guest) root.putBoolean(GENERATED,true);
        return root;
    }

    public static boolean dirty(IChunk chunk) { return chunk.isUnsaved(); }
    public static void retired(boolean saved,IChunk chunk,boolean dirty) {
        if (!saved && dirty) return;
        Chunk full=unwrap(chunk);
        LegacyGeneration state=active;
        if (state!=null && state.guest && full!=null && full.getLevel()==state.world) state.forget(chunk.getPos());
    }

    public static boolean block(WorldGenRegion region,BlockPos pos) {
        return permits(region,pos.getX(),pos.getY(),pos.getZ());
    }
    public static boolean entity(WorldGenRegion region,Entity entity) {
        return block(region,entity.blockPosition());
    }
    private static boolean permits(WorldGenRegion region,int x,int y,int z) {
        LegacyGeneration state=active;
        if (state==null || state.world!=region.getLevel() || region.getCenterX()==(x>>4) && region.getCenterZ()==(z>>4)) return true;
        LiveMount memory=state.mount;
        if (state.writable(memory,x,y,z)) return true;
        long count=state.blocked.incrementAndGet();
        LegacyRuntime runtime=LegacyRuntime.current;
        if (runtime!=null && (count & (count-1))==0)
            runtime.bridge().diagnostics.put("terrainGenerationBoundary","拒绝异属区块生成写入 "
                +region.getCenterX()+","+region.getCenterZ()+" -> "+x+","+y+","+z+" ("+count+")");
        return false;
    }

    private boolean writable(LiveMount memory,int x,int y,int z) {
        if (memory!=null && memory.terrain.pending(x>>4,z>>4)) return guest;
        LegacyBox box=session;
        if (box!=null && box.storageColumn(memory,x>>4,z>>4)) return false;
        ZoneBounds shape=bounds();
        return shape==null || guest==shape.ownsBlock(x,y,z);
    }

    private static final Set<String> SECTION=new HashSet<>(Arrays.asList("Y","Palette","BlockStates","SkyLight","BlockLight"));
    private static boolean pristine(CompoundNBT root,ChunkPos pos) {
        if (!root.getBoolean(CARRIER) || root.contains(GENERATED) || root.contains("EpochNexusBoundary")) return false;
        CompoundNBT level=root.getCompound("Level");
        if (!ChunkStatus.FULL.getName().equals(level.getString("Status")) || level.contains("UpgradeData")
                || !level.contains("xPos",3) || !level.contains("zPos",3) || level.getInt("xPos")!=pos.x || level.getInt("zPos")!=pos.z
                || level.getIntArray("Biomes").length!=BiomeContainer.BIOMES_SIZE) return false;
        if (level.contains("ForgeCaps") && (!level.contains("ForgeCaps",10) || !level.getCompound("ForgeCaps").isEmpty())) return false;
        for (String key:Arrays.asList("Entities","TileEntities","TileTicks","LiquidTicks"))
            if (level.contains(key) && (!(level.get(key) instanceof ListNBT) || !((ListNBT)level.get(key)).isEmpty())) return false;
        for (String key:Arrays.asList("ToBeTicked","LiquidsToBeTicked","PostProcessing")) {
            if (!level.contains(key)) continue;
            if (!level.contains(key,9)) return false;
            for (INBT row:(ListNBT)level.get(key)) if (!(row instanceof ListNBT) || !((ListNBT)row).isEmpty()) return false;
        }
        CompoundNBT structures=level.getCompound("Structures");
        if (!structures.getCompound("Starts").isEmpty() || !structures.getCompound("References").isEmpty()) return false;
        if (!level.contains("Sections",9)) return false;
        for (INBT item:(ListNBT)level.get("Sections")) {
            if (!(item instanceof CompoundNBT)) return false;
            CompoundNBT section=(CompoundNBT)item;
            if (!SECTION.containsAll(section.getAllKeys())) return false;
            if (!section.contains("Palette") && !section.contains("BlockStates")) continue;
            ListNBT palette=section.getList("Palette",10);
            if (palette.size()!=1 || !"minecraft:air".equals(palette.getCompound(0).getString("Name"))) return false;
        }
        return true;
    }

    // Preserve loader extension data. Drop derived lighting and height caches
    // only when an approved, empty projection re-enters the native pipeline.
    private static CompoundNBT restart(CompoundNBT raw) {
        CompoundNBT next=raw.copy();
        next.remove(CARRIER);
        next.putBoolean(GENERATED,true);
        CompoundNBT level=next.getCompound("Level");
        for (String key:Arrays.asList("Sections","Heightmaps","isLightOn","Biomes")) level.remove(key);
        level.putString("Status",ChunkStatus.EMPTY.getName());
        return next;
    }
}
