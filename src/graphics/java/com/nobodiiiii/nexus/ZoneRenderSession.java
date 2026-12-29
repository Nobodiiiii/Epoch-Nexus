package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.bridge.VisualExchange;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;

import java.io.IOException;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Presentation-layer runtime coordinator.
 * Observes pure world/session state transitions via {@link ZonePresentationHooks} and projects them
 * together with local viewport and GPU backend availability onto {@link ZoneFrameSync}.
 */
final class ZoneRenderSession {
    private static volatile RenderPlatform client = RenderPlatform.NONE;
    private record Remote(ZoneSessionState owner, ZoneFrameSync sync) {}
    private static volatile Surface main;
    private static volatile Remote remote;
    private static volatile ZoneFrameWire.UiGeometry viewport;

    private static final ZonePresentationHooks HOOKS = new ZonePresentationHooks() {
        @Override public void onMainStarted(ZoneSessionState owner) {
            synchronized (ZoneRenderSession.class) {
                var previous = main;
                new Surface(owner).publish();
                if (previous != null) previous.close();
            }
        }

        @Override public void onFrameSyncChanged(ZoneSessionState owner, boolean smooth) {
            var sync = bound(owner);
            if (sync != null) sync.smooth(smooth);
        }

        @Override public void onMainClosed(ZoneSessionState owner) {
            synchronized (ZoneRenderSession.class) {
                var current = main;
                if (current == null || current.owner != owner) return;
                main = null;
                current.close();
            }
        }

        @Override public void onRemoteAdopted(LoopbackHub.Lease grant, ZoneSessionState state) {
            synchronized (ZoneRenderSession.class) {
                var previous = remote;
                var next = new ZoneFrameSync(grant);
                next.attachTimeline(state.timeline());
                remote = new Remote(state, next);
                if (previous != null) previous.sync.close();
            }
            diagnostic("zoneWindowVisible", client.visible());
            client.wake();
        }

        @Override public void onRemoteStopped(ZoneSessionState owner) {
            synchronized (ZoneRenderSession.class) {
                var current = remote;
                if (current != null && current.owner != owner) return;
                remote = null;
                if (current != null) current.sync.close();
            }
            client.onSessionDetach();
            diagnostic("zoneWindowVisible", client.visible());
        }

        @Override public void onStateChanged(ZoneSessionState owner, ZoneSessionState.State state) {
            var current = main;
            if (current != null && current.owner == owner) current.apply(state);
            client.wake();
        }

        @Override public void onWarmLanding(ZoneSessionState owner, ChunkKey landing) {
            var sync = bound(owner);
            if (sync != null) {
                if (landing != null) sync.prewarmLanding(landing);
                else sync.prewarmHandoff();
            }
            client.wake();
        }

        @Override public void onVisuals(String peer, ZoneBoxLink link) throws IOException {
            VisualExchange.attach(peer, link);
        }

        @Override public void onPeerReset(ZoneSessionState owner) {
            var current = main;
            if (current != null && current.owner == owner) {
                current.deactivate();
                current.sync.resetPeer();
            }
        }

        @Override public void onFrameControl(ZoneSessionState owner, LoopbackHub.FrameControl link, BooleanSupplier current)
                throws IOException {
            var sync = bound(owner);
            if (sync != null) sync.connect(link, current);
        }

        @Override public FocusStatus probeFocus(ZoneSessionState owner, long epoch, boolean toMain) {
            var sync = bound(owner);
            if (sync == null) return new FocusStatus(false, "session_changed");
            var config = sync.config();
            var target = toMain ? sync.localWindow() : sync.peerWindow();
            var source = toMain ? sync.peerWindow() : sync.localWindow();
            if (config != null && config.epoch() != epoch) config = null;
            boolean focused = ZoneWindowHandoff.Status.focused(target, config);
            String waitingFor = ZoneWindowHandoff.waitingFor(source, target, config, config != null && sync.camera(config) != null);
            return new FocusStatus(focused, waitingFor);
        }

        @Override public String transportName(ZoneSessionState owner) {
            var sync = bound(owner);
            var config = sync == null ? null : sync.config();
            return config == null ? "warming" : config.backendName();
        }

        @Override public boolean presentationReady() {
            var session = ZoneLocalSession.state();
            var sync = bound(session);
            return sync != null && sync.readyFor(session.current());
        }

        @Override public boolean localForeground() {
            return client.foreground();
        }

        @Override public void wake() {
            client.wake();
        }
    };

    private ZoneRenderSession() {}

