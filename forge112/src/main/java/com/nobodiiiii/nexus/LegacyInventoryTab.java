package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.ResourceLocation;

import java.util.EnumMap;

import static com.nobodiiiii.nexus.InventoryTabIcon.DISPLAY;
import static com.nobodiiiii.nexus.InventoryTabIcon.SIZE;

final class LegacyInventoryTab extends LegacyInput.InventoryButton {
    private static final ResourceLocation TABS = new ResourceLocation("textures/gui/advancements/tabs.png");
    private static final EnumMap<InventoryTabIcon, ResourceLocation> ICONS = new EnumMap<>(InventoryTabIcon.class);
    private final GuiContainer screen;
    private final InventoryTab tab;
    private final InventoryTabIcon icon;

    LegacyInventoryTab(GuiScreen screen, InventoryTab tab) {
        super(0x4550 + tab.index(), 0, 0, InventoryTab.WIDTH,
            I18n.format(tab.tooltipKey(), tab.target().caption()), tab.target());
        this.screen = (GuiContainer) screen;
        this.tab = tab;
        icon = InventoryTabIcon.forVersion(tab.target().version());
        position();
    }

    boolean selected() { return tab.selected(); }

    private void position() {
        int right = screen.getGuiLeft() + screen.getXSize();
        x = tab.left(right, screen.width);
        y = tab.top(screen.getGuiTop(), screen.height);
        // With effects on a narrow screen, keep the scrollbar and category arrows clear.
        if (screen instanceof GuiContainerCreative && x < right - 6) {
            x = screen.getGuiLeft() - (tab.index() + 1) * width;
            y = screen.getGuiTop() - height;
        }
    }

    @Override public boolean mousePressed(Minecraft mc, int mx, int my) {
        position();
        return super.mousePressed(mc, mx, my);
    }

    @Override public void drawButton(Minecraft mc, int mx, int my, float partial) {
        if (!visible) return;
        hovered = mousePressed(mc, mx, my);
        mc.getTextureManager().bindTexture(TABS);
        GlStateManager.color(1, 1, 1, 1);
        drawTexturedModalRect(x, y, 96 + tab.part() * width, selected() ? 92 : 64, width, height);
        if (icon == null || icon.pixels() == null) {
            drawCenteredString(LegacyActions.font(mc), tab.shortVersion(), x + 14, y + 10, 0xffffff);
            return;
        }
        mc.getTextureManager().bindTexture(ICONS.computeIfAbsent(icon, LegacyInventoryTab::upload));
        drawScaledCustomSizeModalRect(x + InventoryTab.ICON_X, y + InventoryTab.ICON_Y, 0, 0, SIZE, SIZE, DISPLAY, DISPLAY, SIZE, SIZE);
    }

    private static ResourceLocation upload(InventoryTabIcon icon) {
        DynamicTexture texture = new DynamicTexture(SIZE, SIZE);
        System.arraycopy(icon.pixels(), 0, texture.getTextureData(), 0, SIZE * SIZE);
        texture.updateDynamicTexture();
        texture.setBlurMipmap(true, false);
        return Minecraft.getMinecraft().getTextureManager().getDynamicTextureLocation("nexus_inventory_tab", texture);
    }

    boolean contains(GuiScreen gui, int mx, int my) {
        if (gui != screen || !visible) return false;
        if (gui instanceof GuiInventory && gui.width < 379 && ((GuiInventory)gui).func_194310_f().isVisible()) return false;
        return mousePressed(Minecraft.getMinecraft(), mx, my);
    }
}
