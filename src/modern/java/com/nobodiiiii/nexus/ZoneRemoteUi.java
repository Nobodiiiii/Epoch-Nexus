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
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;

import static org.lwjgl.glfw.GLFW.*;

/** Routes native Screen input and advertises the independently presented screen generation. */
public final class ZoneRemoteUi {
    private record Notice(LoopbackHub.Lease lease, ZonePlayGate.Screen binding, long geometry, boolean open, long arrival) {}

    private record Input(LoopbackHub.Lease lease, UUID interaction, int menu, long geometry, Event event) {}
    private static final ArrayBlockingQueue<Input> inbox = new ArrayBlockingQueue<>(128);
    private static final ArrayBlockingQueue<Notice> transitions = new ArrayBlockingQueue<>(32);
    private static final ZoneScreenWire.Cursor cursor = new ZoneScreenWire.Cursor();
    private static volatile Notice notice;
    private static volatile ZonePlayGate.Screen acknowledgedClose;
    private static Screen screen;
    private static ZonePlayGate.Screen localBinding;
    private static Notice processed;
    private static int revision, buttons, modifiers;
    private static long screenGeometry, nextNotice;
    private static double pointerX = .5, pointerY = .5;
    private static volatile WindowInput frontend;
    private static boolean dispatching;

    static synchronized void receiveState(LoopbackHub.Lease lease, JsonObject data) {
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
        if ((previous == null || !binding.equals(previous.binding) || open != previous.open) && !transitions.offer(nextNotice))
            throw new IllegalStateException("Remote screen transition queue is full");
        notice = nextNotice;
        ZoneFramePresenter.wake();
    }

    static void receiveInput(LoopbackHub.Lease lease, JsonObject data) {
        var input = new Input(lease, UUID.fromString(data.get("interaction").getAsString()),
            data.get("menu").getAsBigDecimal().intValueExact(), data.get("geometry").getAsBigDecimal().longValueExact(),
            Event.read(data));
        if (!inbox.offer(input)) throw new IllegalStateException("Remote screen input queue is full");
        ZoneFramePresenter.wake();
    }

    static void tick(Minecraft client) {
        var sync = ZoneLocalSession.frames();
        var config = sync == null ? null : sync.config();
        var lease = sync == null ? null : sync.connectedLease();
        if (config == null || lease == null) {
            if (screen != null || frontend != null || notice != null || !inbox.isEmpty()) detach(client);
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
        ZoneCrossInteraction.announceSettlement();
        advertise(client, config, active);
        if (!active) {
            if (!ZoneFramePresenter.currentUiGeometry(config)) return;
            for (int i = 0; i < 32; i++) {
                var input = inbox.poll();
                if (input == null) break;
                var event = input.event;
                if (screen != null && client.screen == screen && eligible(client) && input.lease == sync.connectedLease()
                    && localBinding != null && input.interaction.equals(localBinding.id().interaction())
                    && input.menu == localBinding.menu() && input.geometry == screenGeometry && screenGeometry == config.uiEpoch()
                    && cursor.accept(event, epoch, revision)) {
                    var window = client.getWindow();
                    dispatch(screen, window.getGuiScaledWidth(), window.getGuiScaledHeight(), event);
                    Nexus.bridge().diagnostics.put("zoneUiInputSequence", event.sequence());
                }
            }
        } else if (frontend != null) frontend.flushCursor();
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
            if (frontend != null && frontend.binding.equals(binding)) {
                frontend = null;
                ZoneInputRouter.remoteUi(null);
            }
        }
    }

    private static JsonObject screenState(ZonePlayGate.Screen binding, long geometry, boolean open) {
        var state = AtomicFiles.objectOf("epoch", binding.id().epoch(), "geometry", geometry, "revision", binding.revision(),
            "menu", binding.menu(), "open", open);
        if (binding.id().interaction() != null) state.addProperty("interaction", binding.id().interaction().toString());
        return state;
    }

    private static void sendCloseAck(Notice incoming) {
        var reply = screenState(incoming.binding, incoming.geometry, false);
        reply.addProperty("ack", true);
        send(ZoneHandoffControl.Type.UI_STATE, reply);
    }

