package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderFrame;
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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicLong;

/** Keeps resident boundary sections reachable while vanilla rebuilds its cave-visibility graph. */
final class ZoneSectionVisibility extends SectionAccess {
    private static final IdentityHashMap<Object, Boolean> added = new IdentityHashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, BlockPos> required = new IdentityHashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, Boolean> needed = new IdentityHashMap<>();
    private static List<Object> augmented;
    private static LevelRenderer checkedRenderer;
    private static ClientLevel checkedLevel;
    private static boolean gridComplete, queryRenderer;
    private static int rendererFirstY;
    private static ViewArea meshArea;
    private static MethodHandle sectionAt;
    private static final LevelChunk[] neighborhood = new LevelChunk[9];
    private static final HashMap<ChunkKey, MeshInputs> meshInputs = new HashMap<>();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, MeshJob> warming = new IdentityHashMap<>();
    private static final HashMap<ChunkKey, BitSet> projected = new HashMap<>();
    private static final ArrayList<BitSet> masks = new ArrayList<>();
    private static final ArrayList<ChunkKey> candidates = new ArrayList<>();
    private static final BitSet warmSections = new BitSet();
    private static final ArrayList<ChunkKey> near = new ArrayList<>(4);
    private static final double[] distances = new double[4];
    private static ZoneBounds nearBounds;
    private static boolean nearSpecial;
    private static ZoneCameraMath.CameraFramePacket projectedCamera;
    private static int projectedDistance, projectedMinY, projectedMaxY;
    private static boolean projectedExterior;
    private static final AtomicLong lights = new AtomicLong();
    private static final LandingRetry landing = new LandingRetry();
    private static final IdentityHashMap<ChunkRenderDispatcher.RenderChunk, MissingMesh> missingMeshes = new IdentityHashMap<>();
    private static int warmX = Integer.MIN_VALUE, warmZ;
    private static java.util.Iterator<BlockPos.MutableBlockPos> exteriorColumns;
    private static int exteriorRadius;

    private record MeshInputs(LevelChunk[] columns, BitSet prepared, boolean replacedCenter, BlockPos[] origins) {
        BlockPos origin(int index, BlockPos at) {
            var saved = origins[index];
            if (saved == null || !saved.equals(at)) origins[index] = saved = at.immutable();
            return saved;
        }
    }
    private record MeshJob(BlockPos origin, ChunkRenderDispatcher.CompiledChunk older) {}
    private record MissingMesh(BlockPos origin, long retryAt) {}

    record WarmMeshes(boolean anyReady, boolean projectedReady) {}

    public static void lightChanged() { lights.incrementAndGet(); }

    // Some renderers keep a one-column ViewArea for ABI compatibility but own the
    // real meshes and uploads elsewhere. Never move, dirty, or submit to that stub.
    static boolean usableGrid(ViewArea area, int verticalSections) {
        return area != null && verticalSections > 0 && entries(area) > verticalSections;
    }

    // Keep the loader's mapped lookup and the same failure path, without a
    // reflective varargs array for each section. Grid slots can move at any time.
    private static ChunkRenderDispatcher.RenderChunk meshAt(ViewArea area, BlockPos at) throws ReflectiveOperationException {
        if (sectionAt == null) sectionAt = MethodHandles.lookup().unreflect(Native.AT);
        try { return (ChunkRenderDispatcher.RenderChunk) sectionAt.invokeExact(area, at); }
        catch (Throwable failure) { throw new InvocationTargetException(failure); }
    }

    /** Revisit existing native meshes when their block origins first become relevant. */
    static void refreshModelSection(int x, int y, int z) {
        var client = Minecraft.getInstance();
        if (client.level == null || client.levelRenderer == null || Grid.AREA == null || Native.AT == null) return;
        try {
            var area = (ViewArea) Grid.AREA.get(client.levelRenderer);
            if (!usableGrid(area,client.level.getSectionsCount())) return;
            var pos = new BlockPos(x << 4,y << 4,z << 4);
            var mesh = meshAt(area,pos);
            if (mesh != null && pos.equals(mesh.getOrigin()) && !mesh.isDirty())
                client.levelRenderer.setSectionDirty(x,y,z);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            // A replacement backend without the native grid keeps its own rebuild scheduling.
        }
    }

