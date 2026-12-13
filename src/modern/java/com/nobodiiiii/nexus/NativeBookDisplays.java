package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.BookMetadata;
import java.io.IOException;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.WrittenBookItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;

/** A lectern's one book and its visible page belong to the native block state. */
final class NativeBookDisplays {
    static final String LECTERN = "minecraft:lectern";
    static final String BOOKSHELF = "minecraft:chiseled_bookshelf";

    private NativeBookDisplays() {}

    static void verifyMissingPayload(BlockEntity entity) throws IOException {
        if ((entity instanceof LecternBlockEntity && entity.getBlockState().getValue(LecternBlock.HAS_BOOK))
                || NativeBookshelves.hasBooks(entity.getBlockState()))
            throw new IOException("Occupied book display has no inventory payload");
    }

    static void capture(LecternBlockEntity lectern, CompoundTag payload) throws Exception {
        if (!payload.contains("Book", Tag.TAG_COMPOUND)) return;
        payload.put("Book", portableBook(payload.getCompound("Book")));
        int page = payload.getInt("Page");
        if (WrittenBookItem.getPageCount(lectern.getBook()) == 0 && (page == 0 || page == -1)) payload.putInt("Page", 0);
    }

    static void read(LecternBlockEntity lectern, CompoundTag payload, Level level) throws Exception {
        boolean occupied = lectern.getBlockState().getValue(LecternBlock.HAS_BOOK);
        if (payload.contains("Book") != occupied) throw new IOException("Lectern state disagrees with its book");
        CompoundTag expected = payload.copy();
        CompoundTag projected = payload.copy();
        if (occupied) {
            if (!payload.contains("Book", Tag.TAG_COMPOUND) || !payload.contains("Page", Tag.TAG_INT))
                throw new IOException("Invalid lectern book or page");
            CompoundTag portable = portableBook(payload.getCompound("Book"));
            expected.put("Book", portable);
            CompoundTag nativeBook = ItemTransfer.nativeItem(portable);
            ItemStack stack = ItemStack.of(nativeBook.copy());
            if (!(stack.is(Items.WRITABLE_BOOK) || stack.is(Items.WRITTEN_BOOK)) || !stack.is(ItemTags.LECTERN_BOOKS)
                    || !NativeStates.itemEnabled(stack, level))
                throw new IOException("Target lectern cannot use its book");
            CompoundTag bookTag = stack.getTag();
            if (stack.is(Items.WRITTEN_BOOK) && bookTag != null && !bookTag.getBoolean("resolved")
                    && !BookMetadata.contextIndependent(bookTag.toString()))
                throw new IOException("Lectern written book requires its original command context");

            int page = payload.getInt("Page"), pages = WrittenBookItem.getPageCount(stack);
            if (pages == 0 && (page == -1 || page == 0)) {
                expected.putInt("Page", 0);
                projected.putInt("Page", 0);
            } else if (page < 0 || page >= pages) {
                throw new IOException("Lectern page is outside its book");
            }
            projected.put("Book", nativeBook);
        } else if (payload.contains("Page")) {
            throw new IOException("An empty lectern has a persisted book page");
        }

        lectern.load(projected);
        if (lectern.hasBook() != occupied) throw new IOException("Native lectern changed its book presence");
        CompoundTag saved = lectern.saveWithFullMetadata();
        capture(lectern, saved);
        if (!Nexus.preservesNbt(expected, saved)) throw new IOException("Native lectern changed its book or page");
    }

    private static CompoundTag portableBook(CompoundTag item) throws Exception {
        if (!item.contains("Count", Tag.TAG_BYTE) || item.getByte("Count") != 1 || item.contains("Slot"))
            throw new IOException("A lectern holds one book without a slot index");
        CompoundTag book = ItemTransfer.original(item);
        if (!BookMetadata.isBook(book.getString("id"))) throw new IOException("Invalid lectern item");
        return book;
    }
}
