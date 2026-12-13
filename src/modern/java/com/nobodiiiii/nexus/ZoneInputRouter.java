package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.player.LocalPlayer;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.lwjgl.glfw.GLFW.*;

/** Leaves gameplay with the focused owner and routes only a cross-boundary Screen. */
public final class ZoneInputRouter {
    enum Mode { LOCAL_PLAY, REMOTE_UI }

    interface RemoteUi {
        boolean key(int key, int scan, int action, int modifiers);
        boolean character(int codePoint, int modifiers);
        boolean button(int button, int action, int modifiers);
        boolean cursor(double x, double y);
        boolean scroll(double x, double y);
        default void blur() {}
    }

    private static RemoteUi remoteUi;
    private static Mode mode = Mode.LOCAL_PLAY;
    private static final ZonePlayGate gate = new ZonePlayGate();
    private static final ZonePlayGate.Devices<InputConstants.Key> devices = new ZonePlayGate.Devices<>();
    private static final ZonePlayGate.Cursor cursor = new ZonePlayGate.Cursor();
    private static ZonePlayGate.Edge use, attack;
    private static long localEdge;
    private static boolean relocked;
    private static final int[] movementScans = new int[7];

    /** The screen relay can claim the cursor and these callbacks for its current session. */
    static void remoteUi(RemoteUi next) {
        remoteUi = next;
        pump(Minecraft.getInstance());
    }

    static boolean blocked() { return gate.blocked() || remoteUi != null; }
    static ZonePlayGate.Phase phase() { return gate.phase(); }
    static boolean waiting(InputConstants.Key key) { return devices.waiting(key); }

    static ZonePlayGate.Id transaction(UUID interaction, long epoch) {
        String session = AutoRuntime.activeSessionId();
        return session.isEmpty() ? null : new ZonePlayGate.Id(UUID.fromString(session), epoch, interaction);
    }

    static boolean opening(ZonePlayGate.Id id) {
        if (id == null || !gate.begin(id)) return false;
        relocked = false;
        wipe(Minecraft.getInstance());
        return true;
    }

    static boolean screenOpened(ZonePlayGate.Screen screen) {
        if (screen.id().interaction() == null || !screen.id().equals(gate.id())) return false;
        gate.opening(screen);
        return gate.phase() == ZonePlayGate.Phase.OPEN;
    }

    static void disconnect() {
        gate.clear();
        remoteUi = null;
        mode = Mode.LOCAL_PLAY;
        relocked = false;
        use = attack = null;
        cursor.invalidate();
        Arrays.fill(movementScans, 0);
        ZoneHeldKeys.clearDevice();
        ZoneNativeInput.resetDeviceTransition();
    }

    static void screenClosing() { gate.closing(); }
    static void screenClosed(ZonePlayGate.Screen screen) { gate.closed(screen); }
    static void returned(ZonePlayGate.Id id, int menu) { if (id != null) gate.returned(id, menu); }

    static void tick() { gate.tick(); }

    static void localScreenTransition(Minecraft client) { wipe(client); }

    private static void wipe(Minecraft client) {
        devices.fence();
        use = attack = null;
        cursor.invalidate();
        ZoneNativeInput.resetDeviceTransition();
        KeyMapping.releaseAll();
        for (var key : client.options.keyMappings) ZoneHeldKeys.clearBinding(key);
        var mouse = client.mouseHandler;
        ZoneMouseBaseline.clearButtons(mouse);
        ZoneMouseBaseline.align(mouse, mouse.xpos(), mouse.ypos());
        Arrays.fill(movementScans, 0);
    }

    static ZonePlayGate.Edge consumeEdge(boolean attacking) {
        if (attacking) {
            var edge = attack;
            attack = null;
            return edge;
        }
        var edge = use;
        use = null;
        return edge;
    }

    private static void edge(KeyMapping binding, ZonePlayGate.Edge edge) {
        var options = Minecraft.getInstance().options;
        if (binding == options.keyUse) use = edge;
        if (binding == options.keyAttack) attack = edge;
    }

    private static void localEdge(Minecraft client, InputConstants.Key key, int scan, int modifiers) {
        var bindings = List.of(client.options.keyUse, client.options.keyAttack);
        long matches = bindings(bindings, key, scan, modifiers);
        if (matches == 0) return;
        var edge = new ZonePlayGate.Edge(cursor.generation(), ++localEdge);
        for (int i = 0; i < bindings.size(); i++) if ((matches & 1L << i) != 0) edge(bindings.get(i), edge);
    }

