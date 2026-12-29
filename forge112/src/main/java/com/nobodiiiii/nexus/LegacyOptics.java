package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalPage;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.ChunkCache;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.lang.reflect.Field;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Native 1.12.2 lighting, client AO/lightmap, sync, and save sanitization backed by
 * lock-free OpticalSnapshot without mutating native block palettes or persisted heightMaps.
 */
final class LegacyOptics {
    private static final int MAX_PENDING_RELIGHT = 4096;
    private static final Field CHUNK_CACHE_WORLD = NativeField.find(
        "ChunkCache world", ChunkCache.class, "world", "field_72815_e");

    private static final ThreadLocal<int[]> LIGHT_CHECK_DEPTH = new ThreadLocal<int[]>() {
        @Override protected int[] initialValue() { return new int[1]; }
    };
    private static final ThreadLocal<int[]> INTERNAL_RELIGHT_DEPTH = new ThreadLocal<int[]>() {
        @Override protected int[] initialValue() { return new int[1]; }
    };
    private static final ThreadLocal<int[]> NATIVE_OPACITY_DEPTH = new ThreadLocal<int[]>() {
        @Override protected int[] initialValue() { return new int[1]; }
    };
    private static final ThreadLocal<BlockPos.MutableBlockPos> CAPTURE_POS = new ThreadLocal<BlockPos.MutableBlockPos>() {
        @Override protected BlockPos.MutableBlockPos initialValue() { return new BlockPos.MutableBlockPos(); }
    };

