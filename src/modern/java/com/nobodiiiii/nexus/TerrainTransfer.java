package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.io.IOException;
import java.util.*;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

/** Terrain-only adapter. Never teleports a player or changes weather, clocks or inventory. */
final class TerrainTransfer {
    private static final Map<BlockState,String> STATE_NAMES = new IdentityHashMap<>();
    static synchronized String stateName(BlockState state) {
        String name = STATE_NAMES.get(state);
        if (name == null) {
            name = NbtUtils.writeBlockState(state).toString();
            if (STATE_NAMES.size() >= 4096) STATE_NAMES.clear();
            STATE_NAMES.put(state, name);
        }
        return name;
    }

    private static final String PACKED_ACCESS="packed block entity storage";
    private static final class PendingStorage {
        static final java.lang.reflect.Field FIELD=NativeField.find(PACKED_ACCESS,ChunkAccess.class,
                "pendingBlockEntities","f_187609_");
    }
    @SuppressWarnings("unchecked")
    private static Map<BlockPos,CompoundTag> pending(LevelChunk chunk) {
        if(PendingStorage.FIELD!=null)try {
            return (Map<BlockPos,CompoundTag>)PendingStorage.FIELD.get(chunk);
        } catch(ReflectiveOperationException | RuntimeException unavailable) {
            NativeField.warn(PACKED_ACCESS,unavailable);
        }
        return null;
    }
    static final class Prepared {
        String cacheStamp;
        final ChunkSnapshot source;
        final BlockState[] cells;
        final Map<BlockPos, BlockEntity> entities;
        final Map<String, Holder<Biome>> biomes;
        final String[] appliedBiomes;
        Prepared(ChunkSnapshot source, BlockState[] cells, Map<BlockPos, BlockEntity> entities,
                Map<String, Holder<Biome>> biomes, String[] appliedBiomes) {
            this.source = source; this.cells = cells; this.entities = entities;
            this.biomes = biomes; this.appliedBiomes = appliedBiomes;
        }
        WorldExtras.BiomeResidual residual() {
            return new WorldExtras.BiomeResidual(source, source.biomes, WorldExtras.Biomes.of(appliedBiomes));
        }
    }

    static ChunkSnapshot capture(ServerLevel level, LevelChunk chunk, WorldExtras.BiomeResidual residual) throws Exception {
        return capture(level, chunk, residual, level.getMinBuildHeight(), level.getHeight());
    }

    static ChunkSnapshot capture(ServerLevel level, LevelChunk chunk, WorldExtras.BiomeResidual residual, int y0, int height) throws Exception {
        long started=System.nanoTime();
        try { return captureMeasured(level, chunk, residual, y0, height); }
        finally { TerrainMetrics.record("capture",System.nanoTime()-started); }
    }

