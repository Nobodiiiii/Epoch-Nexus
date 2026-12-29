package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;

final class ZoneUiRuntime extends ZonePanelService {
    private ZoneUiRuntime() {}

    static String eligibility(Minecraft client) {
        IntegratedServer server = client.getSingleplayerServer();
        if (server == null || server.isPublished() || client.player == null || client.level == null
            || AutoRuntime.managed() && !managesAsPeer()) return "epoch_nexus.gui.singleplayer";
        return client.level.dimension().equals(Level.OVERWORLD) ? "" : "epoch_nexus.gui.overworld";
    }

    static List<String> stored(Minecraft client) {
        var host = ZoneLocalSession.main();
        if (host != null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) return host.storedItems();
        if (client.player == null) return List.of();
        var list = new ArrayList<String>();
        var player = client.player;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            var item = player.getInventory().getItem(slot);
            if (!item.is(Nexus.UNAVAILABLE_ITEM.get())) continue;
            CompoundTag saved = ModernPlatform.data(item);
            String id = saved == null ? "" : saved.getString("NexusOriginalId");
            list.add((id.isBlank() ? ItemTransfer.ID : id) + " × " + item.getCount());
        }
        return list;
    }
}