    private static void advertise(Minecraft client, ZoneFrameSync.Config config, boolean active) {
        var proxy = ZoneCrossInteraction.proxyUi();
        var candidate = eligible(client) ? client.screen : null;
        int menu = candidate instanceof AbstractContainerScreen<?> container ? container.getMenu().containerId : 0;
        boolean proxyView = !active && proxy != null && proxy.id() != null && proxy.id().epoch() == config.epoch()
            && proxy.menu() == menu && WorldAccess.zoneObserver();
        Screen current = proxyView ? candidate : null;
        if (current != null && !config.gpu()) {
            current.onClose();
            current = null;
        }
        if (current != null && !ZoneFramePresenter.currentUiGeometry(config)) return;
        if (current != screen || current != null && screenGeometry != config.uiEpoch()) {
            if (current != screen) ZoneInputRouter.localScreenTransition(client);
            screen = current;
            if (current != null) {
                localBinding = new ZonePlayGate.Screen(proxy.id(), menu, Math.incrementExact(revision));
                revision = localBinding.revision();
                screenGeometry = config.uiEpoch();
            }
            nextNotice = 0;
            pointerX = pointerY = .5;
            buttons = modifiers = 0;
            cursor.reset();
        }
        if (localBinding != null && localBinding.id().epoch() == config.epoch() && System.nanoTime() >= nextNotice
            && (screen != null || !localBinding.equals(acknowledgedClose))) {
            if (send(ZoneHandoffControl.Type.UI_STATE, screenState(localBinding, screenGeometry, screen != null)))
                nextNotice = System.nanoTime() + 200_000_000L;
        }
    }

    private static boolean eligible(Minecraft client) {
        var current = client.screen;
        return client.player != null && client.level != null && client.getOverlay() == null && !ZoneNativeInput.pending()
            && current != null && !(current instanceof TitleScreen || current instanceof PauseScreen || current instanceof NexusScreen
                || current instanceof ZoneTunerScreen || current instanceof Nexus.FreezeScreen || current instanceof net.minecraft.client.gui.screens.DeathScreen
                || current instanceof net.minecraft.client.gui.screens.ReceivingLevelScreen);
    }

    static int writing() { return !ZoneLocalSession.ownsAuthority() && screen != null && Minecraft.getInstance().screen == screen ? revision : 0; }
    static int reading() { return frontend == null ? 0 : frontend.revision; }

    static boolean matchesGeometry(ZoneFrameSync.Config config) {
        long geometry = ZoneLocalSession.ownsAuthority() ? frontend == null ? 0 : frontend.geometry : screenGeometry;
        return geometry == config.uiEpoch() && ZoneFramePresenter.currentUiGeometry(config);
    }

    static void detach(Minecraft client) {
        notice = null;
        inbox.clear();
        transitions.clear();
        screen = null;
        localBinding = null;
        acknowledgedClose = null;
        processed = null;
        buttons = modifiers = 0;
        cursor.reset();
        screenGeometry = 0;
        nextNotice = 0;
        frontend = null;
        ZoneInputRouter.disconnect();
    }

    public static double pointer(double nativeValue, int axis) {
        if (writing() == 0) return nativeValue;
        var window = Minecraft.getInstance().getWindow();
        return axis == 0 ? ZoneInteractionRules.scale(pointerX, window.getScreenWidth())
            : ZoneInteractionRules.scale(pointerY, window.getScreenHeight());
    }

