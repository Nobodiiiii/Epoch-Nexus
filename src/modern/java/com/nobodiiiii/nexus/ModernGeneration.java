package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxMounts;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.ZoneMountSpec;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.storage.LevelResource;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Native generation and empty Anvil carriers share the ordinary chunk lifecycle. */
public final class ModernGeneration {
    private ModernGeneration() {}

    @Retention(RetentionPolicy.RUNTIME) public @interface ReadCarrier {}
    @Retention(RetentionPolicy.RUNTIME) public @interface ReadFailure {}
    @Retention(RetentionPolicy.RUNTIME) public @interface RetireCarrier {}
    @Retention(RetentionPolicy.RUNTIME) public @interface WriteBlock {}
    @Retention(RetentionPolicy.RUNTIME) public @interface WriteEntity {}

    private static final String CARRIER = "NexusTerrainCarrier";
    private static final String GENERATED = "NexusTerrainGenerated";
    private static final Set<LevelChunk> carriers = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final AtomicLong blocked = new AtomicLong();
    private static volatile ZoneMountSpec prepared;

    private static boolean authorized(ZoneMountSpec spec) {
        return spec != null && spec.nativeTerrain(Nexus.VERSION);
    }

    /** Called on the Data compound of the selected level.dat before the native worldgen codec.
     * The mount spec already verified the primary binding, peer path and lease. Keep that
     * world's seed, dimension types, registry context and datapack-provided generators. */
    public static CompoundTag settings(CompoundTag data, Path file) {
        var spec = WorldAccess.zoneProjection();
        if (!authorized(spec) || !spec.save.equals(file.toAbsolutePath().normalize().getParent())) return data;
        var settings = data.getCompound("WorldGenSettings");
        var overworld = settings.getCompound("dimensions").getCompound("minecraft:overworld");
        var generator = overworld.getCompound("generator");
        if ("minecraft:flat".equals(generator.getString("type"))) {
            var flat = generator.getCompound("settings");
            var layers = flat.getList("layers", Tag.TAG_COMPOUND);
            if (!"minecraft:the_void".equals(flat.getString("biome")) || layers.size() != 1
                    || !"minecraft:air".equals(layers.getCompound(0).getString("block")))
                throw new IllegalStateException("客端存档不是 Nexus 空白投影基底");
            var source = new CompoundTag();
            source.putString("type", "minecraft:multi_noise");
            source.putString("preset", "minecraft:overworld");
            var nativeGenerator = new CompoundTag();
            nativeGenerator.putString("type", "minecraft:noise");
            nativeGenerator.putString("settings", "minecraft:overworld");
            if (ForgeWorldAdapter.NOISE_SEED) {
                if (!settings.contains("seed",Tag.TAG_LONG)) throw new IllegalStateException("原生噪声生成器缺少世界种子");
                nativeGenerator.putLong("seed", settings.getLong("seed"));
            }
            nativeGenerator.put("biome_source", source);
            overworld.put("generator", nativeGenerator);
            settings.putBoolean("generate_features", true);
        }
        prepared = spec;
        return data;
    }

    public static void validate(ServerLevel level, BlockBoxMounts.Mount mount) {
        var spec = WorldAccess.zoneProjection();
        if (mount.special() && !authorized(spec)) {
            if (!(level.getChunkSource().getGenerator() instanceof FlatLevelSource flat)
                    || flat.settings().getLayers().stream().anyMatch(state -> state != null && !state.isAir()))
                throw new IllegalStateException("时区原生目录须使用空白超平坦基底，避免非权威地形参与合成");
            return;
        }
        if (!mount.special() && !GameVersion.terrainPair(Nexus.VERSION,mount.manifest().targetVersion())) return;
        if (mount.special() && (spec != prepared || !spec.save.equals(mount.world())
                || level.getChunkSource().getGenerator() instanceof FlatLevelSource))
            throw new IllegalStateException("客端原生地形生成器未通过挂载校验");
        if (!ZoneTicketManager.hasFence(ChunkMap.class, ZoneTicketManager.NativeChunkLoad.class)
                || !ZoneTicketManager.hasFence(ChunkMap.class, ReadFailure.class)
                || !ZoneTicketManager.hasFence(ChunkMap.class, RetireCarrier.class)
                || !ZoneTicketManager.hasFence(ChunkSerializer.class, ZoneTicketManager.NativeChunkSave.class)
                || !ZoneTicketManager.hasFence(ChunkSerializer.class, ReadCarrier.class)
                || !ZoneTicketManager.hasFence(WorldGenRegion.class, WriteBlock.class)
                || !ZoneTicketManager.hasFence(WorldGenRegion.class, WriteEntity.class))
            throw new IllegalStateException("缺少原生地形加载、保存或生成边界挂接");
    }

