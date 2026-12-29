package com.nobodiiiii.nexus;

import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

final class LegacyStacks {
    private LegacyStacks() {}
    static final ItemStack EMPTY = null;
    static boolean empty(ItemStack stack) { return stack == null || stack.stackSize <= 0 || stack.getItem() == null; }
    static int count(ItemStack stack) { return empty(stack) ? 0 : stack.stackSize; }
    static void count(ItemStack stack, int amount) { stack.stackSize = amount; }
    static String name(Item item) { return String.valueOf(Item.itemRegistry.getNameForObject(item)); }
    static Item lookup(String id) { return (Item) Item.itemRegistry.getObject(id); }
    static boolean knownBlock(String id) { return Block.blockRegistry.containsKey(id); }
    static ItemStack restore(NBTTagCompound data, Item item, int count) {
        data.setShort("id", (short) Item.getIdFromItem(item));
        data.setByte("Count", (byte) count);
        return ItemStack.loadItemStackFromNBT(data);
    }
    static ItemStack copy(ItemStack stack) { return empty(stack) ? EMPTY : stack.copy(); }
    static ItemStack copy(ItemStack stack, int amount) {
        if (empty(stack) || amount <= 0) return EMPTY;
        ItemStack result = stack.copy();
        count(result, amount);
        return result;
    }
}
