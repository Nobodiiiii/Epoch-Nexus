package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalPage;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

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
 * Native 1.7.10 lighting, sync, and save sanitization backed by
 * lock-free OpticalSnapshot without mutating native block palettes or persisted heightMaps.
 */
final class LegacyOptics {
    private static final int MAX_PENDING_RELIGHT = 4096;
    private static final ThreadLocal<int[]> LIGHT_DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    // Survives detach so shutdown saves still sanitize foreign-influenced chunk light caches.
    private static final Map<WorldServer, Set<Long>> FOREIGN_LIT =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Set<Long>>());
    private static final Map<WorldServer, Set<Long>> PENDING_BROADCAST =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Set<Long>>());
    private static final Map<WorldServer, Map<Long, BitSet>> PENDING_RELIGHT =
        Collections.synchronizedMap(new WeakHashMap<WorldServer, Map<Long, BitSet>>());

    private LegacyOptics() {}

    static boolean inLightCheck() { return LIGHT_DEPTH.get()[0]>0; }

    private static long columnKey(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    private static long sectionKey(int sx, int sy, int sz) {
        return (((long) sx & 0x3FFFFFFL) << 38) | (((long) sz & 0x3FFFFFFL) << 12) | (sy & 0xFFFL);
    }

    private static final class Cache {
        static final java.lang.reflect.Field WORLD=cpw.mods.fml.relauncher.ReflectionHelper.findField(
            net.minecraft.world.ChunkCache.class,"worldObj","field_72815_e");
    }

    static WorldServer resolveWorld(Object access) {
        if (access instanceof net.minecraft.world.ChunkCache) {
            try { access=Cache.WORLD.get(access); }
            catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot resolve mesh world",failure); }
        }
        if (access instanceof WorldServer) return (WorldServer) access;
        if (access instanceof WorldClient) {
            LegacyWorld integrated = LegacyHooks.integrated();
            if (integrated != null && access == integrated.runtime.mc.theWorld
                    && LegacyBindings.inOverworld(integrated.runtime.mc)) return integrated.level;
            return null;
        }
        if (access instanceof Chunk) return resolveWorld(((Chunk) access).worldObj);
        return null;
    }

    private static UUID expectedSpace(WorldServer server, int x, int z) {
        LegacyBox box = LegacyHooks.box(server);
        return box == null ? null : box.spaces.column(x, z);
    }

    private static OpticalCell foreignCell(Object access,int x,int y,int z) {
        if (!LegacyTerrainAccess.valid(x,y,z)) return null;
        WorldServer server=resolveWorld(access);
        if (server==null) return null;
        OpticalSnapshot snap=ZoneWorld.opticalSnapshot(server);
        return snap!=null && snap.active() ? snap.cell(x,y,z,expectedSpace(server,x,z)) : null;
    }

    static int opacity(Block block,IBlockAccess world,int x,int y,int z) {
        OpticalCell cell=foreignCell(world,x,y,z);
        return cell==null ? block.getLightOpacity(world,x,y,z) : cell.opacity();
    }
    static int emission(Block block,IBlockAccess world,int x,int y,int z) {
        OpticalCell cell=foreignCell(world,x,y,z);
        return cell==null ? block.getLightValue(world,x,y,z) : cell.emission();
    }
    static boolean canSeeSky(boolean nativeResult,Chunk chunk,int x,int y,int z) {
        if (!nativeResult || y<0 || y>=256) return nativeResult;
        return y>=foreignSkyHeight(chunk,x,z);
    }

    private static int foreignSkyHeight(Chunk chunk, int lx, int lz) {
        WorldServer server = resolveWorld(chunk);
        if (server == null) return Integer.MIN_VALUE;
        OpticalSnapshot snap = ZoneWorld.opticalSnapshot(server);
        if (snap == null || !snap.active()) return Integer.MIN_VALUE;
        UUID space = expectedSpace(server, chunk.xPosition << 4, chunk.zPosition << 4);
        OpticalSnapshot.Column col = snap.column(chunk.xPosition, chunk.zPosition, space);
        return col == null ? Integer.MIN_VALUE : col.foreignSkyHeight(lx, lz, 0, 256);
    }

    static OpticalPage.Reader captureSection(LegacyMobTerrain owner, Section section) {
        int sy = section.y();
        if (sy < 0 || sy >= 16) return null;
        Chunk chunk = (Chunk) owner.resident(section);
        if (chunk == null) return null;
        ExtendedBlockStorage storage = chunk.getBlockStorageArray()[sy];
        if (storage == null || storage.isEmpty()) return OpticalPage.Reader.EMPTY;
        final WorldServer world = owner.world;
        final int baseX = section.x() << 4, baseY = sy << 4, baseZ = section.z() << 4;
        return index -> {
            int lx=index&15, ly=(index>>>8)&15, lz=(index>>>4)&15;
            Block block=storage.getBlockByExtId(lx,ly,lz);
            if (block==LegacyBlocks.AIR) return OpticalCell.AIR;
            if (block==LegacyContent.PROXY) return OpticalCell.UNAVAILABLE;
            int opacity=clampNibble(block.getLightOpacity(world,baseX+lx,baseY+ly,baseZ+lz));
            int emission=clampNibble(block.getLightValue(world,baseX+lx,baseY+ly,baseZ+lz));
            return OpticalCell.of(opacity,emission,block.isOpaqueCube(),block.getCanBlockGrass(),false,
                block.getAmbientOcclusionLightValue(),false,null,block.getMaterial().isSolid(),
                LegacyBlocks.meshLiquid(block,storage.getExtBlockMetadata(lx,ly,lz)));
        };
    }

    private static int clampNibble(int v) {
        return v <= 0 ? 0 : (v >= 15 ? 15 : v);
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
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                long ck = columnKey(sx + dx, sz + dz);
                lit.add(ck);
                broadcast.add(ck);
            }
        }
    }

    static boolean needsLightBroadcast(LegacyBox box, Chunk chunk) {
        if (box.manifest().bounds().hasForeignLightColumn(box.special(), chunk.xPosition, chunk.zPosition)) return true;
        if (box.spaces.column(chunk.xPosition << 4, chunk.zPosition << 4) != null) return true;
        Set<Long> pending = PENDING_BROADCAST.get(box.world);
        return pending != null && pending.remove(columnKey(chunk.xPosition, chunk.zPosition));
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
            LegacyBindings.executeInput(mc,() -> {
                if (LegacyHooks.integrated() != integrated || !LegacyBindings.inOverworld(mc)) return;
                for (Section key : meshes) {
                    int x = key.x() * 16 + 8, y = key.y() * 16 + 8, z = key.z() * 16 + 8;
                    mc.theWorld.markBlockRangeForRenderUpdate(x,y,z,x,y,z);
                }
            });
            return;
        }
        int sx = section.x(), sz = section.z();
        markForeignLitArea(world, sx, sz);

        if (!world.doChunksNearChunkExist((sx<<4)+8,(sy<<4)+8,(sz<<4)+8,25)) {
            queuePendingRelight(world,sx,sy,sz,changed);
            scheduleClientRefresh(sx,sy,sz);
            return;
        }
        relightSection(world,sx,sy,sz,changed,before,after);
        scheduleClientRefresh(sx,sy,sz);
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
        int cx = chunk.xPosition, cz = chunk.zPosition;

        // A null mask means the whole section. A load and a deferred retry may cover the same section.
        Map<Section, BitSet> ready = new LinkedHashMap<>();
        Map<Long, BitSet> map = PENDING_RELIGHT.get(world);
        if (map != null && !map.isEmpty()) {
            synchronized (PENDING_RELIGHT) {
                map = PENDING_RELIGHT.get(world);
                if (map != null && !map.isEmpty()) {
                    for (int dz = -2; dz <= 2; dz++) {
                        for (int dx = -2; dx <= 2; dx++) {
                            int sx = cx + dx, sz = cz + dz;
                            for (int sy = 0; sy < 16; sy++) {
                                long sk = sectionKey(sx, sy, sz);
                                if (!map.containsKey(sk)) continue;
                                if (!world.doChunksNearChunkExist((sx<<4)+8,(sy<<4)+8,(sz<<4)+8,25)) continue;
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
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                int sx = cx + dx, sz = cz + dz;
                UUID space = expectedSpace(world, sx << 4, sz << 4);
                OpticalSnapshot.Column col = snap.column(sx, sz, space);
                if (col == null || !col.hasAnyLight()) continue;
                markForeignLitArea(world, sx, sz);
                for (int sy = 0; sy < 16; sy++) {
                    if (!col.hasLight(sy)) continue;
                    OpticalPage page = col.page(sy);
                    if (page == null || page.isEmpty()) continue;
                    if (!world.doChunksNearChunkExist((sx<<4)+8,(sy<<4)+8,(sz<<4)+8,25)) {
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
        boolean hasSky = !world.provider.hasNoSky;
        BitSet sky = new BitSet(256);
        BitSet light = new BitSet(4096);
        for (int i=changed==null ? 0 : changed.nextSetBit(0);i>=0 && i<4096;i=changed==null ? i+1 : changed.nextSetBit(i+1)) {
            OpticalCell old=previous.isUnavailable() ? OpticalCell.AIR : previous.get(i);
            OpticalCell next=current.isUnavailable() ? OpticalCell.AIR : current.get(i);
            if (old.isUnavailable()) old=OpticalCell.AIR;
            if (next.isUnavailable()) next=OpticalCell.AIR;
            if (old.opacity()!=next.opacity() || old.emission()!=next.emission() || before==null && changed!=null) light.set(i);
            if (hasSky && (old.opacity()!=next.opacity() || before==null && changed!=null)) sky.set(i&255);
        }
        LIGHT_DEPTH.get()[0]++;
        try {
            for (int c=sky.nextSetBit(0);c>=0;c=sky.nextSetBit(c+1)) {
                int lx=c&15,lz=c>>>4,wx=baseX+lx,wz=baseZ+lz;
                int nativeH=chunk.heightMap[c], newForeign=col==null ? 0 : Math.max(0,col.foreignSkyHeight(lx,lz,0,256));
                int oldH=Math.max(nativeH,previousForeignSkyHeight(col,previous,sy,lx,lz,newForeign));
                int newH=Math.max(nativeH,newForeign);
                int low=Math.min(baseY,Math.min(oldH,newH)), high=Math.min(255,Math.max(baseY+15,Math.max(oldH,newH)));
                // Mirror Chunk.relightBlock's vertical pass before asking World to propagate lateral light.
                for (int y=Math.min(oldH,newH);y<Math.max(oldH,newH);y++) {
                    ExtendedBlockStorage st=chunk.getBlockStorageArray()[y>>4];
                    if (st==null) continue;
                    int value=newH>oldH ? 0 : 15;
                    if (st.getExtSkylightValue(lx,y&15,lz)==value) continue;
                    st.setExtSkylightValue(lx,y&15,lz,value);
                    LegacyTerrainAccess.lightChanged(chunk,y);
                }
                for (int y=low;y<=high;y++) {
                    world.updateLightByType(EnumSkyBlock.Sky,wx,y,wz);
                    if (lx==0 || !sky.get(c-1)) world.updateLightByType(EnumSkyBlock.Sky,wx-1,y,wz);
                    if (lx==15 || !sky.get(c+1)) world.updateLightByType(EnumSkyBlock.Sky,wx+1,y,wz);
                    if (lz==0 || !sky.get(c-16)) world.updateLightByType(EnumSkyBlock.Sky,wx,y,wz-1);
                    if (lz==15 || !sky.get(c+16)) world.updateLightByType(EnumSkyBlock.Sky,wx,y,wz+1);
                }
            }
            for (int i=light.nextSetBit(0);i>=0;i=light.nextSetBit(i+1))
                world.updateLightByType(EnumSkyBlock.Block,baseX+(i&15),baseY+(i>>>8),baseZ+((i>>>4)&15));
        } finally { LIGHT_DEPTH.get()[0]--; }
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
        LegacyBindings.executeInput(mc,new Runnable() {
            @Override public void run() {
                if (mc.theWorld == null || !LegacyBindings.inOverworld(mc)) return;
                int x0 = (sx << 4) - 1, y0 = Math.max(0, (sy << 4) - 1), z0 = (sz << 4) - 1;
                int x1 = (sx << 4) + 16, y1 = Math.min(255, (sy << 4) + 16), z1 = (sz << 4) + 16;
                mc.theWorld.markBlockRangeForRenderUpdate(x0, y0, z0, x1, y1, z1);
            }
        });
    }

    /**
     * During normal Anvil chunk save, strip foreign-influenced cached light so standalone
     * opens or reloads cleanly recompute native lighting without ghost light or ghost shadows.
     */
    static void sanitizeSavedLight(Chunk chunk, NBTTagCompound data) {
        if (chunk == null || data == null) return;
        World world = chunk.worldObj;
        if (!(world instanceof WorldServer)) return;
        WorldServer server = (WorldServer) world;
        Set<Long> lit = FOREIGN_LIT.get(server);
        boolean foreignLit = lit != null && lit.contains(columnKey(chunk.xPosition, chunk.zPosition));
        if (!foreignLit) {
            LegacyBox box = LegacyHooks.box(server);
            if (box == null || !box.manifest().bounds().hasForeignLightColumn(box.special(), chunk.xPosition, chunk.zPosition)) return;
        }
        if (!data.hasKey("Level", 10)) return;
        NBTTagCompound level = data.getCompoundTag("Level");
        level.setBoolean("LightPopulated", false);
        if (!level.hasKey("Sections", 9)) return;
        NBTTagList sections = level.getTagList("Sections", 10);
        int[] nativeHeights = chunk.heightMap;
        boolean hasSky = !server.provider.hasNoSky;
        for (int i = 0; i < sections.tagCount(); i++) {
            NBTTagCompound sec = sections.getCompoundTagAt(i);
            int sy = sec.getByte("Y") & 255;
            if (sec.hasKey("BlockLight", 7)) {
                sec.setByteArray("BlockLight", new byte[2048]);
            }
            if (hasSky && sec.hasKey("SkyLight", 7)) {
                NibbleArray sky = new NibbleArray(4096,4);
                int baseY = sy << 4;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int h = nativeHeights[(lz << 4) | lx];
                        for (int ly = 0; ly < 16; ly++) {
                            if (baseY + ly >= h) sky.set(lx, ly, lz, 15);
                        }
                    }
                }
                sec.setByteArray("SkyLight", sky.data);
            }
        }
    }
}
