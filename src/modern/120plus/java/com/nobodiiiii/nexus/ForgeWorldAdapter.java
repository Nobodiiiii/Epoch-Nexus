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
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.material.Fluid;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.ChunkWatchEvent;
import net.minecraftforge.event.level.LevelEvent;

import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CampfireCookingRecipe;
import net.minecraft.world.level.Level;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;

/** Native 1.20.1 and 1.21.1 world bindings. Keep world ownership and transition policy in StreamingWorld. */
final class ForgeWorldAdapter {
    static final net.minecraft.world.level.material.MapColor NO_COLOR =
        net.minecraft.world.level.material.MapColor.NONE;
    static final net.minecraft.tags.TagKey<Block> INVALID_SPAWN = net.minecraft.tags.BlockTags.INVALID_SPAWN_INSIDE;
    static final GameRules.Key<GameRules.IntegerValue> SNOW_HEIGHT = GameRules.RULE_SNOW_ACCUMULATION_HEIGHT;
    static final List<GameRules.Key<GameRules.BooleanValue>> LATER_RULES = List.of(
        GameRules.RULE_DO_WARDEN_SPAWNING, GameRules.RULE_FORGIVE_DEAD_PLAYERS, GameRules.RULE_UNIVERSAL_ANGER,
        GameRules.RULE_BLOCK_EXPLOSION_DROP_DECAY, GameRules.RULE_MOB_EXPLOSION_DROP_DECAY,
        GameRules.RULE_TNT_EXPLOSION_DROP_DECAY, GameRules.RULE_WATER_SOURCE_CONVERSION,
        GameRules.RULE_LAVA_SOURCE_CONVERSION, GameRules.RULE_DO_VINES_SPREAD, GameRules.RULE_GLOBAL_SOUND_EVENTS);

    static int fullTicket() { return net.minecraft.server.level.ChunkLevel.byStatus(net.minecraft.server.level.FullChunkStatus.FULL); }
    static final boolean NOISE_SEED = false;
    static final String FULL_STATUS = "minecraft:full", EMPTY_STATUS = "minecraft:empty";
    static boolean solid(BlockState state) { return state.isSolid(); }
    static boolean replaceable(BlockState state) { return state.canBeReplaced(); }

    static CompletableFuture<Optional<CompoundTag>> readColumn(ServerLevel level, ChunkPos pos) {
        return level.getChunkSource().chunkMap.read(pos);
    }

    static ResourceLocation soundId(net.minecraft.network.protocol.game.ClientboundSoundPacket packet) {
        return packet.getSound().value().getLocation();
    }

    static void neighborChanged(ServerLevel level, BlockPos pos, Block block, BlockPos origin, boolean moved) {
        level.neighborChanged(level.getBlockState(pos), pos, block, origin, moved);
    }

    static void neighborShape(ServerLevel level, Direction dir, BlockState source, BlockPos pos, BlockPos origin,
                              int flags, int depth) {
        level.neighborShapeChanged(dir, source, pos, origin, flags, depth);
    }

    static final boolean TRACK_IMPORTED_TERRAIN = true;
    static final Registry<Block> BLOCKS = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
    static final Registry<Fluid> FLUIDS = net.minecraft.core.registries.BuiltInRegistries.FLUID;
    static boolean itemEnabled(ItemStack stack, Level level) {
        return stack.isItemEnabled(level == null ? FeatureFlags.DEFAULT_FLAGS : level.enabledFeatures());
    }

    static ItemStack campfireResult(CampfireCookingRecipe recipe, Level level) {
        // The exact vanilla cooking recipe returns its stored result, independent of a registry lookup.
        ItemStack result = recipe.getResultItem(RegistryAccess.EMPTY);
        return itemEnabled(result, level) ? result : ItemStack.EMPTY;
    }

    static boolean hasLootTable(MinecraftServer server, ResourceLocation id) {
        return ForgeBindings.hasLootTable(server, id);
    }

