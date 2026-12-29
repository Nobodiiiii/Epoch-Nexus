package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

abstract class NativeScreen extends Screen {
    NativeScreen(Component title) { super(title); }

    abstract void drawContent(PoseStack gui, int x, int y);

    @Override public void render(PoseStack gui, int x, int y, float partial) {
        renderBackground(gui);
        drawContent(gui,x,y);
        super.render(gui,x,y,partial);
    }
}
