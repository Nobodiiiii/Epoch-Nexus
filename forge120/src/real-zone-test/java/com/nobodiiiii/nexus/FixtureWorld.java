package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraftforge.event.ServerChatEvent;


final class FixtureWorld {
    static void open(Minecraft client, String name) {
        client.createWorldOpenFlows().loadLevel(client.screen, name);
    }

    static void text(Minecraft client, String line) {
        var screen = new ChatScreen("");
        client.setScreen(screen);
        if (client.screen != screen) throw new IllegalStateException("Native chat screen was blocked");
        try { screen.handleChatInput(line, true); }
        finally { if (client.screen == screen) client.setScreen(null); }
    }

    static String chatText(ServerChatEvent event) { return event.getRawText(); }

    static InteractionResult use(Minecraft client, BlockHitResult hit) {
        return client.gameMode.useItemOn(client.player, InteractionHand.MAIN_HAND, hit);
    }
}
