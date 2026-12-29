package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.gpu.FrameWorker;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowStyle;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;

/** The old front buffer stays visible until the new owner has swapped a native frame and taken focus. */
final class ZoneWindowHandoff {
    private static final long RETRY = 30_000_000L;
    private final MouseCapture mouse = new MouseCapture();

    // The OS can confirm a window switch before Display/GLFW polls its focus
    // event. Only retry the native mouse grab, never replay the movement grant.
    static final class MouseCapture {
        private long epoch = -1, deadline;

        void begin(long owner, long now) {
            epoch = owner;
            deadline = now + 2_000_000_000L;
        }

        void poll(long owner, boolean focused, long now, java.util.function.BooleanSupplier capture) {
            if (epoch < 0) return;
            if (epoch != owner || !focused || now - deadline >= 0 || capture.getAsBoolean()) epoch = -1;
        }
    }

    record Restore(int x, int y, int width, int height, boolean maximized) {
        Restore {
            if (width <= 0 || height <= 0 || width > 65535 || height > 65535)
                throw new IllegalArgumentException("Invalid window restore size");
        }
    }

    record Held(int mask, List<Integer> scans) {
        Held {
            scans = List.copyOf(scans);
            if (scans.size() != 7 || (mask & ~127) != 0) throw new IllegalArgumentException("Invalid held movement mask");
            for (int i = 0; i < scans.size(); i++) {
                int scan = scans.get(i);
                if (scan < 0 || scan > 0x1ff || ((mask & (1 << i)) != 0) != (scan != 0))
                    throw new IllegalArgumentException("Invalid held movement scan");
            }
        }
    }

    record Grant(long epoch, long resource, long sequence, Held held) {}

    // Sent by the incoming renderer only after it swapped the landing frame and
    // Windows declined a grant. The enclosing Status supplies its ready generation.
    record Retry(long sequence, long border, long revision) {
        Retry {
            if (sequence < 1 || border < 0 || revision < border) throw new IllegalArgumentException("Invalid focus retry");
        }

        boolean matches(ZoneFrameSync.Config config) {
            return border == config.layout().borderRevision && revision == config.layoutRevision();
        }
    }

    interface ViewAccess {
        ViewOptions viewOptions();
        void applyViewOptions(ViewOptions view);
    }

    // These are the player's preferences, independent of the renderer's current sprint/zoom multiplier.
    record ViewOptions(double fov, boolean bobView, double fovEffectScale) {
        static ViewOptions read(JsonObject data) {
            if (data == null) return null;
            double fov = data.get("fov").getAsDouble();
            double scale = data.get("fovEffectScale").getAsDouble();
            if (!(fov > 0 && fov < 180 && scale >= 0 && scale <= 1)) return null;
            return new ViewOptions(fov, data.get("bobView").getAsBoolean(), scale);
        }

        // Preserve precision across integer FOV and float sliders until that option is edited locally.
        ViewOptions retainPrecision(ViewOptions requested, ViewOptions applied) {
            if (requested == null) return this;
            return new ViewOptions(fov == applied.fov ? requested.fov : fov, bobView,
                fovEffectScale == applied.fovEffectScale ? requested.fovEffectScale : fovEffectScale);
        }

        float scaleFov(float modifier) {
            return fovEffectScale == 1 ? modifier : 1 + (modifier - 1) * (float) fovEffectScale;
        }
    }

    /** A key pressed in the previous window may never generate a release event in this window. */
    static final class Movement<B> {
        private final IdentityHashMap<B, Integer> borrowed = new IdentityHashMap<>();
        private final BiPredicate<B, Integer> down;
        private final BiConsumer<B, Boolean> set;

        Movement(BiPredicate<B, Integer> down, BiConsumer<B, Boolean> set) {
            this.down = down;
            this.set = set;
        }

        void begin(Held held, List<B> bindings) {
            clear();
            if (held == null) return;
            for (int i = 0; i < held.scans.size(); i++) {
                int scan = held.scans.get(i);
                B binding = bindings.get(i);
                if (scan != 0 && down.test(binding, scan)) {
                    borrowed.put(binding, scan);
                    set.accept(binding, true);
                }
            }
        }

        boolean active() { return !borrowed.isEmpty(); }

