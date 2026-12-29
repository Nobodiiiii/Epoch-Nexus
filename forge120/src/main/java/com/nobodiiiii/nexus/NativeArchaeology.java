package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ArchaeologyPayloads;
import java.io.IOException;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BrushableBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;
import net.minecraft.world.level.block.state.properties.Property;

/** Dispatch the stock archaeology devices saved by Minecraft 1.20.1. */
final class NativeArchaeology {
    private NativeArchaeology() {}

    static void capture(BlockEntity entity, CompoundTag tag) {
        if (entity.getClass() == BrushableBlockEntity.class) NativeBrushableBlock.capture(entity, tag);
    }

    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        if (entity.getClass() == BrushableBlockEntity.class) NativeBrushableBlock.verifyMissingPayload(entity);
    }

    static void read(BlockEntity entity, CompoundTag tag, ItemTransfer.Destination destination) throws Exception {
        if (ArchaeologyPayloads.DECORATED_POT.equals(tag.getString("id")))
            NativeDecoratedPot.read(entity, tag, destination.level());
        else NativeBrushableBlock.read(entity, tag, destination);
    }

    static CompoundTag projectItem(CompoundTag stack, ItemTransfer.Destination destination) throws Exception {
        String id = stack.getString("id");
        if (ArchaeologyPayloads.DECORATED_POT.equals(id)) {
            NativeDecoratedPot.verifyItem(stack, destination);
            return stack;
        }

        ItemStack item = ItemStack.of(stack.copy());
        Block block = Block.byItem(item.getItem());
        if (!(block instanceof BrushableBlock) || !id.equals(BuiltInRegistries.BLOCK.getKey(block).toString())
                || !ForgeWorldAdapter.itemEnabled(item, destination.level()))
            throw new IOException("Target lacks the stock brushable block item");
        if (stack.contains("tag") && !stack.contains("tag", Tag.TAG_COMPOUND))
            throw new IOException("Invalid brushable block item tag");

        CompoundTag tag = stack.getCompound("tag");
        if (tag.contains("BlockStateTag")) {
            if (!tag.contains("BlockStateTag", Tag.TAG_COMPOUND)) throw new IOException("Invalid brushable BlockStateTag");
            CompoundTag states = tag.getCompound("BlockStateTag");
            for (String key : states.getAllKeys()) {
                Property<?> property = block.getStateDefinition().getProperty(key);
                if (property == null || property.getValue(states.get(key).getAsString()).isEmpty())
                    throw new IOException("Unsupported brushable item block property " + key);
            }
        }
        if (!tag.contains("BlockEntityTag")) return stack;
        if (!tag.contains("BlockEntityTag", Tag.TAG_COMPOUND)) throw new IOException("Invalid brushable BlockEntityTag");

        CompoundTag projected = stack.copy();
        projected.getCompound("tag").put("BlockEntityTag", NativeBrushableBlock.verifyItem(tag.getCompound("BlockEntityTag"), destination));
        return projected;
    }
}
