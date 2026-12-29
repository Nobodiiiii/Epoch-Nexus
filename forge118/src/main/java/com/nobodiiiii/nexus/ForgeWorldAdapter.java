package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.core.Registry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.GameRules;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.ChunkWatchEvent;
import net.minecraftforge.event.world.WorldEvent;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CampfireCookingRecipe;
import net.minecraft.world.level.Level;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;

/** Forge 1.18.2 bindings. Keep world ownership and transition policy in StreamingWorld. */
final class ForgeWorldAdapter {
    static final net.minecraft.world.level.material.MaterialColor NO_COLOR =
        net.minecraft.world.level.material.MaterialColor.NONE;
    static final net.minecraft.tags.TagKey<Block> INVALID_SPAWN = net.minecraft.tags.BlockTags.PREVENT_MOB_SPAWNING_INSIDE;
    static final GameRules.Key<GameRules.IntegerValue> SNOW_HEIGHT = null;
    static final List<GameRules.Key<GameRules.BooleanValue>> LATER_RULES = java.util.Arrays.asList(
        null, GameRules.RULE_FORGIVE_DEAD_PLAYERS, GameRules.RULE_UNIVERSAL_ANGER);

    // DistanceManager.addRegionTicket constructs a ticket at 33 - radius.
    static int fullTicket() { return 33; }
    static final boolean NOISE_SEED = true;
    static final String FULL_STATUS = ChunkStatus.FULL.getName(), EMPTY_STATUS = ChunkStatus.EMPTY.getName();
    static boolean solid(BlockState state) { return state.getMaterial().isSolid(); }
    static boolean replaceable(BlockState state) { return state.getMaterial().isReplaceable(); }

    static CompletableFuture<Optional<CompoundTag>> readColumn(ServerLevel level, ChunkPos pos) {
        // 1.18 returns a nullable tag synchronously and reports I/O failures separately.
        try {
            return CompletableFuture.completedFuture(Optional.ofNullable(level.getChunkSource().chunkMap.read(pos)));
        } catch (java.io.IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    static ResourceLocation soundId(net.minecraft.network.protocol.game.ClientboundSoundPacket packet) {
        return packet.getSound().getLocation();
    }

    static void neighborChanged(ServerLevel level, BlockPos pos, Block block, BlockPos origin, boolean moved) {
        level.getBlockState(pos).neighborChanged(level, pos, block, origin, moved);
    }

    static void neighborShape(ServerLevel level, Direction dir, BlockState source, BlockPos pos, BlockPos origin,
                              int flags, int depth) {
        // 1.18 dispatches these two calls inline in BlockStateBase.updateNeighbourShapes.
        var state = level.getBlockState(pos);
        var next = state.updateShape(dir, source, level, pos, origin);
        Block.updateOrDestroy(state, next, level, pos, flags, depth);
    }

    static final boolean TRACK_IMPORTED_TERRAIN = false;
    static final Registry<Block> BLOCKS = Registry.BLOCK;
    static final Registry<Fluid> FLUIDS = Registry.FLUID;
    static boolean itemEnabled(ItemStack stack, Level level) { return true; }

    static ItemStack campfireResult(CampfireCookingRecipe recipe, Level level) {
        return recipe.getResultItem();
    }

    static boolean hasLootTable(MinecraftServer server, ResourceLocation id) {
        return server.getLootTables().getIds().contains(id);
    }

    static String blockEntityId(net.minecraft.world.level.block.entity.BlockEntity entity) {
        return net.minecraft.core.Registry.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    static boolean emptyTickLists(LevelChunk chunk) {
        return chunk.getBlockTicks().count() == 0 && chunk.getFluidTicks().count() == 0;
    }

    static void worldOpened(WorldEvent.Load event) {
        if (event.getWorld() instanceof ServerLevel level) StreamingWorld.worldOpened(level);
    }
    static void loaded(ChunkEvent.Load event) {
        if (event.getWorld() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk)
            StreamingWorld.loaded(level, chunk);
    }
    static void unloaded(ChunkEvent.Unload event) {
        if (event.getWorld() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk)
            StreamingWorld.unloaded(level, chunk);
    }
    static void watch(ChunkWatchEvent.Watch event) {
        var pos=event.getPos();
        ResidentColumns.watch(event.getWorld(),event.getPlayer(),pos.x,pos.z,true);
    }
    static void unwatch(ChunkWatchEvent.UnWatch event) {
        var pos=event.getPos();
        ResidentColumns.watch(event.getWorld(),event.getPlayer(),pos.x,pos.z,false);
    }
    static void worldSaved(WorldEvent.Save event) {
        if (event.getWorld() instanceof ServerLevel level) StreamingWorld.worldSaved(level);
    }
    static void playerSaved(net.minecraftforge.event.entity.player.PlayerEvent.SaveToFile event) {
        if (event.getPlayer() instanceof ServerPlayer player) StreamingWorld.playerSaved(player);
    }

    static float eyeBrightness(Level level, int light) {
        return level.dimensionType().brightness(light);
    }
    static boolean grounded(Entity entity) { return entity.isOnGround(); }
    static ServerLevel level(ServerPlayer player) { return player.getLevel(); }
    static void warning(ServerPlayer player, String message) {
        player.sendMessage(new net.minecraft.network.chat.TextComponent(message), net.minecraft.Util.NIL_UUID);
    }
    static void sendColumn(ServerLevel level, LevelChunk chunk, ServerPlayer player) {
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket(
            chunk, level.getChunkSource().getLightEngine(), null, null, true));
    }

    static void queueLight(ServerLevel level, LightLayer layer, SectionPos section, DataLayer data, boolean cached) {
        level.getChunkSource().getLightEngine().queueSectionData(layer, section, data, cached);
    }
    static ProtoChunk emptyChunk(ServerLevel level, ChunkPos pos) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, level,
            level.registryAccess().registryOrThrow(Registry.BIOME_REGISTRY), null);
    }

