package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.chat.TranslatableComponent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.lwjgl.glfw.GLFW;

public final class NexusScreen extends Screen {
    enum Tab { GRID, CHUNKS, INSTANCES, STORED }

    private static final KeyMapping KEY = new KeyMapping("key.epoch_nexus.open", GLFW.GLFW_KEY_X, "key.categories.epoch_nexus");
    private final NexusPanel panel;

    private NexusScreen(Minecraft client, Tab tab, com.nobodiiiii.nexus.zone.ZoneBounds draft) {
        super(text("epoch_nexus.gui.title"));
        panel = new NexusPanel(client, tab, draft);
    }

    static Component text(String key, Object... args) {
        return new TranslatableComponent(key, args);
    }

    static Component literal(String text) {
        return new TextComponent(text);
    }

    static void registerKey(IEventBus bus) {
        bus.addListener((net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent event) ->
            event.enqueueWork(() -> net.minecraftforge.client.ClientRegistry.registerKeyBinding(KEY)));
    }

    static void checkKey() {
        var client = Minecraft.getInstance();
        while (KEY.consumeClick()) {
            if (client.screen == null) open(Tab.GRID);
        }
    }

    static void open(com.nobodiiiii.nexus.zone.ZoneBounds draft) {
        open(Tab.GRID, draft);
    }

    static void open(Tab tab) {
        open(tab, null);
    }

    private static void open(Tab tab, com.nobodiiiii.nexus.zone.ZoneBounds draft) {
        var client = Minecraft.getInstance();
        ZoneLocalSession.startMain(client);
        client.setScreen(new NexusScreen(client, tab, draft));
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void tick() {
        panel.tick();
    }

    @Override protected void init() { panel.init(this); }

    void clearButtons() {
        setFocused(null);
        clearWidgets();
    }

    Button button(int x, int y, int w, int h, String label, Button.OnPress press) {
        var message = literal(font.plainSubstrByWidth(label, w - 6));
        return addRenderableWidget(new Button(x, y, w, h, message, press));
    }

    @Override public void render(PoseStack pose, int mouseX, int mouseY, float partial) {
        renderBackground(pose);
        panel.refresh(this);
        super.render(pose, mouseX, mouseY, partial);
        panel.labels((message, y, color) ->
            drawCenteredString(pose, font, font.plainSubstrByWidth(message, width - 16), width / 2, y, color));
    }

    @Override public boolean mouseScrolled(double x, double y, double amount) {
        return panel.scroll(amount) || super.mouseScrolled(x, y, amount);
    }

    @Override public void onClose() {
        if (!panel.back()) super.onClose();
    }
}
