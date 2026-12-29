package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.ProxyFlagsExtractor;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalPage;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderChunkRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ownership-based cross-instance optical bridge for modern native light engines
 * and block AO/flat renderers. Provenance is strictly checked before consulting OpticalSnapshot.
 */
public final class ModernOptics {
    private static final int SHAPE_CACHE_LIMIT = 512;
    private static final ConcurrentHashMap<List<TerrainCell.Box>, VoxelShape[]> FACE_SHAPES = new ConcurrentHashMap<>();
    private static final Map<ServerLevel, Set<Long>> FOREIGN_LIT = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<ServerLevel, Set<Long>> PENDING_BROADCAST = Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<Integer> APPLYING_FOREIGN = ThreadLocal.withInitial(() -> 0);
    private static final AtomicInteger UNREPRESENTABLE_SHAPES = new AtomicInteger();

    private static final class Fields {
        static final Field CHUNK_HEIGHT = NativeField.find("chunk light accessor", ChunkAccess.class,
            "levelHeightAccessor", "f_187611_");
        static final Field REGION_LEVEL = NativeField.find("render region level", RenderChunkRegion.class,
            "level", "f_112908_");
    }

    private ModernOptics() {}

    static OpticalPage.Reader captureSection(ServerLevel world, LevelChunk chunk, Section key) {
        int idx = key.y() - world.getMinSection();
        if (idx < 0 || idx >= chunk.getSectionsCount()) return OpticalPage.Reader.EMPTY;
        var section = chunk.getSections()[idx];
        if (section == null || section.hasOnlyAir()) return OpticalPage.Reader.EMPTY;
        var palette = section.getStates();
        var cursor = new BlockPos.MutableBlockPos();
        int baseX = key.x() << 4, baseY = key.y() << 4, baseZ = key.z() << 4;
        return i -> {
            int lx = i & 15, ly = i >>> 8, lz = (i >>> 4) & 15;
            BlockState state = palette.get(lx, ly, lz);
            if (state.isAir()) return OpticalCell.AIR;
            if (state.getBlock() instanceof ZoneProxyBlock) return OpticalCell.UNAVAILABLE;
            cursor.set(baseX + lx, baseY + ly, baseZ + lz);
            int opacity = state.getLightBlock(world, cursor);
            int emission = state.getLightEmission(world, cursor);
            boolean solidRender = state.isSolidRender(world, cursor);
            boolean viewBlocking = state.isViewBlocking(world, cursor);
            boolean emissive = state.emissiveRendering(world, cursor);
            float shade = state.getShadeBrightness(world, cursor);
            boolean shapeOccludes = state.canOcclude() && state.useShapeForLightOcclusion();
            List<TerrainCell.Box> boxes = TerrainCell.EMPTY;
            if (shapeOccludes) {
                boxes = opticalBoxes(state.getOcclusionShape(world, cursor));
                if (boxes == null) {
                    UNREPRESENTABLE_SHAPES.incrementAndGet();
                    return OpticalCell.UNAVAILABLE;
                }
            }
            return OpticalCell.of(opacity, emission, solidRender, viewBlocking, emissive, shade, shapeOccludes, boxes,
                ForgeWorldAdapter.solid(state), ProxyFlagsExtractor.meshLiquid(state));
        };
    }

    private static List<TerrainCell.Box> opticalBoxes(VoxelShape shape) {
        if (shape.isEmpty()) return TerrainCell.EMPTY;
        if (shape == Shapes.block()) return TerrainCell.FULL;
        var aabbs = shape.toAabbs();
        if (aabbs.size() > TerrainCell.MAX_BOXES) return null;
        var out = new ArrayList<TerrainCell.Box>(aabbs.size());
        for (AABB a : aabbs) {
            if (a.maxX <= a.minX || a.maxY <= a.minY || a.maxZ <= a.minZ) continue;
            out.add(TerrainCell.Box.of(a.minX, a.minY, a.minZ, a.maxX, a.maxY, a.maxZ));
        }
        return out.isEmpty() ? TerrainCell.EMPTY : out;
    }

