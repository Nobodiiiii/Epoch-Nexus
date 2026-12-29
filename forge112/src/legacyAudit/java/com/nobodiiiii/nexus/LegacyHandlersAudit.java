package com.nobodiiiii.nexus;

import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.item.ItemStack;
import net.minecraft.util.NonNullList;
import net.minecraftforge.items.ItemStackHandler;
import net.minecraftforge.energy.EnergyStorage;
import net.minecraftforge.fluids.FluidTank;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.PortGenerations;
import net.minecraftforge.items.wrapper.InvWrapper;

final class LegacyHandlersAudit {
    static void run() throws Exception {
        for (boolean opaque : new boolean[]{true, false}) {
            IBlockState state = LegacyContent.PROXY.getStateFromMeta(LegacyPlatform.proxyShape(1, opaque));
            if (state.isOpaqueCube() || state.getLightOpacity(null, BlockPos.ORIGIN) != (opaque ? 15 : 0))
                throw new AssertionError("Native light opacity must be independent of face culling");
        }
        ownership();
        offsetModel();
        creativeSearch();
        NativeAttackAudit.verify();
        LegacyNativeAudit.resources(new ItemStackHandler(2), new FluidTank(2000), new EnergyStorage(1000));
    }

    private static void ownership() throws Exception {
        class Provider extends net.minecraft.tileentity.TileEntityChest {
            InvWrapper exposed;
            @Override @SuppressWarnings("unchecked")
            public <T> T getCapability(net.minecraftforge.common.capabilities.Capability<T> cap, net.minecraft.util.EnumFacing face) {
                return (T)exposed;
            }
        }
        Provider tile=(Provider)NativeTerrainFixture.allocate(Provider.class);
        PortGenerations devices=new PortGenerations();
        long token=devices.observe(1,tile,1);
        PortGenerations.Handler first=LegacyHandlers.resolve(tile,-1,Kind.ITEM);
        PortGenerations.Handler second=LegacyHandlers.resolve(tile,-1,Kind.ITEM);
        if (first.value()==second.value() || !devices.bind(1,token,-1,Kind.ITEM,first)
                || !devices.bind(1,token,-1,Kind.ITEM,second)) throw new AssertionError("Temporary inventory wrappers");
        devices.revoke(1);
        token=devices.observe(1,tile,1);
        tile.exposed=new InvWrapper(new net.minecraft.inventory.InventoryBasic("one",false,1));
        if (!devices.bind(1,token,-1,Kind.ITEM,LegacyHandlers.resolve(tile,-1,Kind.ITEM))) throw new AssertionError();
        tile.exposed=new InvWrapper(new net.minecraft.inventory.InventoryBasic("two",false,1));
        if (devices.bind(1,token,-1,Kind.ITEM,LegacyHandlers.resolve(tile,-1,Kind.ITEM)))
            throw new AssertionError("Replaced handler inherited an old device lease");
        System.out.println("PASS 1.12.2 temporary wrappers and distinct provider inventories");
    }

    private static void offsetModel() throws Exception {
        ZoneBounds box = ZoneBounds.blockBox(-1,63,0,-1,63,0);
        IBlockState grass = net.minecraft.init.Blocks.TALLGRASS.getDefaultState();
        BufferBuilder out = new BufferBuilder(128);
        out.begin(7,DefaultVertexFormats.BLOCK);
        class Mesh extends BlockRendererDispatcher {
            Mesh() { super(null,null); }
            @Override public boolean renderBlock(IBlockState state, BlockPos pos, net.minecraft.world.IBlockAccess view, BufferBuilder builder) {
                net.minecraft.util.math.Vec3d offset = state.getOffset(view,pos);
                for (int i=0; i<4; i++) builder.pos(15+offset.x+(i==1 || i==2 ? 1 : 0),15+offset.y+(i>=2 ? 1 : 0),offset.z+.5)
                    .color(255,255,255,255).tex(0,0).lightmap(0,0).endVertex();
                return true;
            }
        }
        // Its normal constructor needs an uploaded fluid atlas, absent in the registry-only JVM.
        BlockRendererDispatcher draw = (Mesh)NativeTerrainFixture.allocate(Mesh.class);
        ZoneModelGeometry.configure(box,true,(x,y,z)->{});
        try {
            if (!LegacyNative.emitBlock(draw,grass,new BlockPos(-1,63,0),null,out) || out.getVertexCount()!=4
                    || ZoneModelGeometry.snapshot(box,true,(x,y,z,s)->s==grass).length!=1)
                throw new AssertionError("1.12 native offset range");
            System.out.println("PASS 1.12.2 native grass offset and chunk buffer range");
        } finally { ZoneModelGeometry.reset(); }
    }

    private static void creativeSearch() {
        NonNullList<ItemStack> results = NonNullList.create();
        LegacyContent.AREA.getSubItems(CreativeTabs.SEARCH, results);
        LegacyContent.CHUNK.getSubItems(CreativeTabs.SEARCH, results);
        LegacyContent.STORED.getSubItems(CreativeTabs.SEARCH, results);
        if (results.size() != 2 || results.get(0).getItem() != LegacyContent.AREA
                || results.get(1).getItem() != LegacyContent.CHUNK)
            throw new AssertionError("Expected one creative entry per tuner");
    }
}
