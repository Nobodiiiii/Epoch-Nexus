package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.neoforged.neoforge.registries.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.component.CustomData;

public abstract class ModernRegistry {
  static final DeferredRegister<Block> BLOCKS =
      DeferredRegister.create(BuiltInRegistries.BLOCK, ModIdentity.ID);
  static final DeferredRegister<Item> ITEMS =
      DeferredRegister.create(BuiltInRegistries.ITEM, ModIdentity.ID);
  static final DeferredRegister<BlockEntityType<?>> ENTITIES =
      DeferredRegister.create(BuiltInRegistries.BLOCK_ENTITY_TYPE, ModIdentity.ID);
  public static final DeferredHolder<Block, com.nobodiiiii.nexus.box.ZoneProxyBlock> ZONE_PROXY =
      BLOCKS.register("zone_proxy", com.nobodiiiii.nexus.box.ZoneProxyBlock::new);
  public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<com.nobodiiiii.nexus.box.ZoneProxyBlockEntity>> ZONE_PROXY_ENTITY =
      ENTITIES.register("zone_proxy", () -> BlockEntityType.Builder.of(com.nobodiiiii.nexus.box.ZoneProxyBlockEntity::new, ZONE_PROXY.get()).build(null));
  public static final DeferredHolder<Block, Block> UNKNOWN =
      BLOCKS.register("unknown_block", () -> new UnknownBlock());
  public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<UnknownEntity>> UNKNOWN_ENTITY =
      ENTITIES.register(
          "unknown_block",
          () -> BlockEntityType.Builder.of(UnknownEntity::new, UNKNOWN.get()).build(null));
  public static final DeferredHolder<Item, Item> UNKNOWN_ITEM =
      ITEMS.register("unknown_block", ForgeBindings::unavailableBlock);
  public static final DeferredHolder<Item, Item> UNAVAILABLE_ITEM =
      ITEMS.register("unavailable_item", StoredItem::new);
  public static final DeferredHolder<Item, Item> ZONE_TUNER = ITEMS.register("zone_tuner",
      () -> new ZoneTuner(ForgeBindings.tuner(), ZoneTuner.Mode.AREA));
  public static final DeferredHolder<Item, Item> CHUNK_TUNER = ITEMS.register("chunk_tuner",
      () -> new ZoneTuner(ForgeBindings.tuner(), ZoneTuner.Mode.CHUNK));

  public static class UnknownBlock extends BaseEntityBlock {
    UnknownBlock() { this(ForgeBindings.blockProperties().strength(2).noOcclusion().lightLevel(state -> state.getValue(LIGHT))); }
    @Override protected com.mojang.serialization.MapCodec<UnknownBlock> codec() { return simpleCodec(UnknownBlock::new); }
    private UnknownBlock(net.minecraft.world.level.block.state.BlockBehaviour.Properties properties) {
      super(properties);
      registerDefaultState(physical(defaultBlockState(),0));
    }

    private static final net.minecraft.world.level.block.state.properties.BooleanProperty PASSABLE=net.minecraft.world.level.block.state.properties.BooleanProperty.create("passable");
    private static final net.minecraft.world.level.block.state.properties.IntegerProperty LIGHT=net.minecraft.world.level.block.state.properties.IntegerProperty.create("light",0,15);

    static BlockState physical(BlockState block,int physics) {
      return block.setValue(PASSABLE,UnknownPhysics.passable(physics)).setValue(LIGHT,UnknownPhysics.light(physics));
    }

    @Override protected void createBlockStateDefinition(net.minecraft.world.level.block.state.StateDefinition.Builder<Block,BlockState> builder) {
      builder.add(PASSABLE,LIGHT);
    }

    @Override public net.minecraft.world.phys.shapes.VoxelShape getCollisionShape(BlockState state,net.minecraft.world.level.BlockGetter world,
            BlockPos pos,net.minecraft.world.phys.shapes.CollisionContext context) {
      return state.getValue(PASSABLE)?net.minecraft.world.phys.shapes.Shapes.empty():net.minecraft.world.phys.shapes.Shapes.block();
    }

    @Override public BlockState getStateForPlacement(net.minecraft.world.item.context.BlockPlaceContext context) {
      CompoundTag tag=context.getItemInHand().getOrDefault(DataComponents.BLOCK_ENTITY_DATA, CustomData.EMPTY).copyTag();
      return physical(defaultBlockState(),tag==null?0:tag.getInt(UnknownPhysics.TAG));
    }

    @Override
    public BlockEntity newBlockEntity(BlockPos p, BlockState s) {
      return new UnknownEntity(p, s);
    }

    @Override
    public RenderShape getRenderShape(BlockState s) {
      return RenderShape.ENTITYBLOCK_ANIMATED;
    }

    @Override
    public ItemStack getCloneItemStack(
        net.minecraft.world.level.LevelReader level, BlockPos pos, BlockState state) {
      ItemStack stack = new ItemStack(UNKNOWN_ITEM.get());
      BlockEntity be = level.getBlockEntity(pos);
      if (be instanceof UnknownEntity)
        be.saveToItem(stack, level.registryAccess());
      return stack;
    }
  }

  public static class UnknownEntity extends BlockEntity {
    String originalState = "", originalNbt = "", sourceVersion = "", sourceInstance = "";

    public UnknownEntity(BlockPos p, BlockState s) {
      super(UNKNOWN_ENTITY.get(), p, s);
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
      super.saveAdditional(tag, registries);
      tag.putString("OriginalState", originalState);
      BlockState physical=getBlockState();
      if(physical.hasProperty(UnknownBlock.LIGHT))
        tag.putInt(UnknownPhysics.TAG,physical.getValue(UnknownBlock.LIGHT)+(physical.getValue(UnknownBlock.PASSABLE)?16:0));
      List<String> parts = NbtStringParts.split(originalNbt);
      if (parts.size() == 1) {
        tag.remove(NbtStringParts.ORIGINAL_NBT_PARTS);
        tag.putString(NbtStringParts.ORIGINAL_NBT, parts.get(0));
      } else {
        ListTag encoded = new ListTag();
        for (String part : parts) encoded.add(StringTag.valueOf(part));
        tag.remove(NbtStringParts.ORIGINAL_NBT);
        tag.put(NbtStringParts.ORIGINAL_NBT_PARTS, encoded);
      }
      tag.putString("SourceVersion", sourceVersion);
      tag.putString("SourceInstance", sourceInstance);
    }

    @Override protected void collectImplicitComponents(net.minecraft.core.component.DataComponentMap.Builder components) {
      super.collectImplicitComponents(components);
      var data = saveCustomOnly(ModernPlatform.lookup(this));
      BlockEntity.addEntityType(data, getType());
      components.set(DataComponents.BLOCK_ENTITY_DATA, CustomData.of(data));
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
      return saveWithFullMetadata(registries);
    }

    @Override
    public net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket getUpdatePacket() {
      return net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
      super.loadAdditional(tag, registries);
      originalState = tag.getString("OriginalState");
      ListTag encoded = tag.getList(NbtStringParts.ORIGINAL_NBT_PARTS, Tag.TAG_STRING);
      if (encoded.isEmpty()) {
        originalNbt = tag.getString(NbtStringParts.ORIGINAL_NBT);
      } else {
        List<String> parts = new ArrayList<>(encoded.size());
        for (int index = 0; index < encoded.size(); index++) parts.add(encoded.getString(index));
        originalNbt = NbtStringParts.join(parts);
      }
      sourceVersion = tag.getString("SourceVersion");
      sourceInstance = tag.getString("SourceInstance");
    }
  }
}
