package com.nobodiiiii.nexus;

import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneLayoutPatch;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;
import com.nobodiiiii.nexus.zone.ZoneTelemetry;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Pure cross-world session logic synchronization over the dedicated SESSION_CONTROL duplex link.
 * Carries authoritative ownership, live zone bounds, pause, world environment,
 * logical player pose for observer tracking, landing prewarm hints, and interaction telemetry.
 * Strictly independent of GPU backends, viewports, cameras, shaders, and OS windows.
 */
final class ZoneSessionState implements AutoCloseable {
    private static final int PIPELINE = com.nobodiiiii.nexus.zone.ZoneProtocol.SESSION_PIPELINE;
    private static final long POSE_MAX_AGE = TimeUnit.SECONDS.toNanos(2);
    private static final long POSE_REFRESH = POSE_MAX_AGE / 2;
    private static final long WARM_DURATION = TimeUnit.MILLISECONDS.toNanos(500);
    private static final Gson JSON = new Gson();

    record State(ZoneBounds bounds, long epoch, int owner, long layoutRevision, long regionRevision) {
        State {
            if (bounds == null || epoch < 0 || owner < 0 || owner > 1 || regionRevision < 0
                || layoutRevision < regionRevision || !bounds.isBlockBox() && layoutRevision != regionRevision)
                throw new IllegalArgumentException("Invalid session state");
        }

        boolean specialOwns() { return owner == 1; }

        boolean matches(long region, long epoch, int owner) {
            return this.epoch == epoch && this.owner == owner && regionRevision == region;
        }
    }

    /** Authoritative logical player pose used by the peer server (chunk tracking) and spatial audio. */
    record PlayerPose(long epoch, double x, double y, double z, float yaw, float pitch, double speed, long receivedAt) {
        long age() { return System.nanoTime() - receivedAt; }
    }

    // Capture before starting the reader. A closing session must keep its own observer.
    final ZonePresentationHooks presentation = ZoneLocalSession.presentation();
    private final Thread relay;
    private final AtomicReference<LoopbackHub.FrameControl> control = new AtomicReference<>();
    private volatile State state;
    private volatile boolean interactionPeer, closed;
    private volatile boolean localPaused;
    private volatile boolean autoSwitch = Features.HANDOFF_AUTO;
    private volatile ZoneDebug debug;
    private volatile NexusLog logLevel = NexusLog.DEFAULT;
    private long debugGeneration;
    private volatile long peerPauseEpoch = -1;
    private ZoneBoxEnvironment outgoingEnvironment, incomingEnvironment;
    // The window, not just its epoch number, is invalidated on reconnect. A retained
    // native table must never publish into a new lease for the same layout.
    final class CountWindow {
        final State scope;
        private Map<String,Integer> local;
        private volatile Map<String,Integer> remote;

        CountWindow(State scope) { this.scope = scope; }

        boolean current() {
            return counts == this && scope == state && interactionPeer && !closed;
        }

        Map<String,Integer> peer() {
            var value = remote;
            return current() ? value : null;
        }

        void publish(Map<String,Integer> values) {
            synchronized (ZoneSessionState.this) {
                if (!current() || java.util.Objects.equals(local, values)) return;
                // null withdraws membership, an empty map is a live zero census.
                local = values == null ? null : Map.copyOf(values);
                signal();
            }
        }
    }
    private volatile CountWindow counts;
    CountWindow counts() {
        var window = counts;
        return window != null && window.current() ? window : null;
    }
    private volatile PlayerPose localPose, peerPose;
    private record WarmHint(ChunkKey landing, long until) {}
    private volatile WarmHint localWarm, peerWarm;
    private volatile ZoneTelemetry.Timeline timeline;
    private final ConcurrentMap<String, ZoneTelemetry.Durations> interactionTimes = new ConcurrentHashMap<>();