    // Stable insertion into the closest four retains the original tie order.
    private static void consider(int x, int z, ChunkKey existing) {
        double distance = Math.hypot(x - warmX, z - warmZ);
        int i = near.size();
        while (i > 0 && distance < distances[i-1]) i--;
        if (i == distances.length) return;
        if (near.size() == distances.length) near.remove(distances.length - 1);
        System.arraycopy(distances, i, distances, i+1, near.size()-i);
        distances[i] = distance;
        near.add(i, existing != null ? existing : new ChunkKey(x,z));
    }

    private static void closest(ZoneBounds bounds, boolean special) {
        if (nearBounds == bounds && nearSpecial == special) return;
        nearBounds = null;
        near.clear();
        if (special) {
            for (var key : bounds.columns()) consider(key.x,key.z,key);
            bounds.generated().forEach(warmX-2,warmZ-2,warmX+3,warmZ+3,(x,z)->consider(x,z,null));
        } else {
            for (int x = warmX-2; x <= warmX+2; x++) for (int z = warmZ-2; z <= warmZ+2; z++) {
                if (bounds.isBlockBox() ? !bounds.solidColumnAt(x,z) : !bounds.ownsColumn(x,z))
                    consider(x,z,null);
            }
        }
        nearBounds = bounds;
        nearSpecial = special;
    }

