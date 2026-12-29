package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Event;
import com.nobodiiiii.nexus.zone.ZoneScreenWire.Kind;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

import static org.lwjgl.glfw.GLFW.*;

/** Routes native Screen input and advertises the independently presented screen generation. */
public final class ZoneRemoteUi {
    private record Notice(LoopbackHub.Lease lease, ZonePlayGate.Screen binding, long geometry, boolean open, long arrival) {}

    private static volatile ZoneMenuRelay.Receiver receiver;
    private static final ArrayBlockingQueue<Notice> transitions = new ArrayBlockingQueue<>(32);
    private static volatile Notice notice;
    private static volatile ZonePlayGate.Screen acknowledgedClose;
    private static Screen screen;
    private static ZonePlayGate.Screen localBinding;
    private static ZoneCrossInteraction.MenuAdmission localMenu;
    private static Notice processed;
    private static int revision, buttons, modifiers;
    private static long screenGeometry, nextNotice;
    private static double pointerX = .5, pointerY = .5;
    private static volatile WindowInput frontend;
    private static boolean dispatching;

    static synchronized void receiveState(LoopbackHub.Lease lease, JsonObject data) {
        if (data.has("reject")) {
            var view = receiver;
            if (view != null) view.receive(lease,data,false);
            ZoneFramePresenter.wake();
            return;
        }
        try { transition(lease,data); }
        catch (RuntimeException malformed) { Nexus.bridge().diagnostics.put("zoneUiInputError",malformed.toString()); }
    }

    private static void transition(LoopbackHub.Lease lease, JsonObject data) {
        long epoch = data.get("epoch").getAsBigDecimal().longValueExact();
        long geometry = data.get("geometry").getAsBigDecimal().longValueExact();
        int next = data.get("revision").getAsBigDecimal().intValueExact();
        int menu = data.get("menu").getAsBigDecimal().intValueExact();
        UUID interaction = data.has("interaction") ? UUID.fromString(data.get("interaction").getAsString()) : null;
        boolean open = data.get("open").getAsBoolean();
        var binding = new ZonePlayGate.Screen(new ZonePlayGate.Id(UUID.fromString(lease.session()), epoch, interaction), menu, next);
        if (data.has("ack") && data.get("ack").getAsBoolean()) {
            acknowledgedClose = binding;
            return;
        }
        var previous = notice;
        if (epoch < 1 || geometry < 1 || previous != null && previous.lease == lease
            && (epoch < previous.binding.id().epoch() || next < previous.binding.revision()
                || next == previous.binding.revision()
                    && (!binding.equals(previous.binding) || geometry != previous.geometry || !previous.open && open))) return;
        var nextNotice = new Notice(lease, binding, geometry, open, System.nanoTime());
        // Do not acknowledge or advance the watermark. The owner advertises
        // its current view until it is closed and the closure acknowledged.
        if ((previous == null || !binding.equals(previous.binding) || open != previous.open) && !transitions.offer(nextNotice)) {
            Nexus.bridge().diagnostics.put("zoneUiInputError","远程菜单状态队列已满");
            return;
        }
        notice = nextNotice;
        ZoneFramePresenter.wake();
    }

    static void receiveInput(LoopbackHub.Lease lease, JsonObject data) {
        var view = receiver;
        if (view == null) return;
        view.receive(lease,data,true);
        ZoneFramePresenter.wake();
    }