    private static Level resolveLevel(Object access) {
        if (access == null) return null;
        if (access instanceof Level level) return level;
        if (access instanceof LevelChunk chunk) return chunk.getLevel();
        if (access instanceof ImposterProtoChunk imposter) return imposter.getWrapped().getLevel();
        if (access instanceof MovingPlots.LevelView view) return view.nexus$level();
        if (access instanceof RenderChunkRegion && Fields.REGION_LEVEL != null) {
            try { return (Level) Fields.REGION_LEVEL.get(access); }
            catch (IllegalAccessException ignored) { return null; }
        }
        if (access instanceof ChunkAccess && Fields.CHUNK_HEIGHT != null) {
            try {
                Object height = Fields.CHUNK_HEIGHT.get(access);
                return height instanceof Level level ? level : null;
            } catch (IllegalAccessException ignored) { return null; }
        }
        return null;
    }

    private static OpticalSnapshot snapshotFor(Level level) {
        if (level == null || level.dimension() != Level.OVERWORLD) return null;
        if (level instanceof ServerLevel server) {
            var snap = ZoneWorld.opticalSnapshot(server);
            return snap != null && snap.active() ? snap : null;
        }
        if (!level.isClientSide) return null;
        try {
            var mc = Minecraft.getInstance();
            if (mc == null || mc.level != level) return null;
            var server = mc.getSingleplayerServer();
            if (server == null) return null;
            var snap = ZoneWorld.opticalSnapshot(server.overworld());
            return snap != null && snap.active() ? snap : null;
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    public static ServerLevel meshOwner(BlockAndTintGetter region) {
        var level = resolveLevel(region);
        if (!(level instanceof ClientLevel) || level.dimension() != Level.OVERWORLD) return null;
        var mc = Minecraft.getInstance();
        var server = mc.getSingleplayerServer();
        return mc.level == level && server != null ? server.overworld() : null;
    }

    private static UUID expectedSpace(Level level, OpticalSnapshot snap, int cx, int cz) {
        var bounds = snap.bounds();
        UUID boundSpace = bounds == null ? null : bounds.storageSpace(cx, cz);
        if (boundSpace != null) return boundSpace;
        if (MovingPlots.enabled()) {
            UUID plot = MovingPlots.id(level, new ChunkPos(cx, cz));
            if (plot != null) return plot;
        }
        return null;
    }

    private static OpticalCell foreignCell(Level level, int x, int y, int z) {
        var snap = snapshotFor(level);
        if (snap == null) return null;
        return snap.cell(x, y, z, expectedSpace(level, snap, x >> 4, z >> 4));
    }

    private static VoxelShape[] shapeSet(List<TerrainCell.Box> boxes) {
        var cached = FACE_SHAPES.get(boxes);
        if (cached != null) return cached;
        if (FACE_SHAPES.size() >= SHAPE_CACHE_LIMIT) FACE_SHAPES.clear();
        VoxelShape full = ModernTerrain.shape(boxes);
        var set = new VoxelShape[7];
        for (int d = 0; d < 6; d++) set[d] = Shapes.getFaceShape(full, Direction.from3DDataValue(d));
        set[6] = full;
        FACE_SHAPES.put(boxes, set);
        return set;
    }

    private static VoxelShape faceShape(OpticalCell cell, Direction dir) {
        if (!cell.useShapeOcclusion()) return Shapes.empty();
        if (cell.fullOcclusion()) return Shapes.block();
        return shapeSet(cell.occlusion())[dir.get3DDataValue()];
    }

    private static VoxelShape fullOcclusionShape(OpticalCell cell) {
        if (!cell.useShapeOcclusion()) return Shapes.empty();
        if (cell.fullOcclusion()) return Shapes.block();
        return shapeSet(cell.occlusion())[6];
    }

    /** LightEngine.getOpacity hook: ownership-based, preserving missing-chunk bedrock barrier. */
    public static int opacity(LightChunkGetter source, BlockState state, BlockPos pos) {
        if (source == null || pos == null) return -1;
        var level = resolveLevel(source.getLevel());
        if (level == null) return -1;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var cell = foreignCell(level, x, y, z);
        if (cell == null) return -1;
        if (source.getChunkForLighting(x >> 4, z >> 4) == null) return -1;
        return Math.max(1, cell.opacity());
    }

    /** Native face occlusion query in LightEngine or LayerLightEngine. */
    public static VoxelShape faceOcclusionShape(LightChunkGetter source, BlockState state, long packedPos, Direction dir) {
        if (source == null || dir == null) return null;
        var level = resolveLevel(source.getLevel());
        if (level == null) return null;
        int x = BlockPos.getX(packedPos), y = BlockPos.getY(packedPos), z = BlockPos.getZ(packedPos);
        var cell = foreignCell(level, x, y, z);
        if (cell == null) return null;
        return faceShape(cell, dir);
    }

    /** LightEngine.getLightBlockInto hook covering merged partial shapes across boundaries. */
    public static int lightBlockInto(BlockGetter getter, BlockState fromState, BlockPos fromPos,
                                     BlockState toState, BlockPos toPos, Direction dir, int baseOpacity) {
        var level = resolveLevel(getter);
        if (level == null) return -1;
        var fromCell = foreignCell(level, fromPos.getX(), fromPos.getY(), fromPos.getZ());
        var toCell = foreignCell(level, toPos.getX(), toPos.getY(), toPos.getZ());
        if (fromCell == null && toCell == null) return -1;
        VoxelShape fromShape = fromCell != null ? fullOcclusionShape(fromCell)
            : (!fromState.canOcclude() || !fromState.useShapeForLightOcclusion() ? Shapes.empty()
                : fromState.getOcclusionShape(getter, fromPos));
        VoxelShape toShape = toCell != null ? fullOcclusionShape(toCell)
            : (!toState.canOcclude() || !toState.useShapeForLightOcclusion() ? Shapes.empty()
                : toState.getOcclusionShape(getter, toPos));
        if (fromShape.isEmpty() && toShape.isEmpty()) return baseOpacity;
        return Shapes.mergedFaceOccludes(fromShape, toShape, dir) ? 16 : baseOpacity;
    }

    /** BlockLightEngine.getEmission hook replacing state.getLightEmission with ownership-based lookup. */
    public static int emission(BlockState state, BlockGetter levelObj, BlockPos mutablePos, long packedPos) {
        var level = resolveLevel(levelObj);
        if (level != null) {
            var cell = foreignCell(level, BlockPos.getX(packedPos), BlockPos.getY(packedPos), BlockPos.getZ(packedPos));
            if (cell != null) return cell.emission();
        }
        return state.getLightEmission(levelObj, mutablePos);
    }

    /** LayerLightEngine requests emission directly from the already selected lighting chunk. */
    public static int emission(BlockGetter chunk, BlockPos pos) {
        var level = resolveLevel(chunk);
        var cell = level == null ? null : foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
        return cell != null ? cell.emission() : chunk.getLightEmission(pos);
    }

    /** Emit foreign block light sources directly into BlockLightEngine.propagateLightSources. */
    public static void emitForeignSources(LightChunkGetter source, ChunkPos chunkPos, OpticalLightBridge.EmitterSink sink) {
        if (source == null || chunkPos == null || sink == null) return;
        var level = resolveLevel(source.getLevel());
        var snap = snapshotFor(level);
        if (snap == null) return;
        UUID space = expectedSpace(level, snap, chunkPos.x, chunkPos.z);
        var col = snap.column(chunkPos.x, chunkPos.z, space);
        if (col == null || !col.hasAnyEmitters()) return;
        // The direct emitter is the actual BlockLightEngine, including for separate plot engines.
        // A checkBlock callback has no direct increase queue and follows its own native checks.
        var layer = sink instanceof LayerLightEventListener listener ? listener : null;
        if (layer != null && source.getChunkForLighting(chunkPos.x, chunkPos.z) == null) return;
        var bounds = snap.bounds();
        boolean special = snap.special();
        int minSy = Math.max(level.getMinSection(), OpticalSnapshot.MIN_SECTION);
        int maxSy = Math.min(level.getMaxSection(), OpticalSnapshot.MAX_SECTION);
        for (int sy = minSy; sy < maxSy; sy++) {
            if (!col.hasEmitters(sy)) continue;
            var page = col.page(sy);
            if (page == null || page.isUnavailable()) continue;
            boolean activated = false;
            int bx0 = chunkPos.x << 4, by0 = sy << 4, bz0 = chunkPos.z << 4;
            for (int i = 0; i < 4096; i++) {
                var cell = page.get(i);
                int emit = cell.emission();
                if (emit <= 0 || cell.isUnavailable()) continue;
                int wx = bx0 + (i & 15), wy = by0 + (i >>> 8), wz = bz0 + ((i >>> 4) & 15);
                if (space == null && bounds.ownsBlock(wx, wy, wz) == special) continue;
                // A page can arrive after initializeLight saw an empty native section.
                // propagateIncreases reads its updating DataLayer without checking for null.
                // Activate it on this worker before the first emission, never in a later task.
                if (!activated && layer != null) {
                    layer.updateSectionStatus(SectionPos.of(chunkPos, sy), false);
                    activated = true;
                }
                sink.nexus$emit(BlockPos.asLong(wx, wy, wz),
                    NativeLighting.emission(emit, !cell.useShapeOcclusion()));
            }
        }
    }

    /** ChunkSkyLightSources.fillFrom: include sections with foreign sky blockers above native blocks. */
    public static int highestLightSectionIndex(ChunkAccess chunk, int nativeHighest) {
        if (chunk == null) return nativeHighest;
        var level = resolveLevel(chunk);
        var snap = snapshotFor(level);
        if (snap == null) return nativeHighest;
        int highestSy = snap.highestLightSection(chunk.getPos().x, chunk.getPos().z,
            expectedSpace(level, snap, chunk.getPos().x, chunk.getPos().z));
        if (highestSy == Integer.MIN_VALUE) return nativeHighest;
        int idx = chunk.getSectionIndexFromSectionY(highestSy);
        if (idx >= chunk.getSectionsCount()) idx = chunk.getSectionsCount() - 1;
        return Math.max(nativeHighest, idx);
    }

    /** ChunkSkyLightSources.findLowestSourceY: do not skip a native-air section containing foreign blockers. */
    public static boolean sectionEmptyForSky(boolean nativeAir, ChunkAccess chunk, int sectionIndex) {
        if (!nativeAir || chunk == null) return nativeAir;
        var level = resolveLevel(chunk);
        var snap = snapshotFor(level);
        if (snap == null) return true;
        int sy = chunk.getSectionYFromSectionIndex(sectionIndex);
        return !snap.sectionHasLight(chunk.getPos().x, sy, chunk.getPos().z,
            expectedSpace(level, snap, chunk.getPos().x, chunk.getPos().z));
    }

    /** ChunkSkyLightSources.isEdgeOccluded hook normalizing chunk-local coords and using exact shapes. */
    public static int isSkyEdgeOccluded(BlockGetter getter, BlockPos abovePos, BlockState aboveState,
                                        BlockPos belowPos, BlockState belowState) {
        if (!(getter instanceof ChunkAccess chunk)) return -1;
        var level = resolveLevel(chunk);
        var snap = snapshotFor(level);
        if (snap == null) return -1;
        var cpos = chunk.getPos();
        int wx = cpos.getMinBlockX() + (abovePos.getX() & 15);
        int wz = cpos.getMinBlockZ() + (abovePos.getZ() & 15);
        UUID space = expectedSpace(level, snap, cpos.x, cpos.z);
        var belowCell = snap.cell(wx, belowPos.getY(), wz, space);
        var aboveCell = snap.cell(wx, abovePos.getY(), wz, space);
        if (belowCell == null && aboveCell == null) return -1;
        int belowOp = belowCell != null ? belowCell.opacity() : belowState.getLightBlock(getter, belowPos);
        if (belowOp != 0) return 1;
        VoxelShape downShape = aboveCell != null ? faceShape(aboveCell, Direction.DOWN)
            : NativeLighting.nativeShape(getter, abovePos, aboveState, Direction.DOWN);
        VoxelShape upShape = belowCell != null ? faceShape(belowCell, Direction.UP)
            : NativeLighting.nativeShape(getter, belowPos, belowState, Direction.UP);
        return Shapes.faceShapeOccludes(downShape, upShape) ? 1 : 0;
    }

    /** LevelLightEngine.updateSectionStatus hook: preserve active DataLayers while foreign optics occupy section. */
    public static boolean effectiveSectionEmpty(LevelLightEngine engine, LevelHeightAccessor accessor,
                                                SectionPos pos, boolean isEmpty) {
        if (!isEmpty || engine == null || pos == null) return isEmpty;
        if (!NativeLighting.active(engine, pos)) return true;
        var level = resolveLevel(accessor);
        var snap = snapshotFor(level);
        if (snap == null) return true;
        return !snap.sectionHasLight(pos.x(), pos.y(), pos.z(), expectedSpace(level, snap, pos.x(), pos.z()));
    }

    /** ThreadedLevelLightEngine.initializeLight hook: activate sections that have foreign light on chunk init. */
    public static void initializeLight(ThreadedLevelLightEngine engine, LevelHeightAccessor accessor, ChunkAccess chunk) {
        if (!(engine instanceof OpticalLightBridge bridge) || chunk == null) return;
        var level = resolveLevel(accessor);
        var snap = snapshotFor(level);
        if (snap == null) return;
        var cpos = chunk.getPos();
        var col = snap.column(cpos.x, cpos.z, expectedSpace(level, snap, cpos.x, cpos.z));
        if (col == null || !col.hasAnyLight()) return;
        int minSy = chunk.getMinSection(), maxSy = chunk.getMaxSection();
        bridge.nexus$queueOptics(cpos.x, cpos.z, () -> {
            for (int sy = minSy; sy < maxSy; sy++) {
                if (col.hasLight(sy)) bridge.nexus$rawSectionStatus(SectionPos.of(cpos, sy), false);
            }
            if (!NativeLighting.CACHED_SKY && level instanceof ServerLevel server && col.hasAnyEmitters())
                emitForeignSources(server.getChunkSource(), cpos, (at, emission) -> bridge.nexus$rawCheckBlock(BlockPos.of(at)));
        }, null);
    }

    /** Dynamic light invalidation hook on LevelLightEngine.checkBlock (catches NeoForge AuxiliaryLightManager etc.). */
    public static void onCheckBlock(LevelHeightAccessor accessor, BlockPos pos) {
        if (pos == null || APPLYING_FOREIGN.get() > 0) return;
        if (accessor instanceof ServerLevel server && server.getServer().isSameThread()) {
            ZoneWorld.opticsDirty(server, pos.getX(), pos.getY(), pos.getZ());
        }
    }

    // ---- Client Meshing (AO & Flat Lighting) — Independent of Block.shouldRenderFace ----

    /** LevelRenderer.getLightColor(BlockAndTintGetter, BlockState, BlockPos) hook. */
    public static int lightColor(BlockAndTintGetter getter, BlockState state, BlockPos pos) {
        var level = resolveLevel(getter);
        if (level == null || pos == null) return -1;
        var cell = foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
        if (cell == null) return -1;
        if (state.emissiveRendering(getter, pos) || cell.emissiveRendering()) return 15728880;
        int sky = getter.getBrightness(LightLayer.SKY, pos);
        int block = getter.getBrightness(LightLayer.BLOCK, pos);
        int emit = Math.max(state.getLightEmission(getter, pos), cell.emission());
        if (block < emit) block = emit;
        return sky << 20 | block << 4;
    }

    /** ModelBlockRenderer$Cache.getShadeBrightness hook. */
    public static float shadeBrightness(BlockState state, BlockGetter getter, BlockPos pos) {
        var level = resolveLevel(getter);
        if (level != null && pos != null) {
            var cell = foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
            if (cell != null) return cell.shadeBrightness();
        }
        return state.getShadeBrightness(getter, pos);
    }

    /** ModelBlockRenderer$AmbientOcclusionFace.calculate isViewBlocking hook. */
    public static boolean isViewBlocking(BlockState state, BlockGetter getter, BlockPos pos) {
        var level = resolveLevel(getter);
        if (level != null && pos != null) {
            var cell = foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
            if (cell != null) return cell.viewBlocking();
        }
        return state.isViewBlocking(getter, pos);
    }

    /** ModelBlockRenderer$AmbientOcclusionFace.calculate getLightBlock hook. */
    public static int lightBlock(BlockState state, BlockGetter getter, BlockPos pos) {
        var level = resolveLevel(getter);
        if (level != null && pos != null) {
            var cell = foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
            if (cell != null) return cell.opacity();
        }
        return state.getLightBlock(getter, pos);
    }

    /** ModelBlockRenderer$AmbientOcclusionFace.calculate isSolidRender hook (prevents non-full blackout). */
    public static boolean isSolidRender(BlockState state, BlockGetter getter, BlockPos pos) {
        var level = resolveLevel(getter);
        if (level != null && pos != null) {
            var cell = foreignCell(level, pos.getX(), pos.getY(), pos.getZ());
            if (cell != null) return cell.solidRender();
        }
        return state.isSolidRender(getter, pos);
    }

    // ---- Server & Client Reconciliation, Broadcast Coverage, and Save-Time Cache Safety ----

    private static Set<Long> foreignLitSet(ServerLevel level) {
        synchronized (FOREIGN_LIT) {
            return FOREIGN_LIT.computeIfAbsent(level, ignored -> ConcurrentHashMap.newKeySet());
        }
    }

    private static Set<Long> pendingBroadcastSet(ServerLevel level) {
        synchronized (PENDING_BROADCAST) {
            return PENDING_BROADCAST.computeIfAbsent(level, ignored -> ConcurrentHashMap.newKeySet());
        }
    }

    private static void markForeignLitArea(ServerLevel level, int cx, int cz) {
        var lit = foreignLitSet(level);
        var bcast = pendingBroadcastSet(level);
        for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
            long key = ChunkPos.asLong(cx + dx, cz + dz);
            lit.add(key);
            bcast.add(key);
        }
    }

    private static boolean isSameLightingChunk(BlockGetter active, LevelChunk chunk) {
        if (active == chunk) return true;
        return active instanceof ImposterProtoChunk imposter && imposter.getWrapped() == chunk;
    }

    static void applyOpticsChanged(ServerLevel world, Section section, BitSet diffCells,
                                   OpticalPage previous, OpticalPage current) {
        var snapshot = ZoneWorld.opticalSnapshot(world);
        if (snapshot != null && snapshot.bounds() != null) {
            var meshes = OpticalPage.meshUpdates(section, diffCells, previous, current, snapshot.bounds(), snapshot.special());
            if (meshes != null) {
                if (meshes.isEmpty()) return;
                var mc = Minecraft.getInstance();
                if (mc != null && mc.getSingleplayerServer() == world.getServer()) mc.execute(() -> {
                    if (mc.level == null || mc.level.dimension() != Level.OVERWORLD
                            || mc.getSingleplayerServer() != world.getServer()) return;
                    for (var key : meshes) mc.levelRenderer.setSectionDirty(key.x(), key.y(), key.z());
                });
                return;
            }
        }
        int sx = section.x(), sy = section.y(), sz = section.z();
        markForeignLitArea(world, sx, sz);
        var secPos = SectionPos.of(sx, sy, sz);
        boolean wasLight = previous != null && previous.hasLight();
        boolean isLight = current != null && current.hasLight();
        boolean removedSection = wasLight && !isLight;

        int[] lightPositions = collectLightPositions(section, diffCells, previous, current);
        int[] skyColumns = NativeLighting.CACHED_SKY ? collectSkyChanges(diffCells, previous, current) : null;

        var chunk = world.getChunkSource().getChunkNow(sx, sz);
        var lightEngine = world.getChunkSource().getLightEngine();
        if (chunk != null && lightEngine instanceof OpticalLightBridge bridge
                && sy >= world.getMinSection() && sy < world.getMaxSection()) {
            Runnable pre = () -> {
                if (!isSameLightingChunk(world.getChunkSource().getChunkForLighting(sx, sz), chunk)) return;
                if (isLight) bridge.nexus$rawSectionStatus(secPos, false);
                if (skyColumns != null) NativeLighting.updateSkySources(chunk, sy, skyColumns);
                if (lightPositions != null) {
                    var mutable = new BlockPos.MutableBlockPos();
                    APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() + 1);
                    try {
                        for (int i = 0; i < lightPositions.length; i += 3) {
                            bridge.nexus$rawCheckBlock(mutable.set(lightPositions[i], lightPositions[i + 1], lightPositions[i + 2]));
                        }
                    } finally {
                        APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() - 1);
                    }
                }
            };
            Runnable post = removedSection ? () -> {
                if (!isSameLightingChunk(world.getChunkSource().getChunkForLighting(sx, sz), chunk)) return;
                int idx = chunk.getSectionIndexFromSectionY(sy);
                if (idx >= 0 && idx < chunk.getSectionsCount() && chunk.getSection(idx).hasOnlyAir()) {
                    var snap = snapshotFor(world);
                    if (snap == null || !snap.sectionHasLight(sx, sy, sz, expectedSpace(world, snap, sx, sz))) {
                        bridge.nexus$rawSectionStatus(secPos, true);
                    }
                }
            } : null;
            bridge.nexus$queueOptics(sx, sz, pre, post);
        }