    static void install(RenderPlatform platform) {
        client = platform == null ? RenderPlatform.NONE : platform;
        ZoneLocalSession.installPresentation(HOOKS);
    }

    static RenderPlatform platform() { return client; }

    private static ZoneFrameSync bound(ZoneSessionState owner) {
        if (owner == null) return null;
        if (owner.isRemote()) {
            var current = remote;
            return current != null && current.owner == owner ? current.sync : null;
        }
        var current = main;
        return current != null && current.owner == owner ? current.sync : null;
    }

    static ZoneFrameSync frames() {
        if (!AutoRuntime.managed()) {
            var current = main;
            return current == null ? null : current.sync;
        }
        var session = ZoneLocalSession.state();
        return session == null || WorldAccess.localExit() || WorldAccess.draining() ? null : bound(session);
    }

    static void viewport(ZoneFrameWire.UiGeometry geometry) {
        if (!Objects.equals(geometry, viewport)) viewport = geometry;
        var current = main;
        if (current != null) current.refresh();
    }

    static int useHud(boolean active) {
        return Features.USE_HUD ? ZoneScreenWire.useHud(ZoneHeldUse.activePress(active)) : 0;
    }

    static void hudCapture(boolean submitted, long sample) {
        if (submitted) {
            Count.BLOCK_USE_HUD_SENT.hit();
            diagnostic("zoneUseHudCaptured", sample);
        } else Count.BLOCK_USE_HUD_SKIPPED.hit();
    }

    static void diagnostic(String key, Object value) {
        if (!Features.DETAILS && value instanceof Number) return;
        var sessionPlatform = ZoneLocalSession.platform();
        var bridge = sessionPlatform == null ? null : sessionPlatform.bridge();
        if (bridge != null) bridge.diagnostics.put(key, value);
    }

    private static final class Surface {
        private final ZoneSessionState owner;
        private final ZoneFrameSync sync;
        private boolean active;
        private ZoneBounds bounds;
        private long epoch, layoutRevision, regionRevision;
        private boolean special;
        private long resourceEpoch = 1, uiEpoch, uiResource = -1;
        private ZoneFrameWire.UiGeometry geometry;
        private int gpuBackend;

        Surface(ZoneSessionState owner) {
            this.owner = owner;
            sync = new ZoneFrameSync(null, this::refresh);
            sync.smooth(ZoneLocalSession.smoothFrames());
            sync.attachTimeline(owner.timeline());
        }

        synchronized void publish() {
            main = this;
            // The coordinator can publish its first state before onMainStarted.
            // Read the volatile snapshot under the surface lock, never the state lock.
            var initial = owner.current();
            if (initial != null) apply(initial);
        }

        void close() {
            synchronized (this) {
                active = false;
                bounds = null;
            }
            sync.close();
        }

        synchronized void deactivate() {
            active = false;
            sync.clear();
        }

        synchronized void apply(ZoneSessionState.State state) {
            if (main != this) return;
            if (state == null) {
                deactivate();
                return;
            }
            if (!active) {
                resourceEpoch++;
                active = true;
            }
            bounds = state.bounds();
            epoch = state.epoch();
            special = state.specialOwns();
            layoutRevision = state.layoutRevision();
            regionRevision = state.regionRevision();
            refresh();
        }

        synchronized void refresh() {
            if (main != this || !active || bounds == null) return;
            var peer = sync.peerWindow();
            var local = sync.localWindow();
            boolean peerFront = peer != null && peer.front()
                && (local == null || !local.front() || peer.frontEpoch() > local.frontEpoch());
            var nextGeometry = peerFront ? peer.geometry() : viewport;
            if (nextGeometry == null) return;
            int width = nextGeometry.viewWidth(), height = nextGeometry.viewHeight();
            var bridge = sync.gpu();
            int selectedBackend = bridge == null ? 0 : bridge.backend(width, height);
            if (geometry == null || geometry.viewWidth() != width || geometry.viewHeight() != height || gpuBackend != selectedBackend) {
                gpuBackend = selectedBackend;
                resourceEpoch++;
            }
            if (uiResource != resourceEpoch || !nextGeometry.equals(geometry)) {
                geometry = nextGeometry;
                uiResource = resourceEpoch;
                uiEpoch = Math.incrementExact(uiEpoch);
            }
            sync.configure(new ZoneFrameWire.RenderLayout(resourceEpoch, regionRevision, width, height), bounds, epoch, special,
                geometry, uiEpoch, selectedBackend, layoutRevision);
        }
    }
}
