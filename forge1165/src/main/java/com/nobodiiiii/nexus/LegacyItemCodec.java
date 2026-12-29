package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompoundNBT;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.registries.ForgeRegistries;
import java.io.IOException;

/** Keep unrepresentable stacks sealed. Only the originating registry can reopen a private stack. */
final class LegacyItemCodec {
    private static final String VERSION = LegacyBindings.VERSION;
    private LegacyItemCodec() {}

    static SnbtFields capture(ItemStack stack, int count) throws IOException {
        CompoundNBT saved = stack.save(new CompoundNBT());
        SnbtFields result = LegacyItems.fields(saved);
        String name = result.get("id");
        if (!(name.startsWith("minecraft:") || name.startsWith(ModIdentity.ID + ":")) || saved.contains("ForgeCaps")) {
            result.put(LegacyItemVariants.SOURCE_VERSION, VERSION);
        } else if (saved.contains("tag")) {
            String tag = result.raw("tag");
            if (saved.getCompound("tag").getAllKeys().stream().anyMatch(ItemMetadata::handles)) tag = ItemMetadata.canonicalize(tag);
            if (PotionMetadata.isPotion(name)) tag = PotionMetadata.canonicalize(tag);
            if (BookMetadata.isBook(name)) tag = BookMetadata.canonicalize(name,tag);
            result.raw("tag",tag);
        }
        return result;
    }

    static ItemStack project(SnbtFields entry, String id, int count) throws IOException {
        SnbtFields data = entry.copy();
        data.remove("Slot");
        data.remove(ItemIconStore.TAG);
        if (entry.has(LegacyItemVariants.SOURCE_VERSION)) {
            if (!VERSION.equals(entry.get(LegacyItemVariants.SOURCE_VERSION))) return ItemStack.EMPTY;
            data.remove(LegacyItemVariants.SOURCE_VERSION);
        } else {
            if (!id.startsWith("minecraft:") && !id.startsWith(ModIdentity.ID + ":") || data.has("ForgeCaps")) return ItemStack.EMPTY;
            if (data.has("tag")) {
                String tag = data.raw("tag");
                if (ShulkerPayloads.isBox(id)) tag = ShulkerPayloads.projectItem(tag,VERSION);
                if (data.compound("tag").keys().stream().anyMatch(ItemMetadata::handles))
                    tag = ItemMetadata.project(tag,VERSION,id,
                        block -> ForgeRegistries.BLOCKS.containsKey(new ResourceLocation(block)),
                        attribute -> ForgeRegistries.ATTRIBUTES.containsKey(new ResourceLocation(attribute)));
                if (PotionMetadata.isPotion(id)) tag = PotionMetadata.project(tag,VERSION);
                if (BookMetadata.isBook(id)) tag = BookMetadata.project(id,tag,VERSION);
                data.raw("tag",tag);
            }
        }
        if (!ForgeRegistries.ITEMS.containsKey(new ResourceLocation(id))) return ItemStack.EMPTY;
        CompoundNBT nativeData = LegacyItems.nativeTag(data);
        ItemStack result = ItemStack.of(nativeData.copy());
        return result.getCount() == count && nativeData.equals(result.save(new CompoundNBT())) ? result : ItemStack.EMPTY;
    }
}
