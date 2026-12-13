package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorArrowAnchor;
import com.nobodiiiii.nexus.bridge.ActorNbt;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.WorldObjects;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Native state and collision checks shared by the 1.18 and 1.20 adapters. */
public final class NativeArrowAnchors {
    private static final Field PERSISTENT_DATA = forgeDataField();

    private NativeArrowAnchors() {}

    /** Called at native detach and impact, including two transitions between consecutive saves. */
    public static void invalidate(AbstractArrow arrow) {
        CompoundTag data = null;
        try {
            if (PERSISTENT_DATA != null) data = (CompoundTag)PERSISTENT_DATA.get(arrow);
            else data = arrow.getPersistentData();
        } catch (IllegalAccessException inaccessible) {
            data = arrow.getPersistentData();
        }
        if (data != null) data.remove(ActorArrowAnchor.MARKER);
    }

    private static Field forgeDataField() {
        // The public Forge getter allocates a tag on pristine arrows, changing their saved NBT.
        try {
            Field field = Entity.class.getDeclaredField("persistentData");
            return field.trySetAccessible() ? field : null;
        } catch (NoSuchFieldException unavailable) {
            return null;
        }
    }

    static ActorArrowAnchor.Cell cell(BlockGetter chunk, ActorArrowAnchor.Anchor anchor) {
        BlockPos pos = position(anchor);
        BlockState state = chunk.getBlockState(pos);
        CompoundTag block = NbtUtils.writeBlockState(state);
        String name = block.getString("Name");
        if (state.isAir() || state.hasBlockEntity() || !name.startsWith("minecraft:") || state.getBlock().hasDynamicShape()
                || !Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, pos))
                || !Block.isShapeFullBlock(state.getShape(EmptyBlockGetter.INSTANCE, pos))) return null;
        return new ActorArrowAnchor.Cell(block.toString(), name, -1, -1);
    }

    static boolean touches(Vec3 position, ActorArrowAnchor.Anchor anchor) {
        // Native shouldFall uses an inflated point, so an arrow can stay embedded from just outside a face.
        return new AABB(position, position).inflate(0.06D).intersects(new AABB(position(anchor)));
    }

    private static void verifyEmbedded(AbstractArrow arrow, CompoundTag expected, CompoundTag saved,
            ActorArrowAnchor.Anchor anchor) throws IOException {
        if (!saved.getBoolean("inGround") || saved.contains("Owner") || arrow.isNoPhysics()
                || !expected.contains("inBlockState", Tag.TAG_COMPOUND)
                || !expected.getCompound("inBlockState").equals(saved.getCompound("inBlockState"))
                || !expected.getList("Pos", Tag.TAG_DOUBLE).equals(saved.getList("Pos", Tag.TAG_DOUBLE))
                || !touches(arrow.position(), anchor))
            throw new IOException("Native arrow did not retain the verified embedded state");
    }

    static void install(ActorNbt view, Entity entity, CompoundTag expected, CompoundTag saved) throws IOException {
        if (view.arrowAnchor == null) return;
        if (entity.getClass() != Arrow.class) throw new IOException("Embedded actor did not load as a native arrow");
        Arrow arrow = (Arrow)entity;
        verifyEmbedded(arrow, expected, saved, ActorArrowAnchor.fromWitness(view.arrowAnchor));
        arrow.getPersistentData().putString(ActorArrowAnchor.MARKER, view.arrowAnchor);
    }

    static void capture(WorldObjects.Actor actor, Entity entity, CompoundTag saved) {
        if (!"minecraft:arrow".equals(actor.type) || entity.getClass() != Arrow.class) return;
        capture(actor, (Arrow)entity, saved, (record, anchor) -> {
            if (!(entity.getCommandSenderWorld() instanceof ServerLevel world)) return null;
            LevelChunk chunk = world.getChunkSource().getChunkNow(anchor.x >> 4, anchor.z >> 4);
            if (chunk == null) return null;
            ActorArrowAnchor.Cell current = cell(chunk, anchor);
            if (current == null) throw new IOException("Arrow is no longer embedded in supported terrain");
            return current;
        });
    }

    static void capture(WorldObjects.Actor actor, Arrow arrow, CompoundTag saved, ActorArrowAnchor.Terrain currentTerrain) {
        CompoundTag data = saved.getCompound("ForgeData").copy();
        if (!data.contains(ActorArrowAnchor.MARKER)) return;
        String marker = data.getString(ActorArrowAnchor.MARKER);
        data.remove(ActorArrowAnchor.MARKER);
        if (data.isEmpty()) saved.remove("ForgeData");
        else saved.put("ForgeData", data);
        actor.payload = saved.toString();
        try {
            if (!arrow.isNoPhysics()) {
                String retained = ActorArrowAnchor.retainModern(actor, marker);
                if (retained != null) {
                    ActorArrowAnchor.Anchor anchor = ActorArrowAnchor.fromWitness(retained);
                    ActorArrowAnchor.Cell current = currentTerrain.at(actor, anchor);
                    if (touches(arrow.position(), anchor) && (current == null || saved.getCompound("inBlockState")
                            .equals(TagParser.parseTag(current.canonicalState)))) {
                        actor.arrowAnchor = retained;
                        return;
                    }
                }
            }
        } catch (Exception invalid) {
            // The current native record is still authoritative when its old witness no longer applies.
        }
        invalidate(arrow);
    }

    interface TerrainLookup {
        ActorArrowAnchor.Terrain at(ChunkKey key) throws IOException;
    }

    interface Projection {
        Entity load(WorldObjects.Actor actor, ActorArrowAnchor.Terrain terrain) throws Exception;
    }

    /** Entity pages can register before the corresponding LevelChunk has a verified terrain revision. */
    static final class Deferred {
        private final Map<ChunkKey, Set<String>> pending = new LinkedHashMap<>();
        private final Set<ChunkKey> unloaded = new LinkedHashSet<>();

        Entity project(WorldObjects.Actor actor, ChunkKey key, TerrainLookup terrain, Projection projection) throws Exception {
            ActorArrowAnchor.Terrain admitted = null;
            if (ActorArrowAnchor.needsTerrain(actor, Nexus.VERSION)) {
                admitted = terrain.at(key);
                if (admitted == null) {
                    pending.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(actor.uuid);
                    return null;
                }
            }
            return projection.load(actor, admitted);
        }

        void clear() { pending.clear(); unloaded.clear(); }

        void terrainUnloaded(ChunkKey key) {
            if (pending.containsKey(key)) unloaded.add(key);
        }

        void terrainLoaded(ChunkKey key) { unloaded.remove(key); }

        void retry(ServerLevel world, WorldObjects objects, TerrainLookup terrain,
                Projection projection, int pageBudget) throws Exception {
            for (ChunkKey key : new ArrayList<>(pending.keySet())) {
                if (!world.areEntitiesLoaded(ChunkPos.asLong(key.x, key.z))) {
                    if (unloaded.remove(key)) pending.remove(key);
                    continue;
                }
                ActorArrowAnchor.Terrain admitted = terrain.at(key);
                if (admitted == null) continue;
                List<WorldObjects.Actor> page = objects.actors(key);
                Set<String> remaining = pending.get(key);
                if (page != null) for (WorldObjects.Actor actor : page) {
                    if (!remaining.contains(actor.uuid)) continue;
                    Entity current = world.getEntity(UUID.fromString(actor.uuid));
                    if (current == null) {
                        try {
                            current = projection.load(actor, admitted);
                        } catch (Exception unsupported) {
                        }
                        if (current != null && !world.tryAddFreshEntityWithPassengers(current))
                            throw new IOException("Failed to register deferred arrow " + actor.uuid);
                    }
                    remaining.remove(actor.uuid);
                    if (current != null) objects.resumeActor(key, actor.uuid);
                }
                // The latest page omitted these UUIDs because they moved or were deleted.
                for (String removed : remaining) objects.resumeActor(key, removed);
                pending.remove(key);
                unloaded.remove(key);
                if (--pageBudget == 0) return;
            }
        }
    }

    private static BlockPos position(ActorArrowAnchor.Anchor anchor) {
        return new BlockPos(anchor.x, anchor.y, anchor.z);
    }
}
