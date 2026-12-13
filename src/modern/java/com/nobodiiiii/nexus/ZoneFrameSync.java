package com.nobodiiiii.nexus;

import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Clock;
import com.nobodiiiii.nexus.zone.ZoneTelemetry.Event;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** A duplex, latest-value control stream. Each renderer publishes without waiting for the socket. */
final class ZoneFrameSync implements AutoCloseable {
    private static final long MAX_AGE = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int PIPELINE = 5;
    private static final int HISTORY = 32;
    private static final Gson JSON = new Gson();

    record Config(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, int owner,
                  UiGeometry geometry, long uiEpoch, int gpuBackend) {
        boolean gpu() { return gpuBackend != 0; }
        boolean specialOwns() { return owner == 1; }
        String backendName() {
            return gpuBackend == NativeGpuBridge.EXT ? "EXT" : gpuBackend == NativeGpuBridge.WGL ? "WGL" : "native";
        }
        int nativeWidth() { return geometry.viewWidth(); }
        int nativeHeight() { return geometry.viewHeight(); }
        Stamp uiStamp(long sample) {
            return new Stamp(sample, uiEpoch, epoch, layout.borderRevision, nativeWidth(), nativeHeight());
        }
        boolean matches(ZoneCameraMath.CameraFramePacket frame) { return epoch == frame.activeOwnerEpoch && layout.matches(frame); }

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

    record Sample(ZoneCameraMath.CameraFramePacket frame, long receivedAt, long qpc, long frequency,
                  double playerX, double playerY, double playerZ, double speed) {
        long age() { return System.nanoTime() - receivedAt; }
    }

    private static final class LocalSamples extends LinkedHashMap<Long, Sample> {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Sample> entry) { return size() > HISTORY; }
    }

