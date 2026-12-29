package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxyBlockFlags.CollisionShape;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import java.io.IOException;
import java.util.Set;

final class LegacyBlocks {
    static Runnable restorePoint(WorldServer w,long at) {
        net.minecraftforge.common.util.BlockSnapshot snapshot=w.capturedBlockSnapshots.get(w.capturedBlockSnapshots.size()-1);
        if (LegacyBlockAccess.address(snapshot.getPos())!=at) throw new IllegalStateException("Placement snapshot changed");
        return () -> {
            w.restoringBlockSnapshots=true;
            try {
                if (stored(w,snapshot.getPos())!=snapshot.getReplacedBlock() && !snapshot.restore(true,false))
                    throw new IllegalStateException("Cannot restore captured block "+snapshot.getPos());
            } finally { w.restoringBlockSnapshots=false; }
        };
    }

    static IBlockState stored(WorldServer world,BlockPos pos) {
        ZoneWorld owner=ZoneWorld.of(world);
        if (owner==null) return world.getBlockState(pos);
        owner.raw++;
        try { return world.getBlockState(pos); }
        finally { owner.raw--; }
    }

    static final Block AIR = Blocks.AIR;
    private LegacyBlocks() {}

    static final class Events {
        static final java.lang.reflect.Field QUEUE = com.nobodiiiii.nexus.bridge.NativeField.find("block events",WorldServer.class,
            "blockEventQueue","field_147490_S");
    }

    static void checkEvents(WorldServer world, com.nobodiiiii.nexus.box.BlockBoxManifest manifest)
            throws IOException {
        com.nobodiiiii.nexus.box.PendingBlockEvents.check(world,Events.QUEUE,net.minecraft.block.BlockEventData.class,
            e -> com.nobodiiiii.nexus.zone.ZoneCells.pack(e.getPosition().getX(),e.getPosition().getY(),e.getPosition().getZ()),manifest);
    }

    static boolean material(WorldServer world,int x,int y,int z,int code) {
        if (code == 0) return true;
        Block block = Block.getBlockById(code >> 4);
        if (block == null) return false;
        IBlockState state = block.getStateFromMeta(code & 15);
        return com.nobodiiiii.nexus.box.BlockOperation.independent(state.isFullCube(),
            state.getPushReaction()==net.minecraft.block.material.EnumPushReaction.NORMAL
                && state.getBlockHardness(world,new BlockPos(x,y,z))>=0,
            !state.getMaterial().isLiquid(), !state.canProvidePower(), block.hasTileEntity(state));
    }

    static Set<String> keys(NBTTagCompound data) { return data.getKeySet(); }
    static String name(Block block) { return String.valueOf(block.getRegistryName()); }
    static Iterable<?> registry() { return Block.REGISTRY; }
    static java.util.Map<String,String> mods() {
        java.util.Map<String,String> values = new java.util.TreeMap<>();
        for (net.minecraftforge.fml.common.ModContainer mod : net.minecraftforge.fml.common.Loader.instance().getActiveModList())
            values.put(mod.getModId(),mod.getVersion());
        return values;
    }

    static Block registered(String name) { return Block.getBlockFromName(name); }

    static void pending(WorldServer w, int cx, int cz, com.nobodiiiii.nexus.zone.ZoneSpatialIndex area,
                        com.nobodiiiii.nexus.zone.ZoneCells.Builder result) {
        java.util.List<net.minecraft.world.NextTickListEntry> pending = w.getPendingBlockUpdates(chunk(w,cx,cz),false);
        if (pending == null) return;
        for (net.minecraft.world.NextTickListEntry tick : pending) {
            BlockPos p = tick.position;
            if (area.owns(p.getX(),p.getY(),p.getZ())) result.set(ZoneCells.pack(p.getX(),p.getY(),p.getZ()),true);
        }
    }