    static Mode mode(boolean ui) { return ui ? Mode.REMOTE_UI : Mode.LOCAL_PLAY; }

    private static boolean authority() {
        return ZoneLocalSession.ownsNativePlayer();
    }

    static boolean playFocused(Minecraft client) {
        return client.isWindowActive() && client.player != null && client.screen == null && client.getOverlay() == null;
    }

    static void pump(Minecraft client) {
        var id = gate.id();
        if (id != null && (!id.session().toString().equals(AutoRuntime.activeSessionId()) || client.level == null)) {
            gate.clear();
            remoteUi = null;
            relocked = false;
        }
        var next = mode(remoteUi != null);
        if (mode != next) {
            mode = next;
            if (next == Mode.REMOTE_UI && client.mouseHandler.isMouseGrabbed()) client.mouseHandler.releaseMouse();
            Nexus.bridge().diagnostics.put("zoneInputRoute", next.name());
        }
        if (gate.canRelock() && remoteUi == null && client.screen == null) {
            if (!authority()) gate.baselineReady();
            else if (playFocused(client) && !relocked) {
                wipe(client);
                relocked = true;
                cursor.relock();
                if (!client.mouseHandler.isMouseGrabbed()) client.mouseHandler.grabMouse();
            } else if (relocked && !cursor.priming()) gate.baselineReady();
        }
        Nexus.bridge().diagnostics.put("zonePlayPhase", gate.phase().name());
    }

    public static boolean key(long window, int key, int scan, int action, int modifiers) {
        var client = Minecraft.getInstance();
        if (client.getWindow().getWindow() != window) return true;
        var code = InputConstants.getKey(key, scan);
        var alias = scan <= 0 ? code : InputConstants.Type.SCANCODE.getOrCreate(scan);
        boolean allowed = devices.event(code.equals(alias) ? List.of(code) : List.of(code, alias),
            action == GLFW_PRESS, action == GLFW_RELEASE, blocked());
        if (action == GLFW_RELEASE) {
            for (int i = 0; i < movementScans.length; i++) if (movementScans[i] == scan) movementScans[i] = 0;
        } else if (scan > 0 && scan <= 0x1ff && allowed && action == GLFW_PRESS && authority() && playFocused(client)) {
            long matched = bindings(ZoneHeldKeys.movement(client.options), code, scan, modifiers);
            for (int i = 0; i < movementScans.length; i++) if ((matched & (1L << i)) != 0) movementScans[i] = scan;
        }
        ZoneNativeInput.key(key, scan, action);
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.key(key, scan, action, modifiers);
        if (allowed && action == GLFW_PRESS && tunerPress(client, code, scan, modifiers)) return false;
        if (!WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null && !blocked()) return allowed;
        if (!authority()) return false;
        if (client.screen != null) return true;
        if (!allowed || blocked()) return false;
        if (action == GLFW_PRESS) localEdge(client, code, scan, modifiers);
        return true;
    }

    static ZoneWindowHandoff.Held heldMovement() {
        int mask = 0;
        var scans = new ArrayList<Integer>(movementScans.length);
        var bindings = ZoneHeldKeys.movement(Minecraft.getInstance().options);
        for (int i = 0; i < movementScans.length; i++) {
            int scan = movementScans[i];
            if (movementDown(bindings.get(i), scan)) mask |= 1 << i;
            else scan = 0;
            scans.add(scan);
        }
        return new ZoneWindowHandoff.Held(mask, scans);
    }

    static boolean matchesScan(KeyMapping binding, int scan) {
        if (scan <= 0 || scan > 0x1ff || binding.isUnbound()) return false;
        var key = binding.getKey();
        return switch (key.getType()) {
            case SCANCODE -> key.getValue() == scan;
            case KEYSYM -> key.getValue() >= GLFW_KEY_SPACE && key.getValue() <= GLFW_KEY_LAST
                && glfwGetKeyScancode(key.getValue()) == scan;
            default -> false;
        };
    }

    static boolean movementDown(KeyMapping binding, int scan) {
        return matchesScan(binding, scan) && com.nobodiiiii.nexus.gpu.NativeGpuBridge.windowKeyDown(scan);
    }

    static void arrived(Minecraft client, ZoneWindowHandoff.Held held) {
        wipe(client);
        cursor.relock();
        if (held != null) for (int i = 0; i < movementScans.length; i++) movementScans[i] = held.scans().get(i);
        ZoneNativeInput.acceptHeld(held);
    }

