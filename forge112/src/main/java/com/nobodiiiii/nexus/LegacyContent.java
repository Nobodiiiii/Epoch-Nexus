package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.TerrainCell;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.PropertyInteger;
import net.minecraft.block.properties.IProperty;
import net.minecraftforge.common.property.ExtendedBlockState;
import net.minecraftforge.common.property.IExtendedBlockState;
import net.minecraftforge.common.property.IUnlistedProperty;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.creativetab.CreativeTabs;
import net.minecraft.entity.Entity;
import net.minecraft.item.Item;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import java.util.List;
import net.minecraftforge.client.event.ModelRegistryEvent;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegistryEvent;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.registry.GameRegistry;
import org.lwjgl.input.Keyboard;

public final class LegacyContent {
    private static final PropertyInteger CODE = PropertyInteger.create("code", 0, 15);
    // Keep the four native metadata bits unchanged. Emission exists only on the
    // read view. Forge strips unlisted properties when it resolves a clean state.
    private static final IUnlistedProperty<Integer> EMISSION=new IUnlistedProperty<Integer>() {
        public String getName() { return "emission"; }
        public boolean isValid(Integer value) { return value>=0 && value<=15; }
        public Class<Integer> getType() { return Integer.class; }
        public String valueToString(Integer value) { return value.toString(); }
    };
    static final Block PROXY = new Proxy();
    private static final IBlockState[][] VIEWS=new IBlockState[8][16];
    static {
        for (int code=0;code<VIEWS.length;code++) {
            IExtendedBlockState shape=(IExtendedBlockState)PROXY.getStateFromMeta(code);
            VIEWS[code][0]=shape;
            for (int light=1;light<16;light++) VIEWS[code][light]=shape.withProperty(EMISSION,light);
        }
    }

    static IBlockState view(int code,int light) { return VIEWS[code][light]; }
    static final Item AREA = item("zone_tuner").setCreativeTab(Features.AREA_TUNER ? CreativeTabs.TOOLS : null).setMaxStackSize(1);
    static final Item CHUNK = item("chunk_tuner").setCreativeTab(Features.CHUNK_TUNER ? CreativeTabs.TOOLS : null).setMaxStackSize(1);
    static final Item STORED = new LegacyStoredItem().setTranslationKey(ModIdentity.ID + ".unavailable_item")
        .setRegistryName(ModIdentity.ID, "unavailable_item");
    static KeyBinding PANEL;

    private static Item item(String name) {
        return new Item().setTranslationKey(ModIdentity.ID + "." + name).setRegistryName(ModIdentity.ID, name);
    }

    static void register() {
        MinecraftForge.EVENT_BUS.register(new LegacyContent());
        if (Features.MODELS) MinecraftForge.EVENT_BUS.register(new ModelEvents());
        GameRegistry.registerTileEntity(LegacyProxyTile.class, new ResourceLocation(ModIdentity.ID, "zone_proxy"));
    }

    static void init() {
        if (Features.HOTKEY && LegacyRuntime.current != null) {
            PANEL = new KeyBinding("key.epoch_nexus.open", Keyboard.KEY_X, "key.categories.epoch_nexus");
            ClientRegistry.registerKeyBinding(PANEL);
        }
        STORED.setTileEntityItemStackRenderer(new LegacyIconRenderer());
        if (Features.ITEM_APPEARANCE) LegacyItemIcons.listen();
    }

    @SubscribeEvent public void blocks(RegistryEvent.Register<Block> event) { event.getRegistry().register(PROXY); }
    @SubscribeEvent public void items(RegistryEvent.Register<Item> event) { event.getRegistry().registerAll(AREA, CHUNK, STORED); }
    public static final class ModelEvents {
        @SubscribeEvent public void bake(net.minecraftforge.client.event.ModelBakeEvent event) {
            StoredItemModel.install(event.getModelRegistry());
        }
    }
    @SubscribeEvent public void models(ModelRegistryEvent event) {
        for (Item item : new Item[]{AREA, CHUNK, STORED})
            ModelLoader.setCustomModelResourceLocation(item, 0, new ModelResourceLocation(item.getRegistryName(), "inventory"));
    }