    public static boolean enabled(ServerLevel level) {
        if (level.dimension() != Level.OVERWORLD) return false;
        var spec = WorldAccess.zoneProjection();
        var box = BlockBoxWorldStore.session(level);
        if (box != null) return !box.archived() && (box.special()
            ? spec != null && spec == prepared : GameVersion.terrainPair(Nexus.VERSION,box.manifest().targetVersion()));
        return spec != null && spec == prepared
            && spec.save.equals(level.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize())
            && !(level.getChunkSource().getGenerator() instanceof FlatLevelSource);
    }

    public static void rejectFallback(ServerLevel level, ChunkPos pos, Throwable failure) {
        if (enabled(level)) throw new StreamingWorld.LoadFailure(
            new IllegalStateException("区块 " + pos + " 读取失败，拒绝跨端重新生成",failure));
    }

    // This private request exists only between the disk read and ChunkSerializer.read.
    // A disk tag bearing the marker still goes through the entire native decoder.
    private static final class Request extends CompoundTag {
        Request() { putString("Status", ForgeWorldAdapter.EMPTY_STATUS); }
        @Override public CompoundTag copy() { return new Request(); }
    }

    public static Optional<CompoundTag> carrier(ServerLevel level, ChunkPos pos) {
        return Optional.of(new Request());
    }

    public static boolean carrier(CompoundTag tag) {
        return tag instanceof Request || tag.getBoolean(CARRIER);
    }

    /** Runs on the native chunk decode queue. A real LevelChunk avoids scheduling a second
     * generator. The native read-only worldgen wrapper also fences direct ticks and writes. */
    public static ProtoChunk decode(ServerLevel level, ChunkPos pos, CompoundTag tag) {
        if (!(tag instanceof Request)) return null;
        try {
            return new ImposterProtoChunk(new LevelChunk(level, pos), false);
        } catch (RuntimeException failure) {
            throw new StreamingWorld.LoadFailure(failure);
        }
    }

    public static ProtoChunk loaded(ProtoChunk chunk, CompoundTag tag) {
        if (carrier(tag) && chunk instanceof ImposterProtoChunk full) carriers.add(full.getWrapped());
        return chunk;
    }

    public static CompoundTag saved(CompoundTag tag, ServerLevel level, ChunkAccess access) {
        if (access instanceof ImposterProtoChunk full) access = full.getWrapped();
        if (access instanceof LevelChunk chunk && carriers.contains(chunk)) tag.putBoolean(CARRIER, true);
        else if (TerrainGeneration.guestColumn(level,access.getPos())) tag.putBoolean(GENERATED, true);
        return tag;
    }

    // Unload events precede ChunkMap.save and miss dependency-only wrappers.
    // Retain the reservation until the final native write is visible to IOWorker.
    public static void retired(ChunkAccess access,boolean dirty,boolean saved) {
        if (dirty && !saved) return;
        if (access instanceof ImposterProtoChunk wrapper) access=wrapper.getWrapped();
        if (access instanceof LevelChunk chunk && chunk.getLevel() instanceof ServerLevel level)
            TerrainGeneration.unloaded(level,chunk.getPos());
    }

    public static boolean dirty(ChunkAccess access) { return access.isUnsaved(); }

    private static final Set<String> EMPTY_SECTION = Set.of("Y", "block_states", "biomes", "BlockLight", "SkyLight");
    private static final Set<String> EMPTY_LISTS = Set.of("block_entities", "block_ticks", "fluid_ticks", "entities");