    ZoneSessionState(LoopbackHub.Lease remote) {
        if (remote == null) {
            relay = null;
        } else {
            bindTimeline(remote.session(), remote.instance());
            relay = new Thread(() -> connectRemote(remote), "Epoch Nexus session control reader");
            relay.setDaemon(true);
            relay.start();
        }
    }

    boolean isRemote() { return relay != null; }

    boolean ownsAuthority(State current) {
        return current != null && current.specialOwns() == (relay != null);
    }

    State current() { return state; }
    boolean interactionPeer() { return interactionPeer; }

    boolean autoSwitch() { return autoSwitch; }

    boolean debugging() { return debug != null; }

    NexusLog logLevel() { return logLevel; }

    synchronized void logLevel(NexusLog minimum) {
        if (relay!=null || closed) throw new IllegalStateException("Log session changed");
        if (logLevel==minimum) return;
        logLevel=minimum;
        NexusLog.minimum(minimum);
        // Start both endpoints from their current totals. A lower threshold
        // must not release a backlog or reuse an old peer summary.
        if (debug!=null) debug=new ZoneDebug(++debugGeneration,minimum);
        signal();
    }

    synchronized void debugging(boolean enabled) {
        if (relay != null || closed) throw new IllegalStateException("Debug session changed");
        if (enabled && !Features.DEBUG_CHAT) throw new IllegalStateException("聊天调试已在 features.json 中禁用");
        if (enabled == debugging()) return;
        debug = enabled ? new ZoneDebug(++debugGeneration,logLevel) : null;
        signal();
    }

    void debugTick(SessionPlatform client) {
        ZoneDebug.Summary summary;
        synchronized (this) {
            if (debug == null || closed) return;
            if (state != null && !ownsAuthority(state)) {
                if (!interactionPeer) return;
                var local = debug.poll(System.nanoTime());
                if (local != null) {
                    debug.forward(local, state.epoch);
                    signal();
                }
                return;
            }
            if (!ZoneLocalSession.ownsNativePlayer()) return;
            summary = debug.take(System.nanoTime(),isRemote());
        }
        if (summary != null) summary.show(client);
    }

    synchronized void autoSwitch(boolean enabled) {
        if (!Features.HANDOFF_AUTO || relay != null || closed || autoSwitch == enabled) return;
        autoSwitch = enabled;
        if (!enabled) localWarm = null;
        signal();
    }

    LoopbackHub.Lease connectedLease() {
        var link = control.get();
        return closed || link == null || !link.open() ? null : link.lease();
    }

    void bindTimeline(String session, String instance) {
        if (instance != null) timeline = ZoneTelemetry.timeline(session, instance);
    }

    ZoneTelemetry.Timeline timeline() { return timeline; }

    static void interaction(ZoneTelemetry.Event event, UUID id, long epoch, String lane, long start) {
        if (!Features.DETAILS) return;
        var session = ZoneLocalSession.state();
        if (session == null || session.timeline == null) return;
        session.timeline.interaction(event, id, epoch, lane);
        if (start == 0) return;
        long elapsed = System.nanoTime() - start;
        var platform = ZoneLocalSession.platform();
        if (platform != null && platform.bridge() != null)
            platform.bridge().diagnostics.put("zoneTiming" + lane,
                session.interactionTimes.computeIfAbsent(lane, ignored -> new ZoneTelemetry.Durations()).add(elapsed));
    }

    void localPaused(boolean paused) {
        if (localPaused == paused) return;
        localPaused = paused;
        signal();
    }

    boolean localPaused() { return localPaused; }

    boolean pausedByPeer() {
        var current = state;
        return interactionPeer && current != null && !ownsAuthority(current) && peerPauseEpoch == current.epoch();
    }

    // The save's baseline is always delivered main -> guest. Once control moves,
    // only the current player owner can send settings back for this epoch.
    synchronized void publishEnvironment(State current, ZoneBoxEnvironment value) {
        if (relay != null || current == null || state != current || !current.bounds.isBlockBox() || !interactionPeer) return;
        sendEnvironment(value);
    }

