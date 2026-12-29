package com.nobodiiiii.nexus;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.client.util.InputMappings;
import static org.lwjgl.glfw.GLFW.*;

public final class LegacyControls {
    private final Minecraft mc;
    LegacyControls(Minecraft mc) { this.mc = mc; }

    static java.nio.file.Path selection(LegacyRuntime runtime,String folder) {
        return runtime.mc.getLevelSource().getBaseDir().resolve(folder);
    }
    static void refused(Minecraft client,String detail) {
        client.setScreen(new net.minecraft.client.gui.screen.ErrorScreen(
            new net.minecraft.util.text.StringTextComponent("Epoch Nexus"),
            new net.minecraft.util.text.StringTextComponent(detail)));
    }

    void open(String folder) { mc.loadLevel(folder); }
    void leave() { mc.clearLevel(); }
    // Video settings read MainWindow.isFullscreen() after toggling. Only the
    // exclusive mode needs a vanilla exit before a window handoff.
    public static boolean borderless() {
        return LegacyRuntime.current!=null && ZoneRenderSession.platform().bounds() != null;
    }
    boolean fullscreen() { return !borderless() && mc.getWindow().isFullscreen(); }
    void exitExclusive() {
        mc.getWindow().toggleFullScreen();
        // MainWindow defers the actual mode change until its next display update.
        mc.getWindow().updateDisplay();
    }
    static boolean control() { return Screen.hasControlDown(); }

    KeyBinding[] controls() {
        return new KeyBinding[]{mc.options.keyUp,mc.options.keyDown,mc.options.keyLeft,mc.options.keyRight,
            mc.options.keyJump,mc.options.keySprint,mc.options.keyShift};
    }
    static int scan(KeyBinding binding) {
        InputMappings.Input key = binding.getKey();
        return key.getType() == InputMappings.Type.SCANCODE ? key.getValue() :
            key.getType() == InputMappings.Type.KEYSYM && key.getValue() >= GLFW_KEY_SPACE && key.getValue() <= GLFW_KEY_LAST
                ? glfwGetKeyScancode(key.getValue()) : 0;
    }
    void releaseInput() {
        if (mc.mouseHandler.isMouseGrabbed()) mc.mouseHandler.releaseMouse();
        KeyBinding.releaseAll();
    }
    void drainInput() {} // GLFW callbacks are gated before dispatch.
    boolean focus() {
        if (!mc.isWindowActive()) return false;
        if (mc.mouseHandler.isMouseGrabbed()) return true;
        mc.mouseHandler.grabMouse();
        KeyBinding.releaseAll();
        return mc.mouseHandler.isMouseGrabbed();
    }
}
