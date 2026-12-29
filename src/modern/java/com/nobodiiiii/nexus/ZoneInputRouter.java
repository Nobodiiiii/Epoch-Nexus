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
    private static ZonePlayGate.Edge attack;
    private static long localEdge;
    private static boolean relocked;
    private static boolean inWorld, background;
    private static final int[] movementScans = new int[7];

    /** The screen relay can claim the cursor and these callbacks for its current session. */
    static void remoteUi(RemoteUi next) {
        remoteUi = next;
        pump(Minecraft.getInstance());
    }

    static boolean blocked() { return gate.blocked() || remoteUi != null || ZoneFramePresenter.blocksInput(); }
    private static boolean resuming() {
        return relocked && (gate.canRelock() || gate.phase() == ZonePlayGate.Phase.COOLDOWN);
    }
    static boolean movementAllowed() {
        return remoteUi == null && (!gate.blocked() || gate.placing() || resuming()) && !ZoneFramePresenter.blocksInput();
    }

    // Until a real menu opens, movement and releases stay native. Use presses can
    // update the held bit, but cannot accumulate edges during the loan.
    static boolean placementInput(net.minecraft.client.Options options, InputConstants.Key code, int scan, int action, int modifiers) {
        return remoteUi == null && (gate.placing() || resuming() && movementKey(options, code)) && (action == GLFW_RELEASE
            || bindings(ZoneHeldKeys.movement(options), code, scan, modifiers) != 0);
    }

    private static int scanCode(InputConstants.Key key) {
        return switch (key.getType()) {
            case SCANCODE -> key.getValue();
            case KEYSYM -> key.getValue() >= GLFW_KEY_SPACE && key.getValue() <= GLFW_KEY_LAST
                ? glfwGetKeyScancode(key.getValue()) : 0;
            default -> 0;
        };
    }

    static boolean movementKey(net.minecraft.client.Options options, InputConstants.Key key) {
        if (key.getType() == InputConstants.Type.MOUSE || key.equals(options.keyInventory.getKey())) return false;
        int scan = scanCode(key);
        return scan != glfwGetKeyScancode(GLFW_KEY_ESCAPE) && !matchesScan(options.keyInventory, scan);
    }
    static ZonePlayGate.Phase phase() { return gate.phase(); }
    static boolean waiting(InputConstants.Key key) { return devices.waiting(key); }

    static ZonePlayGate.Id transaction(UUID interaction, long epoch) {
        String session = AutoRuntime.activeSessionId();
        return session.isEmpty() ? null : new ZonePlayGate.Id(UUID.fromString(session), epoch, interaction);
    }

    static boolean opening(ZonePlayGate.Id id) { return opening(id, false); }

    static boolean opening(ZonePlayGate.Id id, boolean placing) {
        if (id == null || !gate.begin(id, placing)) return false;
        relocked = false;
        if (!placing) wipe(Minecraft.getInstance());
        return true;
    }

    static boolean screenOpened(ZonePlayGate.Screen screen) {
        if (screen.id().interaction() == null || !screen.id().equals(gate.id())) return false;
        boolean fromPlay = gate.placing();
        gate.opening(screen);
        if (!gate.showing(screen)) return false;
        if (fromPlay) wipe(Minecraft.getInstance());
        ZoneHeldUse.screenOpened(screen.id().interaction(),screen.menu());
        return true;
    }

    static void screenLost(ZonePlayGate.Screen screen) {
        gate.closed(screen);
        remoteUi = null;
    }

    static void disconnect() {
        ZoneHeldUse.detach();
        ZoneCrossInteraction.cancelDig();
        gate.clear();
        remoteUi = null;
        mode = Mode.LOCAL_PLAY;
        background = false;
        relocked = false;
        attack = null;
        cursor.invalidate();
        Arrays.fill(movementScans, 0);
        ZoneHeldKeys.clearDevice();
        ZoneNativeInput.resetDeviceTransition();
    }

    static void screenClosing() { gate.closing(); }
    static void screenClosed(ZonePlayGate.Screen screen) { gate.closed(screen); }
    static void returned(ZonePlayGate.Id id, int menu) {
        if (id==null) return;
        if (id.equals(gate.id()) && gate.placing()) discardUseClicks();
        ZoneHeldUse.returned(id.interaction());
        gate.returned(id,menu);
    }

    static void tick() {
        gate.tick();
        var mc=Minecraft.getInstance();
        if (mc.player!=null && ZoneHeldUse.tracking())
            ZoneHeldUse.poll(mc.options.keyUse.isDown(),playFocused(mc),remoteUi!=null,useKeys(mc));
        ZoneCrossInteraction.tickDigInput();
    }

    static ZoneHeldUse.Keys useKeys(Minecraft mc) {
        var input=mc.player.input;
        int movement=(input.up?1:0)|(input.down?2:0)|(input.left?4:0)|(input.right?8:0)|(input.jumping?16:0);
        long window=mc.getWindow().getWindow();
        int mods=modifier(window,GLFW_KEY_LEFT_SHIFT,GLFW_KEY_RIGHT_SHIFT,GLFW_MOD_SHIFT)
            | modifier(window,GLFW_KEY_LEFT_CONTROL,GLFW_KEY_RIGHT_CONTROL,GLFW_MOD_CONTROL)
            | modifier(window,GLFW_KEY_LEFT_ALT,GLFW_KEY_RIGHT_ALT,GLFW_MOD_ALT)
            | modifier(window,GLFW_KEY_LEFT_SUPER,GLFW_KEY_RIGHT_SUPER,GLFW_MOD_SUPER);
        return new ZoneHeldUse.Keys(movement,mods);
    }

    private static int modifier(long window,int left,int right,int bit) {
        return glfwGetKey(window,left)==GLFW_PRESS || glfwGetKey(window,right)==GLFW_PRESS ? bit : 0;
    }

    static void localScreenTransition(Minecraft client) { wipe(client); }

    private static void wipe(Minecraft client) {
        ZoneHeldUse.clearTurns();
        devices.fence();
        attack = null;
        cursor.invalidate();
        ZoneNativeInput.resetDeviceTransition();
        KeyMapping.releaseAll();
        for (var key : client.options.keyMappings) ZoneHeldKeys.clearBinding(key);
        var mouse = client.mouseHandler;
        ZoneMouseBaseline.clearButtons(mouse);
        ZoneMouseBaseline.align(mouse, mouse.xpos(), mouse.ypos());
        Arrays.fill(movementScans, 0);
    }

    static ZonePlayGate.Edge nextEdge() { return new ZonePlayGate.Edge(cursor.generation(), ++localEdge); }

    static ZonePlayGate.Edge consumeEdge(boolean attacking) {
        if (attacking) {
            var edge = attack;
            attack = null;
            return edge;
        }
        // Each actual startUseItem dispatch (press or vanilla repeat) owns one id.
        return nextEdge();
    }

    private static void discardUseClicks() {
        var mc=Minecraft.getInstance();
        if (mc!=null && mc.options!=null) ZoneHeldKeys.clearClicks(mc.options.keyUse);
    }

    public static boolean canConsumeUse() {
        if (!gate.placing() && !ZoneNativeInput.pending()) return true;
        discardUseClicks();
        return false;
    }

    public static boolean canRepeatUse() {
        return !ZoneNativeInput.pending() && ZoneHeldUse.canRepeat(gate.placing());
    }

    public static boolean consumeUse(KeyMapping key) {
        return canConsumeUse() && key.consumeClick();
    }

    public static boolean repeatUse(KeyMapping key) {
        return canRepeatUse() && key.isDown();
    }

    private static boolean heldUsePress(Minecraft client, InputConstants.Key key, int scan, int action, int modifiers) {
        return action == GLFW_PRESS && gate.placing() && remoteUi == null && playFocused(client)
            && bindings(List.of(client.options.keyUse), key, scan, modifiers) != 0;
    }

    private static void localEdge(Minecraft client, InputConstants.Key key, int scan, int modifiers) {
        if (bindings(List.of(client.options.keyAttack), key, scan, modifiers) != 0) attack = nextEdge();
    }

    static Mode mode(boolean ui) { return ui ? Mode.REMOTE_UI : Mode.LOCAL_PLAY; }

    private static boolean authority() {
        return ZoneLocalSession.ownsNativePlayer();
    }

    static boolean playFocused(Minecraft client) {
        return client.isWindowActive() && client.player != null && client.screen == null && client.getOverlay() == null;
    }

    static void pump(Minecraft client) {
        if (client.level == null) {
            background = false;
            if (inWorld) {
                inWorld = false;
                ZoneRemoteUi.detach();
                disconnect();
                devices.clear();
                ZoneMouseBaseline.clearButtons(client.mouseHandler);
                if (client.mouseHandler.isMouseGrabbed()) client.mouseHandler.releaseMouse();
            }
            return;
        }
        inWorld = true;
        boolean rear = ZoneFramePresenter.blocksInput();
        if (rear && !background) {
            wipe(client);
            ZoneHeldKeys.clearDevice();
            if (client.mouseHandler.isMouseGrabbed()) client.mouseHandler.releaseMouse();
        }
        background = rear;
        var id = gate.id();
        if (id != null && !id.session().toString().equals(AutoRuntime.activeSessionId())) {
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
            if (rear || !authority()) gate.baselineReady();
            else if (playFocused(client) && !relocked) {
                wipe(client);
                relocked = true;
                cursor.relock();
                if (!client.mouseHandler.isMouseGrabbed()) client.mouseHandler.grabMouse();
                ZoneNativeInput.resumeMovement(client);
                var bindings = ZoneHeldKeys.movement(client.options);
                for (int i = 0; i < movementScans.length; i++) {
                    var binding = bindings.get(i);
                    if (binding.isDown()) movementScans[i] = scanCode(binding.getKey());
                }
            } else if (relocked && !cursor.priming()) gate.baselineReady();
        }
        Nexus.bridge().diagnostics.put("zonePlayPhase", gate.phase().name());
    }

    public static boolean key(long window, int key, int scan, int action, int modifiers) {
        var client = Minecraft.getInstance();
        if (client.level == null || client.getWindow().getWindow() != window) return true;
        if (ZoneNativeUse.dispatching()) return true;
        if (action==GLFW_RELEASE && remoteUi==null && client.options.keyUse.matches(key,scan)) ZoneHeldUse.releaseKey();
        var code = InputConstants.getKey(key, scan);
        var alias = scan <= 0 ? code : InputConstants.Type.SCANCODE.getOrCreate(scan);
        boolean rear = ZoneFramePresenter.blocksInput();
        boolean placement = !rear && (placementInput(client.options, code, scan, action, modifiers)
            || heldUsePress(client, code, scan, action, modifiers));
        boolean allowed = devices.event(code.equals(alias) ? List.of(code) : List.of(code, alias),
            action == GLFW_PRESS, action == GLFW_RELEASE, blocked() && !placement);
        // Track releases for the handoff fence, but never route local events into a borrowed Screen.
        if (rear) return false;
        if (action == GLFW_RELEASE) {
            for (int i = 0; i < movementScans.length; i++) if (movementScans[i] == scan) movementScans[i] = 0;
        } else if (scan > 0 && scan <= 0x1ff && allowed && action == GLFW_PRESS && authority() && playFocused(client)) {
            long matched = bindings(ZoneHeldKeys.movement(client.options), code, scan, modifiers);
            for (int i = 0; i < movementScans.length; i++) if ((matched & (1L << i)) != 0) movementScans[i] = scan;
        }
        ZoneNativeInput.key(key, scan, action);
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.key(key, scan, action, modifiers);
        if (placement) return allowed && authority();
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
        return scanCode(binding.getKey()) == scan;
    }

    static boolean movementDown(KeyMapping binding, int scan) {
        return matchesScan(binding, scan) && com.nobodiiiii.nexus.gpu.NativeGpuBridge.windowKeyDown(scan);
    }

    static void arrived(Minecraft client, ZoneWindowHandoff.Held held) {
        background = false;
        wipe(client);
        cursor.relock();
        if (held != null) for (int i = 0; i < movementScans.length; i++) movementScans[i] = held.scans().get(i);
        ZoneNativeInput.acceptHeld(held);
    }

    public static boolean character(long window, int codePoint, int modifiers) {
        if (remoteUi == null && !ZoneFramePresenter.blocksInput()) return true;
        var client = Minecraft.getInstance();
        if (client.level == null || client.getWindow().getWindow() != window) return true;
        if (ZoneFramePresenter.blocksInput()) return false;
        return remoteUi == null || !client.isWindowActive() || !remoteUi.character(codePoint, modifiers);
    }

    public static boolean button(long window, int button, int action, int modifiers) {
        var client = Minecraft.getInstance();
        if (client.level == null || client.getWindow().getWindow() != window || button < 0 || button > GLFW_MOUSE_BUTTON_LAST) return true;
        if (ZoneNativeUse.dispatching()) return true;
        if (action==GLFW_RELEASE && remoteUi==null && client.options.keyUse.matchesMouse(button)) ZoneHeldUse.releaseKey();
        var code = InputConstants.Type.MOUSE.getOrCreate(button);
        boolean rear = ZoneFramePresenter.blocksInput();
        boolean placement = !rear && (placementInput(client.options, code, 0, action, modifiers)
            || heldUsePress(client, code, 0, action, modifiers));
        boolean allowed = devices.event(List.of(code), action == GLFW_PRESS, action == GLFW_RELEASE, blocked() && !placement);
        if (rear) return false;
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.button(button, action, modifiers);
        if (placement) {
            ZoneNativeInput.mouse(button, action);
            return allowed && authority();
        }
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
        if (client.level == null || client.getWindow().getWindow() != window) return true;
        if (ZoneFramePresenter.blocksInput()) return false;
        if (remoteUi != null) return !client.isWindowActive() || !remoteUi.cursor(x, y);
        if (cursor.priming() || !movementAllowed() && client.screen == null) {
            ZoneMouseBaseline.align(client.mouseHandler, x, y);
            return false;
        }
        return true;
    }

    public static Runnable queueCursor(Runnable motion) {
        long collected = cursor.generation();
        return () -> { if (cursor.current(collected)) motion.run(); };
    }

    public static boolean beforeGrab() {
        if (ZoneNativeUse.dispatching()) return false;
        return movementAllowed();
    }

    public static void afterGrab(MouseHandler mouse) {
        var client = Minecraft.getInstance();
        for (var binding : client.options.keyMappings)
            if (resuming() || !movementAllowed() || waiting(binding.getKey())) ZoneHeldKeys.clearBinding(binding);
    }

    static void polled() {
        if (!cursor.polled()) return;
        var client = Minecraft.getInstance();
        double[] x = new double[1], y = new double[1];
        glfwGetCursorPos(client.getWindow().getWindow(), x, y);
        ZoneMouseBaseline.align(client.mouseHandler, x[0], y[0]);
        ZoneNativeInput.resetMouseTracking();
    }

    public static boolean turnAllowed() { return ZoneNativeUse.invokingTurn() || authority() && movementAllowed() && !cursor.priming(); }

    public static boolean scroll(long window, double x, double y) {
        if (ZoneNativeUse.dispatching()) return true;
        var client = Minecraft.getInstance();
        if (client.level == null || client.getWindow().getWindow() != window) return true;
        if (ZoneFramePresenter.blocksInput()) return false;
        if (remoteUi != null && client.isWindowActive()) return !remoteUi.scroll(x, y);
        if (client.screen==null && ZoneHeldUse.scroll(x,y)) return false;
        return authority() && (!blocked() || client.screen != null);
    }

    public static void turn(LocalPlayer player, double x, double y) {
        if (ZoneNativeUse.invokingTurn()) ZoneNativeUse.passed();
        else if (turnAllowed() && ZoneNativeUse.localTurn(player,x,y)) player.turn(x,y);
    }

    public static void focus(Minecraft client, boolean focused) {
        if (focused) return;
        ZoneHeldUse.releaseKey();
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