    static boolean loaded(WorldServer w, int cx, int cz) { return w.getChunkProvider().getLoadedChunk(cx, cz) != null; }
    static Chunk chunk(WorldServer w, int cx, int cz) { return w.getChunk(cx, cz); }
    static Iterable<TileEntity> tiles(Chunk chunk) { return chunk.getTileEntityMap().values(); }
    static long position(TileEntity tile) { BlockPos pos = tile.getPos(); return ZoneCells.pack(pos.getX(), pos.getY(), pos.getZ()); }
    static void dirty(Chunk chunk) { chunk.markDirty(); }
    static Block block(WorldServer w, int x, int y, int z) { return stored(w,new BlockPos(x, y, z)).getBlock(); }
    static int meta(WorldServer w, int x, int y, int z) {
        IBlockState state = stored(w,new BlockPos(x, y, z));
        return state.getBlock().getMetaFromState(state);
    }
    static boolean opaque(WorldServer w, int x, int y, int z) { return stored(w,new BlockPos(x, y, z)).isOpaqueCube(); }
    static TileEntity tile(WorldServer w, int x, int y, int z) { return w.getTileEntity(new BlockPos(x, y, z)); }
    static boolean variant(Block block, int meta) {
        return block.getMetaFromState(block.getStateFromMeta(meta)) == meta;
    }
    static boolean acceptsMetadata(Block block,int meta) { return supports(block,meta); }
    static boolean supports(Block block, int meta) {
        IBlockState state = block.getStateFromMeta(meta);
        return block.getMetaFromState(state) == meta && !block.hasTileEntity(state);
    }
    static void replace(WorldServer w, int x, int y, int z, Block next, int meta) throws IOException {
        BlockPos pos = new BlockPos(x, y, z);
        if (stored(w,pos).getBlock() != next) w.removeTileEntity(pos);
        IBlockState state = next.getStateFromMeta(meta);
        if (!w.setBlockState(pos, state, 2 | 16 | 32) && stored(w,pos) != state)
            throw new IOException("无法写入原生时区方块 " + pos);
    }
    static boolean hasEntity(Block block, int meta) { return block.hasTileEntity(block.getStateFromMeta(meta)); }

    // A 1.12 AABB can intersect the collection bounds even with zero height.
    // Match Shapes.create on both modern receivers before rounding to wire floats.
    static boolean emptyShape(AxisAlignedBB box) {
        final double epsilon = 1.0E-7;
        return box.maxX - box.minX < epsilon || box.maxY - box.minY < epsilon || box.maxZ - box.minZ < epsilon;
    }

    static ProxyBlockFlags meshLiquid(IBlockState state) {
        Material m = state.getMaterial();
        if (m != Material.WATER && m != Material.LAVA) return null;
        // The native corner sampler reads LEVEL. Other metadata can describe
        // unrelated state even for blocks with a liquid material.
        Integer level = (Integer) state.getProperties().get(net.minecraft.block.BlockLiquid.LEVEL);
        return level == null ? null : ProxyBlockFlags.liquid(m == Material.LAVA, level);
    }

    static ProxyBlockFlags flags(WorldServer w, int x, int y, int z, boolean boundary) {
        BlockPos pos = new BlockPos(x, y, z);
        IBlockState state = stored(w,pos);
        Block b = state.getBlock();
        if (b == AIR || b == LegacyContent.PROXY || b.isAir(state, w, pos)) return ProxyBlockFlags.AIR;
        Material m = state.getMaterial();
        if (m == Material.WATER || m == Material.LAVA) return ProxyBlockFlags.liquid(m == Material.LAVA, b.getMetaFromState(state));
        AxisAlignedBB a = state.getCollisionBoundingBox(w, pos);
        CollisionShape shape = a == null || emptyShape(a) ? CollisionShape.PASSABLE :
            a.maxY <= .5 ? CollisionShape.SLAB_BOTTOM : a.minY >= .5 ? CollisionShape.SLAB_TOP : CollisionShape.FULL;
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, shape, state.getLightOpacity(w, pos) >= 15,
            Math.max(0, Math.min(15, state.getLightValue(w, pos))), 0);
    }
}
