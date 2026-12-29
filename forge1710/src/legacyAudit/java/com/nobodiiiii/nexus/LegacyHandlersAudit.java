package com.nobodiiiii.nexus;

import net.minecraft.inventory.InventoryBasic;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.TileFluidHandler;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.block.Block;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;
import java.lang.reflect.Proxy;

final class LegacyHandlersAudit {
    static void run() throws Exception {
        NativeBiomeAudit.run();
        offsetModel();
        if (!LegacyInput.remoteBlock(new ItemStack(LegacyContent.STORED), false)
                || !LegacyInput.remoteBlock(new ItemStack(net.minecraft.init.Blocks.stone), true)
                || LegacyInput.remoteBlock(new ItemStack(net.minecraft.init.Blocks.stone), false)
                || LegacyInput.remoteBlock(new ItemStack(LegacyContent.AREA), true)
                || LegacyInput.remoteBlock(new ItemStack(LegacyContent.CHUNK), true)
                || LegacyInput.remoteBlock(null, true))
            throw new AssertionError("Stored and selected native blocks must use the placement path");
        System.out.println("PASS 1.7.10 stored item and selected-version placement routing");
        LegacyNativeAudit.resources(new InventoryBasic("boundary", false, 2), new TileFluidHandler(), null);
    }

    private static void offsetModel() {
        Block grass = net.minecraft.init.Blocks.tallgrass;
        IBlockAccess world = (IBlockAccess)Proxy.newProxyInstance(IBlockAccess.class.getClassLoader(),
            new Class<?>[]{IBlockAccess.class},(proxy,method,args)->method.getReturnType()==Block.class ? grass : 0);
        IIcon texture = (IIcon)Proxy.newProxyInstance(IIcon.class.getClassLoader(),
            new Class<?>[]{IIcon.class},(proxy,method,args)->0f);
        RenderBlocks renderer = new RenderBlocks(world) {
            @Override public IIcon getBlockIconFromSideAndMetadata(Block block, int side, int meta) { return texture; }
        };
        // Native random displacement and both crossed quads, without issuing a display draw.
        Tessellator out = Tessellator.instance;
        out.startDrawingQuads();
        renderer.renderCrossedSquares(grass,-1,63,0);
        int[] data = out.getVertexState(0,0,0).getRawBuffer();
        ZoneBounds box = ZoneBounds.blockBox(-1,63,0,-1,63,0);
        ZoneModelGeometry.configure(box,true,(x,y,z)->{});
        try {
            LegacyNative.beginModel(renderer,grass,-1,63,0);
            for (int i=0; i<data.length; i+=8)
                LegacyNative.modelVertex(Float.intBitsToFloat(data[i]), Float.intBitsToFloat(data[i+1]), Float.intBitsToFloat(data[i+2]));
            LegacyNative.endModel();
            if (data.length!=128 || ZoneModelGeometry.snapshot(box,true,(x,y,z,s)->(Integer)s==(Block.getIdFromBlock(grass)<<4)).length!=1)
                throw new AssertionError("Classic native offset range");
            System.out.println("PASS 1.7.10 native displaced crossed grass quads");
        } finally { ZoneModelGeometry.reset(); }
    }
}