    public static boolean character(long window, int codePoint, int modifiers) {
        if (remoteUi == null) return true;
        var client = Minecraft.getInstance();
        return client.getWindow().getWindow() != window || !client.isWindowActive() || !remoteUi.character(codePoint, modifiers);
    }

    public static boolean button(long window, int button, int action, int modifiers) {
        var client = Minecraft.getInstance();
        if (client.getWindow().getWindow() != window || button < 0 || button > GLFW_MOUSE_BUTTON_LAST) return true;
        var code = InputConstants.Type.MOUSE.getOrCreate(button);
        boolean allowed = devices.event(List.of(code), action == GLFW_PRESS, action == GLFW_RELEASE, blocked());
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.button(button, action, modifiers);
        if (allowed && action == GLFW_PRESS && tunerPress(client, code, 0, modifiers)) return false;
        if (!WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null && !blocked()) return allowed;
        if (!authority()) return false;
        ZoneNativeInput.mouse(button, action);
        if (client.screen != null) return true;
        if (!allowed || blocked()) return false;
        if (action == GLFW_PRESS) localEdge(client, code, 0, modifiers);
        return true;
    }

    public static boolean cursor(long window, double x, double y) {
        var client = Minecraft.getInstance();
        if (client.getWindow().getWindow() != window) return true;
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.cursor(x, y);
        if (cursor.priming() || blocked() && client.screen == null) {
            ZoneMouseBaseline.align(client.mouseHandler, x, y);
            return false;
        }
        return true;
    }

    public static void queueCursor(Minecraft client, Runnable motion) {
        long collected = cursor.generation();
        client.execute(() -> { if (cursor.current(collected)) motion.run(); });
    }

    public static boolean beforeGrab() { return !blocked() || relocked && gate.canRelock() && remoteUi == null; }

    public static void afterGrab(MouseHandler mouse) {
        var client = Minecraft.getInstance();
        for (var binding : client.options.keyMappings)
            if (blocked() || waiting(binding.getKey())) ZoneHeldKeys.clearBinding(binding);
    }

    static void polled() {
        if (!cursor.polled()) return;
        var client = Minecraft.getInstance();
        double[] x = new double[1], y = new double[1];
        glfwGetCursorPos(client.getWindow().getWindow(), x, y);
        ZoneMouseBaseline.align(client.mouseHandler, x[0], y[0]);
        ZoneNativeInput.resetMouseTracking();
    }

    public static boolean turnAllowed() { return authority() && !blocked() && !cursor.priming(); }

    public static boolean scroll(long window, double x, double y) {
        var client = Minecraft.getInstance();
        if (client.getWindow().getWindow() != window) return true;
        if (remoteUi != null && client.isWindowActive()) return !remoteUi.scroll(x, y);
        return authority() && (!blocked() || client.screen != null);
    }

    public static void turn(LocalPlayer player, double x, double y) {
        if (turnAllowed()) player.turn(x, y);
    }

    public static void focus(Minecraft client, boolean focused) {
        if (focused) return;
        Arrays.fill(movementScans, 0);
        ZoneHeldKeys.clearDevice();
        if (remoteUi == null && !WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null) {
            ZoneNativeInput.resetDeviceTransition();
            return;
        }
        if (remoteUi != null) remoteUi.blur();
        wipe(client);
    }

    static long bindings(List<KeyMapping> bindings, InputConstants.Key key, int scan, int modifiers) {
        long result = 0;
        for (int i = 0; i < bindings.size(); i++) {
            var binding = bindings.get(i);
            var code = binding.getKey();
            int modifier = switch (binding.getKeyModifier()) {
                case SHIFT -> GLFW_MOD_SHIFT;
                case CONTROL -> GLFW_MOD_CONTROL;
                case ALT -> GLFW_MOD_ALT;
                default -> 0;
            };
            if (!binding.isUnbound() && (modifiers & modifier) == modifier
                && (code.equals(key) || scan > 0 && code.getType() == InputConstants.Type.SCANCODE && code.getValue() == scan))
                result |= 1L << i;
        }
        return result;
    }

    private static boolean tunerPress(Minecraft client, InputConstants.Key code, int scan, int modifiers) {
        if (!ZoneTunerClient.eligible(client)) return false;
        long matched = bindings(List.of(client.options.keyUse), code, scan, modifiers);
        boolean shift = (modifiers & GLFW_MOD_SHIFT) != 0;
        boolean ctrl = (modifiers & GLFW_MOD_CONTROL) != 0;
        return (matched & 1) != 0 && ZoneTunerClient.press(client, shift, ctrl);
    }

    private ZoneInputRouter() {}
}
