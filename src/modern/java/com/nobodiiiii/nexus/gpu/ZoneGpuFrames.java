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

import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;

import static com.nobodiiiii.nexus.gpu.NativeGpuBridge.*;
import static org.lwjgl.opengl.GL32C.*;

/** Transfers shared textures on a GL worker. The game's GL context only blits local textures. */
public final class ZoneGpuFrames implements AutoCloseable {
    public enum Lane {
        DEPTH(NativeGpuBridge.DEPTH, FrameLayout.Format.R32F),
        SCENE(NativeGpuBridge.SCENE, FrameLayout.Format.RGBA8, FrameLayout.Format.R32F, FrameLayout.Format.RGBA8),
        FINAL(NativeGpuBridge.FINAL, FrameLayout.Format.RGBA8);

        final int nativeLane;
        final FrameLayout.Format[] formats;
        Lane(int nativeLane, FrameLayout.Format... formats) {
            this.nativeLane = nativeLane;
            this.formats = formats;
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
    private static final LaneOffer EMPTY = new LaneOffer(null, 0, new FrameNotice[0]);

    private static int channel(Lane lane, int producer) { return lane.ordinal() * 2 + producer; }
    private static final long STALL = TimeUnit.MILLISECONDS.toNanos(500);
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
    private record Endpoint(Identity identity, long adapter, int capabilities, int rejected, int width, int height, LaneOffer[] lanes) {}
    private record Pixels(Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] textures) {}
    private record Outgoing(View view, Pixels pixels) {}
    private record Selection(Slot slot, Pixels pixels) {}
    private record Reservation(Slot slot, int previous) {
        void release() { slot.state.set(previous); }
    }

    private static final int FREE = 0, CHANGING = 1, QUEUED = 2, READY = 3, DRAWING = 4, GPU_OWNED = 5;

    private static final class Slot {
        final AtomicInteger state = new AtomicInteger();
        int[] textures;
        volatile Pixels pixels;
        long fence, received;
    }

    /** A borrowed local texture stays valid until this render context's last sample completes. */
    public static final class Image implements AutoCloseable {
        private Slot slot;
        private Image(Slot slot) { this.slot = slot; }
        public int texture(int plane) { return slot.pixels.textures[plane]; }
        public Stamp stamp() { return slot.pixels.stamp; }
        public Area area() { return slot.pixels.area; }
        public FrameLayout.ColorSpace colorSpace() { return slot.pixels.color; }
        @Override public void close() {
            if (slot == null) return;
            slot.fence = fenced();
            slot.state.set(GPU_OWNED);
            slot = null;
        }
    }

    private final int side;
    private final OffscreenContext context;
    private final Runnable wake, announce;
    private final int[] renderFbo = new int[1];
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
    private final AtomicLong queuedAt = new AtomicLong();
    private volatile boolean closing, stopped;
    private volatile String failureDetail;
    private Identity identity;
    private Caps caps;
    private int rejected;
    private long generation;

    public ZoneGpuFrames(int side, OffscreenContext context, Runnable wake, Runnable announce) {
        if (side != 0 && side != 1) throw new IllegalArgumentException("Invalid GPU endpoint side");
        this.side = side;
        this.context = context;
        this.wake = wake;
        this.announce = announce;
        executor.scheduleWithFixedDelay(this::schedule, 1, 1, TimeUnit.MILLISECONDS);
    }

    public void configure(int width, int height, long resource, long uiEpoch, long epoch, long border,
                          int frameLanes, boolean prepare, int screen, boolean active) {
        var wish = new Target(width, height, resource, uiEpoch, epoch, border, frameLanes, prepare, screen, active);
        if (!wish.equals(target)) {
            target = wish;
            schedule();
        }
    }

    public static int negotiate(int local, int remote, long localAdapter, long remoteAdapter, int rejected) {
        if (localAdapter == 0 || localAdapter != remoteAdapter) return 0;
        int common = local & remote & ~rejected;
        return (common & EXT) != 0 ? EXT : (common & WGL) != 0 ? WGL : 0;
    }

    public static boolean supportsSize(int width, int height) {
        return width > 0 && height > 0 && width <= FrameLayout.MAX_DIMENSION && height <= FrameLayout.MAX_DIMENSION
            && (long) width * height * 12 <= FrameLayout.MAX_FRAME_BYTES;
    }

