package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.world.level.storage.LevelResource;

import java.util.function.Consumer;

/** Pure modern world/server/input session platform (no LWJGL, OS windowing or rendering). */
final class ModernSessionPlatform implements SessionPlatform {
    static final ModernSessionPlatform INSTANCE = new ModernSessionPlatform();
    private Minecraft client() { return Minecraft.getInstance(); }

    @Override public String translate(String key) { return NexusScreen.text(key).getString(); }
    @Override public void debugMessage(String text) {
        var player = client().player;
        if (player != null) player.displayClientMessage(NexusScreen.literal(text), false);
    }
    @Override public void debugSummary(String title,String details) {
        var player=client().player;
        if (player==null) return;
        var hover=new HoverEvent(HoverEvent.Action.SHOW_TEXT,NexusScreen.literal(details));
        player.displayClientMessage(NexusScreen.literal(title).copy().withStyle(style -> style.withHoverEvent(hover)),false);
    }
    @Override public String loader() { return com.nobodiiiii.nexus.bridge.GameVersion.loaders(Nexus.VERSION).get(0); }
    @Override public String version() { return Nexus.VERSION; }
    @Override public BridgeFiles bridge() { return Nexus.bridge(); }

    @Override public Host eligibleHost() {
        var mc = client();
        if (!ZoneUiRuntime.eligibility(mc).isEmpty()) return null;
        return new Host(mc.getSingleplayerServer(), mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT),
            mc.player.getGameProfile().getName(), mc.player.getUUID());
    }

    @Override public boolean hasLevel() { return client().level != null; }
    @Override public boolean hasServer() { return client().getSingleplayerServer() != null; }
    @Override public boolean published() { return hasServer() && client().getSingleplayerServer().isPublished(); }
    @Override public boolean title() { return client().screen instanceof TitleScreen && !hasServer() && !hasLevel(); }
    @Override public boolean paused() { return client().isPaused(); }
    @Override public void execute(Runnable work) { client().execute(work); }

    @Override public boolean submit(Consumer<Commands> work) {
        var server = ModernPlatform.server();
        return ZoneServerWake.submitHandoff(server, () -> {
            if (server instanceof net.minecraft.client.server.IntegratedServer integrated && integrated.isPublished()) return;
            work.accept(new Commands() {
                @Override public JsonObject player(BridgeFiles.Command command) throws Exception {
                    return Nexus.instance.runZonePlayerCommand(server, command);
                }
                @Override public JsonObject prepared(ZoneHandoffControl.Message message) throws Exception {
                    var level = server.overworld();
                    return ZoneTicketManager.hasBox(level) ? ZoneBoxRuntime.prepared(level, message)
                        : StreamingWorld.preparedZoneCommand(level, Nexus.instance.player(server), message);
                }
            });
        });
    }

    @Override public void tickInput() {
        ZoneInputRouter.tick();
        ZoneInventorySwitch.tick(client());
        ZoneCrossInteraction.announceSettlement();
        ZoneRemoteUi.tick(client());
    }

    @Override public void cross(ZoneHandoffControl.Message message, boolean returned) {
        if (returned) ZoneCrossInteraction.receiveReturned(message);
        else ZoneCrossInteraction.receive(message);
    }

    @Override public void screen(LoopbackHub.Lease lease, JsonObject data, boolean input) {
        if (input) ZoneRemoteUi.receiveInput(lease, data);
        else ZoneRemoteUi.receiveState(lease, data);
    }

    @Override public void detach() {
        ZoneRemoteUi.detach();
        ZoneInputRouter.disconnect();
    }

    @Override public void leaveWorld() { Nexus.leaveWorld(); }

    @Override public void returnToMenu() {
        if (!(client().screen instanceof TitleScreen)) client().setScreen(new TitleScreen());
    }
}
