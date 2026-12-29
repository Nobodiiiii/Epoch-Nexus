package com.nobodiiiii.nexus;

import net.minecraft.world.item.ItemStack;

/** The native component codec also validates the holder-backed potion contents. */
final class PotionItemTransfer {
    static void verify(ItemStack stack) { ItemTransfer.portable(stack); }
    private PotionItemTransfer() {}
}
