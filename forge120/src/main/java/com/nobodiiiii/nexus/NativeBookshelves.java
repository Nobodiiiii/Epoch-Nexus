package com.nobodiiiii.nexus;

import java.io.IOException;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChiseledBookShelfBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Compare inventory contents with the native shelf's six gameplay occupancy properties. */
final class NativeBookshelves {
    private NativeBookshelves() {}

    static boolean hasBooks(BlockState state) {
        return state.getBlock() instanceof ChiseledBookShelfBlock
                && ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES.stream().anyMatch(state::getValue);
    }

    static void read(BlockEntity entity, CompoundTag nativePayload, Level level) throws IOException {
        if (entity.getClass() != ChiseledBookShelfBlockEntity.class || !nativePayload.contains("Items", Tag.TAG_LIST)
                || !nativePayload.contains("last_interacted_slot", Tag.TAG_INT))
            throw new IOException("Missing native bookshelf inventory or selector");
        ChiseledBookShelfBlockEntity shelf = (ChiseledBookShelfBlockEntity) entity;
        int size = shelf.getContainerSize(), last = nativePayload.getInt("last_interacted_slot");
        if (last < -1 || last >= size) throw new IOException("Invalid bookshelf last interacted slot");

        NonNullList<ItemStack> items = NonNullList.withSize(size, ItemStack.EMPTY);
        ContainerHelper.loadAllItems(nativePayload, items);
        for (int slot = 0; slot < size; slot++) {
            ItemStack item = items.get(slot);
            boolean occupied = shelf.getBlockState().getValue(ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES.get(slot));
            if (occupied == item.isEmpty()) throw new IOException("Bookshelf state disagrees with slot " + slot);
            if (occupied && (item.getCount() != shelf.getMaxStackSize() || item.getItem() == Nexus.UNAVAILABLE_ITEM.get()
                    || !item.is(ItemTags.BOOKSHELF_BOOKS) || !ForgeWorldAdapter.itemEnabled(item, level)))
                throw new IOException("Target bookshelf cannot use slot " + slot);
        }

        shelf.load(nativePayload);
        if (shelf.getLastInteractedSlot() != last) throw new IOException("Native bookshelf changed its last interacted slot");
        for (int slot = 0; slot < size; slot++) {
            if (!ItemStack.matches(shelf.getItem(slot), items.get(slot)))
                throw new IOException("Native bookshelf changed slot " + slot);
        }
    }
}