    synchronized ZoneBoxEnvironment takeEnvironment(State current) {
        if (relay == null || !interactionPeer || current == null || state != current || !current.bounds.isBlockBox()) return null;
        return consumeEnvironment();
    }

    private void sendEnvironment(ZoneBoxEnvironment value) {
        if (!Features.ENVIRONMENT) return;
        outgoingEnvironment = value;
        signal();
    }

    private ZoneBoxEnvironment consumeEnvironment() {
        var latest = incomingEnvironment;
        incomingEnvironment = null;
        return latest;
    }

    synchronized ZoneBoxEnvironment exchangeEnvironment(State current, ZoneBoxEnvironment sample) {
        if (!interactionPeer || current == null || current != state || !current.bounds.isBlockBox()) return null;
        if (ownsAuthority(current)) {
            if (isRemote()) sendEnvironment(sample);
            else publishEnvironment(current, sample);
            return null;
        }
        return isRemote() ? takeEnvironment(current) : consumeEnvironment();
    }

    void publishPose(State current, double x, double y, double z, float yaw, float pitch, double speed) {
        if (!ownsAuthority(current) || current != state) return;
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
            || !Float.isFinite(yaw) || !Float.isFinite(pitch) || !Double.isFinite(speed) || speed < 0) return;
        var prev = localPose;
        if (prev != null && prev.epoch == current.epoch && prev.age() < POSE_REFRESH
            && Math.abs(prev.x - x) < 1e-4 && Math.abs(prev.y - y) < 1e-4 && Math.abs(prev.z - z) < 1e-4
            && Math.abs(prev.yaw - yaw) < 1e-2f && Math.abs(prev.pitch - pitch) < 1e-2f
            && Math.abs(prev.speed - speed) < 1e-4) return;
        localPose = new PlayerPose(current.epoch, x, y, z, yaw, pitch, speed, System.nanoTime());
        signal();
    }

    PlayerPose peerPose(State current) {
        var pose = peerPose;
        return interactionPeer && pose != null && current != null && current == state && !ownsAuthority(current)
            && pose.epoch == current.epoch && pose.age() < POSE_MAX_AGE ? pose : null;
    }

    void prewarmHandoff() { if (Features.HANDOFF_PREWARM) prewarm(null); }

    void prewarmLanding(ZoneMotionSignal.Point point) {
        if (Features.HANDOFF_PREWARM) prewarm(new ChunkKey(ZoneBounds.chunk(point.x), ZoneBounds.chunk(point.z)));
    }

    private void prewarm(ChunkKey landing) {
        synchronized (this) {
            localWarm = new WarmHint(landing, System.nanoTime() + WARM_DURATION);
            signal();
        }
        presentation.onWarmLanding(this, landing);
    }

    ChunkKey warmLanding() {
        if (!Features.HANDOFF_PREWARM) return null;
        long now = System.nanoTime();
        var peer = peerWarm;
        if (peer != null && peer.landing != null && now - peer.until < 0) return peer.landing;
        var local = localWarm;
        return local != null && now - local.until < 0 ? local.landing : null;
    }

    /** Logical chunk focus for server mirror prewarming, independent of any renderer camera. */
    ChunkKey focusChunk() {
        var landing = warmLanding();
        if (landing != null) return landing;
        var current = state;
        var pose = peerPose(current);
        if (pose == null) return null;
        return new ChunkKey(ZoneBounds.chunk(pose.x), ZoneBounds.chunk(pose.z));
    }

    synchronized void configure(ZoneBounds bounds, long epoch, boolean special, long layoutRevision, long regionRevision) {
        int owner = special ? 1 : 0;
        var active = state;
        if (active != null && active.bounds == bounds && active.layoutRevision == layoutRevision
            && active.matches(regionRevision, epoch, owner)) return;
        replace(new State(bounds, epoch, owner, layoutRevision, regionRevision));
        signal();
    }

    synchronized void clear() {
        if (state == null) return;
        replace(null);
        signal();
    }

    private void replace(State next) {
        var previous = state;
        counts = next == null ? null : new CountWindow(next);
        if (next == null || previous == null || !next.matches(previous.regionRevision, previous.epoch, previous.owner))
            outgoingEnvironment = incomingEnvironment = null;
        if (next == null || previous == null || previous.epoch != next.epoch || previous.owner != next.owner) {
            if (debug != null) debug.reset();
            localWarm = peerWarm = null;
            localPose = peerPose = null;
        }
        state = next;
        if (relay != null && (localPaused || ownsAuthority(next))) signal();
        presentation.onStateChanged(this, next);
    }

    void resetPeer() {
        synchronized (this) {
            disconnect();
            clearPeerState();
            localPose = null;
            localWarm = null;
            clear();
        }
        presentation.onPeerReset(this);
    }

    private void clearPeerState() {
        interactionPeer = false;
        counts = state == null ? null : new CountWindow(state);
        peerPauseEpoch = -1;
        if (relay != null) {
            autoSwitch = Features.HANDOFF_AUTO;
            debug = null;
        } else if (debug != null) debug.reset();
        outgoingEnvironment = incomingEnvironment = null;
        peerPose = null;
        peerWarm = null;
    }

    /** Ordered duplex latest-value writer; incremental single-cell edits only flip changed positions. */
    private final class Outbound {
        private boolean first = true;
        private State sentState;
        private ZoneBoxEnvironment sentEnvironment;
        private PlayerPose sentPose;
        private long sentPauseEpoch = -1;
        private boolean sentAutoSwitch = true;
        private long sentDebug;
        private NexusLog sentLevel;
        private WarmHint sentWarm;
        private Map<String,Integer> sentCounts;
        private CountWindow sentWindow;

        JsonObject snapshot() {
            var data = new JsonObject();
            data.addProperty("pipeline", PIPELINE);
            State current;
            ZoneBoxEnvironment world;
            synchronized (ZoneSessionState.this) {
                current = state;
                world = outgoingEnvironment;
                var window = counts;
                if (window != null && current == window.scope && (window != sentWindow || window.local != sentCounts)
                        && (window.local != null || sentWindow == window)) {
                    data.addProperty("countEpoch", current.epoch);
                    data.addProperty("countLayout", current.layoutRevision);
                    data.addProperty("countRegion", current.regionRevision);
                    data.addProperty("countOwner", current.owner);
                    data.add("counts", window.local == null ? JsonNull.INSTANCE : JSON.toJsonTree(window.local));
                    sentWindow = window;
                    sentCounts = window.local;
                }
                long generation = debug == null ? 0 : debug.generation;
                if (relay == null && (first || generation != sentDebug || logLevel!=sentLevel)) {
                    data.addProperty("logLevel",logLevel.name());
                    data.addProperty("debug", generation);
                    sentLevel=logLevel;
                    sentDebug = generation;
                }
                if (debug != null) debug.append(data);
                var hint = localWarm;
                if (ownsAuthority(current) && hint != null && hint != sentWarm && System.nanoTime() - hint.until < 0) {
                    sentWarm = hint;
                    data.addProperty("warmEpoch", current.epoch);
                    if (hint.landing != null)
                        data.add("warmLanding", JSON.toJsonTree(new int[]{hint.landing.x, hint.landing.z}));
                }
            }
            if (world != null && world != sentEnvironment) {
                data.add("environment", world.json());
                data.addProperty("environmentEpoch", current.epoch);
                data.addProperty("environmentRegion", current.regionRevision);
            }
            sentEnvironment = world;
            long pauseEpoch = localPaused && ownsAuthority(current) ? current.epoch() : -1;
            if (first || pauseEpoch != sentPauseEpoch) {
                data.addProperty("pauseEpoch", pauseEpoch);
                sentPauseEpoch = pauseEpoch;
            }
            if (Features.HANDOFF_AUTO && relay == null && (first || sentAutoSwitch != autoSwitch)) {
                data.addProperty("autoSwitch", autoSwitch);
                sentAutoSwitch = autoSwitch;
            }
            if (relay == null && (first || sentState != current)) {
                if (current == null) {
                    data.add("state", JsonNull.INSTANCE);
                } else {
                    data.addProperty("state", true);
                    data.addProperty("regionRevision", current.regionRevision);
                    data.addProperty("layoutRevision", current.layoutRevision);
                    if (current.bounds.isBlockBox()) writeBox(data, sentState, current);
                    else data.add("columns", current.bounds.jsonColumns());
                    data.addProperty("epoch", current.epoch);
                    data.addProperty("owner", current.owner);
                }
                sentState = current;
            }
            var pose = ownsAuthority(current) ? localPose : null;
            if (pose != null && pose != sentPose && current != null && pose.epoch == current.epoch) {
                var encoded = new JsonObject();
                encoded.addProperty("epoch", pose.epoch);
                encoded.add("pos", JSON.toJsonTree(new double[]{pose.x, pose.y, pose.z, pose.speed}));
                encoded.add("rot", JSON.toJsonTree(new float[]{pose.yaw, pose.pitch}));
                data.add("pose", encoded);
                sentPose = pose;
            }
            first = false;
            return data;
        }
    }

    private synchronized void receive(LoopbackHub.FrameControl link, JsonObject data) {
        if (control.get() != link || closed) return;
        if (data.get("pipeline").getAsInt() != PIPELINE)
            throw new IllegalArgumentException("Incompatible zone session control");
        if (data.has("pauseEpoch")) peerPauseEpoch = data.get("pauseEpoch").getAsLong();
        if (Features.HANDOFF_AUTO && relay != null && data.has("autoSwitch")) {
            autoSwitch = data.get("autoSwitch").getAsBoolean();
            if (!autoSwitch) localWarm = null;
        }
        interactionPeer = true;
        if (relay != null && data.has("state")) readState(data);
        var current = state;
        if (counts != null && current != null && data.has("counts") && current.layoutRevision == data.get("countLayout").getAsLong()
                && current.matches(data.get("countRegion").getAsLong(), data.get("countEpoch").getAsLong(),
                    data.get("countOwner").getAsInt())) {
            if (data.get("counts").isJsonNull()) counts.remote = null;
            else {
                var values = new HashMap<String,Integer>();
                for (var entry : data.getAsJsonObject("counts").entrySet()) {
                    int value = entry.getValue().getAsInt();
                    if (value < 0) throw new IllegalArgumentException("Negative category count");
                    values.put(entry.getKey(), value);
                }
                counts.remote = Map.copyOf(values);
            }
        }
        if (relay != null && data.has("logLevel")) {
            logLevel=NexusLog.valueOf(data.get("logLevel").getAsString());
            NexusLog.minimum(logLevel);
            long generation = Features.DEBUG_CHAT ? data.get("debug").getAsLong() : 0;
            debug = generation > 0 ? new ZoneDebug(generation,logLevel) : null;
        }
        if (debug != null && ownsAuthority(current) && data.has("refusal"))
            debug.receive(data.getAsJsonObject("refusal"), current.epoch,!isRemote());
        if (Features.ENVIRONMENT && current != null && current.bounds.isBlockBox() && data.has("environment")
                && (isRemote() || current.specialOwns())
                && current.epoch == data.get("environmentEpoch").getAsLong()
                && current.regionRevision == data.get("environmentRegion").getAsLong())
            incomingEnvironment = ZoneBoxEnvironment.read(data.getAsJsonObject("environment"));
        if (Features.HANDOFF_PREWARM && current != null && !ownsAuthority(current) && data.has("warmEpoch")
            && data.get("warmEpoch").getAsLong() == current.epoch) {
            var landing = data.getAsJsonArray("warmLanding");
            var target = landing == null ? null : new ChunkKey(landing.get(0).getAsInt(), landing.get(1).getAsInt());
            peerWarm = new WarmHint(target, System.nanoTime() + WARM_DURATION);
            presentation.onWarmLanding(this, target);
        }
        if (current != null && !ownsAuthority(current) && data.has("pose")) {
            var encoded = data.getAsJsonObject("pose");
            long epoch = encoded.get("epoch").getAsLong();
            if (epoch == current.epoch) {
                double[] pos = JSON.fromJson(encoded.get("pos"), double[].class);
                float[] rot = JSON.fromJson(encoded.get("rot"), float[].class);
                if (pos.length == 4 && rot.length == 2
                    && Double.isFinite(pos[0]) && Double.isFinite(pos[1]) && Double.isFinite(pos[2])
                    && Double.isFinite(pos[3]) && pos[3] >= 0 && Float.isFinite(rot[0]) && Float.isFinite(rot[1])) {
                    peerPose = new PlayerPose(epoch, pos[0], pos[1], pos[2], rot[0], rot[1], pos[3], System.nanoTime());
                }
            }
        }
    }

    static void writeBox(JsonObject data, State previous, State current) {
        boolean compatible = previous != null && previous.bounds.isBlockBox() && previous.regionRevision == current.regionRevision
            && previous.epoch == current.epoch && previous.owner == current.owner;
        ZoneLayoutPatch.write(data, compatible ? previous.bounds : null, compatible ? previous.layoutRevision : 0,
            current.bounds, current.layoutRevision);
    }

    static ZoneBounds readBounds(JsonObject data, State previous, long region, long revision) {
        boolean compatible = previous != null && previous.regionRevision == region;
        return ZoneLayoutPatch.read(data, compatible ? previous.bounds : null,
            compatible ? previous.layoutRevision : 0, revision, "session");
    }

    private void readState(JsonObject data) {
        if (data.get("state").isJsonNull()) {
            if (state != null) replace(null);
            return;
        }
        long region = data.get("regionRevision").getAsLong();
        long revision = data.get("layoutRevision").getAsLong();
        long epoch = data.get("epoch").getAsLong();
        int owner = data.get("owner").getAsInt();
        var previous = state;
        if (previous != null && previous.layoutRevision == revision && previous.matches(region, epoch, owner)) return;
        if (owner < 0 || owner > 1 || region < 0 || revision < region
            || previous != null && (epoch < previous.epoch
                || previous.regionRevision == region && revision < previous.layoutRevision))
            throw new IllegalArgumentException("Invalid session state generation");
        var bounds = readBounds(data, previous, region, revision);
        replace(new State(bounds, epoch, owner, revision, region));
    }

    void connect(LoopbackHub.FrameControl link, BooleanSupplier current) throws IOException {
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            var old = control.getAndSet(link);
            if (old != null) old.close();
            clearPeerState();
            presentation.wake();
        }
        try {
            link.read(new Outbound()::snapshot, payload -> {
                if (!current.getAsBoolean()) link.close();
                else receive(link, payload);
            });
        } finally {
            synchronized (this) {
                if (control.compareAndSet(link, null)) {
                    clearPeerState();
                    presentation.wake();
                }
            }
        }
    }

    private void connectRemote(LoopbackHub.Lease lease) {
        while (!closed) {
            try (var link = LoopbackHub.openSessionControl(lease)) {
                connect(link, () -> !closed);
            } catch (IOException | RuntimeException failed) {
                if (!closed) {
                    var platform = ZoneLocalSession.platform();
                    if (platform != null && platform.bridge() != null)
                        platform.bridge().diagnostics.put("zoneSessionControl", failed.toString());
                }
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
        counts = null;
        outgoingEnvironment = incomingEnvironment = null;
        peerPose = null;
        var link = control.getAndSet(null);
        if (link != null) link.close();
    }

    @Override public synchronized void close() {
        closed = true;
        debug = null;
        NexusLog.minimum(NexusLog.DEFAULT);
        disconnect();
        if (relay != null) relay.interrupt();
    }
}
