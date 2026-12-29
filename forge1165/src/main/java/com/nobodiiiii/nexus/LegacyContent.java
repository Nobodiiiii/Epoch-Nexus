package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.PortableItem;
import net.minecraft.block.*;
import net.minecraft.block.material.*;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.item.*;
import net.minecraft.state.*;
import net.minecraft.tileentity.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.shapes.*;
import net.minecraft.util.text.*;
import net.minecraft.world.IBlockReader;
import net.minecraftforge.event.RegistryEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public final class LegacyContent {
    static final IntegerProperty CODE = IntegerProperty.create("code",0,511);
    static final Block PROXY = new Proxy().setRegistryName(ModIdentity.ID,"zone_proxy");
    static final Item AREA = tool("zone_tuner",Features.AREA_TUNER), CHUNK = tool("chunk_tuner",Features.CHUNK_TUNER);
    static Item STORED;
    static Item stored(Item.Properties properties) {
        return new Item(properties) {
            @Override public int getItemStackLimit(ItemStack stack) {
                return PortableItem.sealedLimit(stack.hasTag() ? stack.getTag().getInt(PortableItem.LIMIT) : 0);
            }

            @Override public ITextComponent getName(ItemStack stack) {
                if (!Features.NAMES) return super.getName(stack);
                String label = stack.hasTag() ? LegacyItems.ICONS.label(stack.getTag().getString(ItemIconStore.TAG),
                    stack.getTag().getString("NexusOriginalId")) : "";
                return label.isEmpty() ? super.getName(stack) : new StringTextComponent(label);
            }
        }.setRegistryName(ModIdentity.ID,"unavailable_item");
    }
    static KeyBinding PANEL;
    static TileEntityType<LegacyProxyTile> type;
    private static Item tool(String name,boolean enabled) {
        Item.Properties properties=new Item.Properties().stacksTo(1);
        if (enabled) properties.tab(ItemGroup.TAB_TOOLS);
        return new Item(properties).setRegistryName(ModIdentity.ID,name);
    }

    @SubscribeEvent public void blocks(RegistryEvent.Register<Block> event) { event.getRegistry().register(PROXY); }
    @SubscribeEvent public void models(net.minecraftforge.client.event.ModelBakeEvent event) {
        if (Features.MODELS) StoredItemModel.install(event.getModelRegistry());
    }
    @SubscribeEvent public void items(RegistryEvent.Register<Item> event) {
        STORED = stored(new Item.Properties().setISTER(() -> () -> LegacyItemIcons.INSTANCE));
        event.getRegistry().registerAll(AREA,CHUNK,STORED);
    }
    @SubscribeEvent public void tiles(RegistryEvent.Register<TileEntityType<?>> event) {
        type = TileEntityType.Builder.of(LegacyProxyTile::new,PROXY).build(null);
        event.getRegistry().register(type.setRegistryName(ModIdentity.ID,"zone_proxy"));
    }

    private static final class Proxy extends Block {
        Proxy() {
            super(Properties.of(Material.STONE).strength(-1,3600000).noOcclusion().noDrops()
                .isViewBlocking((s,w,p) -> false).isSuffocating((s,w,p) -> false).lightLevel(s -> s.getValue(CODE) >> 4 & 15));
            registerDefaultState(stateDefinition.any().setValue(CODE,1));
        }
        @Override protected void createBlockStateDefinition(StateContainer.Builder<Block,BlockState> builder) { builder.add(CODE); }
        @Override public String getDescriptionId() {
            return net.minecraft.client.resources.I18n.exists(super.getDescriptionId())
                ? super.getDescriptionId() : "epoch_nexus.proxy.name";
        }
        @Override public ItemStack getPickBlock(BlockState state,net.minecraft.util.math.RayTraceResult hit,
                IBlockReader world,BlockPos pos,net.minecraft.entity.player.PlayerEntity player) {
            return LegacyPickItems.block(world,pos,true,hit,player);
        }
        @Override public ItemStack getCloneItemStack(IBlockReader world,BlockPos pos,BlockState state) {
            return LegacyPickItems.block(world,pos,false,null,null);
        }
        @Override public boolean hasTileEntity(BlockState state) { return (state.getValue(CODE) & 8) != 0; }
        @Override public TileEntity createTileEntity(BlockState state, IBlockReader world) { return new LegacyProxyTile(); }
        @Override public PushReaction getPistonPushReaction(BlockState state) { return PushReaction.BLOCK; }
        @Override public BlockRenderType getRenderShape(BlockState state) {
            return LegacyInput.dormant ? BlockRenderType.MODEL : BlockRenderType.INVISIBLE;
        }
        @Override public int getLightBlock(BlockState state, IBlockReader world, BlockPos pos) {
            return (state.getValue(CODE) & 256) != 0 ? 15 : 0;
        }
        @Override public VoxelShape getCollisionShape(BlockState state,IBlockReader w,BlockPos pos,ISelectionContext ctx) {
            switch (state.getValue(CODE) & 7) {
                case 1: return VoxelShapes.block();
                case 2: return Block.box(0,0,0,16,8,16);
                case 3: return Block.box(0,8,0,16,16,16);
                default: return VoxelShapes.empty();
            }
        }
    }
}
