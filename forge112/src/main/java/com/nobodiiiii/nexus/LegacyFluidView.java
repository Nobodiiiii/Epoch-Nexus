package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraftforge.fluids.FluidRegistry;

import java.lang.ref.WeakReference;

/** Only BlockFluidRenderer reads these neighbours. The compiler still selects
 * draw calls from its own ChunkCache, with no second mesh for a foreign cell. */
final class LegacyFluidView implements IBlockAccess {
    private static final ThreadLocal<WeakReference<LegacyFluidView>> LAST = new ThreadLocal<>();
    private final IBlockAccess region;
    private final OpticalSnapshot snapshot;

    private static final class Samples {
        static final IBlockState[] WATER = levels(FluidRegistry.WATER.getBlock());
        static final IBlockState[] LAVA = levels(FluidRegistry.LAVA.getBlock());

        private static IBlockState[] levels(net.minecraft.block.Block block) {
            IBlockState[] states = new IBlockState[9];
            for (int i = 0; i < states.length; i++) states[i] = block.getStateFromMeta(i);
            return states;
        }
    }

    private LegacyFluidView(IBlockAccess region, OpticalSnapshot snapshot) {
        this.region = region;
        this.snapshot = snapshot;
    }

    static IBlockAccess forMeshing(IBlockAccess region, BlockPos pos) {
        LegacyWorld server = LegacyHooks.integrated();
        LegacyBox box = server == null ? null : server.box;
        if (box == null) return region;
        OpticalSnapshot snapshot = ZoneWorld.opticalSnapshot(server.level);
        if (snapshot == null || !snapshot.active() || snapshot.layout() != box.manifest().layoutRevision()
                || !snapshot.bounds().crossesMeshBoundary(pos.getX(),pos.getY(),pos.getZ())) return region;
        WeakReference<LegacyFluidView> ref = LAST.get();
        LegacyFluidView view = ref == null ? null : ref.get();
        if (view == null || view.region != region || view.snapshot != snapshot) {
            if (LegacyOptics.resolveWorld(region) != server.level) return region;
            view = new LegacyFluidView(region, snapshot);
            LAST.set(new WeakReference<>(view));
        }
        return view;
    }

    private OpticalCell sample(BlockPos pos) {
        return snapshot.cell(pos.getX(),pos.getY(),pos.getZ(),null);
    }

    @Override public IBlockState getBlockState(BlockPos pos) {
        OpticalCell cell = sample(pos);
        if (cell == null) return region.getBlockState(pos);
        ProxyBlockFlags liquid = cell.liquid();
        if (liquid != null)
            return (liquid.fluid() == ProxyBlockFlags.Fluid.LAVA ? Samples.LAVA : Samples.WATER)[liquid.level()];
        if (cell.solidRender()) return Blocks.STONE.getDefaultState();
        return cell.solid() ? LegacyContent.PROXY.getDefaultState() : Blocks.AIR.getDefaultState();
    }

    @Override public boolean isAirBlock(BlockPos pos) {
        OpticalCell cell = sample(pos);
        return cell == null ? region.isAirBlock(pos) : cell.isAir();
    }
    @Override public int getCombinedLight(BlockPos pos, int light) { return region.getCombinedLight(pos,light); }
    @Override public TileEntity getTileEntity(BlockPos pos) { return region.getTileEntity(pos); }
    @Override public Biome getBiome(BlockPos pos) { return region.getBiome(pos); }
    @Override public WorldType getWorldType() { return region.getWorldType(); }
    @Override public int getStrongPower(BlockPos pos, EnumFacing face) { return region.getStrongPower(pos,face); }
    @Override public boolean isSideSolid(BlockPos pos, EnumFacing face, boolean fallback) {
        return region.isSideSolid(pos,face,fallback);
    }
}
