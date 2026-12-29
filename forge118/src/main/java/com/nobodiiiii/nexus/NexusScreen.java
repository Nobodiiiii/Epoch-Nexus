package com.nobodiiiii.nexus;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.chat.TranslatableComponent;
import net.minecraftforge.eventbus.api.IEventBus;
import org.lwjgl.glfw.GLFW;

public final class NexusScreen extends PanelScreen {
    enum Tab { GRID, CHUNKS, INSTANCES, STORED }

    private static final KeyMapping KEY = Features.HOTKEY
        ? new KeyMapping("key.epoch_nexus.open", GLFW.GLFW_KEY_X, "key.categories.epoch_nexus") : null;

    private NexusScreen(Minecraft client, Tab tab, com.nobodiiiii.nexus.zone.ZoneBounds draft) {
        super(text("epoch_nexus.gui.title"), new NexusPanel(client, tab, draft));
    }

    static Component text(String key, Object... args) {
        return new TranslatableComponent(key, args);
    }

    static Component literal(String text) {
        return new TextComponent(text);
    }

    static void registerKey(IEventBus bus) {
        if (!Features.HOTKEY) return;
        bus.addListener((net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent event) ->
            event.enqueueWork(() -> net.minecraftforge.client.ClientRegistry.registerKeyBinding(KEY)));
    }

    static void checkKey() {
        if (!Features.HOTKEY) return;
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
        if (!Features.PANEL) return;
        var client = Minecraft.getInstance();
        ZoneLocalSession.startMain();
        client.setScreen(new NexusScreen(client, tab, draft));
    }

}
