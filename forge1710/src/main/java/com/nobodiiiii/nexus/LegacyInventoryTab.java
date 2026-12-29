package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import cpw.mods.fml.relauncher.ReflectionHelper;
import java.lang.reflect.Field;
import static org.lwjgl.opengl.GL11.*;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.ResourceLocation;

import java.util.EnumMap;

import static com.nobodiiiii.nexus.InventoryTabIcon.DISPLAY;
import static com.nobodiiiii.nexus.InventoryTabIcon.SIZE;

final class LegacyInventoryTab extends LegacyInput.InventoryButton {
    private static final ResourceLocation TABS = new ResourceLocation("textures/gui/container/creative_inventory/tabs.png");
    private static final EnumMap<InventoryTabIcon, ResourceLocation> ICONS = new EnumMap<>(InventoryTabIcon.class);
    private static final Field LEFT=ReflectionHelper.findField(GuiContainer.class,"guiLeft","field_147003_i");
    private static final Field TOP=ReflectionHelper.findField(GuiContainer.class,"guiTop","field_147009_r");
    private static final Field WIDTH=ReflectionHelper.findField(GuiContainer.class,"xSize","field_146999_f");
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
        try {
            int left=LEFT.getInt(screen),top=TOP.getInt(screen),right=left+WIDTH.getInt(screen);
            xPosition=tab.left(right,screen.width);
            yPosition=tab.top(top,screen.height);
            if (screen instanceof GuiContainerCreative && xPosition < right - 6) {
                xPosition=left-(tab.index()+1)*width;
                yPosition=top-height;
            }
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot read native inventory bounds",failure); }
    }

    @Override public boolean mousePressed(Minecraft mc, int mx, int my) {
        position();
        return super.mousePressed(mc, mx, my);
    }

    @Override public void drawButton(Minecraft mc, int mx, int my) {
        if (!visible) return;
        field_146123_n = mousePressed(mc, mx, my);
        int x=xPosition, y=yPosition;
        mc.getTextureManager().bindTexture(TABS);
        glColor4f(1, 1, 1, 1);
        // Classic has only creative tabs. Rotate the native 28x32 strip onto the right edge.
        glPushMatrix();
        try {
            glTranslatef(x+width,y,0);
            glRotatef(90,0,0,1);
            drawTexturedModalRect(0,0,(tab.part()==2 ? 5 : tab.part())*height,selected() ? 32 : 0,height,width);
        } finally { glPopMatrix(); }
        if (icon == null || icon.pixels() == null) {
            drawCenteredString(LegacyActions.font(mc), tab.shortVersion(), x + 14, y + 10, 0xffffff);
            return;
        }
        mc.getTextureManager().bindTexture(ICONS.computeIfAbsent(icon, LegacyInventoryTab::upload));
        func_152125_a(x + InventoryTab.ICON_X, y + InventoryTab.ICON_Y, 0, 0, SIZE, SIZE, DISPLAY, DISPLAY, SIZE, SIZE);
    }

    private static ResourceLocation upload(InventoryTabIcon icon) {
        DynamicTexture texture = new DynamicTexture(SIZE, SIZE);
        System.arraycopy(icon.pixels(), 0, texture.getTextureData(), 0, SIZE * SIZE);
        texture.updateDynamicTexture();
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        return Minecraft.getMinecraft().getTextureManager().getDynamicTextureLocation("nexus_inventory_tab", texture);
    }

    private static final class Tooltip extends GuiScreen {
        void draw(GuiScreen screen,String value,int x,int y) {
            width=screen.width;
            height=screen.height;
            drawHoveringText(java.util.Collections.singletonList(value),x,y,LegacyActions.font(Minecraft.getMinecraft()));
        }
    }
    private static final Tooltip TOOLTIP=new Tooltip();
    void tooltip(int x,int y) { TOOLTIP.draw(screen,displayString,x,y); }

    boolean contains(GuiScreen gui, int mx, int my) {
        if (gui != screen || !visible) return false;
        return mousePressed(Minecraft.getMinecraft(), mx, my);
    }
}