    static void tick(Minecraft client) {
        var sync = ZoneFramePresenter.worldFrames(client.level != null, ZoneRenderSession.frames());
        var config = sync == null ? null : sync.config();
        var lease = sync == null ? null : sync.connectedLease();
        if (config == null || lease == null) {
            var view = receiver;
            if (view != null) view.unavailable();
            // A temporary frame-link gap does not close a native Screen. Keep its
            // identity and pending close notice while the input link is live.
            if (sync != null && ZoneLocalSession.handoffAvailable()) return;
            if (screen != null || frontend != null || notice != null || receiver != null || !transitions.isEmpty())
                detach();
            return;
        }
        long epoch = config.epoch();
        boolean active = sync.ownsAuthority(config);
        if (frontend != null && (!active || frontend.epoch != epoch || frontend.lease != lease)) {
            frontend = null;
            ZoneInputRouter.remoteUi(null);
        }
        String session = AutoRuntime.activeSessionId();
        for (var change = transitions.peek(); change != null; change = transitions.peek()) {
            boolean sameSession = change.lease == lease && change.lease.session().equals(session);
            if (sameSession && change.binding.id().epoch() > epoch) break;
            transitions.poll();
            if (active && sameSession && change.binding.id().epoch() == epoch) peerState(client, change);
        }
        var incoming = notice;
        if (active && incoming != null && incoming.lease == lease && incoming.binding.id().epoch() == epoch && incoming.lease.session().equals(session)) {
            if (processed != null && processed.binding.equals(incoming.binding) && processed.open == incoming.open)
                peerState(client, incoming);
            if (frontend != null && System.nanoTime() - incoming.arrival > 850_000_000L) ZoneInputRouter.screenClosing();
        }
        advertise(client, config, active, lease);
        if (!active) {
            var view = receiver;
            if (view == null) return;
            if (localBinding.id().epoch()!=epoch || screenGeometry != config.uiEpoch()
                    || !ZoneFramePresenter.currentUiGeometry(config)) {
                view.unavailable();
                return;
            }
            for (int i = 0; i < 32; i++) {
                var connection = client.getConnection();
                if (receiver != view || client.screen != screen || !eligible(client)
                        || view.lease != sync.connectedLease() || connection==null) {
                    view.unavailable();
                    break;
                }
                var event = view.next();
                if (event == null) break;
                try {
                    var window = client.getWindow();
                    ZoneServerWake.menuInput(connection.getConnection(), localMenu,
                        () -> dispatch(screen, window.getGuiScaledWidth(), window.getGuiScaledHeight(), event));
                    Nexus.bridge().diagnostics.put("zoneUiInputSequence", event.sequence());
                } catch (RuntimeException failed) {
                    view.reject(failed.toString());
                    break;
                } finally { view.dispatched(); }
            }
        } else if (frontend != null) {
            frontend.relay.flushRefusal(sync,config);
            frontend.flushCursor();
        }
    }

    private static void peerState(Minecraft client, Notice incoming) {
        if (processed != null && processed.binding.equals(incoming.binding) && processed.open == incoming.open) {
            if (!incoming.open && processed != incoming) {
                sendCloseAck(incoming);
                processed = incoming;
            }
            return;
        }
        processed = incoming;
        var binding = incoming.binding;
        if (incoming.open) {
            if (!ZoneInputRouter.screenOpened(binding)) return;
            frontend = new WindowInput(client, binding, incoming.geometry, incoming.lease);
            ZoneInputRouter.remoteUi(frontend);
        } else {
            ZoneInputRouter.screenClosed(binding);
            sendCloseAck(incoming);
            if (frontend != null && (frontend.binding.equals(binding) || frontend.binding.id().equals(binding.id())
                && frontend.binding.revision() < binding.revision())) {
                frontend = null;
                ZoneInputRouter.remoteUi(null);
            }
        }
    }

    private static void sendCloseAck(Notice incoming) {
        var reply = ZoneScreenWire.state(incoming.binding, incoming.geometry, false);
        reply.addProperty("ack", true);
        send(ZoneHandoffControl.Type.UI_STATE, reply);
    }

