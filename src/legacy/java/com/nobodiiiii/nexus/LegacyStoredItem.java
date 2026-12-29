package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.PortableItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

final class LegacyStoredItem extends Item {
    @Override public int getItemStackLimit(ItemStack stack) {
        NBTTagCompound tag = stack.getTagCompound();
        return PortableItem.sealedLimit(tag == null ? 0 : tag.getInteger(PortableItem.LIMIT));
    }

    @Override public String getItemStackDisplayName(ItemStack stack) {
        if (!Features.NAMES) return super.getItemStackDisplayName(stack);
        NBTTagCompound tag = stack.getTagCompound();
        String label = tag == null ? "" : LegacyItems.ICONS.label(tag.getString(ItemIconStore.TAG), tag.getString("NexusOriginalId"));
        return label.isEmpty() ? super.getItemStackDisplayName(stack) : label;
    }
}
