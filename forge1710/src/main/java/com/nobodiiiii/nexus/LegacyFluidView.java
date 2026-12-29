package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.util.ForgeDirection;
import net.minecraftforge.fluids.FluidRegistry;

import java.lang.ref.WeakReference;

/** Only the native liquid renderer and its corner sampler read these neighbours. The compiler still selects
 * draw calls from its own ChunkCache, with no second mesh for a foreign cell. */
final class LegacyFluidView implements IBlockAccess {
    private static final ThreadLocal<WeakReference<LegacyFluidView>> LAST = new ThreadLocal<>();
    private final IBlockAccess region;
    private final OpticalSnapshot snapshot;

    private LegacyFluidView(IBlockAccess region, OpticalSnapshot snapshot) {
        this.region = region;
        this.snapshot = snapshot;
    }

    static IBlockAccess forMeshing(IBlockAccess region) {
        LegacyWorld server = LegacyHooks.integrated();
        LegacyBox box = server == null ? null : server.box;
        if (box == null) return region;
        OpticalSnapshot snapshot = ZoneWorld.opticalSnapshot(server.level);
        if (snapshot == null || !snapshot.active() || snapshot.layout() != box.manifest().layoutRevision()) return region;
        WeakReference<LegacyFluidView> ref = LAST.get();
        LegacyFluidView view = ref == null ? null : ref.get();
        if (view == null || view.region != region || view.snapshot != snapshot) {
            if (LegacyOptics.resolveWorld(region) != server.level) return region;
            view = new LegacyFluidView(region, snapshot);
            LAST.set(new WeakReference<>(view));
        }
        return view;
    }

    @Override public Block getBlock(int x,int y,int z) {
        OpticalCell cell=snapshot.cell(x,y,z,null);
        if (cell==null) return region.getBlock(x,y,z);
        ProxyBlockFlags liquid=cell.liquid();
        if (liquid!=null)
            return (liquid.fluid()==ProxyBlockFlags.Fluid.LAVA ? FluidRegistry.LAVA : FluidRegistry.WATER).getBlock();
        if (cell.solidRender()) return Blocks.stone;
        return cell.solid() ? LegacyContent.PROXY : Blocks.air;
    }

    @Override public int getBlockMetadata(int x,int y,int z) {
        OpticalCell cell=snapshot.cell(x,y,z,null);
        if (cell==null) return region.getBlockMetadata(x,y,z);
        return cell.liquid()==null ? 0 : cell.liquid().level();
    }
    @Override public boolean isAirBlock(int x,int y,int z) {
        OpticalCell cell=snapshot.cell(x,y,z,null);
        return cell==null ? region.isAirBlock(x,y,z) : cell.isAir();
    }
    @Override public int getLightBrightnessForSkyBlocks(int x,int y,int z,int light) {
        return region.getLightBrightnessForSkyBlocks(x,y,z,light);
    }
    @Override public TileEntity getTileEntity(int x,int y,int z) { return region.getTileEntity(x,y,z); }
    @Override public BiomeGenBase getBiomeGenForCoords(int x,int z) { return region.getBiomeGenForCoords(x,z); }
    @Override public int getHeight() { return region.getHeight(); }
    @Override public boolean extendedLevelsInChunkCache() { return region.extendedLevelsInChunkCache(); }
    @Override public int isBlockProvidingPowerTo(int x,int y,int z,int side) { return region.isBlockProvidingPowerTo(x,y,z,side); }
    @Override public boolean isSideSolid(int x,int y,int z,ForgeDirection face,boolean fallback) {
        return region.isSideSolid(x,y,z,face,fallback);
    }
}
