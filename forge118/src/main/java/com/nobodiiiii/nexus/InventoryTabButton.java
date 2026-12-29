package com.nobodiiiii.nexus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.event.ScreenEvent;

import java.util.EnumMap;

import static com.nobodiiiii.nexus.InventoryTabIcon.DISPLAY;
import static com.nobodiiiii.nexus.InventoryTabIcon.SIZE;

public final class InventoryTabButton extends Button {
    private static final ResourceLocation TABS = new ResourceLocation("textures/gui/advancements/tabs.png");
    private static final EnumMap<InventoryTabIcon, ResourceLocation> ICONS = new EnumMap<>(InventoryTabIcon.class);
    private final AbstractContainerScreen<?> screen;
    private final InventoryTab tab;
    private final InventoryTabIcon icon;

    InventoryTabButton(AbstractContainerScreen<?> screen, InventoryTab tab, OnPress press) {
        super(0, 0, InventoryTab.WIDTH, InventoryTab.HEIGHT,
            NexusScreen.text(tab.tooltipKey(), tab.target().caption()), press);
        this.screen = screen;
        this.tab = tab;
        icon = InventoryTabIcon.forVersion(tab.target().version());
        position();
    }

    @Override public void onPress() {
        if (!tab.selected()) super.onPress();
    }

    @Override public void playDownSound(SoundManager sounds) {
        if (!tab.selected()) super.playDownSound(sounds);
    }

    private int right() { return screen.getGuiLeft() + screen.getXSize(); }

    // In this version drawing and hit testing both read the widget fields directly.
    private void position() {
        int space = screen.width - right() - 2;
        boolean above = space >= 32 && space < 32 + InventoryTab.WIDTH - InventoryTab.OVERLAP
            && !Minecraft.getInstance().player.getActiveEffects().isEmpty();
        x = tab.left(right(), screen.width) - (above ? tab.index() * InventoryTab.WIDTH : 0);
        y = above ? screen.getGuiTop() - InventoryTab.HEIGHT : tab.top(screen.getGuiTop(), screen.height);
    }

    @Override protected boolean clicked(double mouseX, double mouseY) {
        position();
        return super.clicked(mouseX, mouseY);
    }

    @Override public boolean isMouseOver(double mouseX, double mouseY) {
        position();
        return super.isMouseOver(mouseX, mouseY);
    }

    @Override public void render(PoseStack gui, int mouseX, int mouseY, float partial) {
        position();
        super.render(gui, mouseX, mouseY, partial);
    }

    @Override public void renderButton(PoseStack gui, int mouseX, int mouseY, float partial) {
        RenderSystem.setShader(GameRenderer::getPositionTexShader);
        RenderSystem.setShaderColor(1, 1, 1, 1);
        RenderSystem.enableBlend();
        RenderSystem.setShaderTexture(0, TABS);
        blit(gui, x, y, 96 + tab.part() * InventoryTab.WIDTH, tab.selected() ? 92 : 64,
            InventoryTab.WIDTH, InventoryTab.HEIGHT);
        if (icon == null || icon.pixels() == null) {
            drawCenteredString(gui, Minecraft.getInstance().font, tab.shortVersion(), x + 14, y + 10, 0xffffff);
            return;
        }
        RenderSystem.setShaderTexture(0, ICONS.computeIfAbsent(icon, InventoryTabButton::upload));
        blit(gui, x + InventoryTab.ICON_X, y + InventoryTab.ICON_Y, DISPLAY, DISPLAY, 0, 0, SIZE, SIZE, SIZE, SIZE);
    }

    private static ResourceLocation upload(InventoryTabIcon icon) {
        var texture = new DynamicTexture(SIZE, SIZE, false);
        PanelSprites.upload(texture, icon.pixels(), SIZE);
        texture.setFilter(true, false);
        return Minecraft.getInstance().getTextureManager().register("nexus_inventory_tab", texture);
    }

    static void drawTooltip(ScreenEvent.DrawScreenEvent.Post event) {
        for (var child : event.getScreen().children()) {
            if (child instanceof InventoryTabButton button && button.visible && button.isHovered) {
                event.getScreen().renderTooltip(event.getPoseStack(), button.getMessage(), event.getMouseX(), event.getMouseY());
                return;
            }
        }
    }

    static boolean release(Screen screen, int button) {
        if (button != 0 || !screen.isDragging() || !(screen.getFocused() instanceof InventoryTabButton)) return false;
        screen.setDragging(false);
        return true;
    }

    static void handleTabRelease(ScreenEvent.MouseReleasedEvent.Pre event) {
        if (release(event.getScreen(), event.getButton())) event.setCanceled(true);
    }

    // Forge 40 exposes only a compact-mode event. Supply the actual offset before
    // the native screen chooses between compact and expanded effects.
    public static int effectsLeft(int left, Screen screen) {
        for (var child : screen.children()) {
            if (!(child instanceof InventoryTabButton button) || !button.visible || left != button.right() + 2) continue;
            int next = left + InventoryTab.WIDTH - InventoryTab.OVERLAP;
            if (screen.width - next >= 32) return next;
        }
        return left;
    }
}
