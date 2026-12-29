package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class ProxyFlagsExtractor {
    private static final ProxyBlockFlags INTERIOR_WATER = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
        ProxyBlockFlags.CollisionShape.EMPTY, false, 0, 0);
    private static final ProxyBlockFlags INTERIOR_LAVA = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY,
        ProxyBlockFlags.CollisionShape.EMPTY, false, 15, 0);

    private ProxyFlagsExtractor() {}

    public static ProxyBlockFlags extract(ServerLevel level, BlockPos pos, ZoneBounds bounds) {
        return extract(level, pos, bounds, level.getBlockState(pos));
    }

    static ProxyBlockFlags extract(ServerLevel level, BlockPos pos, ZoneBounds bounds, BlockState state) {
        if (state.isAir()) return ProxyBlockFlags.AIR;
        if (state.getBlock() instanceof ZoneProxyBlock) throw new IllegalArgumentException("不能采集对侧占位方块");
        // A level change deep inside a volume cannot affect the other side's mesh.
        // Plain liquid cells have no collision, selection or inventory to resample.
        var liquid = liquid(state, pos, bounds);
        if (liquid != null) return liquid;
        var collision = state.getCollisionShape(level, pos);
        return flags(state, collision, collision.isEmpty() && !state.getShape(level, pos).isEmpty(),
            state.getLightBlock(level, pos), state.getLightEmission(level, pos), 0);
    }

    static ProxyBlockFlags liquid(BlockState state, BlockPos pos, ZoneBounds bounds) {
        if (!(state.getBlock() instanceof LiquidBlock) || state.hasBlockEntity()) return null;
        var sample = meshLiquid(state);
        if (sample == null || bounds.isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ())) return sample;
        return sample.fluid() == ProxyBlockFlags.Fluid.LAVA ? INTERIOR_LAVA : INTERIOR_WATER;
    }

    /** Includes contained fluids. Let the native fluid define its block level. */
    public static ProxyBlockFlags meshLiquid(BlockState state) {
        var fluid = state.getFluidState();
        if (fluid.isEmpty()) return null;
        boolean lava = Fluids.LAVA.isSame(fluid.getType());
        if (!lava && !Fluids.WATER.isSame(fluid.getType())) return null;
        var block = state.getBlock() instanceof LiquidBlock ? state : fluid.createLegacyBlock();
        return block.hasProperty(LiquidBlock.LEVEL) ? ProxyBlockFlags.liquid(lava, block.getValue(LiquidBlock.LEVEL)) : null;
    }

    public static ProxyBlockFlags flags(BlockState state, VoxelShape collision, boolean selectable,
                                        int lightBlock, int emission, int capabilities) {
        if (state.isAir()) return ProxyBlockFlags.AIR;
        ProxyBlockFlags.CollisionShape shape;
        if (collision == Shapes.block()) {
            shape = ProxyBlockFlags.CollisionShape.FULL;
        } else if (collision.isEmpty()) {
            shape = selectable ? ProxyBlockFlags.CollisionShape.PASSABLE : ProxyBlockFlags.CollisionShape.EMPTY;
        } else if (same(collision, ZoneProxyBlock.Shape.SLAB_BOTTOM.collision)) {
            shape = ProxyBlockFlags.CollisionShape.SLAB_BOTTOM;
        } else if (same(collision, ZoneProxyBlock.Shape.SLAB_TOP.collision)) {
            shape = ProxyBlockFlags.CollisionShape.SLAB_TOP;
        } else {
            // A conservative collision shape for irregular fences, stairs and custom mod models.
            shape = ProxyBlockFlags.CollisionShape.FULL;
        }
        var fluid = state.getFluidState();
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, shape, lightBlock >= 15, emission, capabilities,
            !fluid.isEmpty() && Fluids.WATER.isSame(fluid.getType())
                ? ProxyBlockFlags.Fluid.WATERLOGGED : ProxyBlockFlags.Fluid.NONE, 0);
    }

    private static boolean same(VoxelShape a, VoxelShape b) { return !Shapes.joinIsNotEmpty(a, b, BooleanOp.NOT_SAME); }

}
