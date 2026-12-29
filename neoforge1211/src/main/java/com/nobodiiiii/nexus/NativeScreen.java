package com.nobodiiiii.nexus;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.WidgetSprites;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

/** 1.21.1 calls renderBackground before rendering widgets. */
abstract class NativeScreen extends Screen {
    NativeScreen(Component title) { super(title); }

    private static final WidgetSprites[] TABS = {tab("top"), tab("middle"), tab("bottom")};

    private static WidgetSprites tab(String part) {
        String path = "advancements/tab_right_" + part;
        return new WidgetSprites(ResourceLocation.withDefaultNamespace(path), ResourceLocation.withDefaultNamespace(path + "_selected"));
    }

    static void drawInventoryTab(GuiGraphics gui, int x, int y, int part, boolean highlighted) {
        gui.blitSprite(TABS[part].get(true, highlighted), x, y, InventoryTab.WIDTH, InventoryTab.HEIGHT);
    }

    abstract void drawContent(GuiGraphics gui, int x, int y);

    @Override public void renderBackground(GuiGraphics gui, int x, int y, float partial) {
        super.renderBackground(gui,x,y,partial);
        drawContent(gui,x,y);
    }
}