    public int backend(int width, int height) {
        var set = streams;
        var remote = peer;
        if (closing || stopped || set == null || remote == null || set.retiring || !set.ready || !set.matches(width, height, remote)) return 0;
        return set.backend;
    }

    public String diagnostics() {
        var local = outbound;
        var remote = peer;
        return "local=" + endpointState(local) + ", peer=" + endpointState(remote)
            + (stopped ? ", stopped" : "")
            + (failureDetail == null ? "" : ", " + failureDetail);
    }

    private static String endpointState(Endpoint endpoint) {
        return endpoint == null ? "pending" : endpoint.width + "x" + endpoint.height
            + " caps=" + endpoint.capabilities + " rejected=" + endpoint.rejected
            + " luid=" + Long.toUnsignedString(endpoint.adapter, 16);
    }

    public String unavailable(int width, int height) {
        if (!supportsSize(width, height)) return "viewport_unsupported " + width + "x" + height;
        if (stopped) return "worker_failed " + failureDetail;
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

    /** Authentication and session identity are established by the relay before this method is called. */
    public void accept(JsonObject packet) {
        peer = read(packet);
        schedule();
    }

    public JsonObject message() { return message; }

    private static JsonObject encode(Endpoint snapshot) {
        var packet = new JsonObject();
        packet.addProperty("pid", snapshot.identity.pid());
        packet.addProperty("created", snapshot.identity.created());
        packet.addProperty("adapter", snapshot.adapter);
        packet.addProperty("hello", encode(WireCodec.encode(
            new TransportHello(WireCodec.VERSION, WireCodec.VERSION, snapshot.capabilities, FrameLayout.MAX_FRAME_BYTES))));
        packet.addProperty("rejected", snapshot.rejected);
        packet.addProperty("width", snapshot.width);
        packet.addProperty("height", snapshot.height);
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
        if (hello.controlVersion != WireCodec.VERSION || hello.frameVersion != WireCodec.VERSION
            || (long) width * height * 12 > hello.frameBudget) throw new IllegalArgumentException("Incompatible GPU frame offer");
        var lanes = value.getAsJsonArray("lanes");
        if (lanes.size() != DIRECTIONS || !supportsSize(width, height)) throw new IllegalArgumentException("Invalid GPU relay layout");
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
        return new Endpoint(new Identity(value.get("pid").getAsInt(), value.get("created").getAsLong()),
            value.get("adapter").getAsLong(), hello.backendMask, value.get("rejected").getAsInt(), width, height, offers);
    }

    private void schedule() {
        if (closed.isDone()) return;
        long now = System.nanoTime(), waiting = queuedAt.get();
        if (waiting != 0) {
            var set = streams;
            if (now - waiting > (set != null && set.ready ? STALL : STARTUP)) {
                failureDetail = "offscreen GL worker deadline";
                stopped = true;
            }
            return;
        }
        if (!queuedAt.compareAndSet(0, now)) return;
        if (closed.isDone()) { queuedAt.set(0); return; }
        context.submit(() -> {
            try { work(); }
            catch (RuntimeException | LinkageError failed) { failureDetail = failed.toString(); stopped = true; }
            finally { queuedAt.set(0); }
            return null;
        });
    }

    private void work() {
        if (caps == null && !closing) {
            identity = NativeGpuBridge.identity();
            caps = NativeGpuBridge.probe().data();
        }
        var wish = target;
        var remote = peer;
        boolean size = supportsSize(wish.width, wish.height);
        int selected = closing || stopped || !size || remote == null || remote.width != wish.width || remote.height != wish.height
            ? 0 : negotiate(caps.backends(), remote.capabilities, caps.luid(), remote.adapter, remote.rejected | rejected);
        var set = streams;
        if (set != null && (selected != set.backend || !set.matches(wish.width, wish.height, remote) || set.retiring)) {
            if (!set.retiring) set.retire();
            if (set.drained()) streams = null;
            set = null;
        }
        if (closing && streams == null) {
            executor.shutdown();
            closed.complete(null);
            return;
        }
        if (selected != 0 && streams == null && wish.prepare) streams = set = new StreamSet(selected, wish, remote.identity);
        LaneOffer[] reply = new LaneOffer[DIRECTIONS];
        for (int i = 0; i < DIRECTIONS; i++) reply[i] = set == null ? EMPTY : set.links[i].step(remote, wish, i);
        if (set != null) {
            boolean available = true;
            for (var link : set.links) available &= link.established;
            if (available && !set.ready) wake.run();
            set.ready = available;
        }
        var previous = outbound;
        var next = size && identity != null
            ? new Endpoint(identity, caps.luid(), caps.backends(), stopped ? EXT | WGL : rejected, wish.width, wish.height, reply)
            : null;
        if (!same(previous, next)) {
            outbound = next;
            message = next == null ? null : encode(next);
            announce.run();
        }
    }

    private static boolean same(Endpoint a, Endpoint b) {
        return a == b || a != null && b != null && a.width == b.width && a.height == b.height && a.rejected == b.rejected
            && Arrays.equals(a.lanes, b.lanes);
    }

    private record LaneOffer(Offer offer, long accepted, FrameNotice[] ready) {
        @Override public boolean equals(Object other) {
            if (!(other instanceof LaneOffer next) || offer != next.offer || accepted != next.accepted || ready.length != next.ready.length)
                return false;
            for (int i = 0; i < ready.length; i++) {
                var a = ready[i];
                var b = next.ready[i];
                if (a != b && (a == null || b == null || a.cycle != b.cycle)) return false;
            }
            return true;
        }
        @Override public int hashCode() { return Objects.hash(offer, accepted); }
    }

    private final class StreamSet {
        final int backend, width, height;
        final Identity other;
        final Link[] links = new Link[DIRECTIONS];
        volatile boolean ready, retiring;

        StreamSet(int backend, Target wish, Identity other) {
            this.backend = backend;
            width = wish.width;
            height = wish.height;
            this.other = other;
            for (Lane lane : LANES) {
                links[channel(lane, side)] = new Link(lane, this, true);
                links[channel(lane, 1 - side)] = new Link(lane, this, false);
            }
        }

        boolean matches(int w, int h, Endpoint peer) { return width == w && height == h && peer != null && other.equals(peer.identity); }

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
        final GpuFrameTransport transport = new GpuFrameTransport(context);
        final Slot[] slots = {new Slot(), new Slot(), new Slot()};
        final Outgoing[] sent = new Outgoing[SLOTS];
        final long[] seen = new long[SLOTS];
        final int[] fbo = new int[2];
        Offer offer;
        long accepted, cycle;
        boolean established;
        Outgoing ending;
        View reading;
        FrameNotice pending;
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

        LaneOffer step(Endpoint remote, Target current, int channel) {
            var incoming = remote.lanes[channel];
            int status = transport.failure();
            if (status == OK) status = writer ? export(incoming, remote.identity) : importOffer(incoming, remote.identity);
            if (status < 0) {
                failureDetail = lane + " backend=" + set.backend + " status=" + status
                    + " hresult=" + transport.failureHresult();
                rejected |= set.backend;
                set.ready = false;
                established = false;
            }
            var ready = new FrameNotice[SLOTS];
            if (established) {
                reclaim();
                if (writer) sendFrame(current);
                else receiveFrame(incoming, current);
                if (writer) for (int i = 0; i < SLOTS; i++) {
                    var gpu = transport.ready(i);
                    var transfer = sent[i];
                    if (transfer != null && gpu != null && gpu.cycle() == transfer.view.cycle()) ready[i] = notice(gpu, transfer.pixels);
                }
            }
            return new LaneOffer(offer, accepted, ready);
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

        void sendFrame(Target current) {
            if (ending != null) {
                boolean publish = current.fits(ending.pixels.stamp, lane, true);
                int status = transport.endWrite(ending.view, publish);
                if (status == OK && publish) sent[ending.view.slot()] = ending;
                if (status == BUSY) return;
                ending = null;
            }
            Slot next = null;
            for (var slot : slots) if (slot.state.get() == QUEUED && complete(slot.fence)) {
                if (!current.fits(slot.pixels.stamp, lane, true)) { unfence(slot, FREE); continue; }
                long sample = slot.pixels.stamp.cameraSampleId();
                if (next == null || sample > next.pixels.stamp.cameraSampleId())
                    next = slot;
            }
            if (next == null) return;
            for (var slot : slots) if (slot != next && slot.state.get() == QUEUED && complete(slot.fence)
                && slot.pixels.stamp.cameraSampleId() <= next.pixels.stamp.cameraSampleId()) unfence(slot, FREE);
            for (int i = 0; i < SLOTS; i++) {
                var write = transport.tryBeginWrite(i, cycle + 1);
                if (write.status() != OK) continue;
                cycle++;
                Slot source = next;
                Pixels pixels = source.pixels;
                unfence(source, CHANGING);
                try {
                    copyTextures(source.textures, write.data().textures(), fbo, pixels.area, set.height);
                    ending = new Outgoing(write.data(), pixels);
                } catch (RuntimeException failed) {
                    transport.endWrite(write.data(), false);
                    throw failed;
                } finally {
                    source.fence = fenced();
                    source.state.set(GPU_OWNED);
                }
                sendFrame(current);
                return;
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
                if (frame.cycle <= receivedThrough || !current.fits(new Stamp(frame), lane, false)) {
                    drop(frame);
                    continue;
                }
                if (newest == null || frame.cycle > newest.cycle) newest = frame;
            }
            if (pending != null && !current.fits(new Stamp(pending), lane, false)) {
                drop(pending);
                pending = null;
            }
            if (newest != null && (pending == null || newest.cycle > pending.cycle)) {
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
                rejected |= set.backend;
                return;
            }
            var frame = pending;
            var read = transport.tryBeginRead(ready(frame));
            if (read.status() == PENDING || read.status() == BUSY) { reservation.release(); return; }
            pending = null;
            pendingSince = 0;
            seen[frame.slot] = frame.cycle;
            if (read.status() != OK) { reservation.release(); return; }
            reading = read.data();
            try {
                var stamp = new Stamp(frame);
                var area = new Area(frame.layout);
                if (!current.fits(stamp, lane, false)) { reservation.release(); return; }
                allocate(available, lane, set.width, set.height);
                copyTextures(reading.textures(), available.textures, fbo, area, set.height);
                available.pixels = new Pixels(stamp, area, frame.layout.colorSpace, available.textures);
                available.received = receivedThrough = frame.cycle;
                available.fence = fenced();
                available.state.set(QUEUED);
            } catch (RuntimeException failed) {
                available.pixels = null;
                available.fence = fenced();
                available.state.set(GPU_OWNED);
                throw failed;
            } finally {
                if (transport.endRead(reading) != BUSY) reading = null;
            }
        }

        private void drop(FrameNotice notice) {
            int result = transport.drop(ready(notice));
            if (result == OK || result == STALE) seen[notice.slot] = notice.cycle;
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

        void reclaim() {
            for (var slot : slots) {
                int state = slot.state.get();
                if (state == GPU_OWNED && complete(slot.fence)) unfence(slot, writer || slot.pixels == null ? FREE : READY);
                if (!writer && state == QUEUED && complete(slot.fence)) {
                    unfence(slot, READY);
                    if (lane != Lane.DEPTH) wake.run();
                }
            }
        }

        boolean drained() {
            if (disposed) return true;
            if (!transport.closeAsync().isDone()) return false;
            for (var slot : slots) {
                int state = slot.state.get();
                if (state == CHANGING || state == DRAWING || !complete(slot.fence)) return false;
            }
            for (var slot : slots) {
                if (slot.textures != null) glDeleteTextures(slot.textures);
                slot.textures = null;
                unfence(slot, FREE);
            }
            glDeleteFramebuffers(fbo);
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

    public boolean submit(Lane lane, Stamp stamp, Area area, FrameLayout.ColorSpace color, int[] sources, int sourceWidth, int sourceHeight) {
        var set = streams;
        if (set == null || backend(stamp.width(), stamp.height()) == 0 || !target.fits(stamp, lane, true) || !lane.fitsArea(stamp, area)
            || sourceWidth != stamp.width() || sourceHeight != stamp.height()) return false;
        var link = set.links[channel(lane, side)];
        if (!link.writer || sources.length != lane.formats.length) return false;
        for (Slot slot : link.slots) if (slot.state.compareAndSet(FREE, CHANGING)) {
            try {
                if (set.retiring) { slot.state.set(FREE); return false; }
                allocate(slot, lane, set.width, set.height);
                blit(sources, slot.textures, renderFbo, area, set.height, false);
                slot.pixels = new Pixels(stamp, area, color, slot.textures);
                slot.fence = fenced();
                slot.state.set(QUEUED);
                schedule();
                return true;
            } catch (RuntimeException failed) {
                slot.fence = fenced();
                slot.state.set(GPU_OWNED);
                failureDetail = failed.toString();
                stopped = true;
                return false;
            }
        }
        return false;
    }

    public boolean contains(Lane lane, Stamp stamp, Area area) { return find(streams, lane, stamp, area, true, ignored -> true) != null; }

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
        var set = streams;
        return borrow(set, lane, find(set, lane, generation, null, false, samples));
    }

    private Image borrow(StreamSet set, Lane lane, Selection found) {
        if (found == null || !found.slot.state.compareAndSet(READY, DRAWING)) return null;
        var pixels = found.slot.pixels;
        if (streams == set && !set.retiring && target.fits(pixels.stamp, lane, false) && pixels == found.pixels) return new Image(found.slot);
        found.slot.state.set(READY);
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
                && samples.test(pixels.stamp.cameraSampleId())
                && (best == null || pixels.stamp.cameraSampleId() > best.pixels.stamp.cameraSampleId())) best = new Selection(slot, pixels);
        }
        return best;
    }

    private static void allocate(Slot slot, Lane lane, int width, int height) {
        if (slot.textures != null) return;
        int previous = glGetInteger(GL_TEXTURE_BINDING_2D), unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        slot.textures = new int[lane.formats.length];
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            for (int i = 0; i < slot.textures.length; i++) {
                boolean depth = lane.formats[i] == FrameLayout.Format.R32F;
                int texture = glGenTextures();
                slot.textures[i] = texture;
                glBindTexture(GL_TEXTURE_2D, texture);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexImage2D(GL_TEXTURE_2D, 0, depth ? GL_R32F : GL_RGBA8, width, height, 0,
                    depth ? GL_RED : GL_RGBA, depth ? GL_FLOAT : GL_UNSIGNED_BYTE, 0L);
            }
        } finally {
            glBindTexture(GL_TEXTURE_2D, previous);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private static void copyTextures(int[] source, int[] destination, int[] fbos, Area area, int height) {
        if (fbos[0] == 0) glGenFramebuffers(fbos);
        blit(source, destination, fbos, area, height, true);
    }

    private static void attach(int target, int texture) {
        glFramebufferTexture2D(target, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        if (glCheckFramebufferStatus(target) != GL_FRAMEBUFFER_COMPLETE) throw new IllegalStateException("Shared texture framebuffer incomplete");
    }

    /** The only copies are ROI blits between the capture, shared slot and local consumer slot. */
    private static void blit(int[] sources, int[] textures, int[] fbo, Area area, int height, boolean sourceTextures) {
        if (fbo[0] == 0) fbo[0] = glGenFramebuffers();
        int beforeRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING), beforeDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean clip = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
        int x = area.left(), y = height - area.bottom(), right = area.right(), top = height - area.top();
        try {
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_FRAMEBUFFER_SRGB);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[0]);
            if (sourceTextures) glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo[1]);
            for (int i = 0; i < sources.length; i++) {
                attach(GL_DRAW_FRAMEBUFFER, textures[i]);
                if (sourceTextures) {
                    attach(GL_READ_FRAMEBUFFER, sources[i]);
                    glBlitFramebuffer(x, y, right, top, x, y, right, top, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                } else {
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, sources[i]);
                    int readBuffer = glGetInteger(GL_READ_BUFFER);
                    try {
                        glReadBuffer(GL_COLOR_ATTACHMENT0);
                        glBlitFramebuffer(x, y, right, top, x, y, right, top, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                    } finally { glReadBuffer(readBuffer); }
                }
            }
        } finally {
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
            if (sourceTextures) glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, beforeRead);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, beforeDraw);
            if (clip) glEnable(GL_SCISSOR_TEST);
            if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
        }
    }

    private static long fenced() {
        long fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
        return fence;
    }

    private static boolean complete(long fence) {
        if (fence == 0) return true;
        int state = glClientWaitSync(fence, 0, 0);
        if (state == GL_WAIT_FAILED) throw new IllegalStateException("Shared texture GL fence failed");
        return state == GL_ALREADY_SIGNALED || state == GL_CONDITION_SATISFIED;
    }

    private static void unfence(Slot slot, int next) {
        if (slot.fence != 0) glDeleteSync(slot.fence);
        slot.fence = 0;
        slot.state.set(next);
    }

    public void releaseRenderObjects() {
        if (renderFbo[0] != 0) {
            glDeleteFramebuffers(renderFbo);
            renderFbo[0] = 0;
        }
    }

    public CompletableFuture<Void> closed() { return closed; }
    @Override public void close() { closing = true; }
}
