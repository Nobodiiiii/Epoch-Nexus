package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxyBlockFlags.CollisionShape;
import net.minecraft.block.*;
import net.minecraft.fluid.FluidState;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.tags.FluidTags;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.Direction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.shapes.VoxelShape;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.chunk.Chunk;
import java.io.IOException;
import java.util.Set;

final class LegacyBlocks {
    static Runnable restorePoint(ServerWorld world,long at) {
        net.minecraftforge.common.util.BlockSnapshot snapshot = world.capturedBlockSnapshots.get(world.capturedBlockSnapshots.size()-1);
        if (snapshot.getPos().asLong()!=at) throw new IllegalStateException("Placement snapshot changed");
        return () -> {
            boolean prior = world.restoringBlockSnapshots;
            world.restoringBlockSnapshots = true;
            try {
                if (stored(world,snapshot.getPos())!=snapshot.getReplacedBlock() && !snapshot.restore(true,false))
                    throw new IllegalStateException("Cannot restore captured block "+snapshot.getPos());
            } finally { world.restoringBlockSnapshots = prior; }
        };
    }

    static BlockState stored(ServerWorld world,BlockPos pos) {
        ZoneWorld owner=ZoneWorld.of(world);
        if (owner==null) return world.getBlockState(pos);
        owner.raw++;
        try { return world.getBlockState(pos); }
        finally { owner.raw--; }
    }

    static final Block AIR = Blocks.AIR;
    private LegacyBlocks() {}

    static final class Events {
        static final java.lang.reflect.Field QUEUE = com.nobodiiiii.nexus.bridge.NativeField.find("block events",ServerWorld.class,
            "blockEvents","field_147490_S");
    }

    static void checkEvents(ServerWorld world, com.nobodiiiii.nexus.box.BlockBoxManifest manifest)
            throws IOException {
        com.nobodiiiii.nexus.box.PendingBlockEvents.check(world,Events.QUEUE,net.minecraft.block.BlockEventData.class,
            e -> e.getPos().asLong(),manifest);
    }

    static boolean material(ServerWorld world,int x,int y,int z,int code) {
        if (code == 0) return true;
        BlockState state = Block.stateById(code);
        BlockPos pos = new BlockPos(x,y,z);
        return com.nobodiiiii.nexus.box.BlockOperation.independent(state.isCollisionShapeFullBlock(world,pos),
            state.getPistonPushReaction()==net.minecraft.block.material.PushReaction.NORMAL
                && state.getDestroySpeed(world,pos)>=0,
            state.getFluidState().isEmpty(), !state.isSignalSource(), state.hasTileEntity());
    }
    static Set<String> keys(CompoundNBT data) { return data.getAllKeys(); }
    static String name(Block block) { return String.valueOf(block.getRegistryName()); }
    static Iterable<?> registry() { return net.minecraftforge.registries.ForgeRegistries.BLOCKS; }
    static java.util.Map<String,String> mods() {
        java.util.Map<String,String> values = new java.util.TreeMap<>();
        for (net.minecraftforge.forgespi.language.IModInfo mod : net.minecraftforge.fml.ModList.get().getMods())
            values.put(mod.getModId(),mod.getVersion().toString());
        return values;
    }

    static void pending(ServerWorld w, int cx, int cz, com.nobodiiiii.nexus.zone.ZoneSpatialIndex area,
                        com.nobodiiiii.nexus.zone.ZoneCells.Builder result) {
        net.minecraft.util.math.ChunkPos key = new net.minecraft.util.math.ChunkPos(cx,cz);
        for (net.minecraft.world.NextTickListEntry<?> tick : w.getBlockTicks().fetchTicksInChunk(key,false,false)) {
            BlockPos p = tick.pos;
            if (area.owns(p.getX(),p.getY(),p.getZ())) result.set(p.asLong(),true);
        }
        for (net.minecraft.world.NextTickListEntry<?> tick : w.getLiquidTicks().fetchTicksInChunk(key,false,false)) {
            BlockPos p = tick.pos;
            if (area.owns(p.getX(),p.getY(),p.getZ())) result.set(p.asLong(),true);
        }
    }