    private static final class Proxy extends Block {
        Proxy() {
            super(Material.ROCK);
            setRegistryName(ModIdentity.ID, "zone_proxy");
            setTranslationKey(ModIdentity.ID + ".zone_proxy");
            setBlockUnbreakable();
            setResistance(6000000);
            disableStats();
            setDefaultState(blockState.getBaseState().withProperty(CODE, 0));
        }
        @Override public String getLocalizedName() {
            return net.minecraft.util.text.translation.I18n.canTranslate(getTranslationKey()+".name")
                ? super.getLocalizedName() : net.minecraft.util.text.translation.I18n.translateToLocal("epoch_nexus.proxy.name");
        }
        @Override protected BlockStateContainer createBlockState() {
            return new ExtendedBlockState(this,new IProperty<?>[]{CODE},new IUnlistedProperty<?>[]{EMISSION});
        }
        @Override public int getLightValue(IBlockState state) {
            Integer light=((IExtendedBlockState)state).getValue(EMISSION);
            return light==null ? 0 : light;
        }
        @Override public IBlockState getStateFromMeta(int meta) { return getDefaultState().withProperty(CODE, meta & 15); }
        @Override public int getMetaFromState(IBlockState state) { return state.getValue(CODE); }
        @Override public boolean isOpaqueCube(IBlockState state) { return false; }
        @Override public net.minecraft.item.ItemStack getPickBlock(IBlockState state,net.minecraft.util.math.RayTraceResult hit,
                World world,BlockPos pos,net.minecraft.entity.player.EntityPlayer player) {
            return LegacyPickItems.block(world,pos,true,hit,player);
        }
        @Override public net.minecraft.item.ItemStack getItem(World world,BlockPos pos,IBlockState state) {
            return LegacyPickItems.block(world,pos,false,null,null);
        }
        @Override public int getLightOpacity(IBlockState state) {
            return LegacyPlatform.proxyOpacity(getMetaFromState(state));
        }
        @Override public boolean isPassable(IBlockAccess level, BlockPos pos) {
            return LegacyMobTerrain.passable(LegacyTerrainAccess.cell(level,pos));
        }
        @Override public boolean isFullCube(IBlockState state) { return false; }
        @Override public EnumBlockRenderType getRenderType(IBlockState state) { return LegacyInput.dormant ? EnumBlockRenderType.MODEL : EnumBlockRenderType.INVISIBLE; }
        @Override public boolean hasTileEntity(IBlockState state) { return (getMetaFromState(state) & 8) != 0; }
        @Override public TileEntity createTileEntity(World world, IBlockState state) { return hasTileEntity(state) ? new LegacyProxyTile() : null; }
        @Override public void addCollisionBoxToList(IBlockState state, World world, BlockPos pos, AxisAlignedBB entityBox,
                                                    List<AxisAlignedBB> collidingBoxes, Entity entity, boolean isActualState) {
            TerrainCell sample = LegacyTerrainAccess.proxyCell(world, pos);
            if (sample != null) {
                for (TerrainCell.Box b : sample.collision()) {
                    AxisAlignedBB box = new AxisAlignedBB(b.x0(), b.y0(), b.z0(), b.x1(), b.y1(), b.z1()).offset(pos);
                    if (entityBox.intersects(box)) collidingBoxes.add(box);
                }
                return;
            }
            super.addCollisionBoxToList(state, world, pos, entityBox, collidingBoxes, entity, isActualState);
        }
        @Override public AxisAlignedBB getBoundingBox(IBlockState state, IBlockAccess world, BlockPos pos) {
            AxisAlignedBB collision = getCollisionBoundingBox(state,world,pos);
            return collision == NULL_AABB ? FULL_BLOCK_AABB : collision;
        }
        @Override public AxisAlignedBB getCollisionBoundingBox(IBlockState state, IBlockAccess world, BlockPos pos) {
            TerrainCell sample = LegacyTerrainAccess.proxyCell(world, pos);
            if (sample != null) {
                List<TerrainCell.Box> boxes = sample.collision();
                if (boxes.isEmpty()) return NULL_AABB;
                TerrainCell.Box first = boxes.get(0);
                AxisAlignedBB bounds = new AxisAlignedBB(first.x0(), first.y0(), first.z0(), first.x1(), first.y1(), first.z1());
                for (int i = 1; i < boxes.size(); i++) {
                    TerrainCell.Box b = boxes.get(i);
                    bounds = bounds.union(new AxisAlignedBB(b.x0(), b.y0(), b.z0(), b.x1(), b.y1(), b.z1()));
                }
                return bounds;
            }
            int shape = getMetaFromState(state) & 3;
            if (shape == 0) return NULL_AABB;
            return new AxisAlignedBB(0, shape == 3 ? .5 : 0, 0, 1, shape == 2 ? .5 : 1, 1);
        }
        @Override public int quantityDropped(java.util.Random rng) { return 0; }
    }
}
