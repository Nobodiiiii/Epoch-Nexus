package com.nobodiiiii.nexus;

import net.minecraft.item.ItemStack;

final class LegacyStacks {
    private LegacyStacks() {}
    static final ItemStack EMPTY = ItemStack.EMPTY;
    static boolean empty(ItemStack stack) { return stack == null || stack.isEmpty(); }
    static int count(ItemStack stack) { return empty(stack) ? 0 : stack.getCount(); }
    static void count(ItemStack stack, int amount) { stack.setCount(amount); }
    static ItemStack copy(ItemStack stack) { return empty(stack) ? EMPTY : stack.copy(); }
    static ItemStack copy(ItemStack stack, int amount) {
        if (empty(stack) || amount <= 0) return EMPTY;
        ItemStack result = stack.copy();
        count(result, amount);
        return result;
    }
}
