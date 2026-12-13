package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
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
        return new Button(x, y, width, 20, label, press);
    }

    @Override public void render(PoseStack pose, int mouseX, int mouseY, float partial) {
        renderBackground(pose);
        labels((message, y, color) -> drawCenteredString(pose, font, message, width / 2, y, color));
        super.render(pose, mouseX, mouseY, partial);
    }

    static boolean replaceable(BlockState state) { return state.getMaterial().isReplaceable(); }
}
