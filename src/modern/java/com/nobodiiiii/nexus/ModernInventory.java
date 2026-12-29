package com.nobodiiiii.nexus;

import com.mojang.brigadier.StringReader;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;

import java.io.IOException;

/** Native player inventory conversion. The caller retains the loan and checkpoint authority. */
final class ModernInventory {
    private ModernInventory() {}

    static ListTag project(ServerLevel level, String portable, Container storage) throws Exception {
        Tag encoded = new TagParser(new StringReader(portable)).readValue();
        if (!(encoded instanceof ListTag list)) throw new IOException("玩家物品栏格式无效");
        ListTag items = ItemTransfer.decodeList(list, ItemTransfer.destination(level));
        Nexus.validateInventory(items, storage);
        return items;
    }

    static ZoneInventoryLoan.Inventory capture(ServerPlayer player) {
        var ender = ModernItems.inventory(player.getEnderChestInventory(),
            ItemTransfer.destination(player.getCommandSenderWorld()), false);
        return new ZoneInventoryLoan.Inventory(ItemTransfer.inventory(player.getInventory()),
            player.getInventory().selected, ender.toString());
    }

    static void clear(ServerPlayer player) {
        player.getInventory().clearContent();
        player.getEnderChestInventory().clearContent();
    }

    static void load(ServerPlayer player, ServerLevel level, ZoneInventoryLoan.Inventory saved) throws Exception {
        // Both containers must pass native validation before either one is modified.
        var items = project(level, saved.items(), null);
        var ender = project(level, saved.ender(), player.getEnderChestInventory());
        player.getInventory().load(items);
        ModernPlatform.loadEnder(player, ender);
        player.getInventory().selected = saved.selected();
    }
}
