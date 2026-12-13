package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicLong;

/** Keeps resident special sections reachable even while vanilla rebuilds its cave-visibility graph. */
final class ZoneSectionVisibility {
    private static final IdentityHashMap<Object, Boolean> added = new IdentityHashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, BlockPos> required = new IdentityHashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, Boolean> needed = new IdentityHashMap<>();
    private static LevelRenderer owner;
    private static ViewArea meshArea;
    private static final HashMap<ChunkKey, MeshInputs> meshInputs = new HashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, MeshJob> warming = new IdentityHashMap<>();
    private static final HashMap<ChunkKey, BitSet> projected = new HashMap<>();
    private static ZoneCameraMath.CameraFramePacket projectedCamera;
    private static int projectedDistance;
    private static final AtomicLong lights = new AtomicLong();
    private static int warmX = Integer.MIN_VALUE, warmZ;
    private static java.util.Iterator<BlockPos.MutableBlockPos> exteriorColumns;
    private static int exteriorRadius;

    private record MeshInputs(LevelChunk[] columns, BitSet prepared) {}
    private record MeshJob(BlockPos origin, ChunkRenderDispatcher.CompiledChunk older) {}

    record WarmMeshes(boolean anyReady, boolean projectedReady) {}

    public static void lightChanged() { lights.incrementAndGet(); }