        void check() {
            borrowed.entrySet().removeIf(entry -> {
                boolean pressed = down.test(entry.getKey(), entry.getValue());
                set.accept(entry.getKey(), pressed);
                return !pressed;
            });
        }

        void release(int scan) {
            borrowed.entrySet().removeIf(entry -> {
                if (entry.getValue() != scan) return false;
                set.accept(entry.getKey(), false);
                return true;
            });
        }

        void clear() {
            borrowed.keySet().forEach(binding -> set.accept(binding, false));
            borrowed.clear();
        }
    }

    record Status(WindowInfo window, UiGeometry geometry, boolean front, long frontEpoch,
                  long readyEpoch, long readyResource, Grant grant, Retry retry, Restore restore, ViewOptions view) {
        static Status read(JsonObject data) {
            var geometry = data.getAsJsonObject("geometry");
            var saved = data.getAsJsonObject("restore");
            var restore = saved == null ? null : new Restore(integer(saved, "x"), integer(saved, "y"),
                integer(saved, "width"), integer(saved, "height"), saved.get("maximized").getAsBoolean());
            var offer = data.getAsJsonObject("grant");
            Grant grant = null;
            if (offer != null) {
                Held movement = null;
                if (Features.HELD_KEYS) {
                    var held = offer.getAsJsonObject("held");
                    var scans = new ArrayList<Integer>();
                    for (var scan : held.getAsJsonArray("scans")) scans.add(scan.getAsBigDecimal().intValueExact());
                    movement = new Held(integer(held, "mask"), scans);
                }
                grant = new Grant(number(offer, "epoch"), number(offer, "resource"), number(offer, "sequence"), movement);
                if (grant.epoch < 1 || grant.resource < 0 || grant.sequence < 1)
                    throw new IllegalArgumentException("Invalid foreground grant");
            }
            var request = data.getAsJsonObject("retry");
            Retry retry = request == null ? null : new Retry(number(request, "sequence"), number(request, "border"),
                number(request, "revision"));
            var encoded = data.getAsJsonObject("window");
            var window = new WindowInfo(number(encoded, "hwnd"), integer(encoded, "pid"), integer(encoded, "flags"),
                integer(encoded, "left"), integer(encoded, "top"), integer(encoded, "right"), integer(encoded, "bottom"));
            return new Status(window, geometry == null ? null : UiGeometry.read(geometry), data.get("front").getAsBoolean(),
                number(data, "frontEpoch"), number(data, "readyEpoch"), number(data, "readyResource"), grant, retry, restore,
                ViewOptions.read(data.getAsJsonObject("view")));
        }

        private static long number(JsonObject data, String key) { return data.get(key).getAsBigDecimal().longValueExact(); }
        private static int integer(JsonObject data, String key) { return Math.toIntExact(number(data, key)); }

        boolean ready(ZoneFrameSync.Config config) {
            return readyEpoch == config.epoch() && readyResource == config.layout().resourceEpoch;
        }

        boolean granted(ZoneFrameSync.Config config) {
            return grant != null && grant.epoch == config.epoch() && grant.resource == config.layout().resourceEpoch;
        }

        static boolean focused(Status window, ZoneFrameSync.Config config) {
            return window != null && config != null && window.front && window.frontEpoch == config.epoch()
                && window.ready(config) && drawable(window.window) && window.window.foreground();
        }
    }

    private final ZoneFrameSync sync;
    private boolean front;
    private long frontEpoch = -1, readyEpoch = -1, readyResource = -1;
    private long nextGrant, grantSequence, triedGrant, assistedGrant;
    private Retry retry;
    private Grant grant;
    private WindowInfo alignedTo;
    private boolean parked;
    private final ZoneBackground background = new ZoneBackground();
    private final ZoneFullscreenProbe probe = Features.FULLSCREEN_PROBE ? new ZoneFullscreenProbe() : null;
    private UiGeometry covered;
    private String notice;
    private long visibleOnlyResource = -1;
    private ZoneFrameSync.Config landingView;
    private FrameWorker.Fence landingFence;
    private long viewEpoch = -1;
    private ViewOptions requestedView, appliedView;

    ZoneWindowHandoff(ZoneFrameSync sync, boolean front) {
        this.sync = sync;
        this.front = front;
    }

    boolean front() { return front; }

    static String windowMode() {
        try { return ZoneRenderSession.platform().windowMode(); }
        catch (RuntimeException | LinkageError failure) { return "unavailable " + failure; }
    }

