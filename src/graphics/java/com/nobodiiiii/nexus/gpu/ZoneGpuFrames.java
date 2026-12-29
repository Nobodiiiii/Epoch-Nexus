package com.nobodiiiii.nexus.gpu;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.protocol.FrameLayout;
import com.nobodiiiii.nexus.protocol.FrameNotice;
import com.nobodiiiii.nexus.protocol.FrameStamp;
import com.nobodiiiii.nexus.protocol.TransportHello;
import com.nobodiiiii.nexus.protocol.WireCodec;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;
// Explicit owners keep the same descriptors on LWJGL 2 and 3. Their GL class hierarchies differ.
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0;
import static org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING;
import static org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_COMPLETE;
import static org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_SRGB;
import static org.lwjgl.opengl.GL30.GL_R32F;
import static org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING;
import static org.lwjgl.opengl.GL30.glBindFramebuffer;
import static org.lwjgl.opengl.GL30.glBlitFramebuffer;
import static org.lwjgl.opengl.GL30.glCheckFramebufferStatus;
import static org.lwjgl.opengl.GL30.glDeleteFramebuffers;
import static org.lwjgl.opengl.GL30.glFramebufferTexture2D;
import static org.lwjgl.opengl.GL30.glGenFramebuffers;

/** Transfers shared textures on a GL worker. The game's GL context owns only local textures. */
public final class ZoneGpuFrames implements AutoCloseable {
    // Each offer belongs to a pair of endpoint revisions. A quick resize back to the
    // original resolution must not reuse one-shot handles from the previous pair.
    private static final AtomicLong REVISIONS = new AtomicLong();

    public enum Lane {
        DEPTH(NativeGpuBridge.DEPTH, FrameLayout.Format.R32F),
        /** Opaque color, linear depth, packed fallback layers, optional sparse transparency. */
        SCENE(NativeGpuBridge.SCENE, FrameLayout.Format.RGBA8, FrameLayout.Format.R32F,
            FrameLayout.Format.RGBA8, FrameLayout.Format.RGBA8),
        FINAL(NativeGpuBridge.FINAL, FrameLayout.Format.RGBA8);

        final int nativeLane;
        final FrameLayout.Format[] formats;
        Lane(int nativeLane, FrameLayout.Format... formats) {
            this.nativeLane = nativeLane;
            this.formats = formats;
        }

        public FrameLayout.Format[] formats() { return formats.clone(); }
        public int payloadBytes(Area area) { return area.bytes(formats.length); }
        int copyPlanes(FrameLayout.ColorSpace color) {
            return this == SCENE && color != FrameLayout.ColorSpace.LINEAR_FRAGMENTS ? 3 : formats.length;
        }

        int[] nativeFormats() {
            int[] values = new int[formats.length];
            for (int i = 0; i < values.length; i++) values[i] = formats[i] == FrameLayout.Format.R32F ? R32F : RGBA8;
            return values;
        }

        boolean nativeUi() { return this == FINAL; }

        boolean fitsArea(Stamp stamp, Area area) {
            return area.right() <= stamp.width() && area.bottom() <= stamp.height()
                && (!nativeUi() || stamp.viewport().equals(area));
        }
    }

    private static final Lane[] LANES = Lane.values();
    private static final int DIRECTIONS = LANES.length * 2;
    private static final LaneOffer EMPTY = new LaneOffer(null, 0, new FrameNotice[SLOTS]);