    static boolean hasPoi(BlockState state) { return PoiType.forState(state).isPresent(); }
    static java.util.Optional<PoiType> poi(BlockState state) {
        return PoiType.forState(state);
    }

    private final NativeDynamics.Evidence proof = new NativeDynamics.Evidence();

    void capture(ServerLevel level, WorldObjects objects, ChunkStore.Lease lease, Collection<ChunkKey> keys) throws Exception {
        NativeDynamics.captureLoaded(level, objects, lease, keys, proof);
    }

    List<Entity> projectColumn(ServerLevel level, WorldObjects objects, ChunkKey key, boolean sealed,
                               NativeArrowAnchors.Deferred anchors, NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        return NativeDynamics.projected(level, objects, key, sealed ? proof : null, anchors, terrain);
    }

    static Entity project(ServerLevel level, WorldObjects.Actor actor, ActorArrowAnchor.Terrain terrain) throws Exception {
        return NativeDynamics.project(level, actor, null, terrain);
    }

    void saveActors(WorldObjects objects, ChunkKey key, List<?> entities, ChunkStore.Lease lease) throws Exception {
        NativeDynamics.writeActors(objects, proof, key, NativeDynamics.captured(entities), lease);
    }

    static void reconcile(ServerLevel level, WorldObjects objects, Collection<ChunkKey> keys,
                          NativeArrowAnchors.Deferred anchors, NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        NativeDynamics.reconcileActors(level, objects, keys, null, anchors, terrain);
    }

    static int apply(ServerLevel level, LevelChunk chunk, TerrainTransfer.Prepared prepared, boolean force) throws Exception {
        if (!force && chunk.getBlockEntitiesPos().isEmpty() && prepared.entities.isEmpty()) {
            int changed = applyNativeDifferences(chunk, prepared);
            if (changed == 2) {
                net.minecraft.world.level.levelgen.Heightmap.primeHeightmaps(chunk, ChunkStatus.FULL.heightmapsAfter());
                chunk.setLightCorrect(false);
            }
            if (changed != 0) chunk.setUnsaved(true);
            return changed;
        }
        TerrainTransfer.apply(level, chunk, prepared);
        return 2;
    }

    /** Convert only actual cell differences inside the target's supported height interval.
     * Returns 2 for block changes, 1 for biome-only changes and 0 for an identical native projection.
     * Block entities and speculative direct mutations take the complete native restore path.
     */
    static int applyNativeDifferences(LevelChunk chunk,TerrainTransfer.Prepared target) {
        int min=target.source.y0, end=min+target.source.sizeY, result=0, i=0;
        for(int y=min;y<end;y++) {
            LevelChunkSection section=chunk.getSection(chunk.getSectionIndex(y));
            for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                var wanted=target.cells[i++];
                if(section.getBlockState(x,y&15,z)!=wanted) {
                    section.setBlockState(x,y&15,z,wanted);
                    result=2;
                }
            }
        }
        for(int y=min>>2;y<end>>2;y++) {
            LevelChunkSection section=chunk.getSection(chunk.getSectionIndex(y*4));
            for(int z=0;z<4;z++) for(int x=0;x<4;x++) {
                int cell=((y-(min>>2))*16+z*4)*16+x*4;
                var wanted=target.biomes.get(target.appliedBiomes[cell]);
                if(!section.getNoiseBiome(x,y&3,z).equals(wanted)) {
                    section.getBiomes().set(x,y&3,z,wanted);
                    if(result==0) result=1;
                }
            }
        }
        return result;
    }
}
