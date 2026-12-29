package com.nobodiiiii.nexus;

import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.common.registry.GameRegistry;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.World;
import org.lwjgl.input.Keyboard;

public final class LegacyContent {
    static final Block PROXY = new Proxy();
    static final Item AREA = item("zone_tuner").setCreativeTab(Features.AREA_TUNER ? CreativeTabs.tabTools : null).setMaxStackSize(1);
    static final Item CHUNK = item("chunk_tuner").setCreativeTab(Features.CHUNK_TUNER ? CreativeTabs.tabTools : null).setMaxStackSize(1);
    static final Item STORED = new LegacyStoredItem().setUnlocalizedName(ModIdentity.ID + ".unavailable_item")
        .setTextureName(ModIdentity.ID + ":unavailable_item");
    static KeyBinding PANEL;

    private static Item item(String name) {
        return new Item().setUnlocalizedName(ModIdentity.ID + "." + name)
            .setTextureName(ModIdentity.ID + ":" + name);
    }

    static void register() {
        GameRegistry.registerBlock(PROXY, "zone_proxy");
        GameRegistry.registerTileEntity(LegacyProxyTile.class, ModIdentity.ID + ":zone_proxy");
        GameRegistry.registerItem(AREA, "zone_tuner");
        GameRegistry.registerItem(CHUNK, "chunk_tuner");
        GameRegistry.registerItem(STORED, "unavailable_item");
    }

    static void init() {
        if (Features.HOTKEY && LegacyRuntime.current != null) {
            PANEL = new KeyBinding("key.epoch_nexus.open", Keyboard.KEY_X, "key.categories.epoch_nexus");
            ClientRegistry.registerKeyBinding(PANEL);
        }
        if (Features.ICONS || Features.MODELS)
            net.minecraftforge.client.MinecraftForgeClient.registerItemRenderer(STORED, new LegacyIconRenderer());
        if (Features.ITEM_APPEARANCE) LegacyItemIcons.listen();
        if (Features.AREA_TUNER) GameRegistry.addShapelessRecipe(new ItemStack(AREA), Items.compass, Items.ender_pearl);
        if (Features.CHUNK_TUNER) GameRegistry.addShapelessRecipe(new ItemStack(CHUNK), Items.compass, Items.quartz);
    }

    private static final class Proxy extends Block {
        Proxy() {
            super(Material.rock);
            setBlockName(ModIdentity.ID + ".zone_proxy");
            setBlockTextureName(ModIdentity.ID + ":zone_proxy_dormant");
            setBlockUnbreakable();
            setResistance(6000000);
            disableStats();
        }
        @Override public String getLocalizedName() {
            return net.minecraft.util.StatCollector.canTranslate(getUnlocalizedName()+".name")
                ? super.getLocalizedName() : net.minecraft.util.StatCollector.translateToLocal("epoch_nexus.proxy.name");
        }
        @Override public ItemStack getPickBlock(net.minecraft.util.MovingObjectPosition hit,World world,int x,int y,int z,
                                                 net.minecraft.entity.player.EntityPlayer player) {
            return LegacyPickItems.block(world,x,y,z,true,hit,player);
        }
        @Override public ItemStack getPickBlock(net.minecraft.util.MovingObjectPosition hit,World world,int x,int y,int z) {
            return LegacyPickItems.block(world,x,y,z,false,hit,null);
        }
        @Override public boolean isOpaqueCube() { return false; }
        @Override public int getLightOpacity(net.minecraft.world.IBlockAccess level, int x, int y, int z) {
            return LegacyPlatform.proxyOpacity(level.getBlockMetadata(x, y, z));
        }
        @Override public int getLightValue(net.minecraft.world.IBlockAccess level, int x, int y, int z) {
            return LegacyTerrainAccess.proxyLight(level, x, y, z);
        }
        @Override public boolean getBlocksMovement(net.minecraft.world.IBlockAccess level, int x, int y, int z) {
            return LegacyMobTerrain.passable(LegacyTerrainAccess.cell(level,x,y,z));
        }
        @Override public boolean renderAsNormalBlock() { return false; }
        @Override public int getRenderType() { return LegacyInput.dormant ? 0 : -1; }
        @Override public boolean hasTileEntity(int meta) { return (meta & 8) != 0; }
        @Override public TileEntity createTileEntity(World world, int meta) { return hasTileEntity(meta) ? new LegacyProxyTile() : null; }
        @Override public void breakBlock(World world, int x, int y, int z, Block previous, int meta) {
            // Forge 1.7 calls breakBlock even on a metadata-only relight.
            if (hasTileEntity(meta) && world.getBlock(x, y, z) == this && hasTileEntity(world.getBlockMetadata(x, y, z))) return;
            super.breakBlock(world, x, y, z, previous, meta);
        }
        @Override public AxisAlignedBB getCollisionBoundingBoxFromPool(World world, int x, int y, int z) {
            int shape = world.getBlockMetadata(x, y, z) & 3;
            if (shape == 0) return null;
            return AxisAlignedBB.getBoundingBox(x, y + (shape == 3 ? .5 : 0), z, x + 1, y + (shape == 2 ? .5 : 1), z + 1);
        }
        @Override public int quantityDropped(java.util.Random rng) { return 0; }
    }
}