    // Use the OS style, not GLFW_DECORATED, to decide whether a write is needed.
    static void popup(String phase, boolean expected) {
        var before = NativeGpuBridge.windowStyle();
        boolean change = before != null && before.popup() != expected;
        boolean applied = !change || NativeGpuBridge.popupCurrent(expected);
        var after = change ? NativeGpuBridge.windowStyle() : before;
        reportStyle(phase, before, after, applied && after != null && after.popup() == expected);
    }

    static void reportStyle(String phase, WindowStyle before, WindowStyle after, boolean applied) {
        if (!applied) NexusLog.WARNING.log("Window style " + phase + " failed, before=" + before + ", after=" + after);
        if (Features.DETAILS || !applied) ZoneRenderSession.diagnostic("zoneWindowStyle" + phase,
            java.util.Map.of("atMs", System.currentTimeMillis(), "before", String.valueOf(before),
                "after", String.valueOf(after), "applied", applied));
    }

    // OS focus can move to the rear window without a player handoff. Keep the input
    // gate closed even while that window prepares its first real landing frame.
    boolean blocksInput() {
        return !front && (sync.config() != null || AutoRuntime.managed());
    }

    // Modern clients can keep the last swap. Older Display.update paths must still
    // run for resizes and may already have drawn a world into the window buffer.
    boolean cover(UiGeometry geometry, boolean retain) {
        var status = sync.localWindow();
        if (parked || status != null && !drawable(status.window)) return false;
        if (retain && (geometry == null || geometry.equals(covered))) return false;
        if (covered == null || notice == null) notice = ZoneLocalSession.platform().translate("epoch_nexus.gui.background");
        background.draw(0, geometry == null ? 0 : geometry.physicalWidth(),
            geometry == null ? 0 : geometry.physicalHeight(), notice);
        background.recordCover("zoneBackgroundDraw", sync);
        covered = geometry;
        return true;
    }

    void releaseCover() {
        resetLanding();
        if (probe != null) probe.close();
        background.close();
        covered = null;
    }

    void beforeSwap(ZoneFrameSync.Config config, UiGeometry geometry, ZoneLandingFrame arriving) {
        if (probe != null && config != null) probe.beforeSwap(config.epoch(), geometry, arriving);
    }

    private void resetLanding() {
        if (landingFence != null) landingFence.delete();
        landingFence = null;
        landingView = null;
    }

    // Certify the first complete swap of this generation, not every newer swap.
    // The rear window can continue drawing without draining its GL command queue.
    private boolean landingComplete(ZoneFrameSync.Config view) {
        if (landingView != view) {
            resetLanding();
            landingFence = RenderGl.api.fence();
            landingView = view;
            org.lwjgl.opengl.GL11.glFlush();
        }
        if (landingFence == null) return true;
        if (!landingFence.signaled()) return false;
        landingFence.delete();
        landingFence = null;
        return true;
    }

    boolean prepareView(ZoneFrameSync.Config config, Status peer, ViewAccess client) {
        if (front || !sync.ownsAuthority(config) || peer == null || !peer.front || peer.view == null) return false;
        // The initial foreground window can precede the first presented zone frame.
        if (peer.frontEpoch != -1 && peer.frontEpoch != config.epoch() - 1) return false;
        if (viewEpoch == config.epoch() && peer.view.equals(requestedView)) return false;
        client.applyViewOptions(peer.view);
        requestedView = peer.view;
        appliedView = client.viewOptions();
        viewEpoch = config.epoch();
        return true;
    }

    ViewOptions currentView(ViewAccess client) {
        var live = client.viewOptions();
        if (!live.equals(appliedView)) {
            requestedView = live.retainPrecision(requestedView, appliedView);
            appliedView = live;
        }
        return requestedView;
    }

    // Forge versions predating the slider expose the movement multiplier through FOVUpdateEvent.
    float scaleFov(float modifier) {
        return requestedView == null ? modifier : requestedView.scaleFov(modifier);
    }

    // Run on the window owner even when the other process (and its HWND) has disappeared.
    void restore() {
        if (!parked) return;
        ZoneRenderSession.platform().restoreWindow();
        parked = false;
        alignedTo = null;
        ZoneRenderSession.diagnostic("zoneWindowVisible", ZoneRenderSession.platform().visible());
    }