    private static void advertise(Minecraft client, ZoneFrameSync.Config config, boolean active, LoopbackHub.Lease lease) {
        var candidate = eligible(client) ? client.screen : null;
        var proxy = ZoneCrossInteraction.proxyUi(candidate!=null && !(candidate instanceof AbstractContainerScreen<?>));
        int menu = candidate instanceof AbstractContainerScreen<?> container ? container.getMenu().containerId : 0;
        boolean proxyView = !active && proxy != null && proxy.id() != null && proxy.id().epoch() == config.epoch()
            && proxy.menu() == menu && WorldAccess.zoneObserver();
        Screen current = proxyView ? candidate : null;
        if (current != null && !config.gpu()) {
            current.onClose();
            current = null;
        }
        if (current != null && !ZoneFramePresenter.currentUiGeometry(config)) return;
        if (current != screen || current != null && (screenGeometry != config.uiEpoch() || localBinding == null
            || localBinding.menu() != menu || !localBinding.id().equals(proxy.id()) || localMenu != proxy.admission()
            || receiver == null || receiver.lease != lease)) {
            ZoneMenuRelay.Receiver next = null;
            if (current != null) {
                var binding = new ZonePlayGate.Screen(proxy.id(), menu, Math.incrementExact(revision));
                next = new ZoneMenuRelay.Receiver(lease,binding,config.uiEpoch(),proxy.presentation(),128);
                if (!proxy.presentation().present(menu,proxy.admission(),next)) return;
                localBinding = binding;
                revision = binding.revision();
                screenGeometry = config.uiEpoch();
            }
            if (current != screen) ZoneInputRouter.localScreenTransition(client);
            screen = current;
            localMenu = current == null ? null : proxy.admission();
            if (receiver != null) receiver.unavailable();
            receiver = next;
            nextNotice = 0;
            pointerX = pointerY = .5;
            buttons = modifiers = 0;
        }
        if (localBinding != null && localBinding.id().epoch() == config.epoch() && System.nanoTime() >= nextNotice
            && (screen != null || !localBinding.equals(acknowledgedClose))) {
            if (send(ZoneHandoffControl.Type.UI_STATE, ZoneScreenWire.state(localBinding, screenGeometry, screen != null)))
                nextNotice = System.nanoTime() + 200_000_000L;
        }
    }

    static boolean eligible(Minecraft client) {
        var current = client.screen;
        return client.player != null && client.level != null && client.getOverlay() == null && !ZoneNativeInput.pending()
            && current != null && !(current instanceof TitleScreen || current instanceof PauseScreen || current instanceof NexusScreen
                || current instanceof ZoneTunerScreen || current instanceof ForgeBindings.FreezeScreen || current instanceof net.minecraft.client.gui.screens.DeathScreen
                || current instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen);
    }

    static int writing() { return !ZoneLocalSession.ownsAuthority() && screen != null && Minecraft.getInstance().screen == screen ? revision : 0; }
    static int reading() { return frontend == null ? 0 : frontend.revision; }

    static void painted(ZoneFrameSync.Config config, int revision, boolean success) {
        var current = frontend;
        if (current == null) return;
        var client = current.client;
        boolean visible = client.isWindowActive() && client.screen == null && client.getOverlay() == null;
        current.relay.painted(config,revision,visible,success);
    }

    static boolean matchesGeometry(ZoneFrameSync.Config config) {
        long geometry = ZoneLocalSession.ownsAuthority() ? frontend == null ? 0 : frontend.geometry : screenGeometry;
        return geometry == config.uiEpoch() && ZoneFramePresenter.currentUiGeometry(config);
    }

    // Gameplay is detached separately by the session or when Minecraft unloads the level.
    static void detach() {
        notice = null;
        receiver = null;
        transitions.clear();
        screen = null;
        localBinding = null;
        localMenu = null;
        acknowledgedClose = null;
        processed = null;
        buttons = modifiers = 0;
        screenGeometry = 0;
        nextNotice = 0;
        var previous = frontend;
        frontend = null;
        if (previous != null) ZoneInputRouter.screenLost(previous.binding);
    }

    public static double pointer(double nativeValue, int axis) {
        if (writing() == 0) return nativeValue;
        var window = Minecraft.getInstance().getWindow();
        return axis == 0 ? ZoneInteractionRules.scale(pointerX, window.getScreenWidth())
            : ZoneInteractionRules.scale(pointerY, window.getScreenHeight());
    }

    private static int modifierState(int key) {
        int held=dispatching || writing()!=0 ? modifiers : ZoneHeldUse.modifiers();
        if (held>=0) {
            int mask = switch (key) {
                case GLFW_KEY_LEFT_SHIFT, GLFW_KEY_RIGHT_SHIFT -> GLFW_MOD_SHIFT;
                case GLFW_KEY_LEFT_CONTROL, GLFW_KEY_RIGHT_CONTROL -> GLFW_MOD_CONTROL;
                case GLFW_KEY_LEFT_ALT, GLFW_KEY_RIGHT_ALT -> GLFW_MOD_ALT;
                case GLFW_KEY_LEFT_SUPER, GLFW_KEY_RIGHT_SUPER -> GLFW_MOD_SUPER;
                default -> 0;
            };
            if (mask != 0) return (held & mask) == 0 ? GLFW_RELEASE : GLFW_PRESS;
        }
        return -1;
    }

