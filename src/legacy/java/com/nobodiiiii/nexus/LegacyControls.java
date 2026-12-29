package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.settings.KeyBinding;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

final class LegacyControls {
    private final Minecraft mc;
    LegacyControls(Minecraft mc) { this.mc = mc; }

    static java.nio.file.Path selection(LegacyRuntime runtime,String folder) {
        return new java.io.File(runtime.home.resolve("saves").toFile(),folder).toPath();
    }
    static void refused(Minecraft client,String detail) {
        client.displayGuiScreen(new net.minecraft.client.gui.GuiErrorScreen("Epoch Nexus",detail));
    }

    void open(String folder) { mc.launchIntegratedServer(folder, "Epoch Nexus " + LegacyBindings.VERSION, null); }
    void leave() { mc.loadWorld((WorldClient) null); }
    boolean fullscreen() { return mc.isFullScreen(); }
    void exitExclusive() { mc.toggleFullscreen(); }
    static boolean control() { return Keyboard.isKeyDown(29) || Keyboard.isKeyDown(157); }

    KeyBinding[] controls() {
        return new KeyBinding[]{mc.gameSettings.keyBindForward, mc.gameSettings.keyBindBack, mc.gameSettings.keyBindLeft,
            mc.gameSettings.keyBindRight, mc.gameSettings.keyBindJump, mc.gameSettings.keyBindSprint, mc.gameSettings.keyBindSneak};
    }

    static int scan(KeyBinding binding) { return LegacyKeys.scan(binding.getKeyCode()); }
    void releaseInput() {
        mc.setIngameNotInFocus();
        KeyBinding.unPressAllKeys();
    }
    void drainInput() {
        // Only drain the native LWJGL queues. Forwarded GUI events have a separate source.
        while (Keyboard.next()) {}
        while (Mouse.next()) {}
        Mouse.getDX();
        Mouse.getDY();
        Mouse.getDWheel();
    }
    boolean focus() {
        if (!org.lwjgl.opengl.Display.isActive()) return false;
        if (mc.inGameHasFocus && Mouse.isGrabbed()) return true;
        if (mc.inGameHasFocus) mc.mouseHelper.grabMouseCursor();
        else mc.setIngameFocus();
        // 1.12 polls every physical binding on grab. Only the granted movement keys carry across.
        KeyBinding.unPressAllKeys();
        return mc.inGameHasFocus && (Mouse.isGrabbed() || Boolean.getBoolean("fml.noGrab"));
    }
}