    private static ChunkSnapshot captureMeasured(ServerLevel level, LevelChunk chunk, WorldExtras.BiomeResidual residual, int y0, int height) throws Exception {
        if (!level.getServer().isSameThread()) throw new IOException("Terrain capture must run on the server thread");
        ChunkSnapshot out = new ChunkSnapshot(); out.chunkX = chunk.getPos().x; out.chunkZ = chunk.getPos().z;
        out.y0 = y0; out.sizeY = height;
        out.version = Nexus.VERSION;out.sourceInstance = com.nobodiiiii.nexus.bridge.Appearance.instance();
        Map<BlockState, String> encoded = new IdentityHashMap<>();
        Map<String, Integer> palette = new HashMap<>(); List<Integer> runs = new ArrayList<>();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(); int previous = -1, count = 0;
        ChunkSnapshot bounds = out;
        for (int index = 0; index < out.volume(); index++) {
            int y = out.y0 + index / 256;
            if ((index & 4095) == 0 && chunk.getSection(chunk.getSectionIndex(y)).hasOnlyAir()
                    && !chunk.getSection(chunk.getSectionIndex(y)).getStates().maybeHas(state -> state != net.minecraft.world.level.block.Blocks.AIR.defaultBlockState())) {
                String air = stateName(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                Integer id = palette.get(air);
                if (id == null) { id = palette.size(); palette.put(air, id); out.palette.add(air); }
                if (id == previous) count += 4096;
                else { if (count > 0) { runs.add(previous); runs.add(count); } previous = id; count = 4096; }
                index += 4095;
                continue;
            }
            pos.set(bounds.blockX(index), bounds.blockY(index), bounds.blockZ(index));
            BlockState state = chunk.getSection(chunk.getSectionIndex(y)).getBlockState(pos.getX() & 15, y & 15, pos.getZ() & 15);
            String canonical = encoded.computeIfAbsent(state, TerrainTransfer::stateName);
            BlockEntity entity = state.hasBlockEntity() ? chunk.getBlockEntity(pos) : null;
            String payload;
            if (entity instanceof Nexus.UnknownEntity unknown && !unknown.originalState.isEmpty()) {
                canonical = unknown.originalState;out.appearanceSources.put(Integer.toString(index), unknown.sourceInstance); payload = unknown.originalNbt.isEmpty() ? null : unknown.originalNbt;
            } else payload = entity == null ? null : capturePayload(entity).toString();
            if (payload != null) out.blockEntities.put(Integer.toString(index), payload);
            Integer id = palette.get(canonical);
            if (id == null) { id = palette.size(); palette.put(canonical, id); out.palette.add(canonical); }
            if (id == previous) count++;
            else { if (count > 0) { runs.add(previous); runs.add(count); } previous = id; count = 1; }
        }
        runs.add(previous); runs.add(count); out.runs = runs.stream().mapToInt(Integer::intValue).toArray();
        String[] cells = new String[out.volume() / 4];
        // Native biome cells cover 4x4 columns; sample once and expand to the existing wire grid.
        for (int y = 0; y < out.sizeY / 4; y++) for (int z = 0; z < 16; z += 4) for (int x = 0; x < 16; x += 4) {
            String biome = chunk.getNoiseBiome((bounds.minBlockX() + x) >> 2, (out.y0 >> 2) + y, (bounds.minBlockZ() + z) >> 2)
                    .unwrapKey().orElseThrow(() -> new IllegalStateException("Unregistered biome")).location().toString();
            for (int dz = 0; dz < 4; dz++) Arrays.fill(cells, (y * 16 + z + dz) * 16 + x,
                    (y * 16 + z + dz) * 16 + x + 4, biome);
        }
        out.biomes = WorldExtras.Biomes.of(residual == null ? cells : residual.restore(bounds, cells));
        com.nobodiiiii.nexus.bridge.Appearance.request(out.palette); out.validate(); return out;
    }

    /** Resolve every state and validate all payloads before touching the destination chunk. */
    static Prepared prepare(ServerLevel level, ChunkSnapshot source) throws Exception {
        boolean mirror = !ZoneTicketManager.canTick(level, net.minecraft.world.level.ChunkPos.asLong(source.chunkX, source.chunkZ));
        return prepare(level, source, mirror);
    }

    static Prepared prepare(ServerLevel level, ChunkSnapshot source, boolean mirror) throws Exception {
        long started=System.nanoTime();
        try { return prepareMeasured(level, source, mirror); }
        finally { TerrainMetrics.record("prepare",System.nanoTime()-started); }
    }

    private static Prepared prepareMeasured(ServerLevel level, ChunkSnapshot source, boolean mirror) throws Exception {
        source.validate();
        if (!mirror) source = BlockPayloads.project(source, Nexus.VERSION);
        source = BlockContext.repairPending(source); ChunkSnapshot bounds = source;
        NativeStates.Context context = NativeStates.context();
        Predicate<ResourceLocation> registeredLoot = id -> NativeStates.hasLootTable(level.getServer(), id);
        RecipeManager recipes = level.getRecipeManager();
        BlockStateCompatibility.Report report = new BlockStateCompatibility.Report(source.version, Nexus.VERSION);
        BlockState[] palette = new BlockState[source.palette.size()];
        for (int n = 0; n < palette.length; n++) palette[n] = context.decode(source.palette.get(n), report, n);
        BlockState[] cells = new BlockState[source.volume()];
        Map<BlockPos, BlockEntity> entities = new HashMap<>(); int index = 0;
        BitSet payloadPositions = new BitSet(source.volume());
        for (String position : source.blockEntities.keySet()) payloadPositions.set(Integer.parseInt(position));
        for (int r = 0; r < source.runs.length; r += 2) {
            int id = source.runs[r];
            int end = index + source.runs[r + 1], nextPayload = payloadPositions.nextSetBit(index);
            if (palette[id] != null && (mirror || !palette[id].hasBlockEntity() && (nextPayload < 0 || nextPayload >= end))) {
                Arrays.fill(cells, index, end, palette[id]); index = end; continue;
            }
            for (int n = 0; n < source.runs[r + 1]; n++, index++) {
                BlockPos pos = new BlockPos(bounds.blockX(index), bounds.blockY(index), bounds.blockZ(index));
                BlockState state = palette[id]; String raw = source.blockEntities.get(Integer.toString(index));
                BlockEntity entity = null; boolean unknown = state == null;
                if (!unknown) try {
                    if (state.hasBlockEntity()) {
                        if (!(state.getBlock() instanceof EntityBlock factory)) throw new IOException("Missing entity factory");
                        // EntityBlock factories may return null for an individual state, e.g. the upper rift half.
                        entity = factory.newBlockEntity(pos, state);
                    }
                    if (raw != null) {
                        if (entity == null) throw new IOException("Payload on non-entity block");
                        CompoundTag tag = TagParser.parseTag(raw);
                        tag.putInt("x", pos.getX()); tag.putInt("y", pos.getY()); tag.putInt("z", pos.getZ());
                        readPayload(entity, tag, registeredLoot, recipes, level);
                    } else if (entity != null) {
                        NativeBookDisplays.verifyMissingPayload(entity);
                        NativeJukeboxRecord.verifyMissingPayload(entity);
                        NativeArchaeology.verifyMissingPayload(entity);
                    }
                } catch (Exception incompatible) { unknown = true; }
                if (unknown) {
                    state = Nexus.UnknownBlock.physical(Nexus.UNKNOWN.get().defaultBlockState(),UnknownPhysics.source(source.originalState(index)));
                    if (!mirror) {
                        Nexus.UnknownEntity placeholder = new Nexus.UnknownEntity(pos, state);
                        placeholder.originalState = source.originalState(index); placeholder.originalNbt = BlockPayloads.placeholderPayload(source,index);
                        placeholder.sourceVersion = BlockPayloads.placeholderVersion(source,index);placeholder.sourceInstance = source.appearanceSource(index); entity = placeholder;
                    }
                }
                cells[index] = state;
                if (entity != null) entities.put(pos, entity);
            }
        }
        Map<String, Holder<Biome>> biomes = EnvironmentTransfer.registry(level);
        String[] applied = BiomeCompatibility.project(source.biomes.expand(source.volume() / 4), 16, source.sizeY / 4, 16, true, biomes.keySet());
        Prepared result = new Prepared(source, cells, entities, biomes, applied);
        result.cacheStamp = ProjectionCache.stamp(Nexus.class, context.rules.fingerprint);
        return result;
    }

    static boolean cachedBlockEntitiesRequireValidation(CompoundTag terrain) {
        for (Tag value : terrain.getList("block_entities", Tag.TAG_COMPOUND)) {
            CompoundTag tile = (CompoundTag) value;
            Tag items = tile.get("Items");
            if (BlockPayloads.cachedBlockEntityRequiresValidation(tile.getString("id"), !(items instanceof ListTag list)
                    || !list.isEmpty(), tile.getString("OriginalState"), Nexus.VERSION)) return true;
            for (Tag entry : tile.getList("Items", Tag.TAG_COMPOUND)) {
                if (ItemTransfer.requiresPlacementValidation((CompoundTag) entry)) return true;
            }
        }
        return false;
    }

    static CompoundTag capturePayload(BlockEntity entity) {
        Level level = entity.getLevel();
        return capturePayload(entity, entity.getClass() == CampfireBlockEntity.class && level != null ? level.getRecipeManager() : null);
    }

    static CompoundTag capturePayload(BlockEntity entity, RecipeManager recipes) {
        CompoundTag tag = entity.saveWithFullMetadata();
        if (EndGatewayPayloads.ID.equals(tag.getString("id"))) {
            NativeEndGateway.capture(entity, tag);
            return tag;
        }
        if (entity.getClass() == ConduitBlockEntity.class) {
            NativeConduit.capture((ConduitBlockEntity) entity, tag);
            return tag;
        }
        if (entity.getClass() == BeaconBlockEntity.class) {
            try {
                NativeBeacon.capture(tag);
            } catch (IOException unverified) {
                tag.putBoolean(BeaconPayloads.UNVERIFIED, true);
            }
            return tag;
        }
        if (entity.getClass() == ShulkerBoxBlockEntity.class) {
            try {
                NativeShulker.captureTile(tag);
            } catch (Exception malformed) {
                // Keep a malformed or disallowed inventory in the original whole tile.
            }
            return tag;
        }
        if (ArchaeologyPayloads.isTile(tag.getString("id"))) {
            NativeArchaeology.capture(entity, tag);
            return tag;
        }
        int slots = BlockPayloads.containerSlots(tag.getString("id"));
        try {
            if(slots==0 && tag.contains("Items"))slots=BlockPayloads.genericContainerSlots(tag.toString());
            if (entity.getClass() == LecternBlockEntity.class) NativeBookDisplays.capture((LecternBlockEntity) entity, tag);
            if (entity.getClass() == JukeboxBlockEntity.class) NativeJukeboxRecord.capture(tag);
            if (slots > 0) {
                ItemTransfer.normalizeContainerItems(tag, slots);
                if (entity.getClass() == CampfireBlockEntity.class)
                    NativeCampfireRecipes.capture((CampfireBlockEntity) entity, tag, recipes, entity.getLevel());
            }
        } catch (Exception malformed) {
            // Keep the raw payload so a target can preserve the entire incompatible tile.
        }
        return tag;
    }

    static void readPayload(BlockEntity entity, CompoundTag tag, Predicate<ResourceLocation> registeredLoot, RecipeManager recipes)
            throws Exception {
        readPayload(entity, tag, registeredLoot, recipes, null);
    }

    private static void readPayload(BlockEntity entity, CompoundTag tag, Predicate<ResourceLocation> registeredLoot, RecipeManager recipes,
            Level level) throws Exception {
        String id = tag.getString("id");
        if (!NativeStates.blockEntityId(entity).equals(id))
            throw new IOException("Incompatible entity type");
        if (EndGatewayPayloads.ID.equals(id)) {
            NativeEndGateway.read(entity, tag);
            return;
        }
        ItemTransfer.Destination items = new ItemTransfer.Destination(level, registeredLoot);
        if (ArchaeologyPayloads.isTile(id)) {
            NativeArchaeology.read(entity, tag, items);
            return;
        }
        if (ShulkerPayloads.ID.equals(id)) {
            if (entity.getClass() != ShulkerBoxBlockEntity.class) throw new IOException("Unsupported native shulker implementation");
            NativeShulker.read((ShulkerBoxBlockEntity) entity, tag, items);
            return;
        }
        if (ConduitPayloads.ID.equals(id)) {
            if (entity.getClass() != ConduitBlockEntity.class) throw new IOException("Unsupported native conduit implementation");
            NativeConduit.read((ConduitBlockEntity) entity, tag);
            return;
        }
        if (BeaconPayloads.ID.equals(id)) {
            if (entity.getClass() != BeaconBlockEntity.class) throw new IOException("Unsupported native beacon implementation");
            NativeBeacon.read((BeaconBlockEntity) entity, tag);
            return;
        }
        if (NativeBookDisplays.LECTERN.equals(id)) {
            if (entity.getClass() != LecternBlockEntity.class) throw new IOException("Unsupported native lectern implementation");
            NativeBookDisplays.read((LecternBlockEntity) entity, tag, level);
            return;
        }
        if (JukeboxPayloads.ID.equals(id)) {
            if (entity.getClass() != JukeboxBlockEntity.class) throw new IOException("Unsupported native jukebox implementation");
            NativeJukeboxRecord.read((JukeboxBlockEntity) entity, tag, level);
            return;
        }
        if (CampfirePayloads.ID.equals(id)) {
            if (entity.getClass() != CampfireBlockEntity.class) throw new IOException("Unsupported native campfire implementation");
            NativeCampfireRecipes.read((CampfireBlockEntity) entity, tag, recipes, level);
            return;
        }
        int slots = BlockPayloads.containerSlots(id);
        boolean generic=slots==0 && tag.contains("Items");
        if(generic)slots=BlockPayloads.genericContainerSlots(tag.toString());
        RecipeType<?> furnaceType = furnaceRecipeType(id);
        CompoundTag nativeTag;
        if (slots > 0) {
            if (tag.contains("LootTable")) {
                ResourceLocation loot = tag.contains("LootTable", Tag.TAG_STRING)
                        ? ResourceLocation.tryParse(tag.getString("LootTable")) : null;
                // Opening a native container consumes even an unresolved loot-table reference.
                if (loot == null || (!BuiltInLootTables.EMPTY.equals(loot) && !registeredLoot.test(loot)))
                    throw new IOException("Unavailable container loot table");
            }
            if (furnaceType != null) verifyRecipeLedger(tag, recipes, furnaceType);
            ItemTransfer.normalizeContainerItems(tag, slots);
            nativeTag = ItemTransfer.decodeContainerItems(tag, items);
            boolean active = furnaceType != null && (tag.getInt("BurnTime") > 0 || tag.getInt("CookTime") > 0)
                    || "minecraft:brewing_stand".equals(id) && tag.getInt("BrewTime") > 0;
            if (active) for (Tag stack : nativeTag.getList("Items", Tag.TAG_COMPOUND)) {
                if (ItemTransfer.ID.equals(((CompoundTag) stack).getString("id")))
                    throw new IOException("An active recipe has an unavailable inventory stack");
            }
        } else nativeTag = tag.copy();
        if (NativeBookDisplays.BOOKSHELF.equals(id)) NativeBookshelves.read(entity, nativeTag, level);
        else entity.load(nativeTag);
        CompoundTag saved = entity.saveWithFullMetadata();
        if (generic && BlockPayloads.genericContainerSlots(saved.toString())!=slots)
            throw new IOException("The native container dropped its Items list");
        if (slots > 0) ItemTransfer.normalizeContainerItems(saved, slots);
        if (furnaceType != null && !tag.getCompound("RecipesUsed").equals(saved.getCompound("RecipesUsed")))
            throw new IOException("Cooking experience ledger changed during load");
        if (!Nexus.preservesNbt(tag, saved)) throw new IOException("Entity payload would lose data");
    }

    private static RecipeType<?> furnaceRecipeType(String id) {
        return switch (id) {
            case "minecraft:furnace" -> RecipeType.SMELTING;
            case "minecraft:blast_furnace" -> RecipeType.BLASTING;
            case "minecraft:smoker" -> RecipeType.SMOKING;
            default -> null;
        };
    }

    private static void verifyRecipeLedger(CompoundTag payload, RecipeManager recipes, RecipeType<?> expected) throws IOException {
        if (!payload.contains("RecipesUsed")) return;
        if (!payload.contains("RecipesUsed", Tag.TAG_COMPOUND)) throw new IOException("Invalid cooking experience ledger");
        CompoundTag ledger = payload.getCompound("RecipesUsed");
        for (String name : ledger.getAllKeys()) {
            ResourceLocation recipeId = ResourceLocation.tryParse(name);
            // Native experience claiming skips missing recipes and clears the entire ledger.
            if (!ledger.contains(name, Tag.TAG_INT) || ledger.getInt(name) <= 0 || recipeId == null || recipes == null
                    || recipes.byKey(recipeId).filter(recipe -> recipe instanceof AbstractCookingRecipe && recipe.getType() == expected).isEmpty())
                throw new IOException("Unavailable cooking experience recipe " + name);
        }
    }

    /** Caller must hold the chunk behind the load barrier and finish lighting before release. */
    static void apply(ServerLevel level, LevelChunk chunk, Prepared prepared) throws Exception {
        long started=System.nanoTime();
        try { applyMeasured(level, chunk, prepared); }
        finally { TerrainMetrics.record("apply",System.nanoTime()-started); }
    }

    private static void applyMeasured(ServerLevel level, LevelChunk chunk, Prepared prepared) throws Exception {
        if (!level.getServer().isSameThread()) throw new IOException("Terrain apply must run on the server thread");
        if (chunk.getPos().x != prepared.source.chunkX || chunk.getPos().z != prepared.source.chunkZ)
            throw new IOException("Prepared terrain belongs to a different chunk");
        Map<BlockPos, CompoundTag> pending = pending(chunk);
        if(pending==null && chunk.getBlockEntitiesPos().stream().anyMatch(pos->prepared.source.containsY(pos.getY())))
            throw new IOException("Cannot safely replace terrain with unverified native block entity storage");
        for (BlockPos pos : new HashSet<>(chunk.getBlockEntitiesPos())) if (pos.getY() >= prepared.source.y0 && pos.getY() < prepared.source.y0 + prepared.source.sizeY) {
            chunk.removeBlockEntity(pos);
            // Native removeBlockEntity leaves packed NBT and, before activation, the live map.
            // Both must be cleared or a deleted container can be promoted again later.
            if(pending!=null)pending.remove(pos);
            BlockEntity removed = chunk.getBlockEntities().remove(pos);
            if (removed != null) removed.setRemoved();
        }
        // Direct section writes deliberately avoid placement callbacks against a half-built world.
        for (int y = prepared.source.y0; y < prepared.source.y0 + prepared.source.sizeY; y++) {
            LevelChunkSection section = chunk.getSection(chunk.getSectionIndex(y));
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
                section.setBlockState(x, y & 15, z, prepared.cells[((y - prepared.source.y0) * 16 + z) * 16 + x]);
        }
        boolean writable = ZoneTicketManager.canTick(level, chunk.getPos().toLong());
        if (writable) for (BlockEntity entity : prepared.entities.values()) chunk.addAndRegisterBlockEntity(entity);
        int x0 = prepared.source.chunkX * 16, z0 = prepared.source.chunkZ * 16;
        chunk.fillBiomesFromNoise((x, y, z, sampler) -> {
            if (y < (prepared.source.y0 >> 2) || y >= ((prepared.source.y0 + prepared.source.sizeY) >> 2)) return chunk.getNoiseBiome(x, y, z);
            return prepared.biomes.get(prepared.appliedBiomes[((y - (prepared.source.y0 >> 2)) * 16 + z * 4 - z0) * 16 + x * 4 - x0]);
        }, null);
        Heightmap.primeHeightmaps(chunk, ChunkStatus.FULL.heightmapsAfter());
        chunk.setLightCorrect(false);
        if (writable) chunk.setUnsaved(true);
    }
}