    private final Thread relay;
    private final AtomicReference<LoopbackHub.FrameControl> control = new AtomicReference<>();
    private final LocalSamples localSamples = new LocalSamples();
    private final ZoneExteriorView exterior = new ZoneExteriorView();
    private final ZoneRenderSchedule schedule = new ZoneRenderSchedule(System::nanoTime);
    private final ZoneRenderSchedule.WindowParking parking = new ZoneRenderSchedule.WindowParking();
    private volatile Config config;
    private volatile Sample latest;
    private Sample before;
    private volatile ZoneTelemetry.Timeline timeline;
    private volatile ZoneRenderSchedule.Decision decision = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.PREWARM_NEAR, 0);
    private volatile long warmupP99 = ZoneRenderSchedule.INITIAL_WARMUP;
    private volatile boolean interactionPeer, closed;
    private volatile boolean localPaused;
    private volatile long peerPauseEpoch = -1;
    private volatile float localMaster = -1, peerMaster = -1;
    private volatile long peerMasterEpoch = -1;
    private ZoneBoxEnvironment environment;
    private volatile long peerRevision, handoffUntil;
    private volatile ChunkKey warmLanding;
    private volatile ZoneGpuFrames gpu;
    private JsonObject pendingGpu;
    private volatile ZoneWindowHandoff.Status localWindow, peerWindow;
    private long peerHwnd, peerFileTime;
    private long nextSample;
    private boolean policyDirty;

    ZoneFrameSync(LoopbackHub.Lease remote) {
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

    void localPaused(boolean paused) {
        if (localPaused == paused) return;
        localPaused = paused;
        signal();
    }

    boolean localPaused() { return localPaused; }

    void localMaster(float gain) {
        if (localMaster == gain) return;
        localMaster = gain;
        signal();
    }

    float peerMaster(Config current) {
        return interactionPeer && current != null && current == config && !ownsAuthority(current) && current.epoch == peerMasterEpoch
            ? peerMaster : -1;
    }

    synchronized void publishEnvironment(Config current, ZoneBoxEnvironment value) {
        if (relay != null || current == null || config != current || !current.bounds.isBlockBox() || !interactionPeer) return;
        environment = value;
        signal();
    }

    synchronized ZoneBoxEnvironment takeEnvironment(Config current) {
        if (relay == null || !interactionPeer || current == null || config != current || !current.bounds.isBlockBox()) return null;
        var latest = environment;
        environment = null;
        return latest;
    }

    boolean pausedByPeer() {
        var current = config;
        return interactionPeer && current != null && !ownsAuthority(current) && peerPauseEpoch == current.epoch();
    }

    void bindTimeline(String session, String instance) {
        if (instance != null) timeline = new ZoneTelemetry.Timeline(session, instance);
    }

    ZoneTelemetry.Timeline timeline() { return timeline; }
    Config config() { return config; }
    boolean interactionPeer() { return interactionPeer; }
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
    synchronized Sample sample(long id) { return localSamples.get(id); }
    ZoneWindowHandoff.Status peerWindow() { return peerWindow; }
    ZoneWindowHandoff.Status localWindow() { return localWindow; }

    boolean parkWindow(Config current) {
        return current != null && current == config && !ownsAuthority(current) && interactionPeer && parking.parked();
    }

    void window(ZoneWindowHandoff.Status status) {
        if (status.equals(localWindow)) return;
        localWindow = status;
        signal();
    }

    synchronized void configure(ZoneFrameWire.RenderLayout layout, ZoneBounds bounds, long epoch, boolean special,
                                UiGeometry geometry, long uiEpoch, int backend) {
        int owner = special ? 1 : 0;
        var active = config;
        if (active != null && active.bounds == bounds && active.gpuBackend == backend && active.uiEpoch == uiEpoch
            && active.matches(layout.resourceEpoch, layout.borderRevision, layout.width, layout.height, epoch, owner)) return;
        replace(new Config(layout, bounds, epoch, owner, geometry, uiEpoch, backend));
        signal();
    }

    synchronized void clear() {
        if (config == null) return;
        replace(null);
        signal();
    }

    private void replace(Config next) {
        var previous = config;
        if (next == null || previous == null || previous.layout.borderRevision != next.layout.borderRevision)
            environment = null;
        if (next == null || previous == null || previous.epoch != next.epoch || previous.owner != next.owner) {
            peerMasterEpoch = -1;
            handoffUntil = 0;
            warmLanding = null;
        }
        if (previous == null || !previous.sameTransport(next) || previous.epoch != next.epoch || previous.owner != next.owner) {
            parking.reset();
            latest = before = null;
            localSamples.clear();
            exterior.reset();
            if (relay == null) {
                decision = schedule.reset();
                policyDirty = true;
            }
        }
        config = next;
        if (relay != null && (localPaused || ownsAuthority(next))) signal();
        ZoneFramePresenter.wake();
    }

    synchronized void resetPeer() {
        disconnect();
        interactionPeer = false;
        peerPauseEpoch = -1;
        pendingGpu = null;
        peerWindow = localWindow = null;
        peerHwnd = peerFileTime = 0;
        peerRevision++;
        if (gpu != null) gpu.close();
        gpu = null;
        handoffUntil = 0;
        warmLanding = null;
        clear();
    }

    synchronized void attachGpu(ZoneGpuFrames bridge) {
        gpu = bridge;
        if (pendingGpu != null && bridge != null) bridge.accept(pendingGpu);
        signal();
    }

    void warm(long estimate) {
        if (warmupP99 == estimate) return;
        warmupP99 = estimate;
        signal();
    }

    synchronized void prewarmHandoff() {
        handoffUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        parking.reset();
        ZoneFramePresenter.wake();
        policyDirty = true;
        signal();
    }

    synchronized void prewarmLanding(ZoneMotionSignal.Point point) {
        warmLanding = new ChunkKey(ZoneBounds.chunk(point.x), ZoneBounds.chunk(point.z));
        prewarmHandoff();
    }

    ChunkKey warmLanding() { return System.nanoTime() - handoffUntil < 0 ? warmLanding : null; }

    ZoneCameraMath.CameraFramePacket camera(Config current) {
        var sample = latest;
        return sample != null && sample.age() < MAX_AGE && current.matches(sample.frame) ? sample.frame : null;
    }

    ZoneCameraMath.CameraFramePacket publish(ZoneCameraMath.CameraFramePacket frame, double x, double y, double z, double speed) {
        var clock = Clock.local();
        var qpc = gpu == null ? null : NativeGpuBridge.clock();
        ZoneCameraMath.CameraFramePacket accepted;
        synchronized (this) {
            var current = config;
            if (!ownsAuthority(current) || !current.matches(frame)) return null;
            accepted = stamped(frame, ++nextSample);
            before = latest;
            long now = System.nanoTime();
            // The wire and the compositor must use exactly the same donor projection. Only
            // the foreground renderer gets the untouched native projection returned below.
            var donor = current.specialOwns() && current.gpu() ? exterior.supply(accepted, now) : accepted;
            latest = new Sample(donor, now, qpc == null ? 0 : qpc.qpc(), qpc == null ? 0 : qpc.frequency(), x, y, z, speed);
            localSamples.put(accepted.cameraSampleId, latest);
            policyDirty = true;
        }
        signal();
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
            speed = Math.max(speed, Math.hypot(last.playerX - previous.playerX, last.playerZ - previous.playerZ) / seconds);
            travel = Math.max(speed, Math.hypot(view.position.x - previous.frame.position.x, view.position.z - previous.frame.position.z) / seconds);
            angle = ZoneCameraMath.angleChange(view, previous.frame) * .2 / seconds;
        }
        boolean visible = ZoneCameraMath.peerArea(view, config.specialOwns()) != null;
        double distance = config.bounds.distanceToBoundary(last.playerX, last.playerY, last.playerZ);
        boolean predicted = visible || (config.specialOwns()
            ? distance <= travel * .2 + 4
            : ZoneCameraMath.predictedOverlap(view, travel * .2, angle));
        decision = schedule.update(distance, speed, warmupP99, visible, predicted, handoff);
    }

    /** The writer includes each part only when it changes. Reconnecting starts with a full snapshot. */
    private final class Outbound {
        private boolean first = true;
        private Config sentConfig;
        private Sample sentCamera;
        private ZoneRenderSchedule.Decision sentMode;
        private ZoneWindowHandoff.Status sentWindow;
        private long sentHandoff;
        private JsonObject sentGpu;
        private ZoneBoxEnvironment sentEnvironment;
        private float sentMaster = -1;
        private long sentMasterEpoch = -1;
        private long sentWarmup = -1;
        private long sentPauseEpoch = -1;

        JsonObject snapshot() {
            var data = new JsonObject();
            data.addProperty("pipeline", PIPELINE);
            Config current;
            Sample camera;
            ZoneBoxEnvironment world;
            ZoneRenderSchedule.Decision mode;
            synchronized (ZoneFrameSync.this) {
                if (relay == null) refreshPolicy();
                current = config;
                world = relay == null ? environment : null;
                camera = ownsAuthority(current) ? latest : null;
                mode = decision;
                // Keep the prediction and its owner epoch together, even during a reversal.
                if (ownsAuthority(current) && sentHandoff != handoffUntil && System.nanoTime() - handoffUntil < 0) {
                    sentHandoff = handoffUntil;
                    data.addProperty("warmEpoch", current.epoch);
                    if (warmLanding != null) data.add("warmLanding", JSON.toJsonTree(new int[]{warmLanding.x, warmLanding.z}));
                }
            }
            if (world != null && world != sentEnvironment) data.add("environment", world.json());
            sentEnvironment = world;
            float master = localMaster;
            if (ownsAuthority(current) && current.bounds.isBlockBox() && master >= 0
                && (sentMasterEpoch != current.epoch || sentMaster != master)) {
                data.addProperty("masterEpoch", current.epoch);
                data.addProperty("master", master);
                sentMasterEpoch = current.epoch;
                sentMaster = master;
            }
            long pauseEpoch = localPaused && ownsAuthority(current) ? current.epoch() : -1;
            if (first || pauseEpoch != sentPauseEpoch) {
                data.addProperty("pauseEpoch", pauseEpoch);
                sentPauseEpoch = pauseEpoch;
            }
            if (relay == null) {
                if (!mode.equals(sentMode)) {
                    data.addProperty("mode", mode.mode().ordinal());
                    data.addProperty("wakeSeq", mode.sequence());
                    sentMode = mode;
                }
                if (first || sentConfig != current) {
                    data.add("layout", current == null ? JsonNull.INSTANCE : JSON.toJsonTree(current.layout));
                    if (current != null) {
                        if (current.bounds.isBlockBox()) data.add("boxGeometry", current.bounds.writeGeometry());
                        else data.add("columns", current.bounds.jsonColumns());
                        data.addProperty("epoch", current.epoch);
                        data.addProperty("owner", current.owner);
                        data.add("geometry", JSON.toJsonTree(current.geometry));
                        data.addProperty("uiEpoch", current.uiEpoch);
                        data.addProperty("gpuBackend", current.gpuBackend);
                    }
                    sentConfig = current;
                }
            } else if (sentWarmup != warmupP99) {
                sentWarmup = warmupP99;
                data.addProperty("warmup", sentWarmup);
            }
            if (camera != null && sentCamera != camera) data.add("camera", encode(camera));
            sentCamera = camera;
            var window = localWindow;
            if (window != null && window != sentWindow) {
                data.add("window", JSON.toJsonTree(window));
                sentWindow = window;
            }
            var bridge = gpu;
            var packet = bridge == null ? null : bridge.message();
            if (packet != null && packet != sentGpu) data.add("gpu", packet);
            sentGpu = packet;
            first = false;
            return data;
        }
    }

    private synchronized void receive(LoopbackHub.FrameControl link, JsonObject data) {
        if (control.get() != link || closed) return;
        if (data.get("pipeline").getAsInt() != PIPELINE) throw new IllegalArgumentException("Incompatible zone frame control");
        if (data.has("pauseEpoch")) peerPauseEpoch = data.get("pauseEpoch").getAsLong();
        interactionPeer = true;
        if (relay != null) {
            if (data.has("layout")) readConfig(data);
            if (config != null && config.bounds.isBlockBox() && data.has("environment"))
                environment = ZoneBoxEnvironment.read(data.getAsJsonObject("environment"));
            if (data.has("mode")) {
                var mode = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.values()[data.get("mode").getAsInt()],
                    data.get("wakeSeq").getAsLong());
                if (!mode.equals(decision)) ZoneFramePresenter.wake();
                decision = mode;
            }
        } else if (data.has("warmup")) {
            long warmup = data.get("warmup").getAsLong();
            if (warmup != warmupP99) {
                warmupP99 = Math.max(0, Math.min(warmup, TimeUnit.SECONDS.toNanos(10)));
                policyDirty = true;
            }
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
                ZoneFramePresenter.wake();
            }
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
        }
        var current = config;
        if (current != null && !ownsAuthority(current) && data.has("warmEpoch") && data.get("warmEpoch").getAsLong() == current.epoch) {
            var landing = data.getAsJsonArray("warmLanding");
            warmLanding = landing == null ? null : new ChunkKey(landing.get(0).getAsInt(), landing.get(1).getAsInt());
            prewarmHandoff();
        }
        if (current != null && current.bounds.isBlockBox() && !ownsAuthority(current) && data.has("master")
            && data.get("masterEpoch").getAsLong() == current.epoch) {
            float gain = data.get("master").getAsFloat();
            if (gain >= 0 && gain <= 1) {
                peerMaster = gain;
                peerMasterEpoch = current.epoch;
            }
        }
        var encoded = data.getAsJsonObject("camera");
        boolean freshCamera = current != null && !ownsAuthority(current) && encoded != null && matches(current, encoded)
            && (latest == null || latest.frame.cameraSampleId < encoded.get("id").getAsLong());
        if (freshCamera) {
            var receipt = relay == null ? Clock.coordinatorReceipt() : Clock.local();
            before = latest;
            latest = readSample(read(encoded, current), encoded);
            boolean parked = parking.parked();
            parking.update(current.bounds.distanceToBoundary(latest.playerX, latest.playerY, latest.playerZ),
                latest.speed, warmupP99, latest.receivedAt - handoffUntil < 0, latest.receivedAt);
            if (parked != parking.parked()) ZoneFramePresenter.wake();
            policyDirty = true;
            recordCamera(latest.frame, Event.CAMERA_RECEIVED, receipt);
        }
        if (relay == null) {
            var previous = decision;
            refreshPolicy();
            if (!previous.equals(decision)) {
                signal();
                ZoneFramePresenter.wake();
            }
        }
        if (freshCamera && decision.hybrid()) ZoneFramePresenter.wake();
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
        var previous = config;
        if (previous != null && previous.uiEpoch == uiEpoch && previous.gpuBackend == backend
            && previous.matches(resource, border, width, height, epoch, owner)) return;
        var geometry = UiGeometry.read(data.getAsJsonObject("geometry"));
        if (uiEpoch < 1 || owner < 0 || owner > 1 || width != geometry.viewWidth() || height != geometry.viewHeight()
            || backend != 0 && backend != NativeGpuBridge.EXT && backend != NativeGpuBridge.WGL
            || previous != null && (epoch < previous.epoch || uiEpoch < previous.uiEpoch
                || uiEpoch == previous.uiEpoch && !geometry.equals(previous.geometry)))
            throw new IllegalArgumentException("Invalid frame generation");
        var bounds = previous != null && previous.layout.borderRevision == border ? previous.bounds
            : data.has("boxGeometry") ? ZoneBounds.readGeometry(data.getAsJsonObject("boxGeometry"))
            : ZoneBounds.read(data.getAsJsonArray("columns"), -64, 320);
        replace(new Config(new ZoneFrameWire.RenderLayout(resource, border, width, height), bounds, epoch, owner, geometry, uiEpoch, backend));
    }

    private static boolean matches(Config config, JsonObject camera) {
        return config.epoch == camera.get("epoch").getAsLong() && config.layout.resourceEpoch == camera.get("resource").getAsLong()
            && config.layout.borderRevision == camera.get("border").getAsLong();
    }

    private static Sample readSample(ZoneCameraMath.CameraFramePacket frame, JsonObject encoded) {
        double[] motion = encoded.has("motion") ? JSON.fromJson(encoded.get("motion"), double[].class)
            : new double[]{frame.position.x, frame.position.z, 0};
        if (motion.length != 3 || !Double.isFinite(motion[0]) || !Double.isFinite(motion[1])
            || !Double.isFinite(motion[2]) || motion[2] < 0) throw new IllegalArgumentException("Invalid render motion sample");
        double y = encoded.has("playerY") ? encoded.get("playerY").getAsDouble() : frame.position.y;
        if (!Double.isFinite(y)) throw new IllegalArgumentException("Invalid player height");
        return new Sample(frame, System.nanoTime(), encoded.has("qpc") ? encoded.get("qpc").getAsLong() : 0,
            encoded.has("qpcHz") ? encoded.get("qpcHz").getAsLong() : 0, motion[0], y, motion[1], motion[2]);
    }

    private static ZoneCameraMath.CameraFramePacket stamped(ZoneCameraMath.CameraFramePacket frame, long id) {
        return new ZoneCameraMath.CameraFramePacket(id, frame.position, frame.yaw, frame.pitch, frame.roll,
            frame.fov, frame.nearPlane, frame.farPlane, frame.width, frame.height, frame.partialTick,
            frame.activeOwnerEpoch, frame.resourceEpoch, frame.borderRev, frame.zoneBounds, frame.transform);
    }

    private static JsonObject encode(Sample sample) {
        var camera = sample.frame;
        var data = new JsonObject();
        data.addProperty("id", camera.cameraSampleId);
        data.addProperty("resource", camera.resourceEpoch);
        data.addProperty("border", camera.borderRev);
        data.addProperty("epoch", camera.activeOwnerEpoch);
        data.add("motion", JSON.toJsonTree(new double[]{sample.playerX, sample.playerZ, sample.speed}));
        data.addProperty("playerY", sample.playerY);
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

    private static ZoneCameraMath.CameraFramePacket read(JsonObject data, Config config) {
        if (data.get("id").getAsLong() < 1) throw new IllegalArgumentException("Invalid camera sample");
        double[] position = JSON.fromJson(data.get("position"), double[].class);
        float[] pose = JSON.fromJson(data.get("pose"), float[].class);
        if (position.length != 3 || pose.length != 7) throw new IllegalArgumentException("Invalid camera pose");
        for (float angle : pose) if (!Float.isFinite(angle)) throw new IllegalArgumentException("Nonfinite camera pose");
        var transform = data.has("projection") ? new ZoneViewTransform(JSON.fromJson(data.get("projection"), float[].class),
            JSON.fromJson(data.get("view"), float[].class), JSON.fromJson(data.get("normal"), float[].class)) : null;
        var camera = new ZoneCameraMath.CameraFramePacket(data.get("id").getAsLong(), new ZoneCameraMath.Vec3(position[0], position[1], position[2]),
            pose[0], pose[1], pose[2], pose[3], pose[4], pose[5], config.layout.width, config.layout.height, pose[6],
            data.get("epoch").getAsLong(), data.get("resource").getAsLong(), data.get("border").getAsLong(), config.bounds, transform);
        return camera;
    }


    void connect(LoopbackHub.FrameControl link, BooleanSupplier current) throws IOException {
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            var old = control.getAndSet(link);
            if (old != null) old.close();
            ZoneFramePresenter.wake();
        }
        try {
            link.read(new Outbound()::snapshot, state -> {
                if (!current.getAsBoolean()) link.close();
                else receive(link, state);
            });
        } finally {
            synchronized (this) {
                if (control.compareAndSet(link, null)) {
                    parking.reset();
                    interactionPeer = false;
                    peerPauseEpoch = -1;
                    peerMasterEpoch = -1;
                    environment = null;
                    peerWindow = null;
                    ZoneFramePresenter.wake();
                }
            }
        }
    }

    private void connectRemote(LoopbackHub.Lease lease) {
        while (!closed) {
            try (var link = LoopbackHub.openFrameControl(lease)) {
                connect(link, () -> !closed);
            } catch (IOException | RuntimeException failed) {
                if (!closed) Nexus.bridge().diagnostics.put("zoneFrameControl", failed.toString());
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
        peerMasterEpoch = -1;
        environment = null;
        var link = control.getAndSet(null);
        if (link != null) link.close();
    }

    @Override public synchronized void close() {
        closed = true;
        disconnect();
        if (relay != null) relay.interrupt();
    }
}