    public static int keyState(int nativeState, long window, int key) {
        int override = modifierState(key);
        if (override >= 0) return override;
        return ZoneFramePresenter.blocksInput() ? GLFW_RELEASE : nativeState;
    }

    public static int keyState(long window, int key) {
        int override = modifierState(key);
        if (override >= 0) return override;
        return ZoneFramePresenter.blocksInput() ? GLFW_RELEASE : glfwGetKey(window, key);
    }

    static void discardUseScreen(Minecraft client,UUID id) {
        if (screen!=null && screen==client.screen && !(screen instanceof AbstractContainerScreen<?>)
                && localBinding!=null && id.equals(localBinding.id().interaction())) client.setScreen(null);
    }

    static void releaseUse(Minecraft client,InputConstants.Key key) {
        var window=client.getWindow();
        if (key.getType()==InputConstants.Type.MOUSE) {
            client.screen.mouseReleased(ZoneInteractionRules.scale(pointerX,window.getGuiScaledWidth()),
                ZoneInteractionRules.scale(pointerY,window.getGuiScaledHeight()),key.getValue());
        } else {
            boolean scan=key.getType()==InputConstants.Type.SCANCODE;
            client.screen.keyReleased(scan ? GLFW_KEY_UNKNOWN : key.getValue(),
                scan ? key.getValue() : glfwGetKeyScancode(key.getValue()),modifiers);
        }
    }

    static void dispatch(Screen current, int width, int height, Event event) {
        modifiers = event.modifiers();
        double x = ZoneInteractionRules.scale(event.x(), width);
        double y = ZoneInteractionRules.scale(event.y(), height);
        double deltaX = x - ZoneInteractionRules.scale(pointerX, width);
        double deltaY = y - ZoneInteractionRules.scale(pointerY, height);
        pointerX = event.x();
        pointerY = event.y();
        dispatching = true;
        try {
            switch (event.kind()) {
                case USE_RELEASE -> ZoneHeldUse.releaseScreen();
                case MOVE -> {
                    current.mouseMoved(x, y);
                    for (int button = 0; button <= GLFW_MOUSE_BUTTON_LAST; button++)
                        if ((buttons & (1 << button)) != 0) current.mouseDragged(x, y, button, deltaX, deltaY);
                }
                case BUTTON -> {
                    int button = event.code();
                    if (button < 0 || button > GLFW_MOUSE_BUTTON_LAST) return;
                    if (event.action() == GLFW_PRESS) {
                        buttons |= 1 << button;
                        current.mouseClicked(x, y, button);
                    } else if (event.action() == GLFW_RELEASE && (buttons & (1 << button)) != 0) {
                        // A press used to enter the UI belongs to gameplay, not to this Screen.
                        buttons &= ~(1 << button);
                        if (!InventoryTabButton.release(current, button)) current.mouseReleased(x, y, button);
                    }
                }
                case SCROLL -> ModernPlatform.scroll(current, x, y, event.scroll());
                case KEY -> {
                    if (event.action() == GLFW_RELEASE) current.keyReleased(event.code(), event.scan(), modifiers);
                    else current.keyPressed(event.code(), event.scan(), modifiers);
                }
                case CLOSE -> {
                    // Native inventory and Creative search fields must get the key before a remapped close.
                    if (!ZoneCrossInteraction.inventoryProxy() || !current.keyPressed(event.code(), event.scan(), modifiers))
                        current.onClose();
                }
                case CHARACTER -> {
                    if (Character.isValidCodePoint(event.code()) && !Character.isISOControl(event.code()))
                        for (char c : Character.toChars(event.code())) current.charTyped(c, modifiers);
                }
                case BLUR -> {
                    for (int button = 0; button <= GLFW_MOUSE_BUTTON_LAST; button++)
                        if ((buttons & (1 << button)) != 0 && !InventoryTabButton.release(current, button))
                            current.mouseReleased(x, y, button);
                    buttons = modifiers = 0;
                }
            }
        } finally { dispatching = false; }
    }