    static boolean mayPark(Status peer, ZoneFrameSync.Config config, boolean front, boolean owns, WindowInfo local) {
        return !front && !owns && !local.foreground() && !local.iconic() && config != null
            && peer != null && peer.front && peer.frontEpoch == config.epoch() && peer.ready(config)
            && peer.window.visible() && !peer.window.iconic();
    }

    static boolean mayOffer(Status peer, ZoneFrameSync.Config config, boolean restoredCamera) {
        return drawable(peer.window) && (peer.ready(config) || restoredCamera && !peer.front);
    }

    // A newer grant may already be in flight. Each rejected sequence can request
    // help once, only for the same player, frame resources and ownership layout.
    static boolean mayAssist(WindowInfo local, Status peer, ZoneFrameSync.Config config, Grant issued, long assisted) {
        return config != null && issued != null && issued.epoch == config.epoch()
            && issued.resource == config.layout().resourceEpoch && peer != null && peer.retry != null
            && peer.retry.sequence > assisted && peer.retry.sequence <= issued.sequence && peer.retry.matches(config)
            && !peer.front && peer.frontEpoch > 0 && peer.frontEpoch < config.epoch() && peer.ready(config)
            && drawable(local) && local.foreground() && drawable(peer.window) && !peer.window.foreground()
            && local.aligned(peer.window);
    }

    /** Capture the failed generation before a rollback publishes the next owner. */
    static String waitingFor(Status source, Status target, ZoneFrameSync.Config config, boolean camera) {
        if (config == null) return "layout";
        if (Status.focused(target, config)) return "first_input";
        if (target == null || source == null) return "window_status";
        if (!drawable(source.window) || !drawable(target.window) || !source.window.aligned(target.window)) return "window_alignment";
        if (!source.window.foreground() && !target.window.foreground()) return "game_focus";
        if (!target.ready(config)) return camera ? "landing_frame" : "arrival_camera";
        if (target.retry != null) return "raise_retry";
        if (!source.granted(config)) return "focus_grant";
        return "target_focus";
    }

    static boolean holdSwap(boolean front, boolean owns, boolean playerView, boolean sized, boolean complete) {
        // An outgoing window is still on screen while it supplies the first donor.
        // Its observer render (sometimes just a clear) must stay in the back buffer.
        if (front) return !owns || !playerView;
        // LWJGL 2 and SDL commit resize notifications inside Display.update(). Allow
        // those updates behind the old window until the render target catches up.
        return owns && sized && !complete;
    }

    private static boolean drawable(WindowInfo window) {
        return window.visible() && !window.iconic() && window.right() > window.left() && window.bottom() > window.top();
    }

    // The geometry was sampled before drawing. A resize, restore or monitor change during
    // the swap can discard that buffer even if both windows now have identical bounds.
    static boolean stableBuffer(Status before, WindowInfo local, UiGeometry geometry) {
        return before != null && drawable(before.window) && drawable(local)
            && before.window.hwnd() == local.hwnd() && before.window.aligned(local)
            && geometry != null && geometry.physicalWidth() == local.right() - local.left()
            && geometry.physicalHeight() == local.bottom() - local.top();
    }