    static WarmMeshes prewarm(LevelRenderer renderer, ZoneCameraMath.CameraFramePacket camera, ZonePrewarm.Step step, boolean special) {
        if (Grid.AREA == null || Native.UPLOAD == null || Native.AT == null) return null;
        try {
            var client = Minecraft.getInstance();
            var area = (ViewArea) Grid.AREA.get(renderer);
            if (client.level == null || !usableGrid(area, client.level.getSectionsCount())) return null;
            var dispatcher = dispatcher(renderer);
            if (dispatcher == null) return null;
            @SuppressWarnings("unchecked")
            var uploads = (Queue<Runnable>) Native.UPLOAD.get(dispatcher);
            if (uploads != null) step.upload(uploads);
            if (area != meshArea) {
                clearVisibleEntries();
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
                nearBounds = null;
                exteriorColumns = null;
            }
            dispatcher.setCamera(new net.minecraft.world.phys.Vec3(eye.x, eye.y, eye.z));
            int distance = client.options.getEffectiveRenderDistance();
            boolean exterior = !special && camera.zoneBounds.isBlockBox();
            boolean scoped = special || exterior;
            if (scoped) project(camera, distance, exterior, client.level);
            int firstY = exterior ? client.level.getMinBuildHeight() : firstSectionY(camera.zoneBounds);
            int sectionCount = exterior ? client.level.getSectionsCount() : (afterLastSectionY(camera.zoneBounds) - firstY) / 16;
            int section = Math.max(0, Math.min(sectionCount - 1,
                Math.floorDiv((int) Math.floor(eye.y) - firstY, 16)));
            // Warm the closest owned sections, including the view back across the boundary.
            closest(camera.zoneBounds, special);
            candidates.clear();
            if (scoped) for (var key : projected.keySet()) candidates.add(key);
            for (var key : near) if (!scoped || !projected.containsKey(key)) candidates.add(key);
            if (!special) meshInputs.keySet().removeIf(key -> !(scoped && projected.containsKey(key)) && !near.contains(key));
            var regions = new RenderRegionCache();
            long lightVersion = lights.get();
            boolean complete = true;
            boolean anyReady = false;
            var at = new BlockPos.MutableBlockPos();
            for (var key : candidates) {
                var checked = scoped ? projected.get(key) : null;
                var inputs = resolveInputs(client.level, key);
                if (inputs == null) { complete &= scoped && checked == null; continue; }
                var sections = checked;
                if (near.contains(key)) {
                    warmSections.clear();
                    if (checked != null) warmSections.or(checked);
                    warmSections.set(Math.max(0, section - 1), Math.min(section + 2, sectionCount));
                    sections = warmSections;
                }
                for (int bit = sections.nextSetBit(0); bit >= 0; bit = sections.nextSetBit(bit + 1)) {
                    int y = firstY + bit * 16;
                    at.set(key.x * 16, y, key.z * 16);
                    if (client.level.isOutsideBuildHeight(y) || exterior && !ZoneRenderCapture.draws(camera.zoneBounds, false, at)) continue;
                    var mesh = meshAt(area, at);
                    var column = inputs.columns[4];
                    int index = column.getSectionIndex(y);
                    boolean empty = column.getSection(index).hasOnlyAir();
                    if (mesh != null && at.equals(mesh.getOrigin())) {
                        if (!empty || !mesh.compiled.get().hasNoRenderableLayers()) {
                            prepareMesh(mesh, at, !inputs.prepared.get(index), !empty, !inputs.replacedCenter);
                            if (mesh.isDirty() && dispatcher.getToBatchCount() < 8) {
                                var older = mesh.compiled.get();
                                if (step.submit(() -> ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, regions)))
                                    warming.put(mesh, new MeshJob(inputs.origin(index, at), older));
                            }
                        }
                        inputs.prepared.set(index, !empty);
                        var pending = warming.get(mesh);
                        boolean uploaded = pending == null || !at.equals(pending.origin) || pending.older != mesh.compiled.get();
                        if (uploaded) warming.remove(mesh);
                        if (empty && mesh.compiled.get().hasNoRenderableLayers() || uploaded && meshReady(mesh, at) && !mesh.isDirty()) {
                            anyReady = true;
                            continue;
                        }
                    }
                    complete &= scoped && (checked == null || !checked.get(bit));
                }
            }
            // Only after the visible boundary has had its turn, spend spare jobs on distant terrain.
            if (exterior) prewarmExterior(client.level, area, dispatcher, camera, step, distance);
            if (lights.get() != lightVersion || client.level.getLightEngine().hasLightWork()) return null;
            return new WarmMeshes(anyReady, complete);
        } catch (ReflectiveOperationException | LinkageError failure) {
            com.nobodiiiii.nexus.bridge.NativeField.warn("section visibility prewarm", failure);
            return null;
        }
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
                var mesh = meshAt(area, at);
                if (mesh == null || !at.equals(mesh.getOrigin()) || !mesh.isDirty()
                    || mesh.compiled.get() != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED
                    || !ZoneTerrainDraw.lightReady(level, column, at) || meshColumns(level, x, z) == null) continue;
                step.submit(() -> ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, regions));
                if (!step.canSubmit() || dispatcher.getToBatchCount() >= 8) return;
            }
        }
    }

    private static void resetInspection() {
        checkedRenderer = null;
        checkedLevel = null;
        required.clear();
        needed.clear();
        if (augmented != null && !added.isEmpty()) augmented.removeIf(added::containsKey);
        added.clear();
        augmented = null;
    }

    static void retain(LevelRenderer renderer, ZoneCameraMath.CameraFramePacket sample, boolean projectAll, boolean exterior) {
        resetInspection();
        var client = Minecraft.getInstance();
        if (client.level == null || sample == null) return;
        try {
            var area = Grid.AREA == null ? null : (ViewArea) Grid.AREA.get(renderer);
            if (area != meshArea) {
                clearVisibleEntries();
                meshInputs.clear();
                warming.clear();
                meshArea = area;
                warmX = Integer.MIN_VALUE;
                exteriorColumns = null;
            }
            @SuppressWarnings("unchecked")
            var visible = usableGrid(area, client.level.getSectionsCount()) && Native.VISIBLE != null
                && Native.AT != null && hasVisibleAccess() ? (List<Object>) Native.VISIBLE.get(renderer) : null;
            queryRenderer = visible == null;
            if (queryRenderer) {
                // A replacement renderer may own all uploads. Query its public
                // compilation contract at draw time, never its placeholder grid.
                project(sample, client.options.getEffectiveRenderDistance(), exterior, client.level);
                rendererFirstY = exterior ? client.level.getMinBuildHeight() : firstSectionY(sample.zoneBounds);
                checkedLevel = client.level;
                checkedRenderer = renderer;
                return;
            }
            var position = new BlockPos.MutableBlockPos();
            int distance = client.options.getEffectiveRenderDistance();
            // The foreground box already retains every resident section. Only cold meshes
            // need a visibility test for diagnostics, even when every view is different.
            if (projectAll || exterior) project(sample, distance, exterior, client.level);
            else meshInputs.keySet().retainAll(boundaryColumns(sample,distance,false));
            int cameraX = ZoneBounds.chunk(sample.position.x), cameraZ = ZoneBounds.chunk(sample.position.z);
            boolean complete = true;
            int firstY = exterior ? client.level.getMinBuildHeight() : firstSectionY(sample.zoneBounds);
            int endY = exterior ? client.level.getMaxBuildHeight() : afterLastSectionY(sample.zoneBounds);
            int firstBit = Math.max(0, (client.level.getMinBuildHeight() - firstY + 15) >> 4);
            int limit = (Math.min(endY, client.level.getMaxBuildHeight()) - firstY + 15) >> 4;
            for (ChunkKey column : exterior ? projected.keySet() : boundaryColumns(sample,distance,false)) {
                if (!exterior && !withinDistance(column, cameraX, cameraZ, distance)) {
                    meshInputs.remove(column);
                    continue;
                }
                var checked = projectAll || exterior ? projected.get(column) : null;
                var inputs = resolveInputs(client.level, column);
                // The centre may already be drawable even if a neighbour is missing.
                var center = neighborhood[4];
                if (inputs == null && complete)
                    complete = projectAll || exterior ? checked == null : !ZoneCameraMath.visibleColumn(sample, column);
                if (center == null) continue;
                // Residency must include the entire loaded column. The projected subset only checks upload readiness.
                for (int section = exterior ? checked.nextSetBit(firstBit) : firstBit; section >= 0 && section < limit;
                        section = exterior ? checked.nextSetBit(section + 1) : section + 1) {
                    int y = firstY + section * 16;
                    boolean check = exterior || checked != null && checked.get(section);
                    position.set(column.x * 16, y, column.z * 16);
                    var chunk = meshAt(area, position);
                    if (chunk == null || !position.equals(chunk.getOrigin())) {
                        if (complete) complete = projectAll || exterior ? !check : !ZoneCameraMath.visibleSection(sample, column, y);
                        continue;
                    }
                    // Only track stable inputs when the entire neighbourhood is present.
                    int index = center.getSectionIndex(y);
                    boolean hasBlocks = !center.getSection(index).hasOnlyAir();
                    if (hasBlocks || !chunk.compiled.get().hasNoRenderableLayers())
                        prepareMesh(chunk, position, inputs != null && !inputs.prepared.get(index),
                            hasBlocks, inputs == null || !inputs.replacedCenter);
                    // Migration can populate an air section in the very same LevelChunk.
                    if (inputs != null) inputs.prepared.set(index, hasBlocks);
                    if ((!projectAll || exterior) && !hasBlocks && chunk.compiled.get().hasNoRenderableLayers()) continue;
                    if (hasBlocks) {
                        if (!projectAll && !exterior && !meshReady(chunk, position))
                            check = ZoneCameraMath.visibleSection(sample, column, y);
                        if (check) required.put(chunk, inputs == null ? position.immutable() : inputs.origin(index, position));
                    }
                    needed.put(chunk, Boolean.TRUE);
                }
            }
            recoverVisible(renderer);
            if (!needed.isEmpty()) {
                for (Object info : visible) needed.remove(visibleMesh(info));
                augmented = visible;
                for (var chunk : needed.keySet()) {
                    var info = visibleEntry(chunk);
                    visible.add(info);
                    added.put(info, Boolean.TRUE);
                }
                if (!added.isEmpty()) {
                    var eye = sample.position;
                    visible.sort(java.util.Comparator.comparingDouble(info -> origin(info).distToCenterSqr(eye.x, eye.y, eye.z)));
                }
            }
            gridComplete = complete;
            checkedLevel = client.level;
            checkedRenderer = renderer;
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IllegalStateException("Cannot inspect native section visibility", failure);
        } finally {
            // A partially enumerated list must never certify this frame.
            if (checkedRenderer == null) resetInspection();
        }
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
        // First inspection (including a newly projected cell) can find a live
        // vanilla VBO. Only a known change of centre invalidates that provenance.
        var ready = new MeshInputs(inputs.clone(), new BitSet(), previous != null && previous.columns[4] != inputs[4],
            new BlockPos[level.getSectionsCount()]);
        meshInputs.put(column, ready);
        return ready;
    }

    private static ZoneBounds frontier;
    private static int frontierX,frontierZ,frontierDistance;
    private static java.util.Set<ChunkKey> inner,outer;

    // Keep only the additional boundary meshes. Native occlusion still owns the interior
    // of a large explored area. Never force every section of the generated world visible.
    private static java.util.Collection<ChunkKey> boundaryColumns(ZoneCameraMath.CameraFramePacket camera,int distance,boolean exterior) {
        var shape=camera.zoneBounds;
        if (shape.generated().isEmpty()) {
            frontier=null;
            return exterior ? shape.spatial().projectionColumns() : shape.columns();
        }
        int x=ZoneBounds.chunk(camera.position.x),z=ZoneBounds.chunk(camera.position.z);
        if (frontier!=shape || frontierX!=x || frontierZ!=z || frontierDistance!=distance) {
            inner=new java.util.LinkedHashSet<>(shape.columns());
            outer=new java.util.LinkedHashSet<>(shape.spatial().projectionColumns());
            shape.generated().forEach(x-distance-1,z-distance-1,x+distance+2,z+distance+2,(cx,cz)->{
                boolean edge=!shape.solidColumnAt(cx,cz);
                for (int i=0;i<4;i++) {
                    int nx=cx+(i==0?-1:i==1?1:0),nz=cz+(i==2?-1:i==3?1:0);
                    if (nx < -ChunkKey.LIMIT || nx>=ChunkKey.LIMIT || nz < -ChunkKey.LIMIT || nz>=ChunkKey.LIMIT
                            || shape.solidColumnAt(nx,nz)) continue;
                    edge=true;
                    outer.add(new ChunkKey(nx,nz));
                }
                if (edge) inner.add(new ChunkKey(cx,cz));
            });
            frontier=shape;
            frontierX=x;
            frontierZ=z;
            frontierDistance=distance;
        }
        return exterior ? outer : inner;
    }

    private static void project(ZoneCameraMath.CameraFramePacket sample, int distance, boolean exterior, ClientLevel level) {
        int minY = level.getMinBuildHeight(), maxY = level.getMaxBuildHeight();
        boolean sameGrid = projectedCamera != null && projectedDistance == distance && projectedExterior == exterior
            && projectedMinY == minY && projectedMaxY == maxY && projectedCamera.zoneBounds == sample.zoneBounds;
        if (sameGrid && projectedCamera == sample) return;
        var columns = boundaryColumns(sample,distance,exterior);
        meshInputs.keySet().retainAll(columns);
        int cameraX = ZoneBounds.chunk(sample.position.x), cameraZ = ZoneBounds.chunk(sample.position.z);
        // Only the geometric mask survives a stationary camera. Residency,
        // compilation and upload state are still sampled on every inspection.
        if (sameGrid && projectedCamera.width == sample.width && projectedCamera.height == sample.height
                && ZonePeerWarp.sameView(projectedCamera, sample)) {
            meshInputs.keySet().removeIf(column -> !withinDistance(column, cameraX, cameraZ, distance));
            projectedCamera = sample;
            return;
        }
        projectedCamera = null;
        projected.clear();
        int firstY = exterior ? minY : firstSectionY(sample.zoneBounds);
        int endY = exterior ? maxY : afterLastSectionY(sample.zoneBounds);
        int startY = firstY + Math.max(0, (minY - firstY + 15) >> 4) * 16;
        int limitY = Math.min(endY, maxY);
        var spatial = exterior ? sample.zoneBounds.spatial() : null;
        for (ChunkKey column : columns) {
            if (!withinDistance(column, cameraX, cameraZ, distance)) {
                meshInputs.remove(column);
                continue;
            }
            if (exterior ? !ZoneCameraMath.columnVisible(sample, column, firstY, endY)
                    : !ZoneCameraMath.visibleColumn(sample, column)) continue;
            int slot = projected.size();
            boolean generatedEdge=exterior && sample.zoneBounds.generated().intersects(
                column.x-1,column.z-1,column.x+2,column.z+2);
            if (slot == masks.size()) masks.add(new BitSet());
            var sections = masks.get(slot);
            sections.clear();
            for (int y = startY; y < limitY; y += 16) {
                if (exterior) {
                    // The exterior is unbounded. Retain only the visible sections touching
                    // the shared boundary, leaving the rest to native occlusion culling.
                    var slice = spatial.slice(column.x, y >> 4, column.z);
                    if (!generatedEdge && (slice == null || slice.count(false) == 0)
                            || !ZoneCameraMath.columnVisible(sample, column, y, y+16)) continue;
                } else if (!ZoneCameraMath.visibleSection(sample, column, y)) continue;
                sections.set((y - firstY) / 16);
            }
            if (!sections.isEmpty()) projected.put(column, sections);
        }
        projectedCamera = sample;
        projectedMinY = minY;
        projectedMaxY = maxY;
        projectedExterior = exterior;
        projectedDistance = distance;
    }

    static int firstSectionY(ZoneBounds bounds) {
        return bounds.isBlockBox() ? Math.floorDiv(bounds.minY, 16) * 16 : bounds.minY;
    }

    static int afterLastSectionY(ZoneBounds bounds) {
        return bounds.isBlockBox() ? (Math.floorDiv(bounds.maxY - 1, 16) + 1) * 16 : bounds.maxY;
    }

    static void prepareMesh(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin, boolean newInputs, boolean hasBlocks) {
        prepareMesh(mesh,origin,newInputs,hasBlocks,true);
    }

    static void prepareMesh(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin, boolean newInputs,
                            boolean hasBlocks, boolean keepDrawable) {
        // Vanilla clears dirty when it schedules the job. Retire results from absent inputs,
        // and keep already renderable meshes visible until ordinary updates are uploaded.
        var compiled = mesh.compiled.get();
        if (newInputs && keepDrawable && hasBlocks && origin.equals(mesh.getOrigin())
                && compiled != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED && !compiled.hasNoRenderableLayers()) {
            // setOrigin drops the entire compiled section, including distant
            // cells. Submit a normal native rebuild and keep its predecessor.
            if (!mesh.isDirty()) mesh.setDirty(false);
            return;
        }
        if (newInputs || hasBlocks && (compiledAsAir(compiled) ||
                mesh.isDirty() && compiled != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED && compiled.hasNoRenderableLayers()))
            mesh.setOrigin(origin.getX(), origin.getY(), origin.getZ());
    }

    static boolean meshReady(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin) {
        var compiled = mesh.compiled.get();
        return origin.equals(mesh.getOrigin()) && compiled != ChunkRenderDispatcher.CompiledChunk.UNCOMPILED && !compiledAsAir(compiled)
            && (!mesh.isDirty() || !compiled.hasNoRenderableLayers());
    }

    // Vanilla clears dirty when a build is queued. If a cancelled prewarm leaves
    // UNCOMPILED behind, retaining the section in the draw list alone cannot
    // recover it. Give native scheduling a chance before resubmitting one visible
    // section per frame. A legitimately occluded mesh counts as complete.
    private static void recoverVisible(LevelRenderer renderer) {
        missingMeshes.keySet().retainAll(required.keySet());
        if (required.isEmpty()) return;
        long now = System.nanoTime();
        for (var mesh : required.keySet()) {
            var origin = required.get(mesh);
            if (!retryVisible(mesh, origin, now) || !mesh.hasAllNeighbors()) continue;
            var dispatcher = dispatcher(renderer);
            if (dispatcher == null || dispatcher.getToBatchCount() >= 8) return;
            ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, new RenderRegionCache());
            Nexus.bridge().diagnostics.put("zoneVisibleMeshRecovery", origin.toShortString());
            return;
        }
    }

    static boolean retryVisible(ChunkRenderDispatcher.RenderChunk mesh, BlockPos origin, long now) {
        if (!origin.equals(mesh.getOrigin()) || meshReady(mesh, origin)) {
            missingMeshes.remove(mesh);
            return false;
        }
        var missing = missingMeshes.get(mesh);
        if (missing == null || !origin.equals(missing.origin)) {
            missingMeshes.put(mesh, new MissingMesh(origin.immutable(), now + 250_000_000L));
            return false;
        }
        if (now - missing.retryAt < 0) return false;
        missingMeshes.put(mesh, new MissingMesh(missing.origin, now + 1_000_000_000L));
        return true;
    }

    static boolean ready() {
        var client = Minecraft.getInstance();
        if (checkedRenderer == null || checkedRenderer != client.levelRenderer || checkedLevel != client.level)
            throw new IllegalStateException("No section inspection for the current renderer and level");
        Nexus.bridge().diagnostics.put("zoneMeshSource", queryRenderer ? "renderer" : "native_grid");
        if (queryRenderer) {
            var pos = new BlockPos.MutableBlockPos();
            for (var entry : projected.entrySet()) {
                var key = entry.getKey();
                var chunk = checkedLevel.getChunkSource().getChunk(key.x, key.z, ChunkStatus.FULL, false);
                if (chunk == null) return false;
                var sections = entry.getValue();
                for (int bit = sections.nextSetBit(0); bit >= 0; bit = sections.nextSetBit(bit + 1)) {
                    int y = rendererFirstY + bit * 16;
                    if (chunk.getSection(chunk.getSectionIndex(y)).hasOnlyAir()) continue;
                    if (!ModernPlatform.compiled(checkedRenderer, pos.set(key.x << 4, y, key.z << 4))) return false;
                }
            }
            return true;
        }
        if (!gridComplete) return false;
        for (var mesh : required.keySet()) if (!meshReady(mesh, required.get(mesh))) return false;
        return true;
    }

    // At takeover only the player's section and the floor immediately beneath it matter.
    // Air may never compile, and an unrelated cold section must not hold up movement.
    static boolean landingReady(Minecraft client, RenderFrame frame) {
        if (client.player == null || client.level == null) return false;
        var feet = client.player.blockPosition();
        boolean ready = landingSection(client, frame, feet);
        // A missing floor mesh can be prepared while the feet mesh is uploading.
        if ((feet.getY() & 15) == 0) ready &= landingSection(client, frame, feet.below());
        return ready;
    }

    // Give vanilla one short opportunity to finish its queued upload. Re-submitting every
    // frame would cancel that upload indefinitely. Feet and floor can be separate sections.
    static final class LandingRetry {
        private long epoch = -1;
        private final HashMap<BlockPos, Long> due = new HashMap<>();
        private final java.util.HashSet<BlockPos> scheduled = new java.util.HashSet<>();

        boolean request(long current, BlockPos origin, long now) {
            if (current != epoch) {
                due.clear();
                scheduled.clear();
                epoch = current;
            }
            var next = due.putIfAbsent(origin, now + 75_000_000L);
            if (next == null || now - next < 0) return false;
            due.put(origin, now + 400_000_000L);
            return true;
        }
    }

    private static boolean landingSection(Minecraft client, RenderFrame frame, BlockPos at) {
        if (frame.special != frame.bounds.contains(at.getX(), at.getY(), at.getZ()) || client.level.isOutsideBuildHeight(at)) return true;
        int cx = at.getX() >> 4, cz = at.getZ() >> 4;
        var chunk = client.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk != null && (chunk.getSection(chunk.getSectionIndex(at.getY())).hasOnlyAir()
                || ModernPlatform.compiled(client.levelRenderer, at))) return true;
        var origin = new BlockPos(cx << 4, at.getY() & ~15, cz << 4);
        if (!landing.request(frame.playerEpoch, origin, System.nanoTime())) return false;
        String action;
        if (chunk == null) {
            ZoneObserverSession.resendLanding(client.getSingleplayerServer(), frame.playerEpoch, cx, cz);
            action = "request_column";
        } else {
            // A once-empty section populated during migration can remain UNCOMPILED
            // outside vanilla's dirty/light pass. Rebuild only the exact native grid slot.
            action = "waiting_for_grid";
            try {
                var renderer = client.levelRenderer;
                var area = Grid.AREA == null ? null : (ViewArea) Grid.AREA.get(renderer);
                if (Native.AT != null && usableGrid(area, client.level.getSectionsCount())) {
                    var mesh = meshAt(area, origin);
                    var dispatcher = dispatcher(renderer);
                    if (mesh != null && origin.equals(mesh.getOrigin()) && dispatcher != null) {
                        if (mesh.hasAllNeighbors() && ZoneTerrainDraw.lightReady(client.level, chunk, origin)
                                && landing.scheduled.add(origin)) {
                            ZoneTerrainDraw.submitPrewarm(dispatcher, mesh, new RenderRegionCache());
                            action = "queue_section";
                        } else {
                            // Keep the native recovery path if the scheduled upload was cancelled.
                            rebuildLanding(dispatcher, mesh);
                            action = "rebuild_section";
                        }
                    }
                }
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                action = unavailable.toString();
            }
        }
        Nexus.bridge().diagnostics.put("zoneLandingRecovery", frame.playerEpoch + " " + origin + " " + action);
        // This frame was already rendered. Only a subsequent frame may certify the upload.
        return false;
    }

    // Render-thread scratch. Always publish the centre in slot 4, including
    // incomplete neighbourhoods. Only resolveInputs takes a persistent copy.
    private static LevelChunk[] meshColumns(ClientLevel level, int x, int z) {
        var cache = level.getChunkSource();
        neighborhood[4] = cache.getChunk(x, z, ChunkStatus.FULL, false);
        if (neighborhood[4] == null) return null;
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            if (dx == 0 && dz == 0) continue;
            var chunk = cache.getChunk(x + dx, z + dz, ChunkStatus.FULL, false);
            if (chunk == null) return null;
            neighborhood[4 + 3*dz + dx] = chunk;
        }
        return neighborhood;
    }

    static void clear() {
        landing.due.clear();
        landing.scheduled.clear();
        clearVisibleEntries();
        clearDraw();
        meshArea = null;
        exteriorColumns = null;
        warmX = Integer.MIN_VALUE;
        meshInputs.clear();
        warming.clear();
        projectedCamera = null;
        projected.clear();
        masks.clear();
        candidates.clear();
        nearBounds = null;
        near.clear();
        Arrays.fill(neighborhood, null);
    }

    static void clearDraw() {
        resetInspection();
        missingMeshes.clear();
    }
}
