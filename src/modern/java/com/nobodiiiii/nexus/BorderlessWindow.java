package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.platform.Window;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.Platform;

import java.util.Optional;
import java.util.function.LongSupplier;

import static org.lwjgl.glfw.GLFW.*;

/** Render-thread state for the single Minecraft window. Offscreen contexts never use these hooks. */
public final class BorderlessWindow {
    private static final boolean ENABLED = Platform.get() == Platform.WINDOWS;
    private static final java.lang.reflect.Field APPLIED = NativeField.find("window handoff", Window.class,
        "actuallyFullscreen", "f_85356_");
    private static Restore restore;
    private static int decorated, autoIconify;

    private BorderlessWindow() {}

    record Restore(int x, int y, int width, int height, boolean maximized) {
        Restore {
            if (width <= 0 || height <= 0 || width > 65535 || height > 65535)
                throw new IllegalArgumentException("Invalid window restore size");
        }
    }

    // Forge creates or hands off the window before Minecraft installs its callbacks and calls setMode.
    public static LongSupplier startupMonitor(LongSupplier original) {
        return ENABLED ? () -> 0L : original;
    }

    public static VideoMode desktopMode(Monitor monitor, Optional<VideoMode> preferred) {
        return ENABLED ? monitor.getCurrentMode() : monitor.getPreferredVidMode(preferred);
    }

    /** Vanilla tests the return value for zero to decide whether to save its windowed bounds. */
    public static long previousMonitor(long monitor, Window window) {
        if (!ENABLED) return monitor;
        if (restore != null) return -1L;
        if (window.isFullscreen()) {
            long handle = window.getWindow();
            boolean maximized = glfwGetWindowAttrib(handle, GLFW_MAXIMIZED) == GLFW_TRUE;
            if (maximized) glfwRestoreWindow(handle);
            remember(handle, new Restore(window.getX(), window.getY(), window.getScreenWidth(), window.getScreenHeight(), maximized));
        }
        return monitor;
    }

    static void remember(long handle, Restore bounds) {
        if (restore != null) return;
        restore = bounds;
        decorated = glfwGetWindowAttrib(handle, GLFW_DECORATED);
        autoIconify = glfwGetWindowAttrib(handle, GLFW_AUTO_ICONIFY);
    }

    private static void style(long handle, boolean fullscreen) {
        glfwSetWindowAttrib(handle, GLFW_AUTO_ICONIFY, fullscreen ? GLFW_FALSE : autoIconify);
        glfwSetWindowAttrib(handle, GLFW_DECORATED, fullscreen ? GLFW_FALSE : decorated);
    }

    /** Keep the GLFW call in Window.setMode so other mods can inject before or after it. */
    public record Placement(long handle, long monitor, int x, int y, int width, int height, int refresh, boolean maximize) {
        public void finish() {
            if (maximize) glfwMaximizeWindow(handle);
        }
    }

    public static Placement prepareMonitor(long handle, long monitor, int x, int y, int width, int height, int refresh) {
        if (!ENABLED || restore == null)
            return new Placement(handle, monitor, x, y, width, height, refresh, false);
        if (monitor != 0) {
            int[] left = new int[1], top = new int[1];
            glfwGetMonitorPos(monitor, left, top);
            style(handle, true);
            return new Placement(handle, 0, left[0], top[0], width, height, GLFW_DONT_CARE, false);
        }
        var saved = restore;
        restore = null;
        style(handle, false);
        return new Placement(handle, 0, saved.x, saved.y, saved.width, saved.height, GLFW_DONT_CARE, saved.maximized);
    }

    static Restore restoreBounds() { return restore; }

    // The parked client skips updateDisplay, so apply its frame style before the native bridge aligns
    // its client area. Leave monitor selection, focus and the actual handoff to the foreground client.
    static boolean follow(Minecraft client, Restore target) {
        if (!ENABLED) return false;
        var window = client.getWindow();
        boolean fullscreen = target != null;
        boolean changed = (restore != null) != fullscreen;
        if (window.isFullscreen() != fullscreen || changed) {
            if (window.isFullscreen() != fullscreen) window.toggleFullScreen();
            // updateDisplay must not reapply the parked window's old coordinates on its first swap.
            if (APPLIED != null) try { APPLIED.setBoolean(window, fullscreen); }
            catch (IllegalAccessException failure) { NativeField.warn("window handoff", failure); }
            ClientSettingsSync.fullscreen(client, fullscreen);
        }
        if (changed) {
            long handle = window.getWindow();
            if (fullscreen) remember(handle, target);
            style(handle, fullscreen);
        }
        restore = target;
        return changed;
    }
}
