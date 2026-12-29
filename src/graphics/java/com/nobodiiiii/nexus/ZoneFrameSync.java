package com.nobodiiiii.nexus;

import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameNotice;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.terrain.Presence;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Clock;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Event;

import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** A duplex, latest-value control stream. Each renderer publishes without waiting for the socket. */
final class ZoneFrameSync implements AutoCloseable {
    private static final long MAX_AGE = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int PIPELINE = ZoneProtocol.FRAME_PIPELINE;
    static final int HISTORY = 32;
    private static final Gson JSON = new Gson();

    record Config(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, int owner,
                  UiGeometry geometry, long uiEpoch, int gpuBackend, long layoutRevision) {
        Config(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, int owner,
               UiGeometry geometry, long uiEpoch, int gpuBackend) {
            this(layout, bounds, epoch, owner, geometry, uiEpoch, gpuBackend, layout.borderRevision);
        }

        Config {
            if (layoutRevision < layout.borderRevision || !bounds.isBlockBox() && layoutRevision != layout.borderRevision)
                throw new IllegalArgumentException("Invalid cell revision");
        }

        boolean gpu() { return gpuBackend != 0; }
        boolean specialOwns() { return owner == 1; }
        boolean needsScene(ZoneCameraMath.CameraFramePacket camera) {
            return gpu() && ZoneCameraMath.peerArea(camera, specialOwns()) != null;
        }
        String backendName() {
            return gpuBackend == NativeGpuBridge.EXT ? "EXT" : gpuBackend == NativeGpuBridge.WGL ? "WGL" : "native";
        }
        int nativeWidth() { return geometry.viewWidth(); }
        int nativeHeight() { return geometry.viewHeight(); }
        Stamp uiStamp(long sample) {
            return new Stamp(sample, uiEpoch, epoch, layout.borderRevision, nativeWidth(), nativeHeight());
        }
        boolean matches(ZoneCameraMath.CameraFramePacket frame) {
            return epoch == frame.activeOwnerEpoch && layout.matches(frame)
                && bounds.cells().equals(frame.liveBounds.cells());
        }

        boolean sameTransport(Config other) {
            return other != null && gpuBackend == other.gpuBackend
                && layout.resourceEpoch == other.layout.resourceEpoch && layout.borderRevision == other.layout.borderRevision
                && layout.width == other.layout.width && layout.height == other.layout.height;
        }

        boolean matches(long resource, long border, int width, int height, long epoch, int owner) {
            return this.epoch == epoch && this.owner == owner && layout.resourceEpoch == resource && layout.borderRevision == border
                && layout.width == width && layout.height == height;
        }
    }

    /** Native entity interpolation is independent of camera offsets and third person. */
    record PlayerView(double oldX,double oldY,double oldZ,float eyeHeight) {
        PlayerView {
            if (!Double.isFinite(oldX) || !Double.isFinite(oldY) || !Double.isFinite(oldZ) || !Float.isFinite(eyeHeight))
                throw new IllegalArgumentException("Invalid player render position");
        }
    }
    record Sample(ZoneCameraMath.CameraFramePacket frame, ZoneCells held, long receivedAt, long qpc, long frequency,
                  double playerX, double playerY, double playerZ, double speed, PlayerView player) {
        Sample(ZoneCameraMath.CameraFramePacket frame, ZoneCells held, long receivedAt, long qpc, long frequency,
               double playerX, double playerY, double playerZ, double speed) {
            this(frame,held,receivedAt,qpc,frequency,playerX,playerY,playerZ,speed,null);
        }
        long age() { return System.nanoTime() - receivedAt; }
    }