        scheduleClientOptics(world, sx, sy, sz, isLight, removedSection, skyColumns);
    }

    static void reconcileLoadedChunk(ServerLevel world, LevelChunk chunk) {
        var snap = snapshotFor(world);
        if (snap == null) return;
        var cpos = chunk.getPos();
        int cx = cpos.x, cz = cpos.z;
        UUID space = expectedSpace(world, snap, cx, cz);
        var col = snap.column(cx, cz, space);
        boolean hasLocalForeign = col != null && col.hasAnyLight();
        boolean hasNeighborForeign = false;
        if (!hasLocalForeign) {
            outer: for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                var n = snap.column(cx + dx, cz + dz, expectedSpace(world, snap, cx + dx, cz + dz));
                if (n != null && n.hasAnyLight()) { hasNeighborForeign = true; break outer; }
            }
        }
        if (!hasLocalForeign && !hasNeighborForeign) return;
        markForeignLitArea(world, cx, cz);
        var lightEngine = world.getChunkSource().getLightEngine();
        if (!(lightEngine instanceof OpticalLightBridge bridge)) return;
        int minSy = chunk.getMinSection(), maxSy = chunk.getMaxSection();
        bridge.nexus$queueOptics(cx, cz, () -> {
            if (!isSameLightingChunk(world.getChunkSource().getChunkForLighting(cx, cz), chunk)) return;
            if (hasLocalForeign) {
                for (int sy = minSy; sy < maxSy; sy++) {
                    if (col.hasLight(sy)) bridge.nexus$rawSectionStatus(SectionPos.of(cpos, sy), false);
                }
                NativeLighting.fillSources(chunk);
                var mutable = new BlockPos.MutableBlockPos();
                APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() + 1);
                try {
                    for (int sy = minSy; sy < maxSy; sy++) {
                        if (!col.hasLight(sy)) continue;
                        var page = col.page(sy);
                        if (page == null || page.isUnavailable()) continue;
                        int bx0 = cx << 4, by0 = sy << 4, bz0 = cz << 4;
                        for (int i = 0; i < 4096; i++) {
                            if (page.get(i).hasLight()) {
                                bridge.nexus$rawCheckBlock(mutable.set(bx0 + (i & 15), by0 + (i >>> 8), bz0 + ((i >>> 4) & 15)));
                            }
                        }
                    }
                } finally {
                    APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() - 1);
                }
            }
            // Re-check border emitters in already-loaded neighbor chunks so their glow crosses into this chunk.
            var mutable = new BlockPos.MutableBlockPos();
            APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() + 1);
            try {
                for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    int nx = cx + dx, nz = cz + dz;
                    var nCol = snap.column(nx, nz, expectedSpace(world, snap, nx, nz));
                    if (nCol == null || !nCol.hasAnyEmitters()) continue;
                    for (int sy = minSy; sy < maxSy; sy++) {
                        if (!nCol.hasEmitters(sy)) continue;
                        var page = nCol.page(sy);
                        if (page == null || page.isUnavailable()) continue;
                        int bx0 = nx << 4, by0 = sy << 4, bz0 = nz << 4;
                        for (int i = 0; i < 4096; i++) {
                            if (page.get(i).emission() > 0) {
                                bridge.nexus$rawCheckBlock(mutable.set(bx0 + (i & 15), by0 + (i >>> 8), bz0 + ((i >>> 4) & 15)));
                            }
                        }
                    }
                }
            } finally {
                APPLYING_FOREIGN.set(APPLYING_FOREIGN.get() - 1);
            }
        }, null);
    }

    private static int[] collectLightPositions(Section section, BitSet diffCells,
                                               OpticalPage previous, OpticalPage current) {
        if (diffCells.isEmpty()) return null;
        OpticalPage a = previous == null ? OpticalPage.EMPTY : previous;
        OpticalPage b = current == null ? OpticalPage.EMPTY : current;
        int[] buf = new int[Math.min(diffCells.cardinality(), 64) * 3];
        int count = 0;
        int bx0 = section.x() << 4, by0 = section.y() << 4, bz0 = section.z() << 4;
        for (int i = diffCells.nextSetBit(0); i >= 0; i = diffCells.nextSetBit(i + 1)) {
            if (!a.get(i).lightDiffers(b.get(i))) continue;
            if (count + 3 > buf.length) buf = java.util.Arrays.copyOf(buf, buf.length * 2);
            buf[count++] = bx0 + (i & 15);
            buf[count++] = by0 + (i >>> 8);
            buf[count++] = bz0 + ((i >>> 4) & 15);
        }
        return count == 0 ? null : (count == buf.length ? buf : java.util.Arrays.copyOf(buf, count));
    }

    /** Encodes per-column changed Y bitmask: low 16 bits = Y bitmask, bits 16..23 = (lz<<4)|lx. */
    private static int[] collectSkyChanges(BitSet diffCells, OpticalPage previous, OpticalPage current) {
        if (diffCells.isEmpty()) return null;
        OpticalPage a = previous == null ? OpticalPage.EMPTY : previous;
        OpticalPage b = current == null ? OpticalPage.EMPTY : current;
        int[] masks = null;
        int columns = 0;
        for (int i = diffCells.nextSetBit(0); i >= 0; i = diffCells.nextSetBit(i + 1)) {
            if (!a.get(i).skyDiffers(b.get(i))) continue;
            if (masks == null) masks = new int[256];
            int col = ((i >>> 4) & 15) << 4 | (i & 15);
            int ly = i >>> 8;
            if (masks[col] == 0) columns++;
            masks[col] |= 1 << ly;
        }
        if (columns == 0) return null;
        int[] packed = new int[columns];
        int n = 0;
        for (int col = 0; col < 256; col++) {
            if (masks[col] != 0) packed[n++] = (col << 16) | masks[col];
        }
        return packed;
    }

    private static void scheduleClientOptics(ServerLevel serverWorld, int sx, int sy, int sz,
                                             boolean isLight, boolean removedSection, int[] skyColumns) {
        try {
            var mc = Minecraft.getInstance();
            if (mc == null || mc.getSingleplayerServer() != serverWorld.getServer()) return;
            mc.execute(() -> {
                ClientLevel clientLevel = mc.level;
                if (clientLevel == null || clientLevel.dimension() != Level.OVERWORLD
                        || mc.getSingleplayerServer() != serverWorld.getServer()) return;
                var secPos = SectionPos.of(sx, sy, sz);
                clientLevel.queueLightUpdate(() -> {
                    if (mc.level != clientLevel) return;
                    var chunk = clientLevel.getChunkSource().getChunkNow(sx, sz);
                    if (chunk == null) return;
                    var light = clientLevel.getLightEngine();
                    if (isLight) {
                        light.updateSectionStatus(secPos, false);
                    }
                    if (skyColumns != null) NativeLighting.updateSkySources(chunk, sy, skyColumns);
                    if (removedSection) {
                        int idx = chunk.getSectionIndexFromSectionY(sy);
                        if (idx >= 0 && idx < chunk.getSectionsCount() && chunk.getSection(idx).hasOnlyAir()) {
                            var snap = snapshotFor(clientLevel);
                            if (snap == null || !snap.sectionHasLight(sx, sy, sz, expectedSpace(clientLevel, snap, sx, sz))) {
                                light.updateSectionStatus(secPos, true);
                            }
                        }
                    }
                });
                // Dirty full 3x3x3 neighborhood including diagonals for AO & non-full block remeshing.
                clientLevel.setSectionDirtyWithNeighbors(sx, sy, sz);
                ZoneSectionVisibility.lightChanged();
            });
        } catch (RuntimeException | LinkageError headless) {
            // Headless off-screen audits have no Minecraft client.
        }
    }

    /** True if ChunkHolder.broadcastChanges must send light updates to all tracking players (not border-only). */
    public static boolean needsFullLightBroadcast(ServerLevel level, LevelChunk chunk) {
        var pos = chunk.getPos();
        long key = pos.toLong();
        var pending = PENDING_BROADCAST.get(level);
        boolean hadPending = pending != null && pending.remove(key);
        var box = BlockBoxWorldStore.session(level);
        if (box == null || box.archived()) return hadPending;
        if (hadPending) return true;
        var bounds = box.manifest().bounds();
        return bounds.hasForeignLightColumn(box.special(), pos.x, pos.z)
            || box.materialColumn(pos.x, pos.z) != null;
    }

    /**
     * Invalidate serialized light cache on normal native save whenever this chunk's light
     * depended on foreign optics, preventing stale ghost light on reload or standalone open.
     */
    public static void sanitizeSavedLight(CompoundTag tag, ServerLevel level, ChunkAccess chunk) {
        if (tag == null || level == null || chunk == null || level.dimension() != Level.OVERWORLD) return;
        var pos = chunk.getPos();
        long key = pos.toLong();
        var lit = FOREIGN_LIT.get(level);
        boolean dirty = lit != null && lit.contains(key);
        if (!dirty) {
            var box = BlockBoxWorldStore.session(level);
            if (box != null && !box.archived()) {
                var bounds = box.manifest().bounds();
                dirty = bounds.hasForeignLightColumn(box.special(), pos.x, pos.z)
                    || box.materialColumn(pos.x, pos.z) != null;
            }
        }
        if (!dirty) return;
        tag.remove("isLightOn");
        var sections = tag.getList("sections", Tag.TAG_COMPOUND);
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag sec = sections.getCompound(i);
            sec.remove("BlockLight");
            sec.remove("SkyLight");
        }
    }

    static void clearLevel(ServerLevel level) {
        FOREIGN_LIT.remove(level);
        PENDING_BROADCAST.remove(level);
    }

    static int unrepresentableShapes() { return UNREPRESENTABLE_SHAPES.get(); }
}
