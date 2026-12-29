package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneTunerPlan;
import net.minecraft.client.Minecraft;
import java.util.UUID;

abstract class ZoneTunerScreen extends PanelScreen {
    ZoneTunerScreen(ZoneBounds bounds, boolean chunk, UUID existing, ChunkKey clicked) {
        super(NexusScreen.text(chunk ? "item.epoch_nexus.chunk_tuner" : "item.epoch_nexus.zone_tuner"),
            new NexusPanel(Minecraft.getInstance(), NexusScreen.Tab.GRID, bounds,
                new ZoneTunerPlan(bounds, chunk, existing, clicked)));
    }
}
