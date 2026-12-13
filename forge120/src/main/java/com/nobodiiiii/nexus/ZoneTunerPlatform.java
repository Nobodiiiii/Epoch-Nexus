package com.nobodiiiii.nexus;

import net.minecraft.client.gui.GuiGraphics;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.state.BlockState;
import java.util.UUID;

final class ZoneTunerPlatform extends ZoneTunerScreen {
    ZoneTunerPlatform(ZoneBounds bounds, boolean chunk, UUID existing, ChunkKey clicked) {
        super(bounds, chunk, existing, clicked);
    }

    @Override Button button(int x, int y, int width, Component label, Button.OnPress press) {
        return Button.builder(label, press).bounds(x, y, width, 20).build();
    }

    @Override public void render(GuiGraphics gui, int mouseX, int mouseY, float partial) {
        renderBackground(gui);
        labels((message, y, color) -> gui.drawCenteredString(font, message, width / 2, y, color));
        super.render(gui, mouseX, mouseY, partial);
    }

    static boolean replaceable(BlockState state) { return state.canBeReplaced(); }
}
