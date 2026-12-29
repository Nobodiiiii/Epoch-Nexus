package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxySections;
import com.nobodiiiii.nexus.terrain.OpticalCell;
import com.nobodiiiii.nexus.terrain.OpticalSnapshot;
import net.minecraft.block.*;
import net.minecraft.fluid.FluidState;
import net.minecraft.state.properties.SlabType;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.Direction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockDisplayReader;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.lighting.WorldLightManager;

import java.lang.ref.WeakReference;

/** Only the liquid tessellator receives corner samples. The chunk builder
 * still uses its native palette to decide which cells emit a mesh. */
final class LegacyFluidView implements IBlockDisplayReader {
    private static final ThreadLocal<WeakReference<LegacyFluidView>> LAST=new ThreadLocal<>();
    private final IBlockDisplayReader region;
    private final OpticalSnapshot snapshot;
    private final ProxySections faces;

    private LegacyFluidView(IBlockDisplayReader region,OpticalSnapshot snapshot,ProxySections faces) {
        this.region=region;
        this.snapshot=snapshot;
        this.faces=faces;
    }

    static IBlockDisplayReader forMeshing(IBlockDisplayReader region,BlockPos pos) {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyBox box=server==null ? null : server.box;
        if (box==null || !box.manifest().bounds().crossesMeshBoundary(pos.getX(),pos.getY(),pos.getZ())) return region;
        OpticalSnapshot snapshot=LegacyOptics.snapshot(region);
        if (snapshot==null || snapshot.layout()!=box.manifest().layoutRevision()) return region;
        WeakReference<LegacyFluidView> ref=LAST.get();
        LegacyFluidView view=ref==null ? null : ref.get();
        if (view==null || view.region!=region || view.snapshot!=snapshot || view.faces!=box.pages) {
            view=new LegacyFluidView(region,snapshot,box.pages);
            LAST.set(new WeakReference<>(view));
        }
        return view;
    }

    private static final class Samples {
        static final BlockState[] WATER=levels(Blocks.WATER.defaultBlockState());
        static final BlockState[] LAVA=levels(Blocks.LAVA.defaultBlockState());
        static final BlockState BOTTOM=Blocks.STONE_SLAB.defaultBlockState();
        static final BlockState TOP=BOTTOM.setValue(SlabBlock.TYPE,SlabType.TOP);
        static final BlockState WET_BOTTOM=BOTTOM.setValue(SlabBlock.WATERLOGGED,true);
        static final BlockState WET_TOP=TOP.setValue(SlabBlock.WATERLOGGED,true);
        private static BlockState[] levels(BlockState source) {
            BlockState[] samples=new BlockState[16];
            for (int i=0;i<samples.length;i++) samples[i]=source.setValue(FlowingFluidBlock.LEVEL,i);
            return samples;
        }
    }

    @Override public BlockState getBlockState(BlockPos pos) {
        int x=pos.getX(),y=pos.getY(),z=pos.getZ();
        OpticalCell cell=snapshot.cell(x,y,z,null);
        if (cell==null) return region.getBlockState(pos);
        if (cell.isAir()) return Blocks.AIR.defaultBlockState();
        ProxyBlockFlags liquid=cell.liquid();
        if (cell.solidRender() && liquid==null) return Blocks.STONE.defaultBlockState();
        int packed=cell.solid() ? faces.cached(x,y,z) : 0;
        if (packed!=0) {
            ProxyBlockFlags flags=ProxyBlockFlags.unpack(packed);
            if (liquid==null || flags.fluid()==ProxyBlockFlags.Fluid.WATERLOGGED
                    && liquid.fluid()==ProxyBlockFlags.Fluid.WATER && liquid.level()==0) {
                if (flags.collisionShape()==ProxyBlockFlags.CollisionShape.SLAB_BOTTOM)
                    return liquid==null ? Samples.BOTTOM : Samples.WET_BOTTOM;
                if (flags.collisionShape()==ProxyBlockFlags.CollisionShape.SLAB_TOP)
                    return liquid==null ? Samples.TOP : Samples.WET_TOP;
            }
        }
        if (liquid!=null) return (liquid.fluid()==ProxyBlockFlags.Fluid.LAVA ? Samples.LAVA : Samples.WATER)[liquid.level()];
        return cell.solid() ? Blocks.GLASS.defaultBlockState() : Blocks.AIR.defaultBlockState();
    }

    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public TileEntity getBlockEntity(BlockPos pos) { return region.getBlockEntity(pos); }
    @Override public WorldLightManager getLightEngine() { return region.getLightEngine(); }
    @Override public float getShade(Direction face,boolean shade) { return region.getShade(face,shade); }
    @Override public int getBlockTint(BlockPos pos,ColorResolver resolver) { return region.getBlockTint(pos,resolver); }
}
