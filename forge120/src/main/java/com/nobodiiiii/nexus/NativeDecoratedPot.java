package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ArchaeologyPayloads;
import java.io.IOException;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity.Decorations;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** Verifies the actual four native decorations before activating a pot or its placeable item. */
final class NativeDecoratedPot {
    private static final String ID = ArchaeologyPayloads.DECORATED_POT;
    private static final String SHERDS = DecoratedPotBlockEntity.TAG_SHERDS;
    private static final String BLOCK_ENTITY_TAG = "BlockEntityTag";
    private static final Set<String> ITEM_TILE_FIELDS = Set.of("id", SHERDS);

    private NativeDecoratedPot() {}

    static void read(BlockEntity entity, CompoundTag payload, Level level) throws IOException {
        if (entity.getClass() != DecoratedPotBlockEntity.class || !entity.getBlockState().is(Blocks.DECORATED_POT)
                || !payload.contains("id", Tag.TAG_STRING) || !ID.equals(payload.getString("id")))
            throw new IOException("Invalid native decorated pot identity");
        CompoundTag expected = payload.copy();
        readDecorations(expected, level);
        if (!expected.contains(SHERDS)) Decorations.EMPTY.save(expected);
        if (expected.contains("keepPacked", Tag.TAG_BYTE) && expected.getByte("keepPacked") == 0)
            expected.remove("keepPacked");
        if (!expected.contains("ForgeData") && entity.saveWithoutMetadata().contains("ForgeData"))
            expected.put("ForgeData", new CompoundTag());
        entity.load(expected.copy());
        if (!expected.equals(entity.saveWithFullMetadata()))
            throw new IOException("Decorated pot would lose persisted data");
    }

    static void verifyItem(CompoundTag encoded, ItemTransfer.Destination destination) throws IOException {
        if (!encoded.contains("Count", Tag.TAG_BYTE) || encoded.getByte("Count") != 1
                || encoded.contains("tag") && !encoded.contains("tag", Tag.TAG_COMPOUND))
            throw new IOException("Invalid decorated pot item count or metadata");
        ItemStack stack = ItemStack.of(encoded.copy());
        if (!stack.is(Items.DECORATED_POT) || !ForgeWorldAdapter.itemEnabled(stack, destination.level()))
            throw new IOException("Decorated pot item is unavailable at the destination");
        CompoundTag tag = encoded.getCompound("tag");
        BlockState state = placementState(tag);
        if (!tag.contains(BLOCK_ENTITY_TAG)) return;
        CompoundTag data = BlockItem.getBlockEntityData(stack);
        if (data == null || !ITEM_TILE_FIELDS.containsAll(data.getAllKeys())
                || data.contains("id") && (!data.contains("id", Tag.TAG_STRING) || !ID.equals(data.getString("id"))))
            throw new IOException("Unsupported decorated pot placement payload");

        readDecorations(data, destination.level());
        DecoratedPotBlockEntity pot = new DecoratedPotBlockEntity(BlockPos.ZERO, state);
        CompoundTag expected = pot.saveWithoutMetadata().merge(data.copy());
        expected.remove("id");
        pot.load(expected.copy());
        if (!expected.equals(pot.saveWithoutMetadata()))
            throw new IOException("Decorated pot item would lose data on placement");
    }

    private static void readDecorations(CompoundTag payload, Level level) throws IOException {
        if (!payload.contains(SHERDS)) return;
        if (!(payload.get(SHERDS) instanceof ListTag list) || list.getElementType() != Tag.TAG_STRING || list.size() != 4)
            throw new IOException("Decorated pot requires four ordered decoration IDs");
        for (int face = 0; face < list.size(); face++) {
            String value = list.getString(face);
            ResourceLocation id = ResourceLocation.tryParse(value);
            if (id == null || !value.equals(id.toString())) throw new IOException("Invalid decoration identity " + value);
            Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
            if (item == null || !id.equals(BuiltInRegistries.ITEM.getKey(item))
                    || !ForgeWorldAdapter.itemEnabled(new ItemStack(item), level))
                throw new IOException("Unknown or disabled decorated pot material " + value);
        }
    }

    private static BlockState placementState(CompoundTag tag) throws IOException {
        BlockState state = Blocks.DECORATED_POT.defaultBlockState();
        if (!tag.contains("BlockStateTag")) return state;
        if (!tag.contains("BlockStateTag", Tag.TAG_COMPOUND)) throw new IOException("Invalid decorated pot BlockStateTag");
        CompoundTag values = tag.getCompound("BlockStateTag");
        for (String name : values.getAllKeys()) {
            Property<?> property = Blocks.DECORATED_POT.getStateDefinition().getProperty(name);
            if (property == null || !values.contains(name, Tag.TAG_STRING))
                throw new IOException("Unsupported decorated pot state " + name);
            state = applyState(state, property, values.getString(name));
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState applyState(BlockState state, Property<T> property, String value)
            throws IOException {
        T typed = property.getValue(value).orElseThrow(() -> new IOException("Invalid decorated pot state " + property.getName()));
        return state.setValue(property, typed);
    }
}