    /** Absence of blocks does not prove origin. Only a FULL carrier created by
     * this adapter may enter generation, never an unmarked native chunk or proto. */
    static boolean pristine(CompoundTag tag,ChunkPos pos) {
        if (!tag.getBoolean(CARRIER) || tag.contains(GENERATED) || !ForgeWorldAdapter.FULL_STATUS.equals(tag.getString("Status"))
                || !tag.contains("xPos",Tag.TAG_INT) || tag.getInt("xPos")!=pos.x
                || !tag.contains("zPos",Tag.TAG_INT) || tag.getInt("zPos")!=pos.z
                || tag.contains("UpgradeData") || tag.contains("blending_data") || tag.contains("below_zero_retrogen")
                || tag.contains("CarvingMasks") || tag.contains(StreamingWorld.PROJECTION)
                || BlockBoxWorldStore.hasChunkReceipts(tag)) return false;
        // Forge deserializes capabilities only for LevelChunk, not ProtoChunk.
        if (tag.contains("ForgeCaps") && (!(tag.get("ForgeCaps") instanceof CompoundTag caps) || !caps.isEmpty())) return false;
        for (String name : EMPTY_LISTS)
            if (tag.contains(name) && (!(tag.get(name) instanceof ListTag values) || !values.isEmpty())) return false;
        if (!(tag.get("PostProcessing") instanceof ListTag rows)) return false;
        for (Tag row : rows) if (!(row instanceof ListTag list) || !list.isEmpty()) return false;
        if (!(tag.get("structures") instanceof CompoundTag structures)) return false;
        for (String name : structures.getAllKeys())
            if (!(structures.get(name) instanceof CompoundTag entries) || !entries.isEmpty()) return false;
        int sections = 0;
        for (Tag entry : tag.getList("sections",Tag.TAG_COMPOUND)) {
            var section = (CompoundTag)entry;
            if (!EMPTY_SECTION.containsAll(section.getAllKeys())) return false;
            if (!section.contains("block_states") && !section.contains("biomes")) continue;
            if (!section.contains("Y",Tag.TAG_BYTE)) return false;
            int index = section.getByte("Y") + 4;
            if (index < 0 || index >= 24 || (sections & (1 << index))!=0) return false;
            var blocks = section.getCompound("block_states").getList("palette",Tag.TAG_COMPOUND);
            if (blocks.size() != 1 || !"minecraft:air".equals(blocks.getCompound(0).getString("Name"))) return false;
            var biomes = section.getCompound("biomes").getList("palette",Tag.TAG_STRING);
            if (biomes.size()!=1) return false;
            sections |= 1 << index;
        }
        return sections == 0xFFFFFF;
    }

    /** Feed an approved carrier to the native proto decoder. Keep extension tags
     * for the loader's ordinary attachment and ChunkDataEvent.Load paths. A raw
     * IOWorker read may alias a pending write, so never edit the supplied NBT. */
    static CompoundTag start(CompoundTag carrier) {
        // The validated sections contain only air, placeholder biomes and
        // derived lighting. Let the native empty status initialize its sections.
        var next=new CompoundTag();
        for (var key:carrier.getAllKeys()) {
            if (key.equals(CARRIER) || key.equals("Status") || key.equals("sections")
                    || key.equals("Heightmaps") || key.equals("isLightOn")) continue;
            next.put(key,carrier.get(key).copy());
        }
        next.putBoolean(GENERATED,true);
        next.putString("Status",ForgeWorldAdapter.EMPTY_STATUS);
        return next;
    }

    public static boolean block(WorldGenRegion region, BlockPos pos) {
        return permits(region,pos.getX(),pos.getY(),pos.getZ());
    }

    public static boolean entity(WorldGenRegion region, Entity entity) {
        return permits(region,entity.getBlockX(),entity.getBlockY(),entity.getBlockZ());
    }

    private static boolean permits(WorldGenRegion region, int x, int y, int z) {
        var center = region.getCenter();
        if (center.x == (x>>4) && center.z == (z>>4) || TerrainGeneration.permits(region.getLevel(),x,y,z)) return true;
        long count = blocked.incrementAndGet();
        var bus = Nexus.bridge();
        if (bus != null && (count & (count - 1)) == 0)
            bus.diagnostics.put("terrainGenerationBoundary", "拒绝异属区块生成写入 " + center + " -> " + x + "," + y + "," + z + " (" + count + ")");
        return false;
    }
}