    static String blockEntityId(net.minecraft.world.level.block.entity.BlockEntity entity) {
        return net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    static boolean emptyTickLists(LevelChunk chunk) {
        return false; // Use the native serialization view for this adapter.
    }

    static void worldOpened(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) StreamingWorld.worldOpened(level);
    }
    static void loaded(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk)
            StreamingWorld.loaded(level, chunk);
    }
    static void unloaded(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk)
            StreamingWorld.unloaded(level, chunk);
    }
    static void watch(ChunkWatchEvent.Watch event) {
        var pos=event.getPos();
        ResidentColumns.watch(event.getLevel(),event.getPlayer(),pos.x,pos.z,true);
    }
    static void unwatch(ChunkWatchEvent.UnWatch event) {
        var pos=event.getPos();
        ResidentColumns.watch(event.getLevel(),event.getPlayer(),pos.x,pos.z,false);
    }
    static void worldSaved(LevelEvent.Save event) {
        if (event.getLevel() instanceof ServerLevel level) StreamingWorld.worldSaved(level);
    }
    static void playerSaved(net.minecraftforge.event.entity.player.PlayerEvent.SaveToFile event) {
        if (event.getEntity() instanceof ServerPlayer player) StreamingWorld.playerSaved(player);
    }

    static float eyeBrightness(Level level, int light) {
        return net.minecraft.client.renderer.LightTexture.getBrightness(level.dimensionType(), light);
    }
    static boolean grounded(Entity entity) { return entity.onGround(); }
    static ServerLevel level(ServerPlayer player) { return player.serverLevel(); }
    static void warning(ServerPlayer player, String message) {
        player.sendSystemMessage(net.minecraft.network.chat.Component.literal(message));
    }
    static void sendColumn(ServerLevel level, LevelChunk chunk, ServerPlayer player) {
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket(
            chunk, level.getChunkSource().getLightEngine(), null, null));
    }

    static void queueLight(ServerLevel level, LightLayer layer, SectionPos section, DataLayer data, boolean cached) {
        level.getChunkSource().getLightEngine().queueSectionData(layer, section, data);
    }
    static ProtoChunk emptyChunk(ServerLevel level, ChunkPos pos) {
        return new ProtoChunk(pos, UpgradeData.EMPTY, level,
            level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME), null);
    }

    static boolean hasPoi(BlockState state) { return PoiTypes.hasPoi(state); }
    static java.util.Optional<net.minecraft.core.Holder<net.minecraft.world.entity.ai.village.poi.PoiType>> poi(BlockState state) {
        return PoiTypes.forState(state);
    }


    void capture(ServerLevel level, WorldObjects objects, ChunkStore.Lease lease, Collection<ChunkKey> keys) throws Exception {
        NativeDynamics.captureLoaded(level, objects, lease, keys);
    }

    List<Entity> projectColumn(ServerLevel level, WorldObjects objects, ChunkKey key, boolean sealed,
                               NativeArrowAnchors.Deferred anchors, NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        return NativeDynamics.projected(level, objects, key, anchors, terrain);
    }

    static Entity project(ServerLevel level, WorldObjects.Actor actor, ActorArrowAnchor.Terrain terrain) throws Exception {
        return NativeDynamics.project(level, actor, terrain);
    }

    void saveActors(WorldObjects objects, ChunkKey key, List<?> entities, ChunkStore.Lease lease) throws Exception {
        objects.actors(key, NativeDynamics.captured(entities), lease);
    }

    static void reconcile(ServerLevel level, WorldObjects objects, Collection<ChunkKey> keys,
                          NativeArrowAnchors.Deferred anchors, NativeArrowAnchors.TerrainLookup terrain) throws Exception {
        NativeDynamics.reconcileActors(level, objects, keys, anchors, terrain);
    }

    static int apply(ServerLevel level, LevelChunk chunk, TerrainTransfer.Prepared prepared, boolean force) throws Exception {
        if (!force && NativeTerrainWitness.matches(chunk, prepared)) return 0;
        TerrainTransfer.apply(level, chunk, prepared);
        return 2;
    }
}