    void update(ZoneFrameSync.Config config, UiGeometry geometry, boolean painted, ZoneLandingFrame frame) {
        if (probe != null) probe.poll();
        var peer = sync.peerWindow();
        if (parked && (config == null || peer == null)) restore();
        var local = NativeGpuBridge.windowInfo();
        if (local == null) return;
        boolean owns = sync.ownsAuthority(config);
        var previous = sync.localWindow();
        if (front || owns || !drawable(local) || previous == null || !local.equals(previous.window)) covered = null;
        var platform = ZoneRenderSession.platform();
        if (prepareView(config, peer, platform)) {
            // If a change arrived during the swap, draw with it before exposing the new window.
            resetLanding();
            readyEpoch = readyResource = -1;
            painted = false;
        }
        boolean matching = config != null && geometry != null && geometry.viewWidth() == config.nativeWidth()
            && geometry.viewHeight() == config.nativeHeight();
        boolean stable = owns && matching && stableBuffer(previous, local, geometry);
        boolean fullscreen = !front && (frame != null || platform.fullscreen());
        if (!stable || !fullscreen || peer == null || landingView != config) resetLanding();
        if (!stable) readyEpoch = readyResource = -1;
        if (retry != null && (!stable || front || readyEpoch != config.epoch()
                || readyResource != config.layout().resourceEpoch || !retry.matches(config))) retry = null;
        if (painted && stable) {
            // Swapping under the outgoing window can discard the new back buffer.
            // Prime it from the complete native image before allowing either focus path.
            if (fullscreen) {
                if (frame == null || !platform.matchesLanding(frame)) {
                    resetLanding();
                    painted = false;
                    ZoneRenderSession.diagnostic("zoneFullscreenLanding", "target_changed");
                } else {
                    // A resize or style update on the parked window can have reinstated WS_POPUP.
                    if (landingView != config && platform.bounds() != null) popup("Handoff", false);
                    frame.copyTo(0);
                    painted = landingComplete(config);
                }
            }
            if (painted) {
                readyEpoch = config.epoch();
                readyResource = config.layout().resourceEpoch;
                if (front) frontEpoch = readyEpoch;
            } else {
                readyEpoch = readyResource = -1;
            }
        }
        if (peer != null && peer.window != null) {
            if (config != null && front && !owns && peer.front && peer.frontEpoch == config.epoch()
                    && peer.ready(config) && drawable(peer.window)) {
                front = false;
                grant = null;
                nextGrant = 0;
            }
            if (!front && peer.front) {
                if (Features.FOLLOW && !peer.window.iconic() && platform.follow(peer.restore)) {
                    resetLanding();
                    alignedTo = null;
                    readyEpoch = readyResource = -1;
                    local = NativeGpuBridge.windowInfo();
                    if (local == null) return;
                }
                // Some drivers stop reporting a usable framebuffer on a hidden window. Fall
                // back to the original visible pair for that resource instead of cycling visibility.
                if (parked && config != null && (!matching || !geometry.pixelAligned()) && local.aligned(peer.window))
                    visibleOnlyResource = config.layout().resourceEpoch;
                boolean hide = matching && geometry.pixelAligned() && config.layout().resourceEpoch != visibleOnlyResource
                    && sync.parkWindow(config) && mayPark(peer, config, front, owns, local);
                if (peer.window.iconic()) alignedTo = null;
                else if (local.iconic() || local.visible() == hide || !local.aligned(peer.window)
                        || alignedTo == null || !peer.window.aligned(alignedTo)) {
                    // Keep the same client rectangle even while hidden so remote rendering stays pixel-aligned.
                    if (sync.transferWindow(peer.window, hide ? WINDOW_PARK : WINDOW_ALIGN)) {
                        resetLanding();
                        alignedTo = peer.window;
                        parked = hide;
                        readyEpoch = readyResource = -1;
                    }
                    local = NativeGpuBridge.windowInfo();
                    if (local == null) return;
                    ZoneRenderSession.diagnostic("zoneWindowVisible", local.visible() ? 1 : 0);
                }
            }
            if (config != null && local.aligned(peer.window)) {
                // Authorize in parallel with rendering the first donor. The recipient still
                // cannot raise until it has swapped a complete frame of this exact generation.
                if (front && !owns && mayAssist(local, peer, config, grant, assistedGrant)
                        && sync.config() == config && sync.peerWindow() == peer) {
                    assistedGrant = peer.retry.sequence;
                    boolean passed = sync.transferWindow(peer.window, WINDOW_PASS);
                    ZoneRenderSession.diagnostic("zoneWindowPass", passed ? "OK" : "NGB_PENDING");
                    // Only the peer's own foreground confirmation can retire this front buffer.
                    if (passed) nextGrant = System.nanoTime() + RETRY;
                } else if (front && !owns && local.foreground() && System.nanoTime() >= nextGrant
                        && mayOffer(peer, config, sync.camera(config) != null)) {
                    nextGrant = System.nanoTime() + RETRY;
                    // User input to the old foreground can revoke the Windows grant. Finish
                    // the key snapshot before authorization and publish the grant immediately.
                    var held = Features.HELD_KEYS ? platform.held() : null;
                    if (sync.transferWindow(peer.window, WINDOW_ALLOW))
                        grant = new Grant(config.epoch(), config.layout().resourceEpoch, ++grantSequence, held);
                } else if (!front && owns && (painted || !fullscreen && retry != null && local.foreground()) && drawable(peer.window)
                        && readyEpoch == config.epoch() && readyResource == config.layout().resourceEpoch) {
                    var offer = peer.granted(config) ? peer.grant : null;
                    boolean focused = local.foreground();
                    if (!focused && offer != null && triedGrant != offer.sequence) {
                        triedGrant = offer.sequence;
                        long start = fullscreen ? System.nanoTime() : 0;
                        focused = sync.transferWindow(peer.window, WINDOW_RAISE);
                        if (fullscreen) ZoneRenderSession.diagnostic("zoneFullscreenFocusMs", (System.nanoTime() - start) / 1e6);
                        if (!focused && frontEpoch > 0 && frontEpoch < config.epoch())
                            retry = new Retry(offer.sequence, config.layout().borderRevision, config.layoutRevision());
                        ZoneRenderSession.diagnostic("zoneWindowRaise", focused ? "OK" : "NGB_PENDING");
                    }
                    if (focused && fullscreen) {
                        // An assisted focus can arrive between frames. Only acknowledge a
                        // current swap, and keep the old front intact until re-presentation.
                        local = NativeGpuBridge.windowInfo();
                        if (local == null) return;
                        focused = presentLanding(config, geometry, previous, local, frame, platform);
                        if (focused) {
                            local = NativeGpuBridge.windowInfo();
                            if (local == null) return;
                            focused = local.foreground() && stableBuffer(previous, local, geometry) && sync.config() == config;
                            ZoneRenderSession.diagnostic("zoneFullscreenLanding", focused ? "presented" : "swap_superseded");
                            if (focused) ZoneRenderSession.diagnostic("zoneFullscreenPresentedEpoch", config.epoch());
                        }
                        if (!focused) readyEpoch = readyResource = -1;
                        resetLanding();
                    }
                    if (focused) {
                        retry = null;
                        front = true;
                        frontEpoch = config.epoch();
                        if (fullscreen && probe != null) probe.arrived(frontEpoch);
                        if (Features.DETAILS) ZoneRenderSession.diagnostic("zoneWindowArrival",
                            java.util.Map.of("epoch", frontEpoch, "atMs", System.currentTimeMillis(),
                                "reswapped", fullscreen, "mode", windowMode()));
                        platform.arrived(offer == null ? null : offer.held);
                        mouse.begin(frontEpoch, System.nanoTime());
                        if (!fullscreen) {
                            local = NativeGpuBridge.windowInfo();
                            if (local == null) return;
                        }
                    }
                }
            }
        }
        if (readyEpoch < 0 || peer == null || !local.aligned(peer.window)) retry = null;
        if (!painted && mouse.epoch >= 0)
            mouse.poll(config == null ? -1 : config.epoch(), front && owns && local.foreground() && drawable(local),
                System.nanoTime(), platform::captureMouse);
        sync.window(new Status(local, geometry, front, frontEpoch, readyEpoch, readyResource, grant, retry, Features.FOLLOW ? platform.bounds() : null,
            front && Features.VIEW_OPTIONS ? currentView(platform) : null));
        ZoneRenderSession.diagnostic("zoneForegroundEpoch", front ? frontEpoch : -1);
        ZoneRenderSession.diagnostic("zoneWindowFocused", local.foreground());
    }

    private boolean presentLanding(ZoneFrameSync.Config config, UiGeometry geometry, Status previous,
                                   WindowInfo local, ZoneLandingFrame frame, RenderPlatform platform) {
        if (!local.foreground() || !stableBuffer(previous, local, geometry)
                || sync.config() != config || !platform.matchesLanding(frame)) {
            ZoneRenderSession.diagnostic("zoneFullscreenLanding", "activation_changed");
            return false;
        }
        long start = System.nanoTime();
        frame.copyTo(0);
        if (probe != null) {
            long begin = System.nanoTime();
            probe.beforeReswap(config.epoch(), geometry, frame);
            ZoneRenderSession.diagnostic("zoneFullscreenProbeMs", (System.nanoTime() - begin) / 1e6);
        }
        if (!platform.swapLanding()) {
            ZoneRenderSession.diagnostic("zoneFullscreenLanding", "swap_failed");
            return false;
        }
        ZoneRenderSession.diagnostic("zoneFullscreenSwapMs", (System.nanoTime() - start) / 1e6);
        return true;
    }

}
