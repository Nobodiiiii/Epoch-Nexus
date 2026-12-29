package com.nobodiiiii.nexus;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.advancements.AdvancementsScreen;
import net.minecraft.network.chat.Component;

/** 1.20.1 draws widgets only in Screen.render. */
abstract class NativeScreen extends Screen {
    NativeScreen(Component title) { super(title); }

    static void drawInventoryTab(GuiGraphics gui, int x, int y, int part, boolean highlighted) {
        gui.blit(AdvancementsScreen.TABS_LOCATION, x, y, 96 + part * InventoryTab.WIDTH,
            highlighted ? 92 : 64, InventoryTab.WIDTH, InventoryTab.HEIGHT);
    }

    abstract void drawContent(GuiGraphics gui, int x, int y);

    @Override public void render(GuiGraphics gui, int x, int y, float partial) {
        renderBackground(gui);
        drawContent(gui,x,y);
        super.render(gui,x,y,partial);
    }
}