    // Survives detach so shutdown saves still sanitize foreign-influenced chunk light caches.
    private static final Map<WorldServer, Set<Long>> FOREIGN_LIT =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Set<Long>>());
    private static final Map<WorldServer, Set<Long>> PENDING_BROADCAST =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Set<Long>>());
    private static final Map<WorldServer, Map<Long, BitSet>> PENDING_RELIGHT =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Map<Long, BitSet>>());

    private LegacyOptics() {}

    static boolean inLightCheck() {
        return LIGHT_CHECK_DEPTH.get()[0] > 0 || INTERNAL_RELIGHT_DEPTH.get()[0] > 0;
    }

    static void beginLightCheck(Object world) { LIGHT_CHECK_DEPTH.get()[0]++; }

    static void endLightCheck(Object world) {
        int[] depth = LIGHT_CHECK_DEPTH.get();
        if (depth[0] > 0) depth[0]--;
    }

    static void beginNativeOpacity() { NATIVE_OPACITY_DEPTH.get()[0]++; }

    static void endNativeOpacity() {
        int[] depth = NATIVE_OPACITY_DEPTH.get();
        if (depth[0] > 0) depth[0]--;
    }

    static void observeLightCheck(Object worldObj, Object posObj) {
        if (INTERNAL_RELIGHT_DEPTH.get()[0] > 0 || LIGHT_CHECK_DEPTH.get()[0] > 0) return;
        if (!(worldObj instanceof WorldServer) || !(posObj instanceof BlockPos)) return;
        WorldServer world = (WorldServer) worldObj;
        LegacyBox box = LegacyHooks.box(world);
        if (box == null || box.archived() || Thread.currentThread() != box.owner.thread) return;
        BlockPos pos = (BlockPos) posObj;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (y < 0 || y >= 256 || !box.owns(x, y, z)) return;
        ZoneWorld.opticsDirty(world, x, y, z);
    }

    private static long columnKey(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    private static long sectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFFL) << 38) | (((long) sz & 0x3FFFFFFL) << 12) | (sy & 0xFFFL);
    }

    static WorldServer resolveWorld(Object access) {
        if (access instanceof WorldServer) return (WorldServer) access;
        if (access instanceof WorldClient) {
            LegacyWorld integrated = LegacyHooks.integrated();
            if (integrated != null && access == integrated.runtime.mc.world
                    && LegacyBindings.inOverworld(integrated.runtime.mc)) return integrated.level;
            return null;
        }
        if (access instanceof Chunk) return resolveWorld(((Chunk) access).getWorld());
        if (access instanceof ChunkCache && CHUNK_CACHE_WORLD != null) {
            try { return resolveWorld(CHUNK_CACHE_WORLD.get(access)); }
            catch (IllegalAccessException | RuntimeException ignored) { return null; }
        }
        return null;
    }

    private static UUID expectedSpace(WorldServer server, int x, int z) {
        LegacyBox box = LegacyHooks.box(server);
        return box == null ? null : box.spaces.column(x, z);
    }

    private static OpticalCell foreignCell(Object access, BlockPos pos) {
        if (pos == null) return null;
        int y = pos.getY();
        if (y < 0 || y >= 256) return null;
        WorldServer server = resolveWorld(access);
        if (server == null) return null;
        OpticalSnapshot snap = ZoneWorld.opticalSnapshot(server);
        if (snap == null || !snap.active()) return null;
        int x = pos.getX(), z = pos.getZ();
        return snap.cell(x, y, z, expectedSpace(server, x, z));
    }

    private static int foreignSkyHeight(Chunk chunk, int lx, int lz) {
        WorldServer server = resolveWorld(chunk);
        if (server == null) return Integer.MIN_VALUE;
        OpticalSnapshot snap = ZoneWorld.opticalSnapshot(server);
        if (snap == null || !snap.active()) return Integer.MIN_VALUE;
        UUID space = expectedSpace(server, chunk.x << 4, chunk.z << 4);
        OpticalSnapshot.Column col = snap.column(chunk.x, chunk.z, space);
        return col == null ? Integer.MIN_VALUE : col.foreignSkyHeight(lx, lz, 0, 256);
    }

    static OpticalPage.Reader captureSection(LegacyMobTerrain owner, Section section) {
        int sy = section.y();
        if (sy < 0 || sy >= 16) return null;
        Chunk chunk = (Chunk) owner.resident(section);
        if (chunk == null) return null;
        ExtendedBlockStorage storage = chunk.getBlockStorageArray()[sy];
        if (storage == Chunk.NULL_BLOCK_STORAGE || storage.isEmpty()) return OpticalPage.Reader.EMPTY;
        final WorldServer world = owner.world;
        final int baseX = section.x() << 4, baseY = sy << 4, baseZ = section.z() << 4;
        final BlockPos.MutableBlockPos cursor = CAPTURE_POS.get();
        return new OpticalPage.Reader() {
            @Override public OpticalCell get(int index) {
                int lx = index & 15, ly = (index >>> 8) & 15, lz = (index >>> 4) & 15;
                IBlockState state = storage.get(lx, ly, lz);
                Block block = state.getBlock();
                if (block == LegacyBlocks.AIR) return OpticalCell.AIR;
                if (block == LegacyContent.PROXY) return OpticalCell.UNAVAILABLE;
                cursor.setPos(baseX + lx, baseY + ly, baseZ + lz);
                int opacity = clampNibble(block.getLightOpacity(state, world, cursor));
                int emission = clampNibble(block.getLightValue(state, world, cursor));
                boolean solid = state.isOpaqueCube();
                boolean viewBlocking = !state.isTranslucent();
                float shade = state.getAmbientOcclusionLightValue();
                return OpticalCell.of(opacity, emission, solid, viewBlocking, false, shade, false, null,
                    state.getMaterial().isSolid(), LegacyBlocks.meshLiquid(state));
            }
        };
    }

    private static int clampNibble(int v) {
        return v <= 0 ? 0 : (v >= 15 ? 15 : v);
    }

    static int opticBlockOpacity(Object blockObj, Object stateObj, Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return cell.opacity();
        return ((Block) blockObj).getLightOpacity((IBlockState) stateObj, (IBlockAccess) accessObj, pos);
    }

    static int opticBlockLight(Object blockObj, Object stateObj, Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return cell.emission();
        return ((Block) blockObj).getLightValue((IBlockState) stateObj, (IBlockAccess) accessObj, pos);
    }

    static boolean canSeeSky(boolean nativeCanSee, Object chunkObj, Object posObj) {
        if (!nativeCanSee) return false;
        BlockPos pos = (BlockPos) posObj;
        int y = pos.getY();
        if (y < 0 || y >= 256) return true;
        int fh = foreignSkyHeight((Chunk) chunkObj, pos.getX() & 15, pos.getZ() & 15);
        return fh == Integer.MIN_VALUE || y >= fh;
    }

    static int emptySubtractedLight(int result, Object chunkObj, Object posObj, int amount) {
        if (result <= 0) return result;
        BlockPos pos = (BlockPos) posObj;
        int y = pos.getY();
        if (y < 0 || y >= 256) return result;
        Chunk chunk = (Chunk) chunkObj;
        if (chunk.getBlockStorageArray()[y >> 4] != Chunk.NULL_BLOCK_STORAGE) return result;
        return canSeeSky(true, chunk, pos) ? result : 0;
    }

    static void onDirectSkyLight(Chunk chunk, int lx, int wy, int lz, int sy) {
        World world = chunk.getWorld();
        if (world == null || world.isRemote) return;
        ZoneWorld terrain = ZoneWorld.of(world);
        if (terrain != null) terrain.view.lighting((chunk.x << 4) | lx, wy, (chunk.z << 4) | lz);
        else ZoneWorld.relit(world, chunk.x, sy, chunk.z);
        LegacyBox box = LegacyHooks.box(world);
        if (box != null && !box.archived() && Thread.currentThread() == box.owner.thread) {
            box.lighting.changed(chunk, sy);
        }
    }

    static int opticStateLightQuery(Object accessObj, Object posObj) {
        OpticalCell cell = foreignCell(accessObj, (BlockPos) posObj);
        return cell == null ? -1 : cell.emission();
    }

    static int opticStateOpacityQuery(Object accessObj, Object posObj) {
        if (NATIVE_OPACITY_DEPTH.get()[0] > 0) return -1;
        OpticalCell cell = foreignCell(accessObj, (BlockPos) posObj);
        return cell == null ? -1 : cell.opacity();
    }

    static int opticStateOpacity(Object stateObj, Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = NATIVE_OPACITY_DEPTH.get()[0] > 0 ? null : foreignCell(accessObj, pos);
        if (cell != null) return cell.opacity();
        return ((IBlockState) stateObj).getLightOpacity((IBlockAccess) accessObj, pos);
    }

    static int opticLightmap(Object stateObj, Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return ((IBlockAccess) accessObj).getCombinedLight(pos, cell.emission());
        return ((IBlockState) stateObj).getPackedLightmapCoords((IBlockAccess) accessObj, pos);
    }

    static int opticFlatLightmap(Object stateObj, Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) {
            IBlockAccess access = (IBlockAccess) accessObj;
            int renderedLight = ((IBlockState) stateObj).getLightValue(access, pos);
            return access.getCombinedLight(pos, Math.max(renderedLight, cell.emission()));
        }
        return ((IBlockState) stateObj).getPackedLightmapCoords((IBlockAccess) accessObj, pos);
    }

    static float opticAo(Object stateObj, Object accessObj, Object posObj) {
        OpticalCell cell = foreignCell(accessObj, (BlockPos) posObj);
        if (cell != null) return cell.shadeBrightness();
        return ((IBlockState) stateObj).getAmbientOcclusionLightValue();
    }

    static float opticAoAt(Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return cell.shadeBrightness();
        return ((IBlockAccess) accessObj).getBlockState(pos).getAmbientOcclusionLightValue();
    }

    static boolean opticTranslucentAt(Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return !cell.viewBlocking();
        return ((IBlockAccess) accessObj).getBlockState(pos).isTranslucent();
    }

    static boolean opticOpaqueCubeAt(Object accessObj, Object posObj) {
        BlockPos pos = (BlockPos) posObj;
        OpticalCell cell = foreignCell(accessObj, pos);
        if (cell != null) return cell.solidRender();
        return ((IBlockAccess) accessObj).getBlockState(pos).isOpaqueCube();
    }

    private static void markForeignLitArea(WorldServer world, int sx, int sz) {
        Set<Long> lit = FOREIGN_LIT.get(world);
        if (lit == null) {
            synchronized (FOREIGN_LIT) {
                lit = FOREIGN_LIT.get(world);
                if (lit == null) {
                    lit = Collections.synchronizedSet(new HashSet<Long>());
                    FOREIGN_LIT.put(world, lit);
                }
            }
        }
        Set<Long> broadcast = PENDING_BROADCAST.get(world);
        if (broadcast == null) {
            synchronized (PENDING_BROADCAST) {
                broadcast = PENDING_BROADCAST.get(world);
                if (broadcast == null) {
                    broadcast = Collections.synchronizedSet(new HashSet<Long>());
                    PENDING_BROADCAST.put(world, broadcast);
                }
            }
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                long ck = columnKey(sx + dx, sz + dz);
                lit.add(ck);
                broadcast.add(ck);
            }
        }
    }

    static boolean needsLightBroadcast(LegacyBox box, Chunk chunk) {
        if (box.manifest().bounds().hasForeignLightColumn(box.special(), chunk.x, chunk.z)) return true;
        if (box.spaces.column(chunk.x << 4, chunk.z << 4) != null) return true;
        Set<Long> pending = PENDING_BROADCAST.get(box.world);
        return pending != null && pending.remove(columnKey(chunk.x, chunk.z));
    }

    static void applyOpticsChanged(LegacyMobTerrain owner, Section section, BitSet changed,
                                   OpticalPage before, OpticalPage after) {
        int sy = section.y();
        if (sy < 0 || sy >= 16) return;
        WorldServer world = owner.world;
        java.util.List<Section> meshes = OpticalPage.meshUpdates(section, changed, before, after,
            owner.view.bounds(), owner.view.special());
        if (meshes != null) {
            if (meshes.isEmpty()) return;
            LegacyWorld integrated = LegacyHooks.integrated();
            if (integrated == null || integrated.level != world) return;
            Minecraft mc = integrated.runtime.mc;
            mc.addScheduledTask(() -> {
                if (LegacyHooks.integrated() != integrated || !LegacyBindings.inOverworld(mc)) return;
                for (Section key : meshes) {
                    int x = key.x() * 16 + 8, y = key.y() * 16 + 8, z = key.z() * 16 + 8;
                    mc.world.markBlockRangeForRenderUpdate(x,y,z,x,y,z);
                }
            });
            return;
        }
        int sx = section.x(), sz = section.z();
        markForeignLitArea(world, sx, sz);

        BlockPos center = new BlockPos((sx << 4) + 8, (sy << 4) + 8, (sz << 4) + 8);
        if (!world.isAreaLoaded(center, 16, false)) {
            queuePendingRelight(world, sx, sy, sz, changed);
            scheduleClientRefresh(sx, sy, sz);
            return;
        }
        relightSection(world, sx, sy, sz, changed, before, after);
        scheduleClientRefresh(sx, sy, sz);
    }

    private static void queuePendingRelight(WorldServer world, int sx, int sy, int sz, BitSet changed) {
        Map<Long, BitSet> map;
        synchronized (PENDING_RELIGHT) {
            map = PENDING_RELIGHT.get(world);
            if (map == null) {
                map = new HashMap<Long, BitSet>();
                PENDING_RELIGHT.put(world, map);
            }
            long key = sectionKey(sx, sy, sz);
            BitSet existing = map.get(key);
            if (existing == null && map.size() >= MAX_PENDING_RELIGHT) return;
            if (changed == null) {
                map.put(key, null);
            } else if (!map.containsKey(key)) {
                map.put(key, (BitSet) changed.clone());
            } else if (existing != null) {
                existing.or(changed);
            }
        }
    }

    static void reconcileLoadedChunk(LegacyMobTerrain owner, Chunk chunk) {
        WorldServer world = owner.world;
        if (world == null || chunk == null) return;
        int cx = chunk.x, cz = chunk.z;

        // A null mask means the whole section. A load and a deferred retry may cover the same section.
        Map<Section, BitSet> ready = new LinkedHashMap<>();
        Map<Long, BitSet> map = PENDING_RELIGHT.get(world);
        if (map != null && !map.isEmpty()) {
            synchronized (PENDING_RELIGHT) {
                map = PENDING_RELIGHT.get(world);
                if (map != null && !map.isEmpty()) {
                    for (int dz = -1; dz <= 1; dz++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            int sx = cx + dx, sz = cz + dz;
                            for (int sy = 0; sy < 16; sy++) {
                                long sk = sectionKey(sx, sy, sz);
                                if (!map.containsKey(sk)) continue;
                                BlockPos center = new BlockPos((sx << 4) + 8, (sy << 4) + 8, (sz << 4) + 8);
                                if (!world.isAreaLoaded(center, 16, false)) continue;
                                ready.put(new Section(sx, sy, sz), map.remove(sk));
                            }
                        }
                    }
                }
            }
        }

        OpticalSnapshot snap = ZoneWorld.opticalSnapshot(world);
        if (snap != null && snap.active()) collectLoadedLight(world, cx, cz, snap, ready);
        for (Map.Entry<Section, BitSet> entry : ready.entrySet()) {
            Section section = entry.getKey();
            relightSection(world, section.x(), section.y(), section.z(), entry.getValue(), null, null);
            scheduleClientRefresh(section.x(), section.y(), section.z());
        }
    }

    private static void collectLoadedLight(WorldServer world, int cx, int cz, OpticalSnapshot snap,
                                           Map<Section, BitSet> ready) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                int sx = cx + dx, sz = cz + dz;
                UUID space = expectedSpace(world, sx << 4, sz << 4);
                OpticalSnapshot.Column col = snap.column(sx, sz, space);
                if (col == null || !col.hasAnyLight()) continue;
                markForeignLitArea(world, sx, sz);
                for (int sy = 0; sy < 16; sy++) {
                    if (!col.hasLight(sy)) continue;
                    OpticalPage page = col.page(sy);
                    if (page == null || page.isEmpty()) continue;
                    BlockPos center = new BlockPos((sx << 4) + 8, (sy << 4) + 8, (sz << 4) + 8);
                    if (!world.isAreaLoaded(center, 16, false)) {
                        queuePendingRelight(world, sx, sy, sz, null);
                    } else {
                        ready.put(new Section(sx, sy, sz), null);
                    }
                }
            }
        }
    }

    private static void relightSection(WorldServer world, int sx, int sy, int sz,
                                       BitSet changed, OpticalPage before, OpticalPage after) {
        if (!LegacyBlocks.loaded(world, sx, sz)) return;
        Chunk chunk = LegacyBlocks.chunk(world, sx, sz);
        OpticalSnapshot snap = ZoneWorld.opticalSnapshot(world);
        UUID space = expectedSpace(world, sx << 4, sz << 4);
        OpticalSnapshot.Column col = snap == null ? null : snap.column(sx, sz, space);
        OpticalPage current = after != null ? after : (col == null ? OpticalPage.EMPTY : col.page(sy));
        if (current == null) current = OpticalPage.EMPTY;
        OpticalPage previous = before == null ? OpticalPage.EMPTY : before;

        int baseX = sx << 4, baseY = sy << 4, baseZ = sz << 4;
        boolean hasSky = world.provider.hasSkyLight();
        int[] skyColMin = hasSky ? new int[256] : null;
        int[] skyColMax = hasSky ? new int[256] : null;
        boolean anySkyCol = false;
        if (hasSky) {
            for (int i = 0; i < 256; i++) { skyColMin[i] = 256; skyColMax[i] = -1; }
        }

        // Collect block-light positions and sky-opacity columns that changed.
        int[] blockCells = new int[64];
        int blockCount = 0;
        BitSet skyAffected = hasSky ? new BitSet(256) : null;

        if (changed != null) {
            for (int idx = changed.nextSetBit(0); idx >= 0; idx = changed.nextSetBit(idx + 1)) {
                OpticalCell prev = previous.isUnavailable() ? OpticalCell.AIR : previous.get(idx);
                OpticalCell curr = current.isUnavailable() ? OpticalCell.AIR : current.get(idx);
                int prevOp = prev.isUnavailable() ? 0 : prev.opacity();
                int currOp = curr.isUnavailable() ? 0 : curr.opacity();
                int prevEm = prev.isUnavailable() ? 0 : prev.emission();
                int currEm = curr.isUnavailable() ? 0 : curr.emission();
                if (prevOp != currOp || prevEm != currEm) {
                    if (blockCount == blockCells.length) {
                        int[] grown = new int[blockCells.length * 2];
                        System.arraycopy(blockCells, 0, grown, 0, blockCount);
                        blockCells = grown;
                    }
                    blockCells[blockCount++] = idx;
                }
                if (hasSky && prevOp != currOp) {
                    int lx = idx & 15, lz = (idx >>> 4) & 15;
                    int ly = (idx >>> 8) & 15;
                    int ci = (lz << 4) | lx;
                    skyAffected.set(ci);
                    int wy = baseY + ly;
                    if (wy < skyColMin[ci]) skyColMin[ci] = wy;
                    if (wy > skyColMax[ci]) skyColMax[ci] = wy;
                    anySkyCol = true;
                }
            }
        } else {
            // Full section reconciliation (either initial load, removal, or deferred retry).
            boolean scanPrev = !previous.isEmpty() && !previous.isUnavailable();
            boolean scanCurr = !current.isEmpty() && !current.isUnavailable();
            if (scanPrev || scanCurr) {
                for (int idx = 0; idx < ZoneSpatialIndex.CELLS; idx++) {
                    OpticalCell prev = scanPrev ? previous.get(idx) : OpticalCell.AIR;
                    OpticalCell curr = scanCurr ? current.get(idx) : OpticalCell.AIR;
                    int prevOp = prev.isUnavailable() ? 0 : prev.opacity();
                    int currOp = curr.isUnavailable() ? 0 : curr.opacity();
                    int prevEm = prev.isUnavailable() ? 0 : prev.emission();
                    int currEm = curr.isUnavailable() ? 0 : curr.emission();
                    if (prevOp != currOp || prevEm != currEm || (before == null && (currOp > 0 || currEm > 0))) {
                        if (blockCount == blockCells.length) {
                            int[] grown = new int[blockCells.length * 2];
                            System.arraycopy(blockCells, 0, grown, 0, blockCount);
                            blockCells = grown;
                        }
                        blockCells[blockCount++] = idx;
                    }
                    if (hasSky && (prevOp != currOp || (before == null && currOp > 0))) {
                        int lx = idx & 15, lz = (idx >>> 4) & 15;
                        int ly = (idx >>> 8) & 15;
                        int ci = (lz << 4) | lx;
                        skyAffected.set(ci);
                        int wy = baseY + ly;
                        if (wy < skyColMin[ci]) skyColMin[ci] = wy;
                        if (wy > skyColMax[ci]) skyColMax[ci] = wy;
                        anySkyCol = true;
                    }
                }
            }
        }

        INTERNAL_RELIGHT_DEPTH.get()[0]++;
        try {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            if (anySkyCol) {
                int[] nativeHeightMap = chunk.getHeightMap();
                ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
                int[] colLo = new int[256];
                int[] colHi = new int[256];
                for (int ci = skyAffected.nextSetBit(0); ci >= 0; ci = skyAffected.nextSetBit(ci + 1)) {
                    int lx = ci & 15, lz = ci >>> 4;
                    int nativeH = nativeHeightMap[ci];
                    int newForeignH = col == null ? 0 : Math.max(0, col.foreignSkyHeight(lx, lz, 0, 256));
                    int oldForeignH = previousForeignSkyHeight(col, previous, sy, lx, lz, newForeignH);
                    int oldEffH = Math.max(nativeH, oldForeignH);
                    int newEffH = Math.max(nativeH, newForeignH);
                    int lo = Math.max(0, Math.min(Math.min(oldEffH, newEffH), skyColMin[ci]));
                    int hi = Math.min(255, Math.max(Math.max(oldEffH, newEffH), skyColMax[ci]));
                    colLo[ci] = lo;
                    colHi[ci] = hi;
                    // Fast vertical shadow/sunlight pass (mirrors Chunk.relightBlock) before edge BFS.
                    if (newEffH > oldEffH) {
                        for (int y = Math.max(0, oldEffH); y < Math.min(256, newEffH); y++) {
                            int ySec = y >> 4;
                            ExtendedBlockStorage st = storages[ySec];
                            if (st != Chunk.NULL_BLOCK_STORAGE && st.getSkyLight(lx, y & 15, lz) != 0) {
                                st.setSkyLight(lx, y & 15, lz, 0);
                                onDirectSkyLight(chunk, lx, y, lz, ySec);
                            }
                        }
                    } else if (newEffH < oldEffH) {
                        for (int y = Math.max(0, newEffH); y < Math.min(256, oldEffH); y++) {
                            int ySec = y >> 4;
                            ExtendedBlockStorage st = storages[ySec];
                            if (st != Chunk.NULL_BLOCK_STORAGE && st.getSkyLight(lx, y & 15, lz) != 15) {
                                st.setSkyLight(lx, y & 15, lz, 15);
                                onDirectSkyLight(chunk, lx, y, lz, ySec);
                            }
                        }
                    }
                }
                // Propagate sky light across updated columns and their 4 horizontal neighbors.
                boolean checkedSky = false;
                int lastSkyX = 0, lastSkyY = 0, lastSkyZ = 0;
                for (int ci = skyAffected.nextSetBit(0); ci >= 0; ci = skyAffected.nextSetBit(ci + 1)) {
                    int lx = ci & 15, lz = ci >>> 4;
                    int wx = baseX + lx, wz = baseZ + lz;
                    int lo = colLo[ci], hi = colHi[ci];
                    for (int y = lo; y <= hi; y++) {
                        world.checkLightFor(EnumSkyBlock.SKY, pos.setPos(wx, y, wz));
                        checkedSky = true;
                        lastSkyX = wx;
                        lastSkyY = y;
                        lastSkyZ = wz;
                    }
                    // Check 4 horizontal neighbors outside this section's affected set (or at edges).
                    relightSkyNeighbor(world, pos, wx - 1, wz, lo, hi, lx > 0 && skyAffected.get(ci - 1));
                    relightSkyNeighbor(world, pos, wx + 1, wz, lo, hi, lx < 15 && skyAffected.get(ci + 1));
                    relightSkyNeighbor(world, pos, wx, wz - 1, lo, hi, lz > 0 && skyAffected.get(ci - 16));
                    relightSkyNeighbor(world, pos, wx, wz + 1, lo, hi, lz < 15 && skyAffected.get(ci + 16));
                }
                if (checkedSky) {
                    // Flush deferred lighting engines via the vanilla World.getLightFor read contract.
                    world.getLightFor(EnumSkyBlock.SKY, pos.setPos(lastSkyX, lastSkyY, lastSkyZ));
                }
            }

            // Propagate block light for changed emissions / opacities.
            if (blockCount > 0) {
                int lastBlockX = 0, lastBlockY = 0, lastBlockZ = 0;
                for (int i = 0; i < blockCount; i++) {
                    int idx = blockCells[i];
                    int wx = baseX + (idx & 15);
                    int wy = baseY + ((idx >>> 8) & 15);
                    int wz = baseZ + ((idx >>> 4) & 15);
                    world.checkLightFor(EnumSkyBlock.BLOCK, pos.setPos(wx, wy, wz));
                    lastBlockX = wx;
                    lastBlockY = wy;
                    lastBlockZ = wz;
                }
                world.getLightFor(EnumSkyBlock.BLOCK, pos.setPos(lastBlockX, lastBlockY, lastBlockZ));
            }
        } finally {
            INTERNAL_RELIGHT_DEPTH.get()[0]--;
        }
    }

    private static void relightSkyNeighbor(WorldServer world, BlockPos.MutableBlockPos pos,
                                           int nx, int nz, int lo, int hi, boolean alreadyInSet) {
        if (alreadyInSet) return;
        for (int y = lo; y <= hi; y++) {
            world.checkLightFor(EnumSkyBlock.SKY, pos.setPos(nx, y, nz));
        }
    }

    private static int previousForeignSkyHeight(OpticalSnapshot.Column col, OpticalPage previous,
                                                int sy, int lx, int lz, int newForeignH) {
        int secTop = (sy + 1) << 4;
        if (newForeignH > secTop) return newForeignH;
        // Check previous page in this section first.
        if (previous != null && !previous.isEmpty() && !previous.isUnavailable()) {
            int baseY = sy << 4;
            for (int ly = 15; ly >= 0; ly--) {
                OpticalCell c = previous.get(ZoneSpatialIndex.local(lx, ly, lz));
                if (!c.isUnavailable() && c.opacity() > 0) return baseY + ly + 1;
            }
        }
        // Otherwise check sections below sy in col.
        if (col != null && sy > 0) {
            int below = col.foreignSkyHeight(lx, lz, 0, sy << 4);
            if (below != Integer.MIN_VALUE) return below;
        }
        return 0;
    }

    private static void scheduleClientRefresh(final int sx, final int sy, final int sz) {
        final LegacyWorld integrated = LegacyHooks.integrated();
        if (integrated == null) return;
        final Minecraft mc = integrated.runtime.mc;
        if (mc == null) return;
        mc.addScheduledTask(new Runnable() {
            @Override public void run() {
                if (mc.world == null || !LegacyBindings.inOverworld(mc)) return;
                int x0 = (sx << 4) - 1, y0 = Math.max(0, (sy << 4) - 1), z0 = (sz << 4) - 1;
                int x1 = (sx << 4) + 16, y1 = Math.min(255, (sy << 4) + 16), z1 = (sz << 4) + 16;
                mc.world.markBlockRangeForRenderUpdate(x0, y0, z0, x1, y1, z1);
            }
        });
    }

    /**
     * During normal Anvil chunk save, strip foreign-influenced cached light so standalone
     * opens or reloads cleanly recompute native lighting without ghost light or ghost shadows.
     */
    static void sanitizeSavedLight(Chunk chunk, NBTTagCompound data) {
        if (chunk == null || data == null) return;
        World world = chunk.getWorld();
        if (!(world instanceof WorldServer)) return;
        WorldServer server = (WorldServer) world;
        Set<Long> lit = FOREIGN_LIT.get(server);
        boolean foreignLit = lit != null && lit.contains(columnKey(chunk.x, chunk.z));
        if (!foreignLit) {
            LegacyBox box = LegacyHooks.box(server);
            if (box == null || !box.manifest().bounds().hasForeignLightColumn(box.special(), chunk.x, chunk.z)) return;
        }
        if (!data.hasKey("Level", 10)) return;
        NBTTagCompound level = data.getCompoundTag("Level");
        level.setBoolean("LightPopulated", false);
        if (!level.hasKey("Sections", 9)) return;
        NBTTagList sections = level.getTagList("Sections", 10);
        int[] nativeHeights = chunk.getHeightMap();
        boolean hasSky = server.provider.hasSkyLight();
        for (int i = 0; i < sections.tagCount(); i++) {
            NBTTagCompound sec = sections.getCompoundTagAt(i);
            int sy = sec.getByte("Y") & 255;
            if (sec.hasKey("BlockLight", 7)) {
                sec.setByteArray("BlockLight", new byte[2048]);
            }
            if (hasSky && sec.hasKey("SkyLight", 7)) {
                NibbleArray sky = new NibbleArray();
                int baseY = sy << 4;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int h = nativeHeights[(lz << 4) | lx];
                        for (int ly = 0; ly < 16; ly++) {
                            if (baseY + ly >= h) sky.set(lx, ly, lz, 15);
                        }
                    }
                }
                sec.setByteArray("SkyLight", sky.getData());
            }
        }
    }
}