    private static boolean send(ZoneHandoffControl.Type type, JsonObject body) {
        String id = AutoRuntime.activeSessionId();
        return !id.isEmpty() && ZoneLocalSession.sendPeer(type, UUID.fromString(id), body);
    }

    private static final class WindowInput implements ZoneInputRouter.RemoteUi {
        final Minecraft client;
        final long epoch;
        final long geometry;
        final int revision;
        final ZonePlayGate.Screen binding;
        final LoopbackHub.Lease lease;
        final ZoneMenuRelay relay;
        private double x = .5, y = .5;
        private boolean moved;
        private int modifiers;

        WindowInput(Minecraft client, ZonePlayGate.Screen binding, long geometry, LoopbackHub.Lease lease) {
            relay = new ZoneMenuRelay(binding,geometry,lease);
            this.lease = lease;
            this.client = client;
            this.binding = binding;
            this.epoch = binding.id().epoch();
            this.geometry = geometry;
            this.revision = binding.revision();
        }

        private boolean currentGeometry() {
            var sync = ZoneRenderSession.frames();
            var config = sync == null ? null : sync.config();
            return frontend == this && config != null && sync.connectedLease() == lease && sync.ownsAuthority(config)
                && config.epoch() == epoch && config.uiEpoch() == geometry && ZoneFramePresenter.currentUiGeometry(config);
        }

        private void event(Kind kind, int code, int scan, int action, double amount) {
            if (!currentGeometry() || kind != Kind.BLUR && (!client.isWindowActive() || client.screen != null || client.getOverlay() != null)) {
                relay.clear();
                return;
            }
            relay.event(kind,x,y,amount,code,scan,action,modifiers);
        }

        @Override public boolean key(int key, int scan, int action, int modifiers) {
            this.modifiers = modifiers;
            flushCursor();
            if (action==GLFW_RELEASE && client.options.keyUse.matches(key,scan)
                    && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu())) {
                event(Kind.USE_RELEASE,0,0,action,0);
                return true;
            }
            boolean inventory = ZoneInputRouter.bindings(List.of(client.options.keyInventory), InputConstants.getKey(key, scan), scan, modifiers) != 0;
            if (action == GLFW_REPEAT && (key == GLFW_KEY_ESCAPE || inventory)) return true;
            if (action == GLFW_PRESS && (key == GLFW_KEY_ESCAPE || inventory)) {
                if (binding.menu() != 0) ZoneInputRouter.screenClosing();
                event(inventory ? Kind.CLOSE : Kind.KEY, key, scan, action, 0);
            } else event(Kind.KEY, key, scan, action, 0);
            return true;
        }

        @Override public boolean character(int codePoint, int modifiers) {
            this.modifiers = modifiers;
            flushCursor();
            event(Kind.CHARACTER, codePoint, 0, 0, 0);
            return true;
        }

        @Override public boolean button(int button, int action, int modifiers) {
            this.modifiers = modifiers;
            flushCursor();
            if (action==GLFW_RELEASE && client.options.keyUse.matchesMouse(button)
                    && ZoneHeldUse.screenRelease(binding.id().interaction(),binding.menu()))
                event(Kind.USE_RELEASE,0,0,action,0);
            else event(Kind.BUTTON, button, 0, action, 0);
            return true;
        }

        @Override public boolean cursor(double x, double y) {
            var window = client.getWindow();
            this.x = ZoneInteractionRules.normalize(x, window.getScreenWidth());
            this.y = ZoneInteractionRules.normalize(y, window.getScreenHeight());
            moved = true;
            return true;
        }

        @Override public boolean scroll(double x, double y) {
            flushCursor();
            event(Kind.SCROLL, 0, 0, 0, Math.max(-100, Math.min(100, ZoneNativeCamera.relayScroll(client, y))));
            return true;
        }

        @Override public void blur() {
            relay.clear();
            moved = false;
            modifiers = 0;
            event(Kind.BLUR, 0, 0, 0, 0);
        }

        void flushCursor() {
            if (!currentGeometry()) {
                relay.clear();
                moved = false;
                return;
            }
            if (moved) {
                moved = false;
                event(Kind.MOVE, 0, 0, 0, 0);
            } else if (client.isWindowActive() && client.screen == null && client.getOverlay() == null) relay.flush();
        }
    }

    private ZoneRemoteUi() {}
}