    private static final class LocalSamples extends LinkedHashMap<Long, Sample> {
        long warpSource;
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Sample> entry) {
            if (size() <= HISTORY) return false;
            if (entry.getKey() != warpSource) return true;
            // Keep the borrowed camera even if no frame is presented for 32 publications.
            var keys = keySet().iterator();
            keys.next();
            keys.next();
            keys.remove();
            return false;
        }
    }

    private final Thread relay;
    private final AtomicReference<LoopbackHub.FrameControl> control = new AtomicReference<>();
    final ZoneMapSurface.Exchange map = new ZoneMapSurface.Exchange();
    private final LocalSamples localSamples = new LocalSamples();
    private final ZoneRenderCells renderCells = new ZoneRenderCells();
    private long renderNanos;
    private final ZoneRenderSchedule schedule = new ZoneRenderSchedule(System::nanoTime);
    private final ZoneRenderSchedule.WindowParking parking = new ZoneRenderSchedule.WindowParking();
    private volatile Config config;
    private volatile Hotbar localHotbar, peerHotbar;
    private int hotbarSequence;
    private volatile Sample latest;
    private List<Presence> publishedBounds;
    private Sample before;
    private volatile ZoneTelemetry.Timeline timeline;
    private volatile ZoneRenderSchedule.Decision decision = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.PREWARM_NEAR, 0);
    private volatile long warmupP99 = ZoneRenderSchedule.INITIAL_WARMUP;
    private volatile boolean peerConnected, closed;
    private volatile boolean smooth;
    private volatile long warpAfter;
    private volatile boolean depthReader, peerDepthReader;
    private volatile long peerRevision, handoffUntil;
    private volatile ChunkKey warmLanding;
    private volatile ZoneGpuFrames gpu;
    private JsonObject pendingGpu;
    private volatile ZoneWindowHandoff.Status localWindow, peerWindow;
    // The last visible zoom survives the camera/texture fence for exactly one change of owner.
    private record ViewFov(long epoch, float modifier) {}
    private volatile ViewFov localFov, peerFov;
    private long peerHwnd, peerFileTime;
    private volatile ZoneFastSync fastSync;
    private ZoneFastSync pendingFastSync;
    private NativeGpuBridge.Identity peerNativeIdentity;
    private Boolean fastSyncReply;
    private volatile long lastFastCameraSample;
    private volatile boolean peerHeldCells, peerCrop;
    private record Rendering(long epoch, long resource, long revision, long id) {}
    private volatile Rendering localRendering, peerRendering;
    private long nextSample;
    private long deferredCamera, skippedCaptures;
    private boolean policyDirty;
    // Only the owning host surface can reconfigure this connection. Invoke outside the frame lock.
    private final Runnable refreshSurface;

    ZoneFrameSync(LoopbackHub.Lease remote) {
        this(remote, () -> {});
    }

    ZoneFrameSync(LoopbackHub.Lease remote, Runnable refreshSurface) {
        this.refreshSurface = refreshSurface;
        if (remote == null) {
            relay = null;
        } else {
            bindTimeline(remote.session(), remote.instance());
            relay = new Thread(() -> connectRemote(remote), "Epoch Nexus frame control reader");
            relay.setDaemon(true);
            relay.start();
        }
    }

    boolean ownsAuthority(Config current) { return current != null && current.specialOwns() == (relay != null); }

    // A display request has no inventory authority. Its revision shares the final
    // texture lane with menus, in a disjoint range, and never accepts screen input.
    record Hotbar(long epoch, int revision, int slot, String items) {
        static final int BASE = 1 << 30;
        Hotbar {
            if (epoch < 1 || revision < BASE || slot < 0 || slot >= 9 || items == null || items.length() > 8192)
                throw new IllegalArgumentException("Invalid hotbar preview");
        }
    }

    void requestHotbar(Config current, int slot, String items) {
        Hotbar old = localHotbar;
        if (!ownsAuthority(current) || !current.gpu() || items == null || items.length() > 8192) {
            if (old == null) return;
            localHotbar = null;
        } else {
            if (old != null && old.epoch == current.epoch && old.slot == slot && old.items.equals(items)) return;
            localHotbar = new Hotbar(current.epoch, Hotbar.BASE | (++hotbarSequence & (Hotbar.BASE - 1)), slot, items);
        }
        signal();
    }

    Hotbar hotbar(Config current) {
        var view = ownsAuthority(current) ? localHotbar : peerHotbar;
        return view != null && current != null && current.gpu() && current.epoch == view.epoch ? view : null;
    }

    void bindTimeline(String session, String instance) {
        if (instance != null) timeline = ZoneTelemetry.timeline(session, instance);
    }

    void attachTimeline(ZoneTelemetry.Timeline shared) {
        if (Features.DETAILS && shared != null) timeline = shared;
    }

    ZoneTelemetry.Timeline timeline() { return timeline; }
    Config config() { return config; }
    boolean peerConnected() { return peerConnected; }

    boolean readyFor(ZoneSessionState.State state) {
        var view = config;
        return peerConnected && view != null && view.gpu() && state != null
            && state.matches(view.layout.borderRevision, view.epoch, view.owner)
            && state.layoutRevision() == view.layoutRevision;
    }

    LoopbackHub.Lease connectedLease() {
        var link = control.get();
        return closed || link == null || !link.open() ? null : link.lease();
    }

    boolean transferWindow(NativeGpuBridge.WindowInfo peer, int action) {
        var lease = connectedLease();
        var status = peerWindow;
        return lease != null && status != null && status.window().equals(peer)
            && lease.peer().pid() == peer.pid() && lease.peer().live()
            && connectedLease() == lease && NativeGpuBridge.windowTransfer(peer, action);
    }
    long peerRevision() { return peerRevision; }
    ZoneGpuFrames gpu() { return gpu; }
    ZoneRenderSchedule.Decision decision() { return decision; }

    record GpuPlan(boolean prepare, int lanes, int screen, boolean active) {
        void apply(ZoneGpuFrames gpu, Config config) {
            gpu.configure(config.nativeWidth(), config.nativeHeight(), config.layout.resourceEpoch, config.uiEpoch,
                config.epoch, config.layout.borderRevision, lanes, prepare, screen, active);
        }
    }

    GpuPlan plan(Config config, int screen, boolean front, boolean readsDepth) {
        if (depthReader != readsDepth) {
            depthReader = readsDepth;
            signal();
        }
        boolean active = ownsAuthority(config);
        var mode = decision;
        boolean prepare = mode.prepares() || screen > 0 || !config.gpu() && peerConnected();
        int lanes = 0;
        if (config.gpu()) {
            if (active || mode.hybrid() || front || screen>0) {
                lanes = 1 << Lane.SCENE.ordinal();
                // Only a hidden renderer that can sample early depth needs the extra R32F copy.
                if (active ? peerDepthReader : readsDepth) lanes |= 1 << Lane.DEPTH.ordinal();
            }
            if (screen > 0) lanes |= 1 << Lane.FINAL.ordinal();
        }
        return new GpuPlan(prepare, lanes, screen, active);
    }

    static boolean drawsHiddenWorld(ZoneRenderSchedule.Decision mode, int backend) {
        return backend != 0 && mode.hybrid();
    }
    synchronized Sample sample(long id) { return localSamples.get(id); }

    boolean smooth() { return smooth; }

    ZoneExteriorView.Coverage coverage(ZoneCameraMath.CameraFramePacket view, boolean activeSpecial) {
        return ZoneExteriorView.coverage(view, activeSpecial, peerCrop && !smooth);
    }

    synchronized void smooth(boolean enabled) {
        smooth = enabled;
        if (!enabled) localSamples.warpSource = 0;
        ZoneRenderSession.diagnostic("zonePairSyncMode", enabled ? "smooth" : "strict");
        if (relay == null) signal();
    }

    boolean canWarp(Config current, long id) {
        return smooth && peerConnected && !closed && current != null && current == config && id > warpAfter;
    }

    synchronized boolean pinSource(Config current, Sample source) {
        long id = source.frame.cameraSampleId;
        if (!canWarp(current, id) || localSamples.get(id) != source) return false;
        localSamples.warpSource = id;
        return true;
    }

    void composed(ZoneCameraMath.CameraFramePacket current, Sample donor) {
        long age;
        synchronized (this) {
            var live = localSamples.get(current.cameraSampleId);
            if (live == null || donor.frame.activeOwnerEpoch != current.activeOwnerEpoch) return;
            // A burst of camera requests can evict a still-valid displayed sample.
            // Keep the compositor's original sample in the same bounded history.
            localSamples.putIfAbsent(donor.frame.cameraSampleId, donor);
            if (!Features.DETAILS) return;
            age = live.receivedAt - donor.receivedAt;
        }
        ZoneRenderSession.diagnostic("zoneCompositeDonorSample", donor.frame.cameraSampleId);
        ZoneRenderSession.diagnostic("zoneCompositeSampleLag", current.cameraSampleId - donor.frame.cameraSampleId);
        ZoneRenderSession.diagnostic("zoneCompositeAgeMs", age / 1_000_000.0);
    }

    synchronized void renderTime(Config measured, long nanos) {
        if (!Features.DETAILS || measured != config || ownsAuthority(config) || nanos <= 0 || nanos > 1_000_000_000L) return;
        // Ignore timer noise; do not wake the reverse control stream every sample.
        if (Math.abs(renderNanos - nanos) <= Math.max(100_000L, renderNanos / 8)) return;
        renderNanos = nanos;
        signal();
    }

    ZoneWindowHandoff.Status peerWindow() { return peerWindow; }
    ZoneWindowHandoff.Status localWindow() { return localWindow; }

    void displayedFov(long epoch, float modifier) {
        var current = config;
        if (!ownsAuthority(current) || current.epoch != epoch || !(modifier >= .1f && modifier <= 1.5f)) return;
        var last = localFov;
        if (last != null && last.epoch == epoch && last.modifier == modifier) return;
        localFov = new ViewFov(epoch, modifier);
        signal();
    }

    float incomingFov(long epoch) {
        var last = peerFov;
        return last != null && last.epoch == epoch - 1 ? last.modifier : Float.NaN;
    }

    boolean parkWindow(Config current) {
        return current != null && current == config && !ownsAuthority(current) && peerConnected && parking.parked();
    }

    void window(ZoneWindowHandoff.Status status) {
        if (status.equals(localWindow)) return;
        localWindow = status;
        signal();
        if (relay == null) refreshSurface.run();
    }

    synchronized void configure(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, boolean special,
                                UiGeometry geometry, long uiEpoch, int backend) {
        configure(layout, bounds, epoch, special, geometry, uiEpoch, backend, layout.borderRevision);
    }

    synchronized void configure(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, boolean special,
                                UiGeometry geometry, long uiEpoch, int backend, long layoutRevision) {
        int owner = special ? 1 : 0;
        var active = config;
        if (active != null && active.bounds == bounds && active.layoutRevision == layoutRevision
            && active.gpuBackend == backend && active.uiEpoch == uiEpoch
            && active.matches(layout.resourceEpoch, layout.borderRevision, layout.width, layout.height, epoch, owner)) return;
        replace(new Config(layout, bounds, epoch, owner, geometry, uiEpoch, backend, layoutRevision));
        signal();
    }

    synchronized void clear() {
        if (config == null) return;
        replace(null);
        signal();
    }

    private void replace(Config next) {
        var previous = config;
        publishedBounds = null;
        if (previous == null || next == null || previous.layoutRevision != next.layoutRevision
                || previous.bounds != next.bounds || previous.epoch != next.epoch || !previous.sameTransport(next)) {
            localSamples.warpSource = 0;
            warpAfter = nextSample;
        }
        if (previous == null || next == null) localFov = peerFov = null;
        if (next == null || previous == null || previous.epoch != next.epoch || previous.owner != next.owner) {
            handoffUntil = 0;
            warmLanding = null;
        }
        if (previous == null || !previous.sameTransport(next) || previous.epoch != next.epoch || previous.owner != next.owner) {
            parking.reset();
            latest = before = null;
            localRendering = peerRendering = null;
            localSamples.clear();
            renderCells.clear();
            renderNanos = 0;
            if (relay == null) {
                decision = schedule.reset();
                policyDirty = true;
            }
        } else if (previous.layoutRevision != next.layoutRevision) {
            // An edit followed by its inverse can repeat the same cell mask.
            // Never stamp the old camera with the new revision on the control link.
            latest = before = null;
            localRendering = peerRendering = null;
            if (next.gpu() && ownsAuthority(next) && next.bounds.isBlockBox())
                renderCells.changed(previous.bounds, next.bounds, System.nanoTime());
        }
        config = next;
        if (relay != null && ownsAuthority(next)) signal();
        ZoneRenderSession.platform().wake();
    }

    synchronized void resetPeer() {
        disconnect();
        peerDepthReader = false;
        peerConnected = false;
        pendingGpu = null;
        peerWindow = localWindow = null;
        peerHwnd = peerFileTime = 0;
        localHotbar = peerHotbar = null;
        peerRevision++;
        if (gpu != null) gpu.close();
        gpu = null;
        handoffUntil = 0;
        warmLanding = null;
        clear();
    }

    void attachGpu(ZoneGpuFrames bridge) {
        synchronized (this) {
            gpu = bridge;
            if (bridge != null) bridge.fastSceneSender(this::sendFastScene);
            if (pendingGpu != null && bridge != null) bridge.accept(pendingGpu);
            signal();
        }
        if (relay == null) refreshSurface.run();
    }

    private void sendFastScene(long generation, FrameNotice notice) {
        var fast = fastSync;
        if (fast != null) fast.writeScene(generation, notice);
    }

    private void closeFastSync() {
        var fast = fastSync;
        fastSync = null;
        peerNativeIdentity = null;
        fastSyncReply = null;
        lastFastCameraSample = 0;
        if (fast != null) fast.close();
        if (pendingFastSync != null) pendingFastSync.close();
        pendingFastSync = null;
    }

    boolean deferred(ZoneCameraMath.CameraFramePacket view) {
        return view != null && deferredCamera != 0 && deferredCamera == view.cameraSampleId;
    }

    private boolean canCapture(boolean supplier) {
        var bridge = gpu;
        if (bridge == null || bridge.tryStartScene(supplier)) return true;
        if (Features.DETAILS) ZoneRenderSession.diagnostic("zonePairGpuBusy", ++skippedCaptures);
        return false;
    }

    boolean markRendering(long sampleId, long epoch) {
        var current = config;
        if (current == null || epoch != current.epoch || ownsAuthority(current) || !canCapture(true)) return false;
        var fast = fastSync;
        if (fast != null) {
            fast.markRendering(sampleId, epoch);
            return true;
        }
        var old = localRendering;
        if (old != null && old.epoch == epoch && old.id == sampleId) return true;
        localRendering = new Rendering(epoch, current.layout.resourceEpoch, current.layoutRevision, sampleId);
        signal();
        return true;
    }

    long peerInFlightSample(long expectedEpoch) {
        var fast = fastSync;
        long id = fast == null ? 0 : fast.peerInFlight(expectedEpoch);
        var peer = peerRendering;
        var current = config;
        if (peer != null && current != null && peer.epoch == expectedEpoch && peer.resource == current.layout.resourceEpoch
                && peer.revision == current.layoutRevision) id = Math.max(id, peer.id);
        return id;
    }

    String cameraTransport() { return fastSync != null ? "shm" : "tcp"; }

    private void receiveFastScene(LoopbackHub.FrameControl link, long generation, FrameNotice notice) {
        var bridge = gpu;
        if (bridge != null && control.get() == link) bridge.acceptFastScene(generation, notice);
    }

    private void receiveFastCamera(LoopbackHub.FrameControl link, ZoneFastSync.CameraPayload payload) {
        boolean wake = false;
        synchronized (this) {
            if (closed || control.get() != link) return;
            var current = config;
            if (current == null || ownsAuthority(current)
                || current.epoch != payload.ownerEpoch()
                || current.layout.resourceEpoch != payload.resourceEpoch()
                || current.layout.borderRevision != payload.borderRev()
                || current.layoutRevision != payload.layoutRevision()) return;
            if (latest != null && latest.frame.cameraSampleId >= payload.sampleId()) return;
            var receipt = !Features.DETAILS ? null : relay == null ? Clock.coordinatorReceipt() : Clock.local();
            before = latest;
            var scene = ZoneRenderCells.scene(current.bounds, payload.held(), before);
            var packet = payload.toPacket(current, scene);
            latest = new Sample(packet, payload.held(), System.nanoTime(), payload.qpc(), payload.frequency(),
                payload.playerX(), payload.playerY(), payload.playerZ(), payload.speed(),payload.player());
            boolean parked = parking.parked();
            parking.update(current.bounds.distanceToBoundary(latest.playerX, latest.playerY, latest.playerZ),
                latest.speed, warmupP99, latest.receivedAt - handoffUntil < 0, latest.receivedAt);
            if (parked != parking.parked()) wake = true;
            policyDirty = true;
            recordCamera(latest.frame, Event.CAMERA_RECEIVED, receipt);
            if (relay == null) {
                var previous = decision;
                refreshPolicy();
                if (!previous.equals(decision)) {
                    signal();
                    wake = true;
                }
            }
            if (decision.hybrid()) wake = true;
        }
        if (wake) ZoneRenderSession.platform().wake();
    }

    void warm(long estimate) {
        if (warmupP99 == estimate) return;
        warmupP99 = estimate;
        signal();
    }

    synchronized void prewarmHandoff() {
        if (!Features.HANDOFF_PREWARM) return;
        handoffUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        parking.reset();
        ZoneRenderSession.platform().wake();
        policyDirty = true;
        signal();
    }

    synchronized void prewarmLanding(ChunkKey landing) {
        if (!Features.HANDOFF_PREWARM) return;
        warmLanding = landing;
        prewarmHandoff();
    }

    synchronized void prewarmLanding(ZoneMotionSignal.Point point) {
        prewarmLanding(new ChunkKey(ZoneBounds.chunk(point.x), ZoneBounds.chunk(point.z)));
    }

    ChunkKey warmLanding() { return System.nanoTime() - handoffUntil < 0 ? warmLanding : null; }

    ZoneCameraMath.CameraFramePacket camera(Config current) {
        var sample=viewSample(current);
        return sample==null ? null : sample.frame;
    }

    Sample viewSample(Config current) {
        var sample = latest;
        return sample != null && sample.age() < MAX_AGE && current.matches(sample.frame) ? sample : null;
    }

    ZoneCameraMath.CameraFramePacket publish(ZoneCameraMath.CameraFramePacket frame, double x, double y, double z, double speed) {
        return publish(frame, x, y, z, speed, p -> false);
    }

    ZoneCameraMath.CameraFramePacket publish(ZoneCameraMath.CameraFramePacket frame, double x, double y, double z, double speed,
                                            LongPredicate replaced) {
        return publish(frame,x,y,z,speed,null,replaced);
    }

    ZoneCameraMath.CameraFramePacket publish(ZoneCameraMath.CameraFramePacket frame, double x, double y, double z, double speed,
                                            PlayerView player,LongPredicate replaced) {
        var clock = Features.DETAILS ? Clock.local() : null;
        var qpc = gpu == null ? null : NativeGpuBridge.clock();
        Config current;
        Map<Long,Long> pending;
        Sample previousSample;
        List<Presence> previousBounds;
        long id;
        synchronized (this) {
            current = config;
            if (!ownsAuthority(current) || !current.matches(frame)) return null;
            pending = renderCells.pending();
            previousSample = latest;
            previousBounds = publishedBounds;
            id = ++nextSample;
        }
        ZoneCells held = ZoneCells.EMPTY;
        if (!pending.isEmpty()) {
            long checkedAt = System.nanoTime();
            var removed = ZoneRenderCells.replaced(pending, checkedAt, replaced);
            synchronized (this) {
                if (config != current || renderCells.pending() != pending) return null;
                held = renderCells.snapshot(checkedAt, removed);
            }
        }
        // The foreground render thread is the sole publisher. Projecting a large sparse
        // layout must not block the control writer, and the native capture reuses its scissor.
        long now = System.nanoTime();
        var actors = ZoneWorld.renderBounds();
        ZoneCameraMath.ScissorRect crop = null;
        if (!actors.isEmpty()) {
            // ZoneWorld replaces the immutable list as a unit. The same bounds can
            // move on screen even when only the native projection changes.
            crop = actors == previousBounds && previousSample != null
                && previousSample.frame.width == frame.width && previousSample.frame.height == frame.height
                && ZonePeerWarp.sameView(previousSample.frame, frame)
                ? previousSample.frame.actors : ZoneCameraMath.actorArea(frame, actors);
        }
        var accepted = frame.stamped(id, ZoneRenderCells.scene(current.bounds, held, previousSample), crop);
        // Keep sampling the live camera during GPU pressure. Request a peer draw
        // only for views whose local half we can also retain. This is a zero-time
        // poll on the render thread and must happen outside the control lock.
        boolean defer = current.needsScene(accepted) && !canCapture(false);
        // Both renderers rasterize the same pixel centres. Prediction is only for scheduling.
        Sample published;
        boolean modeChanged = false;
        synchronized (this) {
            if (config != current) return null;
            published = new Sample(accepted, held, now, qpc == null ? 0 : qpc.qpc(), qpc == null ? 0 : qpc.frequency(), x, y, z, speed,player);
            if (smooth && latest != null && (latest.frame.zoneBounds != accepted.zoneBounds
                    || latest.frame.liveBounds != accepted.liveBounds)) {
                localSamples.warpSource = 0;
                warpAfter = id - 1;
            }
            localSamples.put(accepted.cameraSampleId, published);
            deferredCamera = defer ? accepted.cameraSampleId : 0;
            if (defer) return accepted;
            before = latest;
            latest = published;
            publishedBounds = actors;
            policyDirty = true;
            if (relay == null && fastSync != null) {
                // The writer used to recompute the schedule on every SHM wake.
                // Visible views always select ACTIVE_HYBRID, independent of speed.
                var previous = decision;
                if (previous.hybrid() && ZoneCameraMath.peerArea(accepted, current.specialOwns()) != null)
                    policyDirty = false;
                else refreshPolicy();
                modeChanged = !previous.equals(decision);
            }
        }
        var fast = fastSync;
        boolean pushedFast = fast != null && (held.isEmpty() || peerHeldCells)
            && fast.writeCamera(published, current.layoutRevision);
        if (pushedFast) lastFastCameraSample = accepted.cameraSampleId;
        if (!pushedFast || modeChanged) signal();
        recordCamera(accepted, Event.CAMERA_PUBLISHED, clock);
        return accepted;
    }

    private void recordCamera(ZoneCameraMath.CameraFramePacket frame, Event event, Clock clock) {
        var trace = timeline;
        if (trace != null) trace.recordFrame(event, clock, frame.activeOwnerEpoch, frame.resourceEpoch,
            frame.cameraSampleId, -1, "camera", null, null);
    }

    private void refreshPolicy() {
        if (!policyDirty || config == null) return;
        policyDirty = false;
        var last = latest;
        boolean handoff = System.nanoTime() - handoffUntil < 0;
        if (last == null || last.age() >= MAX_AGE) {
            decision = schedule.update(0, 0, warmupP99, false, true, handoff);
            return;
        }
        var view = last.frame;
        var previous = before;
        double speed = last.speed, travel = speed, angle = 0;
        if (previous != null) {
            double seconds = last.qpc > previous.qpc && last.frequency > 0 && last.frequency == previous.frequency
                ? (double) (last.qpc - previous.qpc) / last.frequency
                : (last.receivedAt - previous.receivedAt) / 1_000_000_000.0;
            seconds = Math.max(.001, seconds);
            boolean box = view.zoneBounds.isBlockBox();
            speed = Math.max(speed, Math.hypot(Math.hypot(last.playerX - previous.playerX, last.playerZ - previous.playerZ),
                box ? last.playerY - previous.playerY : 0) / seconds);
            var eye = previous.frame.position;
            travel = Math.max(speed, Math.hypot(Math.hypot(view.position.x - eye.x, view.position.z - eye.z),
                box ? view.position.y - eye.y : 0) / seconds);
            angle = ZoneCameraMath.angleChange(view, previous.frame) * .2 / seconds;
        }
        boolean visible = ZoneCameraMath.peerArea(view, config.specialOwns()) != null;
        double distance = config.bounds.distanceToBoundary(last.playerX, last.playerY, last.playerZ);
        boolean predicted = visible || distance <= travel * .2 + 4
            || ZoneCameraMath.predictedOverlap(view, config.specialOwns(), travel * .2, angle);
        decision = schedule.update(distance, speed, warmupP99, visible, predicted, handoff);
    }

    /** The writer includes each part only when it changes. Reconnecting starts with a full snapshot. */
    private final class Outbound {
        private boolean first = true;
        private Config sentConfig, sentTiming;
        private Sample sentCamera;
        private ZoneRenderSchedule.Decision sentMode;
        private ZoneWindowHandoff.Status sentWindow;
        private ViewFov sentFov;
        private long sentHandoff;
        private JsonObject sentGpu;
        private long sentWarmup = -1;
        private long sentRenderNanos;
        private boolean sentDepthReader, sentSmooth;
        private Hotbar sentHotbar;
        private Rendering sentRendering;
        private boolean sentIdentity;
        private final LoopbackHub.FrameControl link;
        private boolean sentFastSync;

        Outbound(LoopbackHub.FrameControl link) { this.link = link; }

        private void negotiateFastSync(JsonObject data) {
            if (sentFastSync || control.get() != link) return;
            if (relay != null) {
                if (fastSyncReply == null) return;
                data.addProperty("fastSyncReady", fastSyncReply);
            } else {
                // A legacy peer can announce its identity before the modern host loads the DLL.
                if (peerNativeIdentity == null || !sentIdentity) return;
                var opened = ZoneFastSync.open(payload -> receiveFastCamera(link, payload),
                    (generation, notice) -> receiveFastScene(link, generation, notice));
                if (opened != null) {
                    var offer = opened.exportTo(peerNativeIdentity);
                    if (offer == null) opened.close();
                    else {
                        // Local writes succeed even when the peer fails to import the mapping.
                        pendingFastSync = opened;
                        data.addProperty("fastSync", Base64.getEncoder().encodeToString(offer.encode()));
                    }
                }
            }
            sentFastSync = true;
        }

        JsonObject snapshot() {
            var data = new JsonObject();
            data.addProperty("pipeline", PIPELINE);
            if (first) {
                data.addProperty("fastHeldCells", true);
                data.addProperty("sceneCrop", true);
                data.addProperty("mapColors", true);
            }
            if (!sentIdentity && GpuBridgeLoader.available()) {
                try {
                    var id = NativeGpuBridge.identity();
                    data.addProperty("nativePid", id.pid());
                    data.addProperty("nativeCreated", id.created());
                    sentIdentity = true;
                } catch (RuntimeException | LinkageError ignored) {}
            }
            if (first || sentDepthReader != depthReader) {
                sentDepthReader = depthReader;
                data.addProperty("depthReader", sentDepthReader);
            }
            Config current;
            Sample camera;
            ZoneRenderSchedule.Decision mode;
            synchronized (ZoneFrameSync.this) {
                negotiateFastSync(data);
                if (relay == null) refreshPolicy();
                current = config;
                camera = ownsAuthority(current) && latest != null && current.matches(latest.frame) ? latest : null;
                mode = decision;
                var rendering = localRendering;
                if (rendering != null && rendering != sentRendering && current != null && !ownsAuthority(current)
                        && fastSync == null && current.epoch == rendering.epoch) {
                    data.add("rendering", JSON.toJsonTree(rendering));
                    sentRendering = rendering;
                }
                if (current != null && !ownsAuthority(current) && renderNanos != 0
                        && (renderNanos != sentRenderNanos || sentTiming != current)) {
                    data.addProperty("renderEpoch", current.epoch);
                    data.addProperty("renderResource", current.layout.resourceEpoch);
                    data.addProperty("renderNanos", renderNanos);
                    sentRenderNanos = renderNanos;
                    sentTiming = current;
                }
                // Keep the prediction and its owner epoch together, even during a reversal.
                if (Features.HANDOFF_PREWARM && ownsAuthority(current) && sentHandoff != handoffUntil && System.nanoTime() - handoffUntil < 0) {
                    sentHandoff = handoffUntil;
                    data.addProperty("warmEpoch", current.epoch);
                    if (warmLanding != null) data.add("warmLanding", JSON.toJsonTree(new int[]{warmLanding.x, warmLanding.z}));
                }
            }
            var bar = ownsAuthority(current) ? hotbar(current) : null;
            if (first || bar != sentHotbar) {
                data.add("hotbar", bar == null ? JsonNull.INSTANCE : JSON.toJsonTree(bar));
                sentHotbar = bar;
            }
            boolean configChanged = first || sentConfig != current;
            if (relay == null) {
                if (first || sentSmooth != smooth) {
                    sentSmooth = smooth;
                    data.addProperty("smooth", sentSmooth);
                }
                if (!mode.equals(sentMode)) {
                    data.addProperty("mode", mode.mode().ordinal());
                    data.addProperty("wakeSeq", mode.sequence());
                    sentMode = mode;
                }
                if (configChanged) {
                    data.add("layout", current == null ? JsonNull.INSTANCE : JSON.toJsonTree(current.layout));
                    if (current != null) {
                        data.addProperty("layoutRevision", current.layoutRevision);
                        if (current.bounds.isBlockBox()) writeBox(data, sentConfig, current);
                        else data.add("columns", current.bounds.jsonColumns());
                        data.addProperty("epoch", current.epoch);
                        data.addProperty("owner", current.owner);
                        data.add("geometry", JSON.toJsonTree(current.geometry));
                        data.addProperty("uiEpoch", current.uiEpoch);
                        data.addProperty("gpuBackend", current.gpuBackend);
                    }
                }
            } else if (sentWarmup != warmupP99) {
                sentWarmup = warmupP99;
                data.addProperty("warmup", sentWarmup);
            }
            sentConfig = current;
            if (camera != null && sentCamera != camera) {
                boolean alreadyFast = !configChanged && fastSync != null
                    && camera.frame.cameraSampleId == lastFastCameraSample;
                if (!alreadyFast) {
                    var view = encode(camera);
                    view.addProperty("layoutRevision", current.layoutRevision);
                    data.add("camera", view);
                }
            }
            sentCamera = camera;
            var fov = localFov;
            if (fov != null && fov != sentFov) {
                data.addProperty("fovEpoch", fov.epoch);
                data.addProperty("fovModifier", fov.modifier);
                sentFov = fov;
            }
            var window = localWindow;
            if (window != null && window != sentWindow) {
                data.add("window", JSON.toJsonTree(window));
                sentWindow = window;
            }
            var bridge = gpu;
            var packet = bridge == null ? null : bridge.message();
            if (packet != null && packet != sentGpu) data.add("gpu", packet);
            sentGpu = packet;
            // Keep optional map strips separate from potentially large ownership changes.
            if (map.outgoing.get() != null) {
                if (data.has("layout")) link.signal();
                else {
                    var strip = map.outgoing.getAndSet(null);
                    if (strip != null) data.add("mapStrip", strip);
                }
            }
            first = false;
            return data;
        }
    }

    private synchronized boolean receive(LoopbackHub.FrameControl link, JsonObject data) {
        if (control.get() != link || closed) return false;
        if (data.get("pipeline").getAsInt() != PIPELINE) throw new IllegalArgumentException("Incompatible zone frame control");
        if (data.has("depthReader")) peerDepthReader = data.get("depthReader").getAsBoolean();
        if (data.has("fastHeldCells")) peerHeldCells = data.get("fastHeldCells").getAsBoolean();
        if (data.has("sceneCrop")) peerCrop = data.get("sceneCrop").getAsBoolean();
        if (data.has("mapColors")) map.supported = data.get("mapColors").getAsBoolean();
        if (map.supported && data.has("mapStrip")) map.receive(data.getAsJsonObject("mapStrip"));
        peerConnected = true;
        boolean surfaceChanged = false;
        if (relay != null) {
            if (data.has("smooth")) smooth(data.get("smooth").getAsBoolean());
            if (data.has("layout")) readConfig(data);
            if (data.has("mode")) {
                var mode = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.values()[data.get("mode").getAsInt()],
                    data.get("wakeSeq").getAsLong());
                if (!mode.equals(decision)) ZoneRenderSession.platform().wake();
                decision = mode;
            }
        } else if (data.has("warmup")) {
            long warmup = data.get("warmup").getAsLong();
            if (warmup != warmupP99) {
                warmupP99 = Math.max(0, Math.min(warmup, TimeUnit.SECONDS.toNanos(10)));
                policyDirty = true;
            }
        }
        if (data.has("hotbar")) {
            var value = data.get("hotbar");
            Hotbar bar = null;
            if (!value.isJsonNull()) {
                var payload = value.getAsJsonObject();
                bar = new Hotbar(payload.get("epoch").getAsLong(), payload.get("revision").getAsInt(),
                    payload.get("slot").getAsInt(), payload.get("items").getAsString());
            }
            peerHotbar = bar;
            ZoneRenderSession.platform().wake();
        }
        var window = data.getAsJsonObject("window");
        if (window != null) {
            var next = ZoneWindowHandoff.Status.read(window);
            var identity = link.lease().peer();
            var reported = next.window();
            if (identity.pid() != reported.pid() || (peerHwnd != 0 && peerHwnd != reported.hwnd())
                || (peerHwnd == 0 && !identity.live()))
                throw new IllegalArgumentException("Window differs from the authorized Epoch Nexus peer");
            peerHwnd = reported.hwnd();
            if (!next.equals(peerWindow)) {
                peerWindow = next;
                surfaceChanged = true;
                ZoneRenderSession.platform().wake();
            }
        }
        if (data.has("nativePid") && data.has("nativeCreated")) {
            int pid = data.get("nativePid").getAsInt();
            long created = data.get("nativeCreated").getAsLong();
            if (!link.lease().peer().matchesGpu(pid, created) || (peerFileTime != 0 && created != peerFileTime))
                throw new IllegalArgumentException("Native identity differs from the authorized Epoch Nexus peer");
            peerFileTime = created;
            if (relay == null && peerNativeIdentity == null) {
                peerNativeIdentity = new NativeGpuBridge.Identity(pid, created);
                signal();
            }
        }
        if (relay != null && fastSyncReply == null && data.has("fastSync")) {
            String encodedOffer = data.get("fastSync").getAsString();
            if (encodedOffer.length() <= 128 && GpuBridgeLoader.available()) {
                var offer = NativeGpuBridge.SyncOffer.decode(Base64.getDecoder().decode(encodedOffer));
                if (offer.target.equals(NativeGpuBridge.identity())) {
                    fastSync = ZoneFastSync.openImported(offer, payload -> receiveFastCamera(link, payload),
                        (generation, notice) -> receiveFastScene(link, generation, notice));
                }
            }
            fastSyncReply = fastSync != null;
            signal();
        }
        if (pendingFastSync != null && data.has("fastSyncReady")) {
            if (data.get("fastSyncReady").getAsBoolean()) fastSync = pendingFastSync;
            else pendingFastSync.close();
            pendingFastSync = null;
        }
        var packet = data.getAsJsonObject("gpu");
        if (packet != null && !packet.equals(pendingGpu)) {
            long created = packet.get("created").getAsBigDecimal().longValueExact();
            int pid = packet.get("pid").getAsBigDecimal().intValueExact();
            if (!link.lease().peer().matchesGpu(pid, created) || (peerFileTime != 0 && created != peerFileTime))
                throw new IllegalArgumentException("GPU process differs from the authorized Epoch Nexus peer");
            peerFileTime = created;
            pendingGpu = packet;
            if (gpu != null) gpu.accept(packet);
            surfaceChanged = true;
        }
        var current = config;
        if (ownsAuthority(current) && data.has("rendering")) {
            var started = JSON.fromJson(data.get("rendering"), Rendering.class);
            if (started != null && started.epoch == current.epoch && started.resource == current.layout.resourceEpoch
                    && started.revision == current.layoutRevision && latest != null
                    && started.id > 0 && started.id <= latest.frame.cameraSampleId) peerRendering = started;
        }
        if (Features.DETAILS && ownsAuthority(current) && data.has("renderNanos") && data.get("renderEpoch").getAsLong() == current.epoch
            && data.get("renderResource").getAsLong() == current.layout.resourceEpoch)
            ZoneRenderSession.diagnostic("zonePeerRenderNanos", data.get("renderNanos").getAsLong());
        if (current != null && data.has("fovEpoch")) {
            long epoch = data.get("fovEpoch").getAsLong();
            float modifier = data.get("fovModifier").getAsFloat();
            if (epoch == current.epoch - (ownsAuthority(current) ? 1 : 0) && epoch > 0
                    && modifier >= .1f && modifier <= 1.5f)
                peerFov = new ViewFov(epoch, modifier);
        }
        if (Features.HANDOFF_PREWARM && current != null && !ownsAuthority(current) && data.has("warmEpoch") && data.get("warmEpoch").getAsLong() == current.epoch) {
            var landing = data.getAsJsonArray("warmLanding");
            warmLanding = landing == null ? null : new ChunkKey(landing.get(0).getAsInt(), landing.get(1).getAsInt());
            prewarmHandoff();
        }
        var encoded = data.getAsJsonObject("camera");
        boolean freshCamera = current != null && !ownsAuthority(current) && encoded != null && matches(current, encoded)
            && (latest == null || latest.frame.cameraSampleId < encoded.get("id").getAsLong());
        if (freshCamera) {
            var receipt = !Features.DETAILS ? null : relay == null ? Clock.coordinatorReceipt() : Clock.local();
            before = latest;
            var held = encoded.has("heldCells") ? ZoneCells.decode(encoded.get("heldCells").getAsString()) : ZoneCells.EMPTY;
            latest = readSample(read(encoded, current, ZoneRenderCells.scene(current.bounds, held, before)), held, encoded);
            boolean parked = parking.parked();
            parking.update(current.bounds.distanceToBoundary(latest.playerX, latest.playerY, latest.playerZ),
                latest.speed, warmupP99, latest.receivedAt - handoffUntil < 0, latest.receivedAt);
            if (parked != parking.parked()) ZoneRenderSession.platform().wake();
            policyDirty = true;
            recordCamera(latest.frame, Event.CAMERA_RECEIVED, receipt);
        }
        if (relay == null) {
            var previous = decision;
            refreshPolicy();
            if (!previous.equals(decision)) {
                signal();
                ZoneRenderSession.platform().wake();
            }
        }
        if (freshCamera && decision.hybrid()) ZoneRenderSession.platform().wake();
        return surfaceChanged && relay == null;
    }

    /** The ordered frame control link starts with a full snapshot. Later edits only flip named cells. */
    static void writeBox(JsonObject data, Config previous, Config current) {
        boolean compatible = previous != null && previous.bounds.isBlockBox() && previous.sameTransport(current)
            && previous.epoch == current.epoch && previous.owner == current.owner;
        ZoneLayoutPatch.write(data, compatible ? previous.bounds : null, compatible ? previous.layoutRevision : 0,
            current.bounds, current.layoutRevision);
    }

    static ZoneBounds readBounds(JsonObject data, Config previous, long border, long revision) {
        boolean compatible = previous != null && previous.layout.borderRevision == border;
        return ZoneLayoutPatch.read(data, compatible ? previous.bounds : null,
            compatible ? previous.layoutRevision : 0, revision, "frame");
    }

    private void readConfig(JsonObject data) {
        if (data.get("layout").isJsonNull()) {
            if (config != null) replace(null);
            return;
        }
        var layout = data.getAsJsonObject("layout");
        long resource = layout.get("resourceEpoch").getAsLong(), border = layout.get("borderRevision").getAsLong();
        int width = layout.get("width").getAsInt(), height = layout.get("height").getAsInt();
        long epoch = data.get("epoch").getAsLong(), uiEpoch = data.get("uiEpoch").getAsLong();
        int owner = data.get("owner").getAsInt(), backend = data.get("gpuBackend").getAsInt();
        long revision = data.get("layoutRevision").getAsLong();
        var previous = config;
        if (previous != null && previous.uiEpoch == uiEpoch && previous.gpuBackend == backend && previous.layoutRevision == revision
            && previous.matches(resource, border, width, height, epoch, owner)) return;
        var geometry = UiGeometry.read(data.getAsJsonObject("geometry"));
        if (uiEpoch < 1 || owner < 0 || owner > 1 || width != geometry.viewWidth() || height != geometry.viewHeight()
            || backend != 0 && backend != NativeGpuBridge.EXT && backend != NativeGpuBridge.WGL
            || previous != null && (epoch < previous.epoch || uiEpoch < previous.uiEpoch
                || previous.layout.borderRevision == border && revision < previous.layoutRevision
                || uiEpoch == previous.uiEpoch && !geometry.equals(previous.geometry)))
            throw new IllegalArgumentException("Invalid frame generation");
        var bounds = readBounds(data, previous, border, revision);
        replace(new Config(new ZoneFrameWire.RenderLayout(resource, border, width, height), bounds, epoch, owner, geometry, uiEpoch, backend, revision));
    }

    private static boolean matches(Config config, JsonObject camera) {
        return config.epoch == camera.get("epoch").getAsLong() && config.layout.resourceEpoch == camera.get("resource").getAsLong()
            && config.layout.borderRevision == camera.get("border").getAsLong()
            && config.layoutRevision == camera.get("layoutRevision").getAsLong();
    }

    private static Sample readSample(ZoneCameraMath.CameraFramePacket frame, ZoneCells held, JsonObject encoded) {
        double[] motion = encoded.has("motion") ? JSON.fromJson(encoded.get("motion"), double[].class)
            : new double[]{frame.position.x, frame.position.z, 0};
        if (motion.length != 3 || !Double.isFinite(motion[0]) || !Double.isFinite(motion[1])
            || !Double.isFinite(motion[2]) || motion[2] < 0) throw new IllegalArgumentException("Invalid render motion sample");
        double y = encoded.has("playerY") ? encoded.get("playerY").getAsDouble() : frame.position.y;
        if (!Double.isFinite(y)) throw new IllegalArgumentException("Invalid player height");
        PlayerView player=null;
        if (encoded.has("playerView")) {
            var v=encoded.getAsJsonArray("playerView");
            if (v.size()!=4) throw new IllegalArgumentException("Invalid player render sample");
            player=new PlayerView(v.get(0).getAsDouble(),v.get(1).getAsDouble(),v.get(2).getAsDouble(),v.get(3).getAsFloat());
        }
        return new Sample(frame, held, System.nanoTime(), encoded.has("qpc") ? encoded.get("qpc").getAsLong() : 0,
            encoded.has("qpcHz") ? encoded.get("qpcHz").getAsLong() : 0, motion[0], y, motion[1], motion[2],player);
    }

    private static JsonObject encode(Sample sample) {
        var camera = sample.frame;
        var data = new JsonObject();
        data.addProperty("id", camera.cameraSampleId);
        data.addProperty("resource", camera.resourceEpoch);
        data.addProperty("border", camera.borderRev);
        data.addProperty("epoch", camera.activeOwnerEpoch);
        writeClip(data, "actors", camera.actors);
        if (!sample.held.isEmpty()) data.addProperty("heldCells", sample.held.encode());
        data.add("motion", JSON.toJsonTree(new double[]{sample.playerX, sample.playerZ, sample.speed}));
        data.addProperty("playerY", sample.playerY);
        var p=sample.player;
        if (p!=null) data.add("playerView",JSON.toJsonTree(new double[]{p.oldX,p.oldY,p.oldZ,p.eyeHeight}));
        if (sample.frequency > 0) {
            data.addProperty("qpc", sample.qpc);
            data.addProperty("qpcHz", sample.frequency);
        }
        data.add("position", JSON.toJsonTree(new double[]{camera.position.x, camera.position.y, camera.position.z}));
        data.add("pose", JSON.toJsonTree(new float[]{camera.yaw, camera.pitch, camera.roll, camera.fov, camera.nearPlane, camera.farPlane, camera.partialTick}));
        if (camera.transform != null) {
            data.add("projection", JSON.toJsonTree(camera.transform.projection()));
            data.add("view", JSON.toJsonTree(camera.transform.view()));
            data.add("normal", JSON.toJsonTree(camera.transform.normal()));
        }
        return data;
    }

    private static void writeClip(JsonObject data, String key, ZoneCameraMath.ScissorRect crop) {
        if (crop != null) data.add(key, JSON.toJsonTree(new int[]{crop.left, crop.top, crop.right, crop.bottom}));
    }

    private static ZoneCameraMath.ScissorRect readClip(JsonObject data, String key) {
        if (!data.has(key)) return null;
        int[] r = JSON.fromJson(data.get(key), int[].class);
        if (r.length != 4) throw new IllegalArgumentException("Invalid " + key);
        return new ZoneCameraMath.ScissorRect(r[0], r[1], r[2], r[3]);
    }

    private static ZoneCameraMath.CameraFramePacket read(JsonObject data, Config config, ZoneBounds scene) {
        if (data.get("id").getAsLong() < 1) throw new IllegalArgumentException("Invalid camera sample");
        double[] position = JSON.fromJson(data.get("position"), double[].class);
        float[] pose = JSON.fromJson(data.get("pose"), float[].class);
        if (position.length != 3 || pose.length != 7) throw new IllegalArgumentException("Invalid camera pose");
        for (float angle : pose) if (!Float.isFinite(angle)) throw new IllegalArgumentException("Nonfinite camera pose");
        var transform = data.has("projection") ? new ZoneViewTransform(JSON.fromJson(data.get("projection"), float[].class),
            JSON.fromJson(data.get("view"), float[].class), JSON.fromJson(data.get("normal"), float[].class)) : null;
        var actors = readClip(data, "actors");
        return new ZoneCameraMath.CameraFramePacket(data.get("id").getAsLong(), new ZoneCameraMath.Vec3(position[0], position[1], position[2]),
            pose[0], pose[1], pose[2], pose[3], pose[4], pose[5], config.layout.width, config.layout.height, pose[6],
            data.get("epoch").getAsLong(), data.get("resource").getAsLong(), data.get("border").getAsLong(), scene, transform, config.bounds, actors);
    }


    void connect(LoopbackHub.FrameControl link, BooleanSupplier current) throws IOException {
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            var old = control.getAndSet(link);
            if (old != null) {
                old.close();
                clearPeerControl();
            }
            ZoneRenderSession.platform().wake();
        }
        try {
            link.read(new Outbound(link)::snapshot, state -> {
                if (!current.getAsBoolean()) link.close();
                // Surface.refresh enters configure; never take the surface lock under the frame lock.
                else if (receive(link, state)) refreshSurface.run();
            });
        } finally {
            synchronized (this) {
                if (control.compareAndSet(link, null)) {
                    clearPeerControl();
                    ZoneRenderSession.platform().wake();
                }
            }
        }
    }

    private void clearPeerControl() {
        map.clear();
        peerHeldCells = peerCrop = false;
        peerHotbar = null;
        peerDepthReader = false;
        parking.reset();
        peerConnected = false;
        localSamples.warpSource = 0;
        warpAfter = nextSample;
        peerFov = null;
        peerWindow = null;
        closeFastSync();
    }

    private void connectRemote(LoopbackHub.Lease lease) {
        while (!closed) {
            try (var link = LoopbackHub.openFrameControl(lease)) {
                connect(link, () -> !closed);
            } catch (IOException | RuntimeException failed) {
                if (!closed) ZoneRenderSession.diagnostic("zoneFrameControl", failed.toString());
            }
            try { Thread.sleep(200); }
            catch (InterruptedException stopped) { return; }
        }
    }

    void signal() {
        var link = control.get();
        if (link != null) link.signal();
    }

    private void disconnect() {
        var link = control.getAndSet(null);
        if (link != null) link.close();
        clearPeerControl();
    }

    @Override public synchronized void close() {
        closed = true;
        disconnect();
        if (relay != null) relay.interrupt();
    }
}
