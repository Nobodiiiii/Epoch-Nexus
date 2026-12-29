package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.*;
import net.minecraftforge.registries.*;

public abstract class ModernRegistry {
  static final DeferredRegister<Block> BLOCKS =
      DeferredRegister.create(ForgeRegistries.BLOCKS, ModIdentity.ID);
  static final DeferredRegister<Item> ITEMS =
      DeferredRegister.create(ForgeRegistries.ITEMS, ModIdentity.ID);
  static final DeferredRegister<BlockEntityType<?>> ENTITIES =
      DeferredRegister.create(ForgeBindings.blockEntities(), ModIdentity.ID);
  public static final RegistryObject<com.nobodiiiii.nexus.box.ZoneProxyBlock> ZONE_PROXY =
      BLOCKS.register("zone_proxy", com.nobodiiiii.nexus.box.ZoneProxyBlock::new);
  public static final RegistryObject<BlockEntityType<com.nobodiiiii.nexus.box.ZoneProxyBlockEntity>> ZONE_PROXY_ENTITY =
      ENTITIES.register("zone_proxy", () -> BlockEntityType.Builder.of(com.nobodiiiii.nexus.box.ZoneProxyBlockEntity::new, ZONE_PROXY.get()).build(null));
  public static final RegistryObject<Block> UNKNOWN =
      BLOCKS.register("unknown_block", UnknownBlock::new);
  public static final RegistryObject<BlockEntityType<UnknownEntity>> UNKNOWN_ENTITY =
      ENTITIES.register(
          "unknown_block",
          () -> BlockEntityType.Builder.of(UnknownEntity::new, UNKNOWN.get()).build(null));
  public static final RegistryObject<Item> UNKNOWN_ITEM =
      ITEMS.register("unknown_block", ForgeBindings::unavailableBlock);
  public static final RegistryObject<Item> UNAVAILABLE_ITEM =
      ITEMS.register("unavailable_item", StoredItem::new);
  public static final RegistryObject<Item> ZONE_TUNER = ITEMS.register("zone_tuner",
      () -> new ZoneTuner(ForgeBindings.tuner(Features.AREA_TUNER), ZoneTuner.Mode.AREA));
  public static final RegistryObject<Item> CHUNK_TUNER = ITEMS.register("chunk_tuner",
      () -> new ZoneTuner(ForgeBindings.tuner(Features.CHUNK_TUNER), ZoneTuner.Mode.CHUNK));

  public static class UnknownBlock extends BaseEntityBlock {
    UnknownBlock() {
      super(ForgeBindings.blockProperties().strength(2).noOcclusion().lightLevel(state -> state.getValue(LIGHT)));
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
      CompoundTag tag=context.getItemInHand().getTagElement("BlockEntityTag");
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
        net.minecraft.world.level.BlockGetter level, BlockPos pos, BlockState state) {
      ItemStack stack = new ItemStack(UNKNOWN_ITEM.get());
      BlockEntity be = level.getBlockEntity(pos);
      if (be instanceof UnknownEntity)
        stack.getOrCreateTag().put("BlockEntityTag", be.saveWithFullMetadata());
      return stack;
    }
  }

  public static class UnknownEntity extends BlockEntity {
    String originalState = "", originalNbt = "", sourceVersion = "", sourceInstance = "";

    public UnknownEntity(BlockPos p, BlockState s) {
      super(UNKNOWN_ENTITY.get(), p, s);
    }

    @Override
    protected void saveAdditional(CompoundTag tag) {
      super.saveAdditional(tag);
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

    @Override
    public CompoundTag getUpdateTag() {
      return saveWithFullMetadata();
    }

    @Override
    public net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket getUpdatePacket() {
      return net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public void load(CompoundTag tag) {
      super.load(tag);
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
