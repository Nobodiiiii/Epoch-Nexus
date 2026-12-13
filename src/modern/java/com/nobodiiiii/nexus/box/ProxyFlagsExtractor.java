package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

public final class ProxyFlagsExtractor {
    private ProxyFlagsExtractor() {}

    public static ProxyBlockFlags extract(ServerLevel level, BlockPos pos, ZoneBounds bounds) {
        var state = level.getBlockState(pos);
        if (state.isAir()) return ProxyBlockFlags.AIR;
        if (state.getBlock() instanceof ZoneProxyBlock) throw new IllegalArgumentException("不能采集对侧占位方块");
        int capabilities = bounds.isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ()) ? capabilities(level.getBlockEntity(pos)) : 0;
        return flags(state, state.getCollisionShape(level, pos), !state.getShape(level, pos).isEmpty(),
            state.getLightBlock(level, pos), state.getLightEmission(level, pos), capabilities);
    }

    public static ProxyBlockFlags flags(BlockState state, VoxelShape collision, boolean selectable,
                                        int lightBlock, int emission, int capabilities) {
        if (state.isAir()) return ProxyBlockFlags.AIR;
        ProxyBlockFlags.CollisionShape shape;
        if (collision.isEmpty()) {
            shape = selectable ? ProxyBlockFlags.CollisionShape.PASSABLE : ProxyBlockFlags.CollisionShape.EMPTY;
        } else if (same(collision, ZoneProxyBlock.Shape.SLAB_BOTTOM.collision)) {
            shape = ProxyBlockFlags.CollisionShape.SLAB_BOTTOM;
        } else if (same(collision, ZoneProxyBlock.Shape.SLAB_TOP.collision)) {
            shape = ProxyBlockFlags.CollisionShape.SLAB_TOP;
        } else {
            // A conservative collision shape for irregular fences, stairs and custom mod models.
            shape = ProxyBlockFlags.CollisionShape.FULL;
        }
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, shape, lightBlock >= 15, emission, capabilities);
    }

    private static boolean same(VoxelShape a, VoxelShape b) { return !Shapes.joinIsNotEmpty(a, b, BooleanOp.NOT_SAME); }

    private static int capabilities(BlockEntity tile) {
        if (tile == null || tile instanceof ZoneProxyBlockEntity) return 0;
        int mask = capabilities(tile, null, 0);
        for (Direction face : Direction.values()) {
            if (mask == 7) break;
            mask = capabilities(tile, face, mask);
        }
        return mask;
    }

    private static int capabilities(BlockEntity tile, Direction face, int present) {
        if ((present & ProxyBlockFlags.CAP_ITEM) == 0 && tile.getCapability(BoxPlatform.items(), face).isPresent())
            present |= ProxyBlockFlags.CAP_ITEM;
        if ((present & ProxyBlockFlags.CAP_FLUID) == 0 && tile.getCapability(BoxPlatform.fluids(), face).isPresent())
            present |= ProxyBlockFlags.CAP_FLUID;
        if ((present & ProxyBlockFlags.CAP_ENERGY) == 0 && tile.getCapability(BoxPlatform.energy(), face).isPresent())
            present |= ProxyBlockFlags.CAP_ENERGY;
        return present;
    }
}