    public static int keyState(long window, int key) {
        if (dispatching || writing() != 0) {
            int mask = switch (key) {
                case GLFW_KEY_LEFT_SHIFT, GLFW_KEY_RIGHT_SHIFT -> GLFW_MOD_SHIFT;
                case GLFW_KEY_LEFT_CONTROL, GLFW_KEY_RIGHT_CONTROL -> GLFW_MOD_CONTROL;
                case GLFW_KEY_LEFT_ALT, GLFW_KEY_RIGHT_ALT -> GLFW_MOD_ALT;
                case GLFW_KEY_LEFT_SUPER, GLFW_KEY_RIGHT_SUPER -> GLFW_MOD_SUPER;
                default -> 0;
            };
            if (mask != 0) return (modifiers & mask) == 0 ? GLFW_RELEASE : GLFW_PRESS;
        }
        return glfwGetKey(window, key);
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
                        current.mouseReleased(x, y, button);
                    }
                }
                case SCROLL -> current.mouseScrolled(x, y, event.scroll());
                case KEY -> {
                    if (event.action() == GLFW_RELEASE) current.keyReleased(event.code(), event.scan(), modifiers);
                    else current.keyPressed(event.code(), event.scan(), modifiers);
                }
                case CLOSE -> current.onClose();
                case CHARACTER -> {
                    if (Character.isValidCodePoint(event.code()) && !Character.isISOControl(event.code()))
                        for (char c : Character.toChars(event.code())) current.charTyped(c, modifiers);
                }
                case BLUR -> {
                    for (int button = 0; button <= GLFW_MOUSE_BUTTON_LAST; button++)
                        if ((buttons & (1 << button)) != 0) current.mouseReleased(x, y, button);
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
        private long sequence;
        private double x = .5, y = .5;
        private boolean moved;
        private int modifiers;
        private final ArrayDeque<Event> pending = new ArrayDeque<>();

        WindowInput(Minecraft client, ZonePlayGate.Screen binding, long geometry, LoopbackHub.Lease lease) {
            this.lease = lease;
            this.client = client;
            this.binding = binding;
            this.epoch = binding.id().epoch();
            this.geometry = geometry;
            this.revision = binding.revision();
        }

        private boolean currentGeometry() {
            var sync = ZoneLocalSession.frames();
            var config = sync == null ? null : sync.config();
            return frontend == this && config != null && sync.connectedLease() == lease && sync.ownsAuthority(config)
                && config.epoch() == epoch && config.uiEpoch() == geometry && ZoneFramePresenter.currentUiGeometry(config);
        }

        private void flushEvents() {
            while (!pending.isEmpty()) {
                var data = pending.peek().json();
                data.addProperty("interaction", binding.id().interaction().toString());
                data.addProperty("menu", binding.menu());
                data.addProperty("geometry", geometry);
                if (!send(ZoneHandoffControl.Type.UI_INPUT, data)) return;
                pending.remove();
            }
        }

        private void event(Kind kind, int code, int scan, int action, double amount) {
            if (!currentGeometry() || kind != Kind.BLUR && (!client.isWindowActive() || client.screen != null || client.getOverlay() != null)) {
                pending.clear();
                return;
            }
            if (kind == Kind.MOVE && !pending.isEmpty() && pending.peekLast().kind() == Kind.MOVE) pending.removeLast();
            if (pending.size() >= 64 && !pending.removeIf(event -> event.kind() == Kind.MOVE)) {
                pending.clear();
                pending.add(new Event(epoch, revision, ++sequence, Kind.BLUR, x, y, 0, 0, 0, 0, 0));
                Nexus.bridge().diagnostics.put("zoneUiInputError", "输入积压，已清理远端按住状态");
            }
            pending.add(new Event(epoch, revision, ++sequence, kind, x, y, amount, code, scan, action, modifiers));
            flushEvents();
        }

        @Override public boolean key(int key, int scan, int action, int modifiers) {
            this.modifiers = modifiers;
            flushCursor();
            boolean inventory = ZoneInputRouter.bindings(List.of(client.options.keyInventory), InputConstants.getKey(key, scan), scan, modifiers) != 0;
            if (action == GLFW_REPEAT && (key == GLFW_KEY_ESCAPE || inventory)) return true;
            if (action == GLFW_PRESS && (key == GLFW_KEY_ESCAPE || inventory)) {
                ZoneInputRouter.screenClosing();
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
            event(Kind.BUTTON, button, 0, action, 0);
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
            pending.clear();
            moved = false;
            modifiers = 0;
            event(Kind.BLUR, 0, 0, 0, 0);
        }

        void flushCursor() {
            if (!currentGeometry()) {
                pending.clear();
                moved = false;
                return;
            }
            if (moved) {
                moved = false;
                event(Kind.MOVE, 0, 0, 0, 0);
            } else if (client.isWindowActive() && client.screen == null && client.getOverlay() == null) flushEvents();
        }
    }

    private ZoneRemoteUi() {}
}