    static WarmMeshes prewarm(LevelRenderer renderer, ZoneCameraMath.CameraFramePacket camera, ZonePrewarm.Step step, boolean special) {
        try {
            var client = Minecraft.getInstance();
            var area = (ViewArea) Native.AREA.get(renderer);
            var dispatcher = (ChunkRenderDispatcher) Native.DISPATCHER.get(renderer);
            if (area == null || dispatcher == null || client.level == null) return null;
            @SuppressWarnings("unchecked")
            var uploads = (Queue<Runnable>) Native.UPLOAD.get(dispatcher);
            step.upload(uploads);
            if (area != meshArea) {
                meshArea = area;
                meshInputs.clear();
                warming.clear();
                warmX = Integer.MIN_VALUE;
            }
            final var eye = camera.position;
            int centerX = ZoneBounds.chunk(eye.x), centerZ = ZoneBounds.chunk(eye.z);
            if (warmX != centerX || warmZ != centerZ) {
                area.repositionCamera(eye.x, eye.z);
                warmX = centerX;
                warmZ = centerZ;
                exteriorColumns = null;
            }
            dispatcher.setCamera(new net.minecraft.world.phys.Vec3(eye.x, eye.y, eye.z));
            int distance = client.options.getEffectiveRenderDistance();
            if (!special && camera.zoneBounds.isBlockBox()) {
                prewarmExterior(client.level, area, dispatcher, camera, step, distance);
                // Off-screen terrain is speculative and must not affect handoff readiness.
                return null;
            }
            if (special) project(camera, distance);
            var candidates = special ? new java.util.LinkedHashMap<>(projected) : new java.util.LinkedHashMap<ChunkKey, BitSet>();
            int firstY = firstSectionY(camera.zoneBounds);
            int sectionCount = (afterLastSectionY(camera.zoneBounds) - firstY) / 16;
            int section = Math.max(0, Math.min(sectionCount - 1,
                Math.floorDiv((int) Math.floor(eye.y) - firstY, 16)));
            // Warm the closest owned sections, including the view back across the boundary.
            var near = new java.util.ArrayList<ChunkKey>();
            if (special) near.addAll(camera.zoneBounds.columns());
            else for (int x = centerX - 2; x <= centerX + 2; x++) for (int z = centerZ - 2; z <= centerZ + 2; z++) {
                if (!camera.zoneBounds.ownsColumn(x, z)) near.add(new ChunkKey(x, z));
            }
            near.stream().sorted(java.util.Comparator.comparingDouble(key -> Math.hypot(key.x - centerX, key.z - centerZ)))
                .limit(4).forEach(key -> {
                    var set = candidates.get(key);
                    set = set == null ? new BitSet() : (BitSet) set.clone();
                    set.set(Math.max(0, section - 1), Math.min(section + 2, sectionCount));
                    candidates.put(key, set);
                });
            if (!special) meshInputs.keySet().retainAll(candidates.keySet());
            var regions = new RenderRegionCache();
            long lightVersion = lights.get();
            boolean complete = true;
            boolean anyReady = false;
            var at = new BlockPos.MutableBlockPos();
            for (var entry : candidates.entrySet()) {
                var key = entry.getKey();
                var inputs = resolveInputs(client.level, key);
                if (inputs == null) { complete &= special && !projected.containsKey(key); continue; }
                var sections = entry.getValue();
                for (int bit = sections.nextSetBit(0); bit >= 0; bit = sections.nextSetBit(bit + 1)) {
                    int y = firstY + bit * 16;
                    at.set(key.x * 16, y, key.z * 16);
                    var mesh = (ChunkRenderDispatcher.RenderChunk) Native.AT.invoke(area, at);
                    var column = inputs.columns[4];
                    boolean empty = column.getSection(column.getSectionIndex(y)).hasOnlyAir();
                    if (mesh != null && at.equals(mesh.getOrigin())) {
                        if (!empty || mesh.getCompiledChunk() != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED) {
                            if (!inputs.prepared.get(bit)) {
                                prepareMesh(mesh, at, true, !empty);
                                inputs.prepared.set(bit);
                            }
                            if (mesh.isDirty() && dispatcher.getToBatchCount() < 8) {
                                var older = mesh.getCompiledChunk();
                                if (step.submit(() -> ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, regions)))
                                    warming.put(mesh, new MeshJob(at.immutable(), older));
                            }
                        }
                        var pending = warming.get(mesh);
                        boolean uploaded = pending == null || !at.equals(pending.origin) || pending.older != mesh.getCompiledChunk();
                        if (uploaded) warming.remove(mesh);
                        if (empty && mesh.getCompiledChunk().hasNoRenderableLayers() || uploaded && meshReady(mesh, at) && !mesh.isDirty()) {
                            anyReady = true;
                            continue;
                        }
                    }
                    complete &= special && (!projected.containsKey(key) || !projected.get(key).get(bit));
                }
            }
            if (lights.get() != lightVersion || client.level.getLightEngine().hasLightWork()) return null;
            return new WarmMeshes(anyReady, complete);
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("时区网格预热入口不可用", failure); }
    }

    // The main world extends past all six box faces. Warm resident surface and eye-level
    // sections in every direction, without resetting compiled meshes or restarting on yaw.
    private static void prewarmExterior(ClientLevel level, ViewArea area, ChunkRenderDispatcher dispatcher,
                                        ZoneCameraMath.CameraFramePacket camera, ZonePrewarm.Step step, int distance)
            throws ReflectiveOperationException {
        if (!step.canSubmit() || dispatcher.getToBatchCount() >= 8) return;
        if (exteriorColumns == null || exteriorRadius != distance || !exteriorColumns.hasNext()) {
            exteriorRadius = distance;
            exteriorColumns = BlockPos.spiralAround(new BlockPos(warmX, 0, warmZ), distance, Direction.EAST, Direction.SOUTH).iterator();
        }
        int eyeY = Math.floorDiv((int) Math.floor(camera.position.y), 16) * 16;
        var at = new BlockPos.MutableBlockPos();
        var regions = new RenderRegionCache();
        for (int i = 0; i < 8 && exteriorColumns.hasNext(); i++) {
            var key = exteriorColumns.next();
            int x = key.getX(), z = key.getZ();
            var column = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
            if (column == null) continue;
            int surface = column.getHighestSectionPosition();
            int bottom = Math.max(level.getMinBuildHeight(), Math.min(surface - 16, eyeY - 16));
            for (int y = surface; y >= bottom; y -= 16) {
                if (surface - y > 16 && Math.abs(eyeY - y) > 16) continue;
                if (column.getSection(column.getSectionIndex(y)).hasOnlyAir()) continue;
                at.set(x * 16, y, z * 16);
                var mesh = (ChunkRenderDispatcher.RenderChunk) Native.AT.invoke(area, at);
                if (mesh == null || !at.equals(mesh.getOrigin()) || !mesh.isDirty()
                    || mesh.getCompiledChunk() != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED
                    || !ZoneTerrainDraw.lightReady(level, column, at) || meshColumns(level, x, z) == null) continue;
                step.submit(() -> ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, regions));
                if (!step.canSubmit() || dispatcher.getToBatchCount() >= 8) return;
            }
        }
    }

    static boolean retain(LevelRenderer renderer, ZoneCameraMath.CameraFramePacket sample, boolean projectAll) {
        try {
            @SuppressWarnings("unchecked")
            var visible = (List<Object>) Native.VISIBLE.get(renderer);
            if (owner == renderer && !added.isEmpty()) visible.removeIf(added::containsKey);
            added.clear();
            required.clear();
            needed.clear();
            owner = renderer;
            if (sample == null) return true;
            var area = (ViewArea) Native.AREA.get(renderer);
            if (area != meshArea) {
                meshInputs.clear();
                warming.clear();
                meshArea = area;
            }
            if (area == null) return false;
            var position = new BlockPos.MutableBlockPos();
            var client = Minecraft.getInstance();
            int distance = client.options.getEffectiveRenderDistance();
            // The foreground box already retains every resident section. Only cold meshes
            // need a visibility test for diagnostics, even when every view is different.
            if (projectAll) project(sample, distance);
            else meshInputs.keySet().retainAll(sample.zoneBounds.columns());
            int cameraX = ZoneBounds.chunk(sample.position.x), cameraZ = ZoneBounds.chunk(sample.position.z);
            boolean complete = true;
            int firstY = firstSectionY(sample.zoneBounds), endY = afterLastSectionY(sample.zoneBounds);
            for (ChunkKey column : sample.zoneBounds.columns()) {
                if (!withinDistance(column, cameraX, cameraZ, distance)) {
                    meshInputs.remove(column);
                    continue;
                }
                var checked = projectAll ? projected.get(column) : null;
                if (client.level.getChunkSource().getChunk(column.x, column.z, ChunkStatus.FULL, false) == null) {
                    meshInputs.remove(column);
                    complete &= projectAll ? checked == null : !ZoneCameraMath.visibleColumn(sample, column);
                    continue;
                }
                var inputs = resolveInputs(client.level, column);
                if (inputs == null) complete &= projectAll ? checked == null : !ZoneCameraMath.visibleColumn(sample, column);
                // Residency must include the entire loaded column. The projected subset only checks upload readiness.
                for (int y = firstY; y < endY; y += 16) {
                    int section = (y - firstY) / 16;
                    boolean check = checked != null && checked.get(section);
                    position.set(column.x * 16, y, column.z * 16);
                    var chunk = (ChunkRenderDispatcher.RenderChunk) Native.AT.invoke(area, position);
                    if (chunk == null || !position.equals(chunk.getOrigin())) {
                        complete &= projectAll ? !check : !ZoneCameraMath.visibleSection(sample, column, y);
                        continue;
                    }
                    if (inputs != null) {
                        var center = inputs.columns[4];
                        boolean hasBlocks = !center.getSection(center.getSectionIndex(y)).hasOnlyAir();
                        boolean alreadyPrepared = inputs.prepared.get(section);
                        if (hasBlocks || !chunk.getCompiledChunk().hasNoRenderableLayers())
                            prepareMesh(chunk, position, !alreadyPrepared, hasBlocks);
                        inputs.prepared.set(section);
                        if (!projectAll && !hasBlocks && chunk.getCompiledChunk() == ChunkRenderDispatcher.CompiledChunk.UNCOMPILED)
                            continue;
                        if (!projectAll && !meshReady(chunk, position)) check = ZoneCameraMath.visibleSection(sample, column, y);
                        if (check && (hasBlocks || !chunk.getCompiledChunk().hasNoRenderableLayers()))
                            required.put(chunk, position.immutable());
                    }
                    needed.put(chunk, Boolean.TRUE);
                }
            }
            if (needed.isEmpty()) return complete;
            for (Object info : visible) needed.remove(Native.CHUNK.get(info));
            for (var chunk : needed.keySet()) {
                var info = Native.INFO.newInstance(chunk, null, 0);
                visible.add(info);
                added.put(info, Boolean.TRUE);
            }
            if (!added.isEmpty()) {
                var eye = sample.position;
                visible.sort(java.util.Comparator.comparingDouble(info -> origin(info).distToCenterSqr(eye.x, eye.y, eye.z)));
            }
            return complete;
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException("无法保留时区可见区段", failure); }
    }

    static boolean residentActor(ClientLevel level, BlockPos pos) {
        return level != null && level.getChunkSource().getChunk(Math.floorDiv(pos.getX(), 16), Math.floorDiv(pos.getZ(), 16),
            ChunkStatus.FULL, false) != null;
    }

    static boolean withinDistance(ChunkKey column, int cameraX, int cameraZ, int distance) {
        return Math.abs(column.x - cameraX) <= distance && Math.abs(column.z - cameraZ) <= distance;
    }

    private static MeshInputs resolveInputs(ClientLevel level, ChunkKey column) {
        var inputs = meshColumns(level, column.x, column.z);
        if (inputs == null) {
            meshInputs.remove(column);
            return null;
        }
        var previous = meshInputs.get(column);
        if (previous != null && Arrays.equals(previous.columns, inputs)) return previous;
        var ready = new MeshInputs(inputs, new BitSet());
        meshInputs.put(column, ready);
        return ready;
    }

    private static void project(ZoneCameraMath.CameraFramePacket sample, int distance) {
        if (projectedCamera == sample && projectedDistance == distance) return;
        meshInputs.keySet().retainAll(sample.zoneBounds.columns());
        projected.clear();
        int cameraX = ZoneBounds.chunk(sample.position.x), cameraZ = ZoneBounds.chunk(sample.position.z);
        int firstY = firstSectionY(sample.zoneBounds), endY = afterLastSectionY(sample.zoneBounds);
        for (ChunkKey column : sample.zoneBounds.columns()) {
            if (!withinDistance(column, cameraX, cameraZ, distance)) {
                meshInputs.remove(column);
                continue;
            }
            if (!ZoneCameraMath.visibleColumn(sample, column)) continue;
            var sections = new BitSet();
            for (int y = firstY; y < endY; y += 16)
                if (ZoneCameraMath.visibleSection(sample, column, y)) sections.set((y - firstY) / 16);
            if (!sections.isEmpty()) projected.put(column, sections);
        }
        projectedCamera = sample;
        projectedDistance = distance;
    }

    static int firstSectionY(ZoneBounds bounds) {
        return bounds.isBlockBox() ? Math.floorDiv(bounds.minY, 16) * 16 : bounds.minY;
    }

    static int afterLastSectionY(ZoneBounds bounds) {
        return bounds.isBlockBox() ? (Math.floorDiv(bounds.maxY - 1, 16) + 1) * 16 : bounds.maxY;
    }

    static void prepareMesh(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin, boolean newInputs, boolean hasBlocks) {
        // Vanilla clears dirty when it schedules the job. Retire results from absent inputs,
        // and keep already renderable meshes visible until ordinary updates are uploaded.
        var compiled = mesh.getCompiledChunk();
        if (newInputs || hasBlocks && mesh.isDirty() && compiled != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED
                && compiled.hasNoRenderableLayers())
            mesh.setOrigin(origin.getX(), origin.getY(), origin.getZ());
    }

    static boolean meshReady(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin) {
        var compiled = mesh.getCompiledChunk();
        return origin.equals(mesh.getOrigin()) && compiled != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED
            && (!mesh.isDirty() || !compiled.hasNoRenderableLayers());
    }

    static boolean ready() {
        for (var section : required.entrySet()) if (!meshReady(section.getKey(), section.getValue())) return false;
        return true;
    }

    private static LevelChunk[] meshColumns(ClientLevel level, int x, int z) {
        var cache = level.getChunkSource();
        var inputs = new LevelChunk[9];
        int i = 0;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            var chunk = cache.getChunk(x + dx, z + dz, ChunkStatus.FULL, false);
            if (chunk == null) return null;
            inputs[i++] = chunk;
        }
        return inputs;
    }

    static void clear() {
        clearDraw();
        meshArea = null;
        exteriorColumns = null;
        warmX = Integer.MIN_VALUE;
        meshInputs.clear();
        warming.clear();
        projectedCamera = null;
        projected.clear();
    }

    static void clearDraw() {
        if (owner != null) retain(owner, null, false);
        owner = null;
    }

    private static BlockPos origin(Object info) {
        try { return ((ChunkRenderDispatcher.RenderChunk) Native.CHUNK.get(info)).getOrigin(); }
        catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    private static final class Native {
        static final Field VISIBLE = ObfuscationReflectionHelper.findField(LevelRenderer.class, "f_194297_");
        static final Field AREA = ObfuscationReflectionHelper.findField(LevelRenderer.class, "f_109469_");
        static final Field DISPATCHER = ObfuscationReflectionHelper.findField(LevelRenderer.class, "f_109436_");
        static final Field UPLOAD = ObfuscationReflectionHelper.findField(ChunkRenderDispatcher.class, "f_112675_");
        static final Method AT = ObfuscationReflectionHelper.findMethod(ViewArea.class, "m_110866_", BlockPos.class);
        static final Constructor<?> INFO = constructor();
        static final Field CHUNK = ObfuscationReflectionHelper.findField(INFO.getDeclaringClass(), "f_109839_");

        private static Constructor<?> constructor() {
            try {
                var info = Class.forName(LevelRenderer.class.getName() + "$RenderChunkInfo");
                var constructor = info.getDeclaredConstructor(ChunkRenderDispatcher.RenderChunk.class, Direction.class, int.class);
                constructor.setAccessible(true);
                return constructor;
            } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
        }
    }
}
