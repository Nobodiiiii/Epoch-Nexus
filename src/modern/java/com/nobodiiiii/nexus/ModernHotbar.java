package com.nobodiiiii.nexus;

import com.mojang.brigadier.StringReader;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class ModernHotbar extends ZoneHotbarPass<ItemStack> {
    private Inventory inventory() { return Minecraft.getInstance().player.getInventory(); }
    @Override int selected() { return inventory().selected; }
    @Override void select(int slot) { inventory().selected = slot; }
    @Override ItemStack get(int slot) { return inventory().items.get(slot); }
    @Override void set(int slot, ItemStack item) { inventory().items.set(slot, item); }
    @Override ItemStack copy(ItemStack item) { return item.copy(); }
    @Override boolean same(ItemStack a, ItemStack b) { return ItemStack.matches(a, b); }

    @Override String encode(List<ItemStack> items) throws Exception {
        ListTag tags = new ListTag();
        for (int slot = 0; slot < 9; ++slot) {
            var item = items.get(slot);
            if (item.isEmpty()) continue;
            var tag = ModernItems.carried(item);
            tag.putByte("Slot", (byte) slot);
            tags.add(tag);
        }
        return tags.toString();
    }

    @Override List<ItemStack> decode(String items) throws Exception {
        if (!(new TagParser(new StringReader(items)).readValue() instanceof ListTag tags) || tags.size() > 9)
            throw new IOException("Invalid hotbar contents");
        var slots = new ArrayList<>(Collections.nCopies(9, ItemStack.EMPTY));
        for (int i = 0; i < tags.size(); ++i) {
            var tag = tags.getCompound(i);
            int slot = tag.getByte("Slot");
            if (!tag.contains("Slot", 1) || slot < 0 || slot >= 9 || !slots.get(slot).isEmpty())
                throw new IOException("Invalid hotbar slot");
            slots.set(slot, ModernPlatform.parse(ItemTransfer.decode(tag)));
        }
        return slots;
    }
}
