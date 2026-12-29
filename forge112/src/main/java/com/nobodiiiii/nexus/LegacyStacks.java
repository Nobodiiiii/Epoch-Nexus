package com.nobodiiiii.nexus;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

final class LegacyStacks {
    private LegacyStacks() {}
    static final ItemStack EMPTY = ItemStack.EMPTY;
    static boolean empty(ItemStack stack) { return stack == null || stack.isEmpty(); }
    static int count(ItemStack stack) { return empty(stack) ? 0 : stack.getCount(); }
    static void count(ItemStack stack, int amount) { stack.setCount(amount); }
    static String name(Item item) { return String.valueOf(item.getRegistryName()); }
    static Item lookup(String id) {
        ResourceLocation key = new ResourceLocation(id);
        return Item.REGISTRY.containsKey(key) ? Item.REGISTRY.getObject(key) : null;
    }
    static boolean knownBlock(String id) { return Block.REGISTRY.containsKey(new ResourceLocation(id)); }
    static ItemStack restore(NBTTagCompound data, Item item, int count) {
        data.setString("id", name(item));
        data.setByte("Count", (byte) count);
        return new ItemStack(data);
    }
    static ItemStack copy(ItemStack stack) { return empty(stack) ? EMPTY : stack.copy(); }
    static ItemStack copy(ItemStack stack, int amount) {
        if (empty(stack) || amount <= 0) return EMPTY;
        ItemStack result = stack.copy();
        count(result, amount);
        return result;
    }
}