    private static int channel(Lane lane, int producer) { return lane.ordinal() * 2 + producer; }
    private static final long STALL = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long MAINTENANCE = TimeUnit.MILLISECONDS.toNanos(16);
    private static final long STARTUP = TimeUnit.SECONDS.toNanos(5);
    private record Target(int width, int height, long resource, long uiEpoch, long epoch, long border,
                          int frameLanes, boolean prepare, int screen, boolean active) {
        boolean fits(Stamp stamp, Lane lane, boolean writer) {
            return (frameLanes & (1 << lane.ordinal())) != 0 && stamp.width() == width && stamp.height() == height
                && (lane == Lane.DEPTH || active != writer)
                && stamp.resourceEpoch() == (lane.nativeUi() ? uiEpoch : resource)
                && stamp.playerEpoch() == epoch && stamp.borderRevision() == border
                && (lane != Lane.FINAL || screen != 0 && ZoneScreenWire.matches(stamp.cameraSampleId(), screen));
        }
    }
    private record Endpoint(Identity identity, long adapter, int capabilities, int rejected, int width, int height,
                            long revision, long partner, LaneOffer[] lanes) {}
    private record Pixels(Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] textures) {}
    private record Outgoing(View view, Pixels pixels) {}
    private record Selection(Slot slot, Pixels pixels) {}
    private record Reservation(Slot slot, int previous) {
        void release() { slot.state.set(previous); }
    }

    private static final int FREE = 0, CHANGING = 1, QUEUED = 2, READY = 3, DRAWING = 4;

    /** Render thread only. Exchange ownership of complete, same-sized
     * textures with a reserved writer slot. For a scene the packed sheet stays put. */
    public interface TextureSource {
        void exchange(int[] planes, boolean fragments);
    }

    private static final class Slot {
        final AtomicInteger state = new AtomicInteger();
        int[] textures;
        int[] renderTargets;
        boolean exchanging;
        volatile Pixels pixels;
        FrameWorker.Fence fence;
        boolean sampled;
        long received;

        // Only the slot owner may consume the previous context's flushed sync.
        void waitGpu() {
            if (fence == null) return;
            fence.waitGpu();
            fence.delete();
            fence = null;
        }
    }

    /** A borrowed local texture stays valid until this render context's last sample completes. */
    public final class Image implements AutoCloseable {
        private Slot slot;
        private final boolean ready;
        private Image(Slot slot, boolean ready) { this.slot = slot; this.ready = ready; }
        public int texture(int plane) {
            // A zero-time completion check or a prior read by this render
            // context already established the dependency.
            if (slot.fence != null) {
                if (!ready && !slot.sampled) slot.fence.waitGpu();
                slot.fence.delete();
                slot.fence = null;
            }
            return slot.pixels.textures[plane];
        }
        public Stamp stamp() { return slot.pixels.stamp; }
        public Area area() { return slot.pixels.area; }
        public FrameLayout.ColorSpace colorSpace() { return slot.pixels.color; }
        @Override public void close() {
            if (slot == null) return;
            // Metadata-only rejection leaves the worker's original fence intact.
            if (slot.fence == null) {
                slot.fence = fenced();
                slot.sampled = true;
            }
            slot.state.set(READY);
            slot = null;
        }
    }

    private final int side;
    private final OffscreenContext context;
    private final Runnable wake, announce;
    private StreamSet renderSet;
    private static final int MAX_CAPTURES = 3;
    private final ArrayDeque<FrameWorker.Fence> captures = new ArrayDeque<>(MAX_CAPTURES);
    private FrameWorker.Fence watching;
    private final AtomicBoolean retryQueued = new AtomicBoolean();
    private boolean collectingScene, marked;
    private volatile boolean retryCapture;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Epoch Nexus shared GPU frames");
        thread.setDaemon(true);
        return thread;
    });
    private final CompletableFuture<Void> closed = new CompletableFuture<>();
    private volatile Target target = new Target(1, 1, 0, 0, 0, 0, 0, false, 0, false);
    private volatile Endpoint peer, outbound;
    private volatile JsonObject message;
    private volatile StreamSet streams;
    // A borrowed image is a local copy. The compositor may still sample it after the
    // native transport closes. Keep only those textures until its render fence completes.
    private final ArrayList<Slot> retiredImages = new ArrayList<>();
    private volatile int borrowed;
    private final AtomicLong queuedAt = new AtomicLong();
    private volatile BiConsumer<Long, FrameNotice> fastSceneSender;
    private volatile long sceneBudget = 1_200_000L;
    private volatile boolean changed;
    private volatile boolean pendingWork;
    private volatile boolean closing, stopped, timedOut;
    private long retryAt, lastRestart, lastMaintenance;
    private int restarts;
    private volatile String failureDetail;
    private Identity identity;
    private Caps caps;
    private int rejected;
    private long generation, revision;
    private int requestedWidth, requestedHeight;

    public ZoneGpuFrames(int side, OffscreenContext context, Runnable wake, Runnable announce) {
        if (side != 0 && side != 1) throw new IllegalArgumentException("Invalid GPU endpoint side");
        this.side = side;
        this.context = context;
        this.wake = wake;
        this.announce = announce;
        // Notices, configuration and submissions wake the worker directly.
        // Keep a low-rate watchdog even if a driver call stops returning.
        executor.scheduleWithFixedDelay(this::schedule, 16, 16, TimeUnit.MILLISECONDS);
    }

    public void configure(int width, int height, long resource, long uiEpoch, long epoch, long border,
                          int frameLanes, boolean prepare, int screen, boolean active) {
        var wish = new Target(width, height, resource, uiEpoch, epoch, border, frameLanes, prepare, screen, active);
        if (!wish.equals(target)) {
            target = wish;
            signal();
        }
    }

    public static int negotiate(int local, int remote, long localAdapter, long remoteAdapter, int rejected) {
        if (localAdapter == 0 || localAdapter != remoteAdapter) return 0;
        int common = local & remote & ~rejected;
        return (common & EXT) != 0 ? EXT : (common & WGL) != 0 ? WGL : 0;
    }

    public static boolean supportsSize(int width, int height) {
        return width > 0 && height > 0 && width <= FrameLayout.MAX_DIMENSION && height <= FrameLayout.MAX_DIMENSION
            && sceneBytes(width, height) <= FrameLayout.MAX_FRAME_BYTES;
    }

    private static int sceneBytes(int width, int height) {
        return FrameLayout.pixelBytes(width, height, Lane.SCENE.formats.length);
    }

    public int backend(int width, int height) {
        var set = streams;
        var remote = peer;
        if (closing || stopped || timedOut || set == null || remote == null || set.retiring || !set.ready || !set.matches(width, height, remote)
                || remote.partner != set.localRevision) return 0;
        return set.backend;
    }

    public String diagnostics() {
        var local = outbound;
        var remote = peer;
        var set = streams;
        return "local=" + endpointState(local) + ", peer=" + endpointState(remote)
            + ", lanes=" + (set == null ? "idle" : set.retiring ? "retiring" : set.ready ? "ready" : "opening")
            + (set == null ? "" : ", sharedBytes=" + set.sharedBytes
                + ", localWglBytes=" + (set.backend == WGL ? set.sharedBytes : 0))
            + ", borrowedOld=" + borrowed
            + (timedOut ? ", retiring after timeout" : "")
            + (stopped ? ", stopped" : "")
            + (failureDetail == null ? "" : ", " + failureDetail);
    }

    private static String endpointState(Endpoint endpoint) {
        return endpoint == null ? "pending" : endpoint.width + "x" + endpoint.height
            + " caps=" + endpoint.capabilities + " rejected=" + endpoint.rejected
            + " epoch=" + endpoint.revision + "/" + endpoint.partner
            + " luid=" + Long.toUnsignedString(endpoint.adapter, 16);
    }

    public String unavailable(int width, int height) {
        if (!supportsSize(width, height)) return "viewport_unsupported " + width + "x" + height;
        if (stopped) return "worker_failed " + failureDetail;
        if (timedOut) return "worker_timeout " + failureDetail;
        var local = outbound;
        var remote = peer;
        if (local == null) return "waiting_for_local_gpu_probe";
        if (local.capabilities == 0) return "local_ext_wgl_unavailable";
        if (remote == null) return "waiting_for_peer_gpu_probe";
        if (remote.capabilities == 0) return "peer_ext_wgl_unavailable";
        if (local.adapter == 0 || local.adapter != remote.adapter) return "different_gpu_luid";
        if (negotiate(local.capabilities, remote.capabilities, local.adapter, remote.adapter, local.rejected | remote.rejected) == 0)
            return "no_common_ext_wgl " + diagnostics();
        return "waiting_for_gpu_lanes";
    }

    /** Bound worker-only fence waiting for the WGL copy path. */
    public void sceneWaitBudget(long nanos) {
        long requested = Math.max(0, Math.min(1_200_000L, nanos));
        if (requested != sceneBudget) sceneBudget = requested;
    }

    /** Optional low-latency SHM notifier for submitted SCENE signals. */
    public void fastSceneSender(BiConsumer<Long, FrameNotice> sender) {
        fastSceneSender = sender;
    }

    /** Inject a SCENE notice delivered via SHM ahead of TCP frame control. */
    public void acceptFastScene(long generation, FrameNotice notice) {
        var set = streams;
        if (set == null || set.retiring || closing || stopped || timedOut || notice == null) return;
        if (notice.slot < 0 || notice.slot >= SLOTS || notice.frameSeq != notice.cycle
            || notice.layout.width != set.width || notice.layout.height != set.height
            || notice.layout.planeCount() != Lane.SCENE.formats.length
            || !Lane.SCENE.fitsArea(new Stamp(notice), new Area(notice.layout))) return;
        for (int p = 0; p < Lane.SCENE.formats.length; p++)
            if (notice.layout.format(p) != Lane.SCENE.formats[p]) return;
        var link = set.links[channel(Lane.SCENE, 1 - side)];
        if (link.writer) return;
        link.injectFast(generation, notice);
        signal();
    }

    /** Authentication and session identity are established by the relay before this method is called. */
    public void accept(JsonObject packet) {
        peer = read(packet);
        signal();
    }

    public JsonObject message() { return message; }

    private static JsonObject encode(Endpoint snapshot) {
        var packet = new JsonObject();
        packet.addProperty("pid", snapshot.identity.pid());
        packet.addProperty("created", snapshot.identity.created());
        packet.addProperty("adapter", snapshot.adapter);
        packet.addProperty("hello", encode(WireCodec.encode(
            new TransportHello(WireCodec.VERSION, TransportHello.FRAME_VERSION, snapshot.capabilities, FrameLayout.MAX_FRAME_BYTES))));
        packet.addProperty("rejected", snapshot.rejected);
        packet.addProperty("width", snapshot.width);
        packet.addProperty("height", snapshot.height);
        packet.addProperty("revision", snapshot.revision);
        packet.addProperty("partner", snapshot.partner);
        var lanes = new JsonArray();
        for (var lane : snapshot.lanes) {
            var value = new JsonObject();
            if (lane.offer != null) value.addProperty("offer", encode(lane.offer.encode()));
            if (lane.accepted > 0) value.addProperty("ack", lane.accepted);
            var notices = new JsonArray();
            for (var notice : lane.ready) if (notice != null) notices.add(encode(WireCodec.encode(notice)));
            value.add("ready", notices);
            lanes.add(value);
        }
        packet.add("lanes", lanes);
        return packet;
    }

    private static String encode(byte[] value) { return Base64.getEncoder().encodeToString(value); }

    private static byte[] decode(JsonElement value, int maxCharacters) {
        String encoded = value.getAsString();
        if (encoded.length() > maxCharacters) throw new IllegalArgumentException("GPU relay value exceeds its budget");
        return Base64.getDecoder().decode(encoded);
    }

    private static Endpoint read(JsonObject value) {
        int width = value.get("width").getAsInt(), height = value.get("height").getAsInt();
        var hello = WireCodec.decodeTransportHello(decode(value.get("hello"), 48));
        if (hello.controlVersion != WireCodec.VERSION || hello.frameVersion != TransportHello.FRAME_VERSION
            || !supportsSize(width, height) || sceneBytes(width, height) > hello.frameBudget)
            throw new IllegalArgumentException("Incompatible GPU frame offer");
        var lanes = value.getAsJsonArray("lanes");
        if (lanes.size() != DIRECTIONS) throw new IllegalArgumentException("Invalid GPU relay layout");
        LaneOffer[] offers = new LaneOffer[DIRECTIONS];
        for (int i = 0; i < DIRECTIONS; i++) {
            Lane lane = LANES[i / 2];
            var entry = lanes.get(i).getAsJsonObject();
            Offer offer = entry.has("offer") ? Offer.decode(decode(entry.get("offer"), 320)) : null;
            var notices = entry.getAsJsonArray("ready");
            if (notices.size() > SLOTS) throw new IllegalArgumentException("Too many GPU notices in one lane");
            var ready = new FrameNotice[SLOTS];
            for (JsonElement notice : notices) {
                var frame = WireCodec.decodeFrameNotice(decode(notice, 160), FrameLayout.MAX_FRAME_BYTES);
                if (offer == null || frame.slot < 0 || frame.slot >= SLOTS || ready[frame.slot] != null
                    || frame.layout.width != width || frame.layout.height != height || frame.frameSeq != frame.cycle
                    || frame.layout.planeCount() != lane.formats.length) throw new IllegalArgumentException("Invalid GPU slot notice");
                if (!lane.fitsArea(new Stamp(frame), new Area(frame.layout))) throw new IllegalArgumentException("Invalid GPU frame crop");
                for (int p = 0; p < lane.formats.length; p++) if (frame.layout.format(p) != lane.formats[p])
                    throw new IllegalArgumentException("Unexpected GPU plane format");
                ready[frame.slot] = frame;
            }
            offers[i] = new LaneOffer(offer, entry.has("ack") ? entry.get("ack").getAsLong() : 0, ready);
        }
        long revision = value.get("revision").getAsLong(), partner = value.get("partner").getAsLong();
        if (revision <= 0 || partner < 0) throw new IllegalArgumentException("Invalid GPU endpoint generation");
        return new Endpoint(new Identity(value.get("pid").getAsInt(), value.get("created").getAsLong()),
            value.get("adapter").getAsLong(), hello.backendMask, value.get("rejected").getAsInt(), width, height,
            revision, partner, offers);
    }

    private void signal() {
        changed = true;
        schedule();
    }

    private void schedule() {
        if (closed.isDone()) return;
        long now = System.nanoTime(), waiting = queuedAt.get();
        if (waiting != 0) {
            var set = streams;
            if (now - waiting > (set != null && set.ready ? STALL : STARTUP) && queuedAt.get() == waiting) {
                failureDetail = "offscreen GL worker deadline";
                timedOut = true;
            }
            return;
        }
        if (!queuedAt.compareAndSet(0, now)) return;
        if (closed.isDone()) { queuedAt.set(0); return; }
        context.submit(() -> {
            changed = false;
            try { work(); }
            catch (RuntimeException | LinkageError failed) { failureDetail = failed.toString(); stopped = true; }
            finally {
                queuedAt.set(0);
                // A peer notice or local submission may have raced the previous snapshot.
                if (changed && !closed.isDone()) schedule();
            }
            return null;
        });
    }

    // Only this same worker can reopen the lanes, after it has resumed and released the
    // native handles. A fresh endpoint revision prevents re-importing one-shot offers.
    private void recoverTimeout() {
        if (!timedOut || stopped || closing || streams != null) return;
        long now = System.nanoTime();
        if (now - lastRestart > TimeUnit.SECONDS.toNanos(30)) restarts = 0;
        if (restarts >= 2) { stopped = true; return; }
        if (retryAt == 0) retryAt = now + (STALL << restarts);
        if (now - retryAt < 0) return;
        retryAt = 0;
        lastRestart = now;
        restarts++;
        revision = REVISIONS.incrementAndGet();
        failureDetail = null;
        timedOut = false;
    }

    private void work() {
        boolean pending = false;
        for (int i = retiredImages.size()-1; i >= 0; i--) {
            var slot = retiredImages.get(i);
            if (slot.state.get() == DRAWING || !complete(slot.fence)) continue;
            dispose(slot);
            retiredImages.remove(i);
        }
        borrowed = retiredImages.size();
        if (caps == null && !closing) {
            identity = NativeGpuBridge.identity();
            caps = NativeGpuBridge.probe().data();
        }
        var wish = target;
        var remote = peer;
        if (requestedWidth != wish.width || requestedHeight != wish.height) {
            requestedWidth = wish.width;
            requestedHeight = wish.height;
            revision = REVISIONS.incrementAndGet();
        }
        recoverTimeout();
        boolean size = supportsSize(wish.width, wish.height);
        int selected = closing || stopped || timedOut || !size || remote == null || remote.width != wish.width || remote.height != wish.height
            ? 0 : negotiate(caps.backends(), remote.capabilities, caps.luid(), remote.adapter, remote.rejected | rejected);
        var set = streams;
        if (set != null && (selected != set.backend || !set.matches(wish.width, wish.height, remote) || set.retiring)) {
            if (!set.retiring) set.retire();
            if (set.drained()) streams = null;
            set = null;
        }
        if (closing && streams == null && retiredImages.isEmpty()) {
            executor.shutdown();
            closed.complete(null);
            return;
        }
        if (selected != 0 && streams == null && wish.prepare) streams = set = new StreamSet(selected, wish, remote);
        var previous = outbound;
        long now = System.nanoTime();
        boolean maintenance = now - lastMaintenance >= MAINTENANCE;
        if (maintenance) lastMaintenance = now;
        LaneOffer[] reply = null;
        boolean available = true;
        long bytes = 0;
        for (int i = 0; i < DIRECTIONS; i++) {
            LaneOffer state = EMPTY;
            if (set != null) {
                var link = set.links[i];
                state = link.step(remote, wish, i, maintenance);
                // Both scene directions stay hot across handoffs. A new UI or
                // early-depth offer can open while the scene keeps flowing.
                if (link.lane == Lane.SCENE) available &= link.established;
                if (link.transport.descriptor() != null)
                    bytes += (long) set.width * set.height * link.lane.formats.length * 4 * SLOTS;
                pending |= link.established && (link.localPending() || set.backend == WGL && link.transport.pendingGpu());
            }
            if (previous == null || previous.lanes[i] != state) {
                if (reply == null) reply = previous == null ? new LaneOffer[DIRECTIONS] : previous.lanes.clone();
                reply[i] = state;
            }
        }
        if (set != null) {
            if (set.sharedBytes != bytes) set.sharedBytes = bytes;
            boolean opened = available && !set.ready;
            set.ready = available && !timedOut && (rejected & set.backend) == 0;
            if (opened && set.ready) wake.run();
        }
        long partner = set == null ? 0 : set.peerRevision;
        int refused = stopped || timedOut ? EXT | WGL : rejected;
        boolean advertise = size && identity != null;
        if (advertise ? previous == null || reply != null || previous.revision != revision || previous.partner != partner
                || previous.rejected != refused : previous != null) {
            var next = advertise ? new Endpoint(identity, caps.luid(), caps.backends(), refused, wish.width, wish.height,
                revision, partner, reply == null ? previous.lanes : reply) : null;
            outbound = next;
            message = next == null ? null : encode(next);
            announce.run();
        }
        // Wait on the actual capture fence only on the GL worker, after
        // processing transfers. Never hold the render thread's queue lock here.
        if (!closing && retryCapture && captureReady()) wake.run();
        pendingWork = pending || closing || streams != null && streams.retiring;
        if ((pendingWork || retryCapture) && retryQueued.compareAndSet(false, true)) {
            executor.schedule(() -> {
                retryQueued.set(false);
                if (pendingWork || retryCapture) schedule();
            }, 500, TimeUnit.MICROSECONDS);
        }
    }

    private record LaneOffer(Offer offer, long accepted, FrameNotice[] ready) {}

    private final class StreamSet {
        final int backend, width, height;
        final boolean copyImage;
        final Identity other;
        final long localRevision, peerRevision;
        final Link[] links = new Link[DIRECTIONS];
        volatile boolean ready, retiring;
        volatile long sharedBytes;

        StreamSet(int backend, Target wish, Endpoint remote) {
            this.backend = backend;
            int major = glGetInteger(org.lwjgl.opengl.GL30.GL_MAJOR_VERSION);
            copyImage = backend == EXT && (major > 4 || major == 4 && glGetInteger(org.lwjgl.opengl.GL30.GL_MINOR_VERSION) >= 3);
            width = wish.width;
            height = wish.height;
            this.other = remote.identity;
            localRevision = revision;
            peerRevision = remote.revision;
            for (Lane lane : LANES) {
                links[channel(lane, side)] = new Link(lane, this, true);
                links[channel(lane, 1 - side)] = new Link(lane, this, false);
            }
        }

        boolean matches(int w, int h, Endpoint peer) {
            return width == w && height == h && peer != null && peerRevision == peer.revision && other.equals(peer.identity);
        }

        void retire() {
            retiring = true;
            for (var link : links) link.transport.closeAsync();
        }

        boolean drained() {
            boolean done = true;
            for (var link : links) done &= link.drained();
            return done;
        }
    }

    private final class Link {
        final Lane lane;
        final StreamSet set;
        final boolean writer;
        final GpuFrameTransport transport = new GpuFrameTransport(context, false);
        final Slot[] slots = {new Slot(), new Slot(), new Slot()};
        final Outgoing[] sent = new Outgoing[SLOTS];
        final long[] seen = new long[SLOTS];
        LaneOffer snapshot = EMPTY;
        final int[] fbo = new int[2];
        Offer offer;
        volatile long accepted;
        long cycle;
        volatile long fastGeneration;
        volatile FrameNotice fastNotice;
        boolean established;
        Outgoing ending;
        View reading;
        FrameNotice pending;
        boolean wglReadStarted;
        long pendingSince, receivedThrough;
        boolean disposed;

        Link(Lane lane, StreamSet set, boolean writer) {
            this.lane = lane;
            this.set = set;
            this.writer = writer;
        }

        Descriptor descriptor(long generation) {
            return new Descriptor(set.backend, lane.nativeLane, set.width, set.height, lane.nativeFormats(), caps.luid(), generation);
        }

        LaneOffer step(Endpoint remote, Target current, int channel, boolean maintenance) {
            var incoming = remote.partner == set.localRevision ? remote.lanes[channel] : EMPTY;
            // A one-shot offer must be imported even when demand changed in flight.
            // Retain opened lanes until this endpoint generation drains.
            if (transport.descriptor() == null && (writer
                    ? lane != Lane.SCENE && (current.frameLanes & (1 << lane.ordinal())) == 0
                    : incoming.offer == null)) return EMPTY;
            if (established && !maintenance && transport.failure() == OK && !localPending() && !transport.pendingGpu()
                    && (writer ? incoming.accepted == offer.generation : incoming.offer != null
                        && incoming.offer.generation == accepted && !unread(incoming))) return snapshot;
            transport.advance();
            int status = transport.failure();
            if (status == OK) status = writer ? export(incoming, remote.identity) : importOffer(incoming, remote.identity);
            if (status < 0) {
                failureDetail = lane + " backend=" + set.backend + " status=" + status
                    + " hresult=" + transport.failureHresult();
                if (transport.timedOut()) timedOut = true;
                else rejected |= set.backend;
                set.ready = false;
                established = false;
            }
            FrameNotice[] ready = snapshot.ready;
            if (established) {
                if (writer) sendFrame(current);
                else receiveFrame(incoming, current);
                if (set.backend == WGL && lane == Lane.SCENE && sceneBudget > 0) advanceScene(incoming, current, sceneBudget);
            }
            if (writer) for (int i = 0; i < SLOTS; i++) {
                var gpu = established ? transport.ready(i) : null;
                var transfer = sent[i];
                var prior = ready[i];
                boolean publish = transfer != null && gpu != null && gpu.cycle() == transfer.view.cycle();
                if (publish ? prior != null && prior.cycle == gpu.cycle() : prior == null) continue;
                if (ready == snapshot.ready) ready = ready.clone();
                ready[i] = publish ? notice(gpu, transfer.pixels) : null;
                if (publish && lane == Lane.SCENE) {
                    var sender = fastSceneSender;
                    if (sender != null) sender.accept(offer.generation, ready[i]);
                }
            }
            if (snapshot.offer != offer || snapshot.accepted != accepted || snapshot.ready != ready)
                snapshot = new LaneOffer(offer, accepted, ready);
            return snapshot;
        }

        private boolean unread(LaneOffer incoming) {
            for (var frame : incoming.ready) if (frame != null && frame.cycle > seen[frame.slot]) return true;
            var fast = fastNotice;
            return fast != null && fastGeneration == accepted && fast.cycle > seen[fast.slot];
        }

        int export(LaneOffer incoming, Identity other) {
            if (transport.descriptor() == null) {
                generation = Math.max(generation + 1, NativeGpuBridge.clock().qpc());
                int status = transport.openProducer(descriptor(generation));
                if (status != OK) return status;
            }
            if (offer == null) {
                var result = transport.exportTo(other);
                if (result.status() != OK) return result.status();
                offer = result.data();
            }
            established = incoming.accepted == offer.generation;
            return OK;
        }

        int importOffer(LaneOffer incoming, Identity other) {
            if (incoming.offer == null || incoming.offer.backend != set.backend) return PENDING;
            long proposed = incoming.offer.generation;
            if (accepted != 0) return proposed == accepted ? OK : STALE;
            int status = transport.openConsumer(descriptor(proposed), incoming.offer, other);
            // ABI transfer offers are one-use, including a failed import.
            if (status != OK) return status > 0 ? DRIVER_ERROR : status;
            accepted = proposed;
            established = true;
            return OK;
        }

        private boolean localPending() {
            if (ending != null || reading != null || pending != null) return true;
            for (Slot slot : slots) if (slot.state.get() == QUEUED) return true;
            return false;
        }

        /** Matching is latency sensitive. A timer tick can outlast the entire frame.
         * Give the actual GL fences a short worker-only deadline. Never wait for a
         * peer here, nor change the device/stream recovery policy when it expires. */
        private void advanceScene(LaneOffer incoming, Target current, long nanos) {
            if (!localPending() && !transport.pendingGpu()) return;
            long deadline = System.nanoTime() + nanos;
            for (int pass = 0; pass < 12; pass++) {
                boolean local = localPending(), shared = transport.pendingGpu();
                long budget = deadline - System.nanoTime();
                if ((!local && !shared) || budget <= 0 || closing || timedOut || set.retiring || transport.failure() != OK)
                    return;
                if (shared) {
                    // This fence follows the native bridge's queued GL copy and signal.
                    var fence = fenced();
                    try { if (!fence.await(budget)) return; }
                    finally { fence.delete(); }
                }
                transport.advance();
                if (local) {
                    if (writer) sendFrame(current);
                    else receiveFrame(incoming, current);
                }
            }
        }

        private boolean endWrite(Target current) {
            boolean publish = current.fits(ending.pixels.stamp, lane, true);
            int status = transport.endWrite(ending.view, publish);
            if (status == OK && publish) sent[ending.view.slot()] = ending;
            if (status != BUSY) ending = null;
            return status == OK;
        }

        void sendFrame(Target current) {
            if (ending != null && !endWrite(current)) return;
            Slot next = null;
            for (var slot : slots) if (slot.state.get() == QUEUED) {
                if (!current.fits(slot.pixels.stamp, lane, true)) { slot.state.set(FREE); continue; }
                long sample = slot.pixels.stamp.cameraSampleId();
                if (next == null || sample > next.pixels.stamp.cameraSampleId())
                    next = slot;
            }
            if (next == null) return;
            for (var slot : slots) if (slot != next && slot.state.get() == QUEUED
                && slot.pixels.stamp.cameraSampleId() <= next.pixels.stamp.cameraSampleId()) slot.state.set(FREE);
            for (int i = 0; i < SLOTS; i++) {
                var write = transport.tryBeginWrite(i, cycle + 1, next.pixels.area, lane.copyPlanes(next.pixels.color));
                if (write.status() != OK) continue;
                cycle++;
                Slot source = next;
                Pixels pixels = source.pixels;
                source.state.set(CHANGING);
                try {
                    source.waitGpu();
                    copyTextures(source.textures, write.data().textures(), fbo, pixels.area, set.height, pixels.color, set.copyImage);
                    // The bridge flushes the slot fence and its own signal together.
                    source.fence = context.worker.insert();
                    ending = new Outgoing(write.data(), pixels);
                    if (!endWrite(current)) glFlush();
                } catch (RuntimeException failed) {
                    transport.endWrite(write.data(), false);
                    throw failed;
                } finally {
                    source.state.set(FREE);
                }
                return;
            }
        }

        void injectFast(long gen, FrameNotice notice) {
            if (gen == accepted) {
                var existing = fastNotice;
                if (existing == null || fastGeneration != gen || notice.cycle > existing.cycle) {
                    fastGeneration = gen;
                    fastNotice = notice;
                }
            }
        }

        void receiveFrame(LaneOffer incoming, Target current) {
            if (reading != null) {
                if (transport.endRead(reading) == BUSY) return;
                reading = null;
            }
            FrameNotice newest = null;
            for (var frame : incoming.ready) {
                if (frame == null || frame.cycle <= seen[frame.slot]) continue;
                if (isPending(frame)) continue;
                if (frame.cycle <= receivedThrough || !current.fits(new Stamp(frame), lane, false)) {
                    drop(frame);
                    continue;
                }
                if (newest == null || frame.cycle > newest.cycle) newest = frame;
            }
            var fast = fastNotice;
            if (fast != null && fastGeneration == accepted && fast.cycle > seen[fast.slot] && !isPending(fast)) {
                if (fast.cycle > receivedThrough && current.fits(new Stamp(fast), lane, false)) {
                    if (newest == null || fast.cycle > newest.cycle) newest = fast;
                } else drop(fast);
            }
            if (pending != null && (!current.fits(new Stamp(pending), lane, false)
                    || !wglReadStarted && newest != null && newest.cycle > pending.cycle)) {
                // An early SHM notice can be superseded before the TCP snapshot.
                // Complete the old cycle even when the new frame is in another slot.
                if (!drop(pending) && wglReadStarted) return;
                wglReadStarted = false;
                pending = null;
            }
            if (pending == null && newest != null) {
                pending = newest;
                pendingSince = 0;
            }
            if (pending == null) return;
            var reservation = reserveLocal();
            if (reservation == null) {
                pendingSince = 0;
                return;
            }
            var available = reservation.slot;
            if (pendingSince == 0) pendingSince = System.nanoTime();
            if (System.nanoTime() - pendingSince > STALL) {
                reservation.release();
                failureDetail = lane + " backend=" + set.backend + " pending frame deadline";
                timedOut = true;
                return;
            }
            var frame = pending;
            var area = new Area(frame.layout);
            var read = transport.beginAnnouncedRead(ready(frame), area, lane.copyPlanes(frame.layout.colorSpace));
            if (read.status() == PENDING || read.status() == BUSY) {
                // WGL may already own the keyed mutex in COPY_READ. Keep this
                // cycle until read completion or an acknowledged cancellation.
                wglReadStarted = set.backend == WGL;
                reservation.release();
                return;
            }
            wglReadStarted = false;
            pending = null;
            pendingSince = 0;
            seen[frame.slot] = frame.cycle;
            if (read.status() != OK) { reservation.release(); return; }
            reading = read.data();
            try {
                var stamp = new Stamp(frame);
                if (!current.fits(stamp, lane, false)) { reservation.release(); return; }
                available.waitGpu();
                allocate(available, lane, set.width, set.height, frame.layout.colorSpace);
                copyTextures(reading.textures(), available.textures, fbo, area, set.height, frame.layout.colorSpace, set.copyImage);
                available.pixels = new Pixels(stamp, area, frame.layout.colorSpace, available.textures);
                available.sampled = false;
                available.received = receivedThrough = frame.cycle;
                available.fence = context.worker.insert();
            } catch (RuntimeException failed) {
                available.pixels = null;
                available.fence = fenced();
                available.state.set(FREE);
                throw failed;
            } finally {
                int status = transport.endRead(reading);
                if (status != OK) glFlush();
                if (status != BUSY) reading = null;
            }
            available.state.set(READY);
            if (lane != Lane.DEPTH) wake.run();
        }

        private boolean isPending(FrameNotice notice) {
            return pending != null && notice.slot == pending.slot && notice.cycle == pending.cycle;
        }

        private boolean drop(FrameNotice notice) {
            int result = transport.drop(ready(notice));
            if (result != OK && result != STALE) return false;
            seen[notice.slot] = notice.cycle;
            return true;
        }

        private Reservation reserveLocal() {
            Slot oldest = null;
            for (var slot : slots) {
                if (slot.state.compareAndSet(FREE, CHANGING)) return new Reservation(slot, FREE);
                if (slot.state.get() == READY && (oldest == null || slot.received < oldest.received)) oldest = slot;
            }
            return oldest != null && oldest.state.compareAndSet(READY, CHANGING) ? new Reservation(oldest, READY) : null;
        }

        private GpuFrameTransport.Ready ready(FrameNotice notice) { return new GpuFrameTransport.Ready(accepted, notice.slot, notice.cycle, 0); }

        boolean drained() {
            if (disposed) return true;
            transport.advance();
            if (!transport.closeAsync().isDone()) return false;
            int held = 0;
            for (var slot : slots) {
                int state = slot.state.get();
                if (state == DRAWING) held++;
                else if (state == CHANGING || !complete(slot.fence)) return false;
            }
            if (retiredImages.size() + held > DIRECTIONS * SLOTS) return false;
            for (var slot : slots) {
                // The render thread may have just returned the loan with a new fence.
                if (slot.state.get() == DRAWING || !complete(slot.fence)) retiredImages.add(slot);
                else dispose(slot);
            }
            for (int target : fbo) glDeleteFramebuffers(target);
            disposed = true;
            return true;
        }

        FrameNotice notice(GpuFrameTransport.Ready gpu, Pixels pixels) {
            var stamp = pixels.stamp;
            var area = pixels.area;
            return new FrameNotice(new FrameStamp(stamp.cameraSampleId(), stamp.resourceEpoch(), stamp.playerEpoch(), stamp.borderRevision()),
                new FrameLayout(stamp.width(), stamp.height(), area.left(), area.top(), area.right(), area.bottom(), pixels.color, lane.formats),
                gpu.cycle(), gpu.slot(), gpu.cycle());
        }
    }

    // Only completed capture boundaries count. Superseded camera requests
    // do not reserve space. Allow two prior frames of normal GPU latency.
    public boolean tryStartScene(boolean supplier) {
        if (renderSet != null && renderSet.retiring) releaseTargets();
        synchronized (captures) {
            if (captures.size() >= MAX_CAPTURES) {
                var first = captures.getFirst();
                if (!first.signaled()) {
                    retryCapture = supplier;
                    if (supplier) signal();
                    return false;
                }
                captures.removeFirst();
                if (first != watching) first.delete();
            }
            retryCapture = false;
        }
        collectingScene = true;
        marked = false;
        return true;
    }

    // A parked supplier may have no further camera events. Signal its existing
    // pacer once, leaving admission and camera selection on the render thread.
    private boolean captureReady() {
        FrameWorker.Fence fence;
        synchronized (captures) {
            if (!retryCapture) return false;
            watching = fence = captures.getFirst();
        }
        boolean done;
        try { done = fence.await(500_000L); }
        finally {
            synchronized (captures) {
                watching = null;
                if (captures.peekFirst() != fence) fence.delete();
            }
        }
        synchronized (captures) {
            if (!done || !retryCapture || captures.peekFirst() != fence) return false;
            retryCapture = false;
            return true;
        }
    }

    /** Preserve the capture boundary without flushing a partial render batch. */
    public void markSceneCaptured() {
        if (!collectingScene || marked) return;
        var fence = context.worker.insert();
        synchronized (captures) { captures.addLast(fence); }
        marked = true;
    }

    public void finishScene() {
        if (!collectingScene) return;
        // A supplier has no local composite and reaches this point directly.
        markSceneCaptured();
        collectingScene = false;
        glFlush();
    }

    /** SCENE source FBOs comprise opaque color, depth, two compatibility sheets and the optional sparse atlas. */
    public boolean submit(Lane lane, Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] sources, int sourceWidth, int sourceHeight) {
        return submit(lane, stamp, area, color, sources, sourceWidth, sourceHeight, null);
    }

    public boolean submit(Lane lane, Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] sources,
                          int sourceWidth, int sourceHeight, TextureSource exchange) {
        try {
            return stage(lane, stamp, area, color, sources, sourceWidth, sourceHeight, exchange);
        } finally {
            // Include captures that could not find a free transport slot.
            if (lane == Lane.SCENE) finishScene();
        }
    }

    private boolean stage(Lane lane, Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] sources,
                          int sourceWidth, int sourceHeight, TextureSource exchange) {
        var set = streams;
        var current = target;
        if (set == null || backend(stamp.width(), stamp.height()) == 0 || !current.fits(stamp, lane, true) || !lane.fitsArea(stamp, area)
            || sourceWidth != stamp.width() || sourceHeight != stamp.height()) return false;
        var link = set.links[channel(lane, side)];
        if (exchange != null && lane != Lane.SCENE && lane != Lane.FINAL)
            throw new IllegalArgumentException("Only complete scene or UI planes can be exchanged");
        if (!link.writer || sources.length != lane.formats.length + (lane == Lane.SCENE ? 1 : 0)) return false;
        if (color == FrameLayout.ColorSpace.LINEAR_FRAGMENTS && (lane != Lane.SCENE || sources[4] == 0)) return false;
        boolean hud = lane == Lane.FINAL && ZoneScreenWire.isUseHud(current.screen);
        for (Slot slot : link.slots) if (slot.state.compareAndSet(FREE, CHANGING)) {
            try {
                if (set.retiring) { slot.state.set(FREE); return false; }
                // FREE means the worker submitted the read, which can still be running.
                // A hint must not queue the next world draw behind that read.
                if (hud && !complete(slot.fence)) { slot.state.set(FREE); continue; }
                slot.waitGpu();
                // A conventional blit slot has permanent FBO attachments and a
                // mutable fourth plane. Never give those to an image-store writer.
                if (slot.exchanging != (exchange != null)) {
                    if (slot.renderTargets != null) for (int fbo : slot.renderTargets) glDeleteFramebuffers(fbo);
                    if (slot.textures != null) for (int texture : slot.textures) glDeleteTextures(texture);
                    slot.renderTargets = slot.textures = null;
                    slot.exchanging = exchange != null;
                }
                allocate(slot, lane, set.width, set.height, color);
                if (renderSet != set) {
                    releaseTargets();
                    renderSet = set;
                }
                if (slot.renderTargets == null) slot.renderTargets = new int[slot.textures.length];
                blit(sources, slot.textures, slot.renderTargets, area, set.height, false, color, exchange);
                slot.pixels = new Pixels(stamp, area, color, slot.textures);
                slot.fence = context.worker.insert();
                if (lane == Lane.SCENE && collectingScene) finishScene();
                else glFlush();
                slot.state.set(QUEUED);
                signal();
                return true;
            } catch (RuntimeException failed) {
                slot.fence = fenced();
                slot.state.set(FREE);
                failureDetail = failed.toString();
                stopped = true;
                return false;
            }
        }
        return false;
    }

    /** Render-thread probe. A scene must be usable by the nonblocking compositor.
     * Pin the slot while polling its fence so the worker cannot recycle it. */
    public boolean contains(Lane lane, Stamp stamp, Area area) {
        var set = streams;
        var found = find(set, lane, stamp, area, true, ignored -> true);
        if (lane != Lane.SCENE) return found != null;
        try (var image = borrow(set, lane, found, true)) {
            return image != null;
        }
    }

    public Stamp latest(Lane lane, Stamp generation, Area area) {
        return latest(lane, generation, area, ignored -> true);
    }

    public Stamp latest(Lane lane, Stamp generation, Area area, LongPredicate samples) {
        var found = find(streams, lane, generation, area, false, samples);
        return found == null ? null : found.pixels.stamp;
    }

    public Image acquire(Lane lane, Stamp stamp, Area area) {
        var set = streams;
        return borrow(set, lane, find(set, lane, stamp, area, true, ignored -> true));
    }

    public Image acquireLatest(Lane lane, Stamp generation, LongPredicate samples) {
        return acquireLatest(lane, generation, null, samples);
    }

    public Image acquireLatest(Lane lane, Stamp generation, Area area, LongPredicate samples) {
        var set = streams;
        return borrow(set, lane, find(set, lane, generation, area, false, samples));
    }

    // READY means the worker has submitted the copy, not that the GPU has
    // finished it. Smooth presentation never queues behind a pending copy.
    public Image acquireReadyScene(Stamp generation, Area area, LongPredicate samples) {
        return acquireReady(Lane.SCENE, generation, area, samples);
    }

    /** HUD hints are independent of a world swap. Only a real Screen needs the
     * newest announced texture for its input geometry, even when that copy is pending. */
    public Image acquireOverlay(Stamp generation, int revision) {
        LongPredicate samples = id -> ZoneScreenWire.matches(id, revision);
        return ZoneScreenWire.isUseHud(revision) ? acquireReady(Lane.FINAL, generation, null, samples)
            : acquireLatest(Lane.FINAL, generation, samples);
    }

    private Image acquireReady(Lane lane, Stamp generation, Area area, LongPredicate samples) {
        var set = streams;
        long before = Long.MAX_VALUE;
        while (true) {
            long limit = before;
            var found = find(set, lane, generation, area, false, id -> id < limit && samples.test(id));
            if (found == null) return null;
            var result = borrow(set, lane, found, true);
            if (result != null) return result;
            before = found.pixels.stamp.cameraSampleId();
        }
    }

    private Image borrow(StreamSet set, Lane lane, Selection found) {
        return borrow(set, lane, found, false);
    }

    private Image borrow(StreamSet set, Lane lane, Selection found, boolean readyOnly) {
        if (found == null || !found.slot.state.compareAndSet(READY, DRAWING)) return null;
        Slot slot = found.slot;
        try {
            if (streams == set && !set.retiring && slot.pixels == found.pixels && target.fits(slot.pixels.stamp, lane, false)
                    && (!readyOnly || slot.sampled || complete(slot.fence))) {
                return new Image(slot, readyOnly);
            }
        } catch (RuntimeException | Error failed) {
            slot.state.set(READY);
            throw failed;
        }
        slot.state.set(READY);
        return null;
    }

    private Selection find(StreamSet set, Lane lane, Stamp stamp, Area area, boolean exact, LongPredicate samples) {
        if (set == null || set != streams || backend(stamp.width(), stamp.height()) == 0
            || !target.fits(stamp, lane, false) || area != null && !lane.fitsArea(stamp, area)) return null;
        var link = set.links[channel(lane, 1 - side)];
        if (link.writer) return null;
        Selection best = null;
        for (Slot slot : link.slots) {
            if (slot.state.get() != READY) continue;
            Pixels pixels = slot.pixels;
            if (pixels == null) continue;
            if ((exact ? stamp.equals(pixels.stamp) : stamp.sameGeneration(pixels.stamp)) && (area == null || area.equals(pixels.area))
                && (best == null || pixels.stamp.cameraSampleId() > best.pixels.stamp.cameraSampleId())
                && samples.test(pixels.stamp.cameraSampleId())) best = new Selection(slot, pixels);
        }
        return best;
    }

    private static void allocate(Slot slot, Lane lane, int width, int height, FrameLayout.ColorSpace color) {
        int count = lane.copyPlanes(color);
        if (slot.textures != null && (slot.exchanging || slot.textures[count - 1] != 0)) return;
        int previous = glGetInteger(GL_TEXTURE_BINDING_2D), unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (slot.textures == null) slot.textures = new int[lane.formats.length];
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            for (int i = 0; i < count; i++) {
                // The first exchange supplies the immutable image. Return zero
                // to the renderer so its next atlas remains demand-allocated.
                if (slot.textures[i] != 0 || i == 3 && slot.exchanging) continue;
                boolean depth = lane.formats[i] == FrameLayout.Format.R32F;
                int texture = glGenTextures();
                slot.textures[i] = texture;
                glBindTexture(GL_TEXTURE_2D, texture);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexImage2D(GL_TEXTURE_2D, 0, depth ? GL_R32F : GL_RGBA8, width, height, 0,
                    depth ? GL_RED : GL_RGBA, depth ? GL_FLOAT : GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
            }
        } finally {
            glBindTexture(GL_TEXTURE_2D, previous);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private static void copyTextures(int[] source, int[] destination, int[] fbos, Area area, int height,
                                     FrameLayout.ColorSpace color, boolean copyImage) {
        if (copyImage) {
            int x = area.left(), y = height - area.bottom();
            for (int i = 0; i < destination.length; i++) {
                if (i == 3 && color != FrameLayout.ColorSpace.LINEAR_FRAGMENTS) continue;
                org.lwjgl.opengl.GL43.glCopyImageSubData(source[i], GL_TEXTURE_2D, 0, x, y, 0,
                    destination[i], GL_TEXTURE_2D, 0, x, y, 0, area.width(), area.height(), 1);
            }
            return;
        }
        if (fbos[0] == 0) for (int i = 0; i < fbos.length; i++) fbos[i] = glGenFramebuffers();
        blit(source, destination, fbos, area, height, true, color, null);
    }

    private static void attach(int target, int texture) {
        glFramebufferTexture2D(target, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        if (glCheckFramebufferStatus(target) != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("Shared texture framebuffer incomplete");
    }

    /** Reuse render-context attachments. The worker blit fallback also handles WGL textures. */
    private static void blit(int[] sources, int[] textures, int[] fbo, Area area, int height, boolean sourceTextures,
                             FrameLayout.ColorSpace color, TextureSource exchange) {
        int beforeRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING), beforeDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean clip = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
        int x = area.left(), y = height - area.bottom(), right = area.right(), top = height - area.top();
        try {
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_FRAMEBUFFER_SRGB);
            if (sourceTextures) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[0]);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo[1]);
            }
            for (int i = 0; i < textures.length; i++) {
                if (exchange != null && i != 2) continue;
                // No sparse data for a compatibility capture. ColorSpace forbids
                // sampling this plane even when reusing a previously populated slot.
                if (i == 3 && color != FrameLayout.ColorSpace.LINEAR_FRAGMENTS) continue;
                if (sourceTextures) attach(GL_DRAW_FRAMEBUFFER, textures[i]);
                else if (fbo[i] == 0) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[i] = glGenFramebuffers());
                    attach(GL_DRAW_FRAMEBUFFER, textures[i]);
                } else glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[i]);
                if (!sourceTextures && i == 2) {
                    packTransparency(sources[2], sources[3], area, height);
                    continue;
                }
                if (sourceTextures) {
                    attach(GL_READ_FRAMEBUFFER, sources[i]);
                    glBlitFramebuffer(x, y, right, top, x, y, right, top, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                } else {
                    // Two fallback sheets share plane 2. Plane 3 is the optional fragment list.
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, sources[i < 2 ? i : i + 1]);
                    int readBuffer = glGetInteger(GL_READ_BUFFER);
                    try {
                        glReadBuffer(GL_COLOR_ATTACHMENT0);
                        glBlitFramebuffer(x, y, right, top, x, y, right, top, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                    } finally { glReadBuffer(readBuffer); }
                }
            }
            // The slot is CHANGING and its previous worker read has a GPU
            // wait queued. No texture remains on loan across a frame boundary.
            if (exchange != null) exchange.exchange(textures, color == FrameLayout.ColorSpace.LINEAR_FRAGMENTS);
        } finally {
            if (sourceTextures) {
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
                glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
            }
            glBindFramebuffer(GL_READ_FRAMEBUFFER, beforeRead);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, beforeDraw);
            if (clip) glEnable(GL_SCISSOR_TEST);
            if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
        }
    }

    /**
     * Pack straight into the bound scene slot, with scissor and sRGB disabled.
     * The four tiles are relative to the transmitted crop, so every subsequent
     * copy is still one ordinary ROI blit. Ignore the spare odd row/column.
     */
    public static void packTransparency(int first, int second, Area area, int height) {
        int left = area.left(), bottom = height - area.bottom();
        int w = area.width() / 2, h = area.height() / 2;
        if (w == 0 || h == 0) return;
        int x = left / 2, y = bottom / 2;
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            for (int layer = 0; layer < 2; layer++) {
                glBindFramebuffer(GL_READ_FRAMEBUFFER, layer == 0 ? first : second);
                int buffer = glGetInteger(GL_READ_BUFFER);
                try {
                    for (int plane = 0; plane < 2; plane++) {
                        glReadBuffer(GL_COLOR_ATTACHMENT0 + plane);
                        int u = left + plane * w, v = bottom + layer * h;
                        glBlitFramebuffer(x, y, x + w, y + h, u, v, u + w, v + h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                    }
                } finally { glReadBuffer(buffer); }
            }
        } finally { glBindFramebuffer(GL_READ_FRAMEBUFFER, read); }
    }

    private FrameWorker.Fence fenced() {
        var fence = context.worker.insert();
        glFlush();
        return fence;
    }

    private static boolean complete(FrameWorker.Fence fence) {
        return fence == null || fence.signaled();
    }

    private static void dispose(Slot slot) {
        if (slot.textures != null) for (int texture : slot.textures) glDeleteTextures(texture);
        slot.textures = null;
        slot.pixels = null;
        if (slot.fence != null) slot.fence.delete();
        slot.fence = null;
        slot.state.set(FREE);
    }

    // FBO names, unlike the attached textures, belong to the render context.
    private void releaseTargets() {
        if (renderSet == null) return;
        for (var link : renderSet.links) for (var slot : link.slots) {
            if (slot.renderTargets == null) continue;
            for (int fbo : slot.renderTargets) glDeleteFramebuffers(fbo);
            slot.renderTargets = null;
        }
        renderSet = null;
    }

    public void releaseRenderObjects() {
        synchronized (captures) {
            retryCapture = false;
            while (!captures.isEmpty()) {
                var fence = captures.removeFirst();
                if (fence != watching) fence.delete();
            }
        }
        collectingScene = false;
        releaseTargets();
    }

    public CompletableFuture<Void> closed() { return closed; }
    @Override public void close() {
        closing = true;
        signal();
    }
}
