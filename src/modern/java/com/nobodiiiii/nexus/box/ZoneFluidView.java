package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernOptics;
import com.nobodiiiii.nexus.ZoneWorld;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.lang.ref.WeakReference;

/**
 * Only the native liquid tessellator sees these neighbours. The chunk compiler
 * still sees an empty fluid at the proxy itself, so only the owner emits a mesh.
 */
public final class ZoneFluidView implements BlockAndTintGetter {
    // One immutable view per worker's current region, never a strong reference
    // from a pooled thread to a chunk snapshot or a world after disconnect.
    private static final ThreadLocal<WeakReference<ZoneFluidView>> LAST = new ThreadLocal<>();
    private final BlockAndTintGetter region;
    private final ZoneBounds bounds;
    private final OpticalSnapshot snapshot;
    private final ProxySections faces;
    private final int x0, y0, z0;

    private ZoneFluidView(BlockAndTintGetter region, ZoneBounds bounds, int x, int y, int z) {
        this.region = region;
        this.bounds = bounds;
        var owner = ModernOptics.meshOwner(region);
        var session = BlockBoxWorldStore.session(owner);
        var published = owner == null ? null : ZoneWorld.opticalSnapshot(owner);
        snapshot = published != null && session != null && published.layout() == session.manifest().layoutRevision()
            && published.active() ? published : null;
        faces = snapshot == null ? null : session.sections();
        x0 = x & ~15;
        y0 = y & ~15;
        z0 = z & ~15;
    }

    public static BlockAndTintGetter forMeshing(BlockAndTintGetter region, BlockPos pos) {
        var bounds = BlockBoxWorldStore.meshBounds;
        if (bounds == null) return region;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (!bounds.crossesMeshBoundary(x,y,z)) return region;
        var ref = LAST.get();
        var view = ref == null ? null : ref.get();
        if (view == null || view.region != region || view.bounds != bounds
            || view.x0 != (x & ~15) || view.y0 != (y & ~15) || view.z0 != (z & ~15)) {
            view = new ZoneFluidView(region, bounds, x, y, z);
            LAST.set(new WeakReference<>(view));
        }
        return view;
    }

    private static final class Samples {
        static final BlockState[] WATER = levels(Blocks.WATER.defaultBlockState());
        static final BlockState[] LAVA = levels(Blocks.LAVA.defaultBlockState());
        static final BlockState BOTTOM = Blocks.STONE_SLAB.defaultBlockState();
        static final BlockState TOP = BOTTOM.setValue(SlabBlock.TYPE, SlabType.TOP);
        static final BlockState WET_BOTTOM = BOTTOM.setValue(SlabBlock.WATERLOGGED, true);
        static final BlockState WET_TOP = TOP.setValue(SlabBlock.WATERLOGGED, true);

        private static BlockState[] levels(BlockState source) {
            var samples = new BlockState[16];
            for (int i = 0; i < samples.length; i++) samples[i] = source.setValue(LiquidBlock.LEVEL, i);
            return samples;
        }
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        // RenderChunk copies the native palette. Foreign cells are absent there.
        // The optical snapshot covers the entire corner stencil, including diagonals
        // outside the six-face projection. Keep its ownership and level together.
        if (snapshot != null) {
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            var cell = snapshot.cell(x,y,z,null);
            if (cell != null) {
                if (cell.isAir()) return Blocks.AIR.defaultBlockState();
                var liquid = cell.liquid();
                if (cell.solidRender() && liquid == null) return Blocks.STONE.defaultBlockState();
                // Only a solid bank can need the finer slab shape from the face projection.
                int packed = cell.solid() ? faces.cached(x,y,z) : 0;
                if (packed != 0) {
                    var flags = ProxyBlockFlags.unpack(packed);
                    if (liquid == null || flags.fluid() == ProxyBlockFlags.Fluid.WATERLOGGED
                            && liquid.fluid() == ProxyBlockFlags.Fluid.WATER && liquid.level() == 0) {
                        if (flags.collisionShape() == ProxyBlockFlags.CollisionShape.SLAB_BOTTOM)
                            return liquid == null ? Samples.BOTTOM : Samples.WET_BOTTOM;
                        if (flags.collisionShape() == ProxyBlockFlags.CollisionShape.SLAB_TOP)
                            return liquid == null ? Samples.TOP : Samples.WET_TOP;
                    }
                }
                if (liquid != null)
                    return (liquid.fluid() == ProxyBlockFlags.Fluid.LAVA ? Samples.LAVA : Samples.WATER)[liquid.level()];
                return cell.solid() ? Blocks.GLASS.defaultBlockState() : Blocks.AIR.defaultBlockState();
            }
        }
        var state = region.getBlockState(pos);
        if (!(state.getBlock() instanceof ZoneProxyBlock) || state.getValue(ZoneProxyBlock.DORMANT)) return state;
        return switch (state.getValue(ZoneProxyBlock.SHAPE)) {
            case WATER -> Samples.WATER[state.getValue(ZoneProxyBlock.LIGHT)];
            case LAVA -> Samples.LAVA[state.getValue(ZoneProxyBlock.LIGHT)];
            case WET_EMPTY, WET_FULL, WET_PASSABLE -> Samples.WATER[0];
            case WET_SLAB_BOTTOM -> Samples.WET_BOTTOM;
            case WET_SLAB_TOP -> Samples.WET_TOP;
            case SLAB_BOTTOM -> Samples.BOTTOM;
            case SLAB_TOP -> Samples.TOP;
            case FULL -> state.getValue(ZoneProxyBlock.OPAQUE) ? Blocks.STONE.defaultBlockState() : state;
            case EMPTY, PASSABLE -> Blocks.AIR.defaultBlockState();
        };
    }

    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return region.getBlockEntity(pos); }
    @Override public int getHeight() { return region.getHeight(); }
    @Override public int getMinBuildHeight() { return region.getMinBuildHeight(); }
    @Override public LevelLightEngine getLightEngine() { return region.getLightEngine(); }
    @Override public float getShade(Direction face, boolean shade) { return region.getShade(face, shade); }
    @Override public int getBlockTint(BlockPos pos, ColorResolver resolver) { return region.getBlockTint(pos, resolver); }
}
