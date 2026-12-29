package com.nobodiiiii.nexus;

import com.mojang.blaze3d.matrix.MatrixStack;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.inventory.ContainerScreen;
import net.minecraft.client.gui.screen.inventory.CreativeScreen;
import net.minecraft.client.gui.screen.inventory.InventoryScreen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.ResourceLocation;
import java.util.EnumMap;

import static com.nobodiiiii.nexus.InventoryTabIcon.DISPLAY;
import static com.nobodiiiii.nexus.InventoryTabIcon.SIZE;

final class LegacyInventoryTab extends LegacyInput.InventoryButton {
    private static final ResourceLocation TABS = new ResourceLocation("textures/gui/advancements/tabs.png");
    private static final EnumMap<InventoryTabIcon,ResourceLocation> ICONS = new EnumMap<>(InventoryTabIcon.class);
    private final ContainerScreen<?> screen;
    private final InventoryTab tab;
    private final InventoryTabIcon icon;

    LegacyInventoryTab(Screen screen, InventoryTab tab) {
        super(0x4550 + tab.index(), 0, 0, InventoryTab.WIDTH,
            I18n.get(tab.tooltipKey(), tab.target().caption()), tab.target());
        this.screen = (ContainerScreen<?>)screen;
        this.tab = tab;
        icon = InventoryTabIcon.forVersion(tab.target().version());
        position();
    }

    boolean selected() { return tab.selected(); }

    private void position() {
        int right = screen.getGuiLeft() + screen.getXSize();
        x = tab.left(right, screen.width);
        y = tab.top(screen.getGuiTop(), screen.height);
        if (screen instanceof CreativeScreen && x < right - 6) {
            x = screen.getGuiLeft() - (tab.index() + 1) * width;
            y = screen.getGuiTop() - height;
        }
    }

    @Override public boolean isMouseOver(double mx, double my) {
        position();
        if (screen instanceof InventoryScreen && screen.width < 379 &&
                ((InventoryScreen)screen).getRecipeBookComponent().isVisible()) return false;
        return super.isMouseOver(mx,my);
    }
    @Override protected boolean clicked(double mx,double my) { return isMouseOver(mx,my) && super.clicked(mx,my); }
    @Override public void playDownSound(net.minecraft.client.audio.SoundHandler sounds) {
        if (!selected()) super.playDownSound(sounds);
    }

    @Override public void renderButton(MatrixStack pose,int mx,int my,float partial) {
        position();
        Minecraft mc = Minecraft.getInstance();
        mc.getTextureManager().bind(TABS);
        RenderSystem.color4f(1,1,1,1);
        blit(pose,x,y,96 + tab.part() * width,selected() ? 92 : 64,width,height);
        if (icon == null || icon.pixels() == null) {
            drawCenteredString(pose,mc.font,tab.shortVersion(),x + 14,y + 10,0xffffff);
            return;
        }
        mc.getTextureManager().bind(ICONS.computeIfAbsent(icon,LegacyInventoryTab::upload));
        blit(pose,x + InventoryTab.ICON_X,y + InventoryTab.ICON_Y,DISPLAY,DISPLAY,0f,0f,SIZE,SIZE,SIZE,SIZE);
    }

    private static ResourceLocation upload(InventoryTabIcon icon) {
        DynamicTexture texture = new DynamicTexture(SIZE,SIZE,false);
        PanelSprites.upload(texture,icon.pixels(),SIZE);
        texture.setFilter(true,false);
        return Minecraft.getInstance().getTextureManager().register("nexus_inventory_tab",texture);
    }

    static boolean release(Screen screen,int button) {
        if (button != 0 || !screen.isDragging() || !(screen.getFocused() instanceof LegacyInventoryTab)) return false;
        screen.setDragging(false);
        return true;
    }
}
