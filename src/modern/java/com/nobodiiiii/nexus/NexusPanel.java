package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.NexusScreen.Tab;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.client.Minecraft;
import java.util.List;

final class NexusPanel extends ZoneMenu {
    private final Minecraft client;
    private PanelScreen owner;

    NexusPanel(Minecraft client, Tab tab, ZoneBounds draft) {
        this(client, tab, draft, null);
    }

    NexusPanel(Minecraft client, Tab tab, ZoneBounds draft, com.nobodiiiii.nexus.zone.ZoneTunerPlan plan) {
        super(Page.valueOf(tab.name()), draft, plan, (key, args) -> NexusScreen.text(key, args).getString());
        this.client = client;
    }

    void update(PanelScreen screen) {
        owner = screen;
        String problem = ZoneUiRuntime.eligibility(client);
        if (problem.isEmpty()) {
            var chunk = client.player.chunkPosition();
            position(chunk.x, chunk.z, client.player.getYRot());
        }
        tick(client.gameDirectory.toPath(), problem);
    }

    @Override boolean current() { return client.screen == owner; }
    @Override void close() { if (current()) client.setScreen(null); }
    @Override void switchTo(InventoryTarget target) { ZoneInventorySwitch.select(client,owner,null,target); }
    @Override List<String> items() { return ZoneUiRuntime.stored(client); }
    @Override ZoneCreation creation() { return ZoneTunerClient.creation; }
    @Override ZonePanelService.Endpoint endpoint() {
        return ZoneUiRuntime.eligibility(client).isEmpty()
            ? ZonePanelService.Endpoint.capture(client.gameDirectory.toPath(),client.player.getUUID()) : null;
    }
}
