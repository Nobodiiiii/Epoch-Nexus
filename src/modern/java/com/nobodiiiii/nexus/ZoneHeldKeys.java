package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Options;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Predicate;

import static org.lwjgl.glfw.GLFW.*;

/** Temporarily restores held bindings for the focused recipient. GLFW still owns all input events. */
final class ZoneHeldKeys {
    private final Map<KeyMapping, InputConstants.Key> borrowed = new IdentityHashMap<>();

    void begin(Iterable<KeyMapping> bindings, Predicate<InputConstants.Key> down) {
        clear();
        for (var binding : bindings) {
            var key = binding.getKey();
            if (!binding.isUnbound() && down.test(key)) {
                borrowed.put(binding, key);
                setDown(binding, true);
            }
        }
    }

    void check(Predicate<InputConstants.Key> down) {
        borrowed.entrySet().removeIf(entry -> {
            if (entry.getValue().equals(entry.getKey().getKey()) && down.test(entry.getValue())) {
                setDown(entry.getKey(), true);
                return false;
            }
            setDown(entry.getKey(), false);
            return true;
        });
    }

    void release(InputConstants.Key key) {
        borrowed.entrySet().removeIf(entry -> {
            if (!entry.getValue().equals(key)) return false;
            setDown(entry.getKey(), false);
            return true;
        });
    }

    void clear() {
        for (var binding : borrowed.keySet()) setDown(binding, false);
        borrowed.clear();
    }
    boolean active() { return !borrowed.isEmpty(); }

    static java.util.List<KeyMapping> movement(Options options) {
        return java.util.List.of(options.keyUp, options.keyDown, options.keyLeft, options.keyRight,
            options.keyJump, options.keySprint, options.keyShift);
    }

    static Iterable<KeyMapping> gameplay(Options options) {
        return java.util.List.of(options.keyUp, options.keyDown, options.keyLeft, options.keyRight, options.keyJump,
            options.keySprint, options.keyShift, options.keyAttack, options.keyUse);
    }

    static void setDown(KeyMapping binding, boolean down) {
        // KeyMapping.setDown is virtual. A ToggleKeyMapping treats true as a new edge and ignores false.
        try { Binding.DOWN.setBoolean(binding, down); }
        catch (IllegalAccessException failure) { throw new IllegalStateException("无法恢复原生按键按住状态", failure); }
    }

    private static final class Binding {
        static final Field DOWN = ZoneNativeMining.field(KeyMapping.class, "isDown", "f_90817_");
        static final Field CLICKS = ZoneNativeMining.field(KeyMapping.class, "clickCount", "f_90818_");
    }

    static void clearBinding(KeyMapping binding) {
        setDown(binding, false);
        clearClicks(binding);
    }

    static void clearClicks(KeyMapping binding) {
        try { Binding.CLICKS.setInt(binding, 0); }
        catch (IllegalAccessException failure) { throw new IllegalStateException("无法清理原生按键边沿", failure); }
    }

    private static final java.util.Set<Integer> SCANS = new java.util.HashSet<>();

    static void clearDevice() { SCANS.clear(); }

    static void observe(int scan, int action) {
        if (scan <= 0) return;
        if (action == GLFW_RELEASE) SCANS.remove(scan);
        else if (action == GLFW_PRESS) SCANS.add(scan);
    }

    static boolean localDown(InputConstants.Key key) {
        return !ZoneInputRouter.waiting(key) && physicallyDown(key);
    }

    // A device fence consumes edges, including releases. Borrowed movement
    // still follows physical state without replaying a click or toggle.
    static boolean physicallyDown(InputConstants.Key key) {
        var client = net.minecraft.client.Minecraft.getInstance();
        long window = client.getWindow().getWindow();
        int code = key.getValue();
        return switch (key.getType()) {
            case MOUSE -> glfwGetMouseButton(window, code) == GLFW_PRESS;
            case SCANCODE -> SCANS.contains(code) && client.isWindowActive();
            case KEYSYM -> code >= GLFW_KEY_SPACE && code <= GLFW_KEY_LAST && glfwGetKey(window, code) == GLFW_PRESS;
        };
    }
}
