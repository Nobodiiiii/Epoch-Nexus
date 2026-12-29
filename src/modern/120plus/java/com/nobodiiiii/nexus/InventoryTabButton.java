package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.ScreenEvent;

import java.util.EnumMap;

import static com.nobodiiiii.nexus.InventoryTabIcon.DISPLAY;
import static com.nobodiiiii.nexus.InventoryTabIcon.SIZE;

final class InventoryTabButton extends Button {
    private static final EnumMap<InventoryTabIcon, ResourceLocation> ICONS = new EnumMap<>(InventoryTabIcon.class);
    private final AbstractContainerScreen<?> screen;
    private final InventoryTab tab;
    private final InventoryTabIcon icon;

    InventoryTabButton(AbstractContainerScreen<?> screen, InventoryTab tab, OnPress press) {
        super(0, 0, InventoryTab.WIDTH, InventoryTab.HEIGHT,
            NexusScreen.text(tab.tooltipKey(), tab.target().caption()), press, DEFAULT_NARRATION);
        this.screen = screen;
        this.tab = tab;
        icon = InventoryTabIcon.forVersion(tab.target().version());
        setTooltip(Tooltip.create(getMessage()));
    }

    @Override public void setMessage(Component message) {
        super.setMessage(message);
        setTooltip(Tooltip.create(message));
    }

    // Keep consuming presses on the selected tab so a carried stack cannot drop outside.
    @Override public void onPress() {
        if (!tab.selected()) super.onPress();
    }

    @Override public void playDownSound(SoundManager sounds) {
        if (!tab.selected()) super.playDownSound(sounds);
    }

    // Toggling the recipe book moves the inventory without reinitializing the screen.
    private int right() { return screen.getGuiLeft() + screen.getXSize(); }

    private boolean aboveEffects() {
        int space = screen.width - right() - 2;
        return space >= 32 && space < 32 + InventoryTab.WIDTH - InventoryTab.OVERLAP
            && !Minecraft.getInstance().player.getActiveEffects().isEmpty();
    }

    @Override public int getX() {
        int x = tab.left(right(), screen.width);
        return aboveEffects() ? x - tab.index() * InventoryTab.WIDTH : x;
    }

    @Override public int getY() {
        return aboveEffects() ? screen.getGuiTop() - InventoryTab.HEIGHT : tab.top(screen.getGuiTop(), screen.height);
    }

    @Override protected void renderWidget(GuiGraphics gui, int mouseX, int mouseY, float partial) {
        int x = getX(), y = getY();
        NativeScreen.drawInventoryTab(gui, x, y, tab.part(), tab.selected());
        if (icon == null || icon.pixels() == null) {
            gui.drawCenteredString(Minecraft.getInstance().font, tab.shortVersion(), x + 14, y + 10, 0xffffff);
            return;
        }
        var texture = ICONS.computeIfAbsent(icon, InventoryTabButton::upload);
        gui.blit(texture, x + InventoryTab.ICON_X, y + InventoryTab.ICON_Y, DISPLAY, DISPLAY, 0, 0, SIZE, SIZE, SIZE, SIZE);
    }

    private static ResourceLocation upload(InventoryTabIcon icon) {
        var texture = new DynamicTexture(SIZE, SIZE, false);
        PanelSprites.upload(texture, icon.pixels(), SIZE);
        texture.setFilter(true, false);
        return Minecraft.getInstance().getTextureManager().register("nexus_inventory_tab", texture);
    }

    // AbstractContainerScreen handles outside releases even after a widget took the press.
    static boolean release(Screen screen, int button) {
        if (button != 0 || !screen.isDragging() || !(screen.getFocused() instanceof InventoryTabButton)) return false;
        screen.setDragging(false);
        return true;
    }

    static void handleTabRelease(ScreenEvent.MouseButtonReleased.Pre event) {
        if (release(event.getScreen(), event.getButton())) event.setCanceled(true);
    }

    static void positionEffects(ScreenEvent.RenderInventoryMobEffects event) {
        for (var child : event.getScreen().children()) {
            if (!(child instanceof InventoryTabButton button) || !button.visible) continue;
            int x = button.getX() + button.getWidth() + 2;
            int space = button.screen.width - x;
            if (space >= 32 && event.getHorizontalOffset() == button.right() + 2) {
                event.setHorizontalOffset(x);
                if (space < 120) event.setCompact(true);
            }
            return;
        }
    }
}