    static boolean loaded(ServerWorld w, int x, int z) { return w.getChunkSource().getChunkNow(x,z) != null; }
    static Chunk chunk(ServerWorld w, int x, int z) { return w.getChunk(x,z); }
    static Iterable<TileEntity> tiles(Chunk chunk) { return chunk.getBlockEntities().values(); }
    static long position(TileEntity tile) { return tile.getBlockPos().asLong(); }
    static void dirty(Chunk chunk) { chunk.markUnsaved(); }
    static Block block(ServerWorld w, int x, int y, int z) { return w.getBlockState(new BlockPos(x,y,z)).getBlock(); }
    static int meta(ServerWorld w, int x, int y, int z) {
        BlockState state = w.getBlockState(new BlockPos(x,y,z));
        return state.getBlock() == LegacyContent.PROXY ? state.getValue(LegacyContent.CODE) : Block.getId(state);
    }
    static boolean opaque(ServerWorld w, int x, int y, int z) {
        BlockPos pos = new BlockPos(x,y,z);
        return w.getBlockState(pos).isSolidRender(w,pos);
    }
    static TileEntity tile(ServerWorld w, int x, int y, int z) { return w.getBlockEntity(new BlockPos(x,y,z)); }
    static boolean hasEntity(Block b, int meta) { return Block.stateById(meta).hasTileEntity(); }
    static void replace(ServerWorld w, int x, int y, int z, Block block, int meta) throws IOException {
        BlockPos pos = new BlockPos(x,y,z);
        BlockState next = block == LegacyContent.PROXY ? block.defaultBlockState().setValue(LegacyContent.CODE,meta)
            : block == AIR ? AIR.defaultBlockState() : Block.stateById(meta);
        if (next.getBlock() != block) throw new IOException("Invalid native state " + meta);
        if (w.getBlockState(pos).getBlock() != block) w.removeBlockEntity(pos);
        if (!w.setBlock(pos,next,2 | 16 | 32) && w.getBlockState(pos) != next) throw new IOException("无法写入原生方块 " + pos);
    }
    static ProxyBlockFlags meshLiquid(BlockState state) {
        FluidState fluid=state.getFluidState();
        if (fluid.isEmpty()) return null;
        boolean lava=net.minecraft.fluid.Fluids.LAVA.isSame(fluid.getType());
        if (!lava && !net.minecraft.fluid.Fluids.WATER.isSame(fluid.getType())) return null;
        BlockState block=state.getBlock() instanceof FlowingFluidBlock ? state : fluid.createLegacyBlock();
        return block.hasProperty(FlowingFluidBlock.LEVEL) ? ProxyBlockFlags.liquid(lava,block.getValue(FlowingFluidBlock.LEVEL)) : null;
    }

    static ProxyBlockFlags flags(ServerWorld w, int x, int y, int z, boolean boundary) {
        BlockPos pos = new BlockPos(x,y,z);
        BlockState state = w.getBlockState(pos);
        if (state.isAir() || state.getBlock() == LegacyContent.PROXY) return ProxyBlockFlags.AIR;
        FluidState fluid = state.getFluidState();
        if (state.getBlock() instanceof FlowingFluidBlock && !state.hasTileEntity()) {
            ProxyBlockFlags sample=meshLiquid(state);
            if (sample!=null) return sample;
        }
        VoxelShape bounds = state.getCollisionShape(w,pos);
        CollisionShape shape = bounds.isEmpty() ? CollisionShape.PASSABLE :
            bounds.max(Direction.Axis.Y) <= .5 ? CollisionShape.SLAB_BOTTOM :
            bounds.min(Direction.Axis.Y) >= .5 ? CollisionShape.SLAB_TOP : CollisionShape.FULL;
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,shape,state.getLightBlock(w,pos) >= 15,
            Math.max(0,Math.min(15,state.getLightValue(w,pos))),0,
            fluid.is(FluidTags.WATER) ? ProxyBlockFlags.Fluid.WATERLOGGED : ProxyBlockFlags.Fluid.NONE,0);
    }
}
