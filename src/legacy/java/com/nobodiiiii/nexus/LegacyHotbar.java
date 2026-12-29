package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.SnbtFields;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class LegacyHotbar extends ZoneHotbarPass<ItemStack> {
    private final Minecraft mc;
    LegacyHotbar(Minecraft mc) { this.mc = mc; }

    private InventoryPlayer inventory() { return LegacyBindings.clientPlayer(mc).inventory; }
    @Override int selected() { return inventory().currentItem; }
    @Override void select(int slot) { inventory().currentItem = slot; }
    @Override ItemStack get(int slot) { return inventory().getStackInSlot(slot); }
    @Override void set(int slot, ItemStack item) { LegacyBindings.displaySlot(inventory(),slot,item); }
    @Override ItemStack copy(ItemStack item) { return LegacyStacks.copy(item); }
    @Override boolean same(ItemStack a, ItemStack b) { return ItemStack.areItemStacksEqual(a,b); }

    @Override String encode(List<ItemStack> items) throws IOException {
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            ItemStack stack = items.get(i);
            if (LegacyStacks.empty(stack)) continue;
            SnbtFields tag = LegacyItems.display(stack);
            tag.raw("Slot", i + "b");
            entries.add(tag.toString());
        }
        return "[" + String.join(",", entries) + "]";
    }

    @Override List<ItemStack> decode(String items) throws IOException {
        return Arrays.asList(new LegacyItems.Prepared(9, items).contents);
    }
}
