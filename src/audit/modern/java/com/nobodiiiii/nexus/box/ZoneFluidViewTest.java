package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.client.renderer.block.LiquidBlockRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.shapes.Shapes;

/** Exercise the actual Forge fluid face predicates without starting a game. */
public final class ZoneFluidViewTest {
    private static final BlockPos EDGE = new BlockPos(15, 62, 5);
    private static final BlockPos CORE = new BlockPos(12, 62, 5);
    private static final ZoneBounds BOX = ZoneBounds.blockBox(10, 60, 3, 15, 64, 7);

    private static final class Region implements BlockAndTintGetter {
        BlockState sample;
        public BlockState getBlockState(BlockPos pos) { return sample; }
        public FluidState getFluidState(BlockPos pos) { return sample.getFluidState(); }
        public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        public int getHeight() { return 384; }
        public int getMinBuildHeight() { return -64; }
        public float getShade(Direction face, boolean shade) { return 1; }
        public LevelLightEngine getLightEngine() { throw new AssertionError(); }
        public int getBlockTint(BlockPos pos, ColorResolver color) { return 0; }
    }

    public static void verify(ZoneProxyBlock block) throws Exception {
        Region region = new Region();
        var previous = BlockBoxWorldStore.meshBounds;
        try {
            BlockBoxWorldStore.meshBounds = null;
            check(ZoneFluidView.forMeshing(region, EDGE) == region, "Inactive mesh fast path");
            BlockBoxWorldStore.meshBounds = BOX;
            check(ZoneFluidView.forMeshing(region, CORE) == region
                && ZoneFluidView.forMeshing(region, EDGE.east(2)) == region, "Interior and distant mesh fast paths");
            var view = ZoneFluidView.forMeshing(region, EDGE.east());
            check(view != region && ZoneFluidView.forMeshing(region, EDGE) != region, "Both sides of the section seam");
            var parts = new java.util.ArrayList<ZoneBounds>();
            for (int i = 0; i < 64; i++) parts.add(ZoneBounds.blockBox(i * 32, 60, 0, i * 32 + 15, 64, 15));
            BlockBoxWorldStore.meshBounds = ZoneBounds.union(parts);
            var end = new BlockPos(63 * 32, 62, 4);
            var last = ZoneFluidView.forMeshing(region, end);
            check(last != region && ZoneFluidView.forMeshing(region, end.south()) == last
                && ZoneFluidView.forMeshing(region, end.east(2)) == region
                && ZoneFluidView.forMeshing(region, end.west(5)) == region
                && ZoneFluidView.forMeshing(region, end.west()) != region, "64th part, region reuse and section changes");
            var extra = new BlockPos(63 * 32 + 2, 70, 4);
            BlockBoxWorldStore.meshBounds = BlockBoxWorldStore.meshBounds.withCells(
                com.nobodiiiii.nexus.zone.ZoneCells.EMPTY.with(extra.asLong(), true));
            check(ZoneFluidView.forMeshing(region, extra.east()) != region, "Sparse fluid neighbour after the 64th part");
            BlockBoxWorldStore.meshBounds = BOX;
            check(ZoneFluidView.forMeshing(region, end) == region, "A geometry edit retires the previous section filter");
            var stone = Blocks.STONE.defaultBlockState();
            var slab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.WATERLOGGED, true);
            var water = Blocks.WATER.defaultBlockState();
            var lava = Blocks.LAVA.defaultBlockState();
            // Standalone registry bootstrap does not run the client state cache pass.
            for (var state : new BlockState[]{water, lava, stone, slab, Blocks.AIR.defaultBlockState()}) state.initCache();
            for (var source : new BlockState[]{water, lava}) {
                var interior = ProxyFlagsExtractor.liquid(source, CORE, BOX);
                for (int level = 0; level <= 15; level++) {
                    var nativeState = source.setValue(LiquidBlock.LEVEL, level);
                    nativeState.initCache();
                    var flags = ProxyFlagsExtractor.liquid(nativeState, EDGE, BOX);
                    check(ProxyFlagsExtractor.liquid(nativeState, CORE, BOX) == interior
                        && flags == ProxyFlagsExtractor.liquid(nativeState, EDGE.east(), BOX), "Sync levels only at seams");
                    var proxy = block.projection(ProxyBlockFlags.unpack(flags.pack()), true, false);
                    proxy.initCache();
                    region.sample = proxy;
                    check(region.getFluidState(EDGE).isEmpty() && !proxy.canOcclude()
                        && proxy.getLightEmission() == source.getLightEmission()
                        && ZoneProxyBlock.flags(proxy, 0).equals(flags), "Dry physical proxy and reload");
                    check(view.getFluidState(EDGE) == nativeState.getFluidState()
                        && view.getBlockState(EDGE.above().north()).getFluidState() == nativeState.getFluidState(),
                        "Native corner height and flow sample");
                    check(!side(view, source) && side(view, source == water ? lava : water), "Cull only matching liquids");
                    region.sample = proxy.setValue(ZoneProxyBlock.DORMANT, true);
                    check(view.getBlockState(EDGE) == region.sample && view.getFluidState(EDGE).isEmpty(), "Dormant proxy");
                }
            }
            var bank = ProxyFlagsExtractor.flags(stone, Shapes.block(), true, 15, 0, 0);
            region.sample = block.projection(bank, true, false);
            check(!side(view, water) && !side(view, lava) && !region.sample.canOcclude(), "Cull bank only for liquid mesh");
            var wet = ProxyFlagsExtractor.flags(slab, ZoneProxyBlock.Shape.SLAB_BOTTOM.collision, true, 0, 7, 7);
            region.sample = block.projection(wet, true, false);
            check(!side(view, water) && view.getBlockState(EDGE) == slab && region.sample.getValue(ZoneProxyBlock.HAS_CAP)
                && region.sample.getLightEmission() == 7 && ZoneProxyBlock.flags(region.sample, 7).equals(wet), "Waterlogged proxy");
            region.sample = Blocks.AIR.defaultBlockState();
            check(side(view, water) && side(view, lava), "An exposed waterfall must stay visible");
            System.out.println("PASS liquid mesh neighbours, native side occlusion, levels, dormancy and real waterfalls");
        } finally {
            BlockBoxWorldStore.meshBounds = previous;
        }
    }

    private static boolean side(BlockAndTintGetter view, BlockState state) throws Exception {
        var fluid = state.getFluidState();
        var neighbour = view.getBlockState(EDGE);
        if (!LiquidBlockRenderer.shouldRenderFace(view, EDGE.west(), fluid, state, Direction.EAST, neighbour.getFluidState()))
            return false;
        var occluded = LiquidBlockRenderer.class.getDeclaredMethod("isFaceOccludedByNeighbor", BlockGetter.class,
            BlockPos.class, Direction.class, float.class, BlockState.class);
        occluded.setAccessible(true);
        return !(boolean) occluded.invoke(null, view, EDGE.west(), Direction.EAST, fluid.getOwnHeight(), neighbour);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private ZoneFluidViewTest() {}
}
