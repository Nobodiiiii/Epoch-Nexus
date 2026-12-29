package com.nobodiiiii.nexus.gpu;

import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Fixed-width JNI marshalling. The GL and polling threads each reuse their own direct buffers. */
public final class NativeGpuBridge {
    public static final int ABI = 2;
    public static final int OK = 0, PENDING = 1, BUSY = 2, BAD_ABI = -1, BAD_ARGUMENT = -2,
        UNSUPPORTED = -3, WRONG_ADAPTER = -4, DEVICE_LOST = -5, PEER_GONE = -6, STALE = -7, DRIVER_ERROR = -8;
    public static final int EXT = 1, WGL = 2, RGBA8 = 1, R32F = 2, DEPTH = 1, SCENE = 2, FINAL = 3;
    public static final int WINDOW_ALIGN = 1, WINDOW_ALLOW = 2, WINDOW_RAISE = 3, WINDOW_PARK = 4, WINDOW_PASS = 5;
    public static final int WGL_COPY = 2, WGL_DIRECT_REGISTERED = 4;
    public static final int SLOTS = 3;
    public static final int SYNC_CAMERA = 0, SYNC_SCENE = 1;
    private static final int DESC = 64, SHARE = 240, SYNC_SHARE = 64, MAX = 4;
    private static final int SHARE_TAG = 0x3153474e, SYNC_TAG = 0x3159534e;
    private static final ThreadLocal<Buffers> ARENA = ThreadLocal.withInitial(Buffers::new);

    private static final class Buffers {
        final ByteBuffer args = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer reply = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN);
    }

    public record Result<T>(int status, T data) {}
    public record Clock(long qpc, long frequency) {}
    public record WindowInfo(long hwnd, int pid, int flags, int left, int top, int right, int bottom) {
        public WindowInfo {
            if (hwnd == 0 || pid <= 0 || (flags & ~7) != 0)
                throw new IllegalArgumentException("Invalid window identity");
        }
        public boolean visible() { return (flags & 1) != 0; }
        public boolean iconic() { return (flags & 2) != 0; }
        public boolean foreground() { return (flags & 4) != 0; }
        public boolean aligned(WindowInfo other) {
            return left == other.left && top == other.top && right == other.right && bottom == other.bottom;
        }
    }

    public static WindowInfo windowInfo() {
        var data = header(ARENA.get().reply, 40);
        return invoke(18, 0, 0, 0, null, data) != OK ? null : new WindowInfo(data.getLong(8), data.getInt(16),
            data.getInt(20), data.getInt(24), data.getInt(28), data.getInt(32), data.getInt(36));
    }

    public record WindowStyle(int style, int extended) {
        public boolean popup() { return (style & 0x80000000) != 0; }
        @Override public String toString() {
            return "style=0x" + Integer.toHexString(style) + " exStyle=0x" + Integer.toHexString(extended)
                + " popup=" + popup() + " topmost=" + ((extended & 8) != 0);
        }
    }

    public static WindowStyle windowStyle() {
        if (!GpuBridgeLoader.available()) return null;
        var data = ARENA.get().reply;
        return invoke(49, 0, 0, 0, null, data) == OK ? new WindowStyle(data.getInt(0), data.getInt(4)) : null;
    }

    public static boolean popupCurrent(boolean popup) {
        return onWindowThread(() -> invoke(50, 0, popup ? 1 : 0, 0, null, null) == OK);
    }

    private static volatile Executor windowThread;

    /** A split render/event backend supplies a synchronous executor on its window owner. */
    public static void windowThread(Executor executor) { windowThread = executor; }

    static boolean onWindowThread(BooleanSupplier operation) {
        var dispatch = windowThread;
        if (dispatch == null) return operation.getAsBoolean();
        if (invoke(24, 0, 1, 0, null, null) != OK) return false;
        try {
            boolean[] result = new boolean[1];
            dispatch.execute(() -> result[0] = operation.getAsBoolean());
            return result[0];
        } finally {
            invoke(24, 0, 0, 0, null, null);
        }
    }

    public static boolean windowTransfer(WindowInfo peer, int action) {
        return onWindowThread(() -> invoke(19, peer.hwnd, peer.pid, action, null, null) == OK);
    }

    public static boolean showCurrentWindow() {
        return onWindowThread(() -> invoke(22, 0, 0, 0, null, null) == OK);
    }
    public static boolean borderlessCurrent(boolean on, int x, int y, int width, int height) {
        var data = ARENA.get().args;
        data.clear().putInt(x).putInt(y).putInt(width).putInt(height);
        return onWindowThread(() -> invoke(23, 0, on ? 1 : 0, 0, data, null) == OK);
    }

    public static boolean windowKeyDown(int scan) {
        return onWindowThread(() -> invoke(20, 0, scan, 0, null, null) == 1);
    }

    /** One synchronous SDL dispatch for a single snapshot of the movement bindings. */
    public static int movementMask(int[] scans) {
        if (scans.length != 7) throw new IllegalArgumentException("Expected seven movement bindings");
        int[] mask = {0};
        boolean sampled = onWindowThread(() -> {
            for (int i = 0; i < scans.length; ++i) {
                int scan = scans[i];
                if (scan <= 0 || scan > 0x1ff) continue;
                long state = invoke(20, 0, scan, 0, null, null);
                if (state < 0) return false;
                if (state == 1) mask[0] |= 1 << i;
            }
            return true;
        });
        return sampled ? mask[0] : 0;
    }
    public record Identity(int pid, long created) {
        public Identity {
            if (pid <= 0 || created <= 0) throw new IllegalArgumentException("Invalid GPU peer identity");
        }
    }
    public record Caps(int backends, int formats, long luid, long frequency) {}
    public record Descriptor(int backend, int lane, int width, int height, int[] formats, long luid, long generation) {
        public Descriptor {
            if (backend < 0 || backend > WGL || lane < DEPTH || lane > FINAL || width < 1 || width > 8192
                || height < 1 || height > 8192 || formats.length < 1 || formats.length > MAX || generation <= 0)
                throw new IllegalArgumentException("Invalid GPU stream dimensions or generation");
            formats = formats.clone();
            for (int format : formats) if (format != RGBA8 && format != R32F) throw new IllegalArgumentException("Invalid GPU plane format");
        }
        @Override public int[] formats() { return formats.clone(); }
        public Descriptor backend(int selected, long adapter) { return new Descriptor(selected, lane, width, height, formats, adapter, generation); }
    }
    public record View(int slot, long cycle, long generation, int[] textures) {}
    public record Completion(long generation, long[] ready, long[] released, int hresult, int flags, long qpc) {}
    public record Stats(int status, int hresult, long submitted, long ready, long consumed, long busy,
                        long bridgeCopies, long deviceLosses, long maxCallQpc) {}

    /** Authenticated channel payload. Each recipient imports this offer at most once per lane generation. */
    public static final class Offer {
        public final Identity target;
        public final int backend, slots, planes;
        public final long generation, luid;
        private final long[] textures, ready, released;

        private Offer(ByteBuffer data) {
            int pid = data.getInt(), selector = data.getInt();
            generation = data.getLong();
            luid = data.getLong();
            target = new Identity(pid, data.getLong());
            backend = selector;
            slots = data.getInt();
            planes = data.getInt();
            if ((backend != EXT && backend != WGL) || slots != SLOTS || planes < 1 || planes > MAX || generation <= 0 || luid == 0)
                throw new IllegalArgumentException("Invalid GPU share layout");
            textures = longs(data, MAX * MAX);
            ready = longs(data, MAX);
            released = longs(data, MAX);
            for (int i = 0; i < MAX; i++) {
                checkHandle(ready[i], i < slots);
                checkHandle(released[i], i < slots);
                for (int j = 0; j < MAX; j++) checkHandle(textures[i * MAX + j], i < slots && j < planes);
            }
        }

        private static void checkHandle(long handle, boolean present) {
            if (present ? handle == 0 || (handle & 3) != 0 : handle != 0)
                throw new IllegalArgumentException("Invalid GPU share handle shape");
        }

        public byte[] encode() {
            var data = ByteBuffer.allocate(SHARE).order(ByteOrder.LITTLE_ENDIAN);
            data.putInt(SHARE_TAG).putInt(ABI);
            write(data);
            return data.array();
        }

        public static Offer decode(byte[] encoded) {
            if (encoded.length != SHARE) throw new IllegalArgumentException("Invalid GPU offer length");
            var data = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
            if (data.getInt() != SHARE_TAG || data.getInt() != ABI) throw new IllegalArgumentException("Invalid GPU offer version");
            return new Offer(data);
        }

        private void write(ByteBuffer targetBuffer) {
            targetBuffer.putInt(target.pid).putInt(backend).putLong(generation).putLong(luid).putLong(target.created)
                .putInt(slots).putInt(planes);
            for (long handle : textures) targetBuffer.putLong(handle);
            for (long handle : ready) targetBuffer.putLong(handle);
            for (long handle : released) targetBuffer.putLong(handle);
        }

        public boolean matches(Descriptor desc, Identity receiver) {
            return backend == desc.backend && generation == desc.generation && luid == desc.luid
                && planes == desc.formats.length && target.equals(receiver);
        }
    }

    private static native long invoke(int operation, long stream, long first, long second, ByteBuffer in, ByteBuffer out);

    public static int abiVersion() { return (int) invoke(0, 0, 0, 0, null, null); }

    public static Clock clock() {
        var data = ARENA.get().reply;
        int status = (int) invoke(1, 0, 0, 0, null, data);
        if (status != OK) throw new IllegalStateException("Native QPC unavailable " + status);
        return new Clock(data.getLong(0), data.getLong(8));
    }

    public static boolean sameUserProcess(int pid, long startedUnixMillis) {
        return pid > 0 && startedUnixMillis > 0 && invoke(21, 0, pid, startedUnixMillis, null, null) == 1;
    }

    public static Identity identity() {
        var data = ARENA.get().reply;
        int status = (int) invoke(17, 0, 0, 0, null, data);
        if (status != OK) throw new IllegalStateException("Native process identity unavailable " + status);
        return new Identity(Math.toIntExact(data.getLong(0)), data.getLong(8));
    }

    public static Result<Caps> probe() {
        var data = header(ARENA.get().reply, 32);
        int status = (int) invoke(2, 0, 0, 0, null, data);
        return new Result<>(status, new Caps(data.getInt(8), data.getInt(12), data.getLong(16), data.getLong(24)));
    }

    private static ByteBuffer descriptor(Descriptor desc) {
        ByteBuffer data = header(ARENA.get().args, DESC);
        data.putInt(desc.backend).putInt(desc.lane).putInt(desc.width).putInt(desc.height).putInt(SLOTS).putInt(desc.formats.length);
        for (int i = 0; i < MAX; i++) data.putInt(i < desc.formats.length ? desc.formats[i] : 0);
        return data.putLong(desc.luid).putLong(desc.generation);
    }

    public static long openProducer(Descriptor desc) { return invoke(3, 0, 0, 0, descriptor(desc), null); }

    public static Result<Offer> exportTo(long stream, Identity peer) {
        var data = header(ARENA.get().reply, SHARE);
        int status = (int) invoke(4, stream, peer.pid, peer.created, null, data);
        return new Result<>(status, status == OK ? new Offer(data.position(8)) : null);
    }

    public static long openConsumer(Descriptor desc, Offer offer) {
        var data = header(ARENA.get().reply, SHARE);
        offer.write(data);
        return invoke(5, 0, 0, 0, descriptor(desc), data);
    }

    static Result<View> begin(long stream, int slot, long cycle, boolean writer, boolean announced, Area area, int planes) {
        var buffers = ARENA.get();
        var data = header(buffers.reply, 48);
        ByteBuffer crop = area == null ? null : buffers.args.clear().putInt(area.left()).putInt(area.top())
            .putInt(area.right()).putInt(area.bottom()).putInt(planes);
        int status = (int) invoke(writer ? 6 : announced ? 33 : 9, stream, slot, cycle, crop, data);
        if (status != OK) return new Result<>(status, null);
        int[] textures = new int[data.getInt(12)];
        for (int i = 0; i < textures.length; i++) textures[i] = data.getInt(16 + i * 4);
        return new Result<>(OK, new View(data.getInt(8), data.getLong(32), data.getLong(40), textures));
    }

    static int end(long stream, int slot, long cycle, boolean writer, boolean publish) {
        return (int) invoke(writer ? publish ? 7 : 8 : 10, stream, slot, cycle, null, null);
    }

    static int drop(long stream, int slot, long cycle) { return (int) invoke(11, stream, slot, cycle, null, null); }

    // Private to the owning GL worker. Published Completion snapshots keep independent arrays.
    static final class Collector {
        private final ByteBuffer data = ByteBuffer.allocateDirect(96).order(ByteOrder.LITTLE_ENDIAN);
        long generation() { return data.getLong(8); }
        long ready(int slot) { return data.getLong(16 + slot * 8); }
        long released(int slot) { return data.getLong(48 + slot * 8); }
        long qpc() { return data.getLong(88); }
    }

    static int collect(long stream, Collector target) {
        return (int) invoke(13, stream, 0, 0, null, header(target.data, 96));
    }

    static Result<Completion> poll(long stream) {
        var data = header(ARENA.get().reply, 96);
        int status = (int) invoke(12, stream, 0, 0, null, data);
        if (status < 0 || status == BUSY) return new Result<>(status, null);
        long generation = data.getLong(8);
        data.position(16);
        return new Result<>(status, new Completion(generation, longs(data, MAX), longs(data, MAX),
            data.getInt(80), data.getInt(84), data.getLong(88)));
    }

    static int observeDevice(long stream) {
        return (int) invoke(12, stream, 0, 0, null, header(ARENA.get().reply, 96));
    }

    static Result<Stats> stats(long stream) {
        var data = header(ARENA.get().reply, 72);
        int status = (int) invoke(14, stream, 0, 0, null, data);
        return new Result<>(status, status == OK ? new Stats(data.getInt(8), data.getInt(12), data.getLong(16), data.getLong(24),
            data.getLong(32), data.getLong(40), data.getLong(48), data.getLong(56), data.getLong(64)) : null);
    }

    public static final class SyncOffer {
        public final Identity target;
        public final boolean terrain;
        private final long mapping, cam01, cam10, scene01, scene10;

        private SyncOffer(ByteBuffer data) {
            int pid = data.getInt();
            int kind = data.getInt();
            if (kind != 0 && kind != 1) throw new IllegalArgumentException("Invalid sync channel kind");
            terrain = kind == 1;
            target = new Identity(pid, data.getLong());
            mapping = data.getLong();
            cam01 = data.getLong();
            cam10 = data.getLong();
            scene01 = data.getLong();
            scene10 = data.getLong();
            if (mapping == 0 || cam01 == 0 || cam10 == 0 || scene01 == 0 || scene10 == 0)
                throw new IllegalArgumentException("Invalid sync share handles");
        }

        public byte[] encode() {
            var data = ByteBuffer.allocate(SYNC_SHARE).order(ByteOrder.LITTLE_ENDIAN);
            data.putInt(SYNC_TAG).putInt(ABI);
            write(data);
            return data.array();
        }

        public static SyncOffer decode(byte[] encoded) {
            if (encoded.length != SYNC_SHARE) throw new IllegalArgumentException("Invalid sync offer length");
            var data = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
            if (data.getInt() != SYNC_TAG || data.getInt() != ABI) throw new IllegalArgumentException("Invalid sync offer version");
            return new SyncOffer(data);
        }

        private void write(ByteBuffer out) {
            out.putInt(target.pid).putInt(terrain ? 1 : 0).putLong(target.created)
                .putLong(mapping).putLong(cam01).putLong(cam10).putLong(scene01).putLong(scene10);
        }
    }

    public static long syncOpen() { return invoke(25, 0, 0, 0, null, null); }

    static long openMethods(ByteBuffer offer) { return invoke(44, 0, 0, 0, null, offer); }
    static long joinMethods(ByteBuffer offer, int pid, long started) {
        return invoke(45, 0, pid, started, offer, null);
    }
    static int transferMethods(long id, ByteBuffer data, int size, boolean write) {
        return (int) (write ? invoke(46, id, size, 0, data, null) : invoke(47, id, size, 0, null, data));
    }
    static void methodsEof(long id) { invoke(48, id, 0, 0, null, null); }

    /** Independent, anonymous terrain mapping. Transfer and close it like a sync channel. */
    public static long terrainOpen() { return invoke(34, 0, 0, 0, null, null); }

    /**
     * 0 mark column, 1 merge a 16-long region, 2 invalidate, 3 set gate, 4 claim,
     * 5 drain x/z pairs, 6 read gate, 7 mark guest carrier, 8 reserve a half-open rectangle.
     * Buffers start at offset zero. Their positions are not advanced by JNI.
     */
    public static long terrain(long id, int op, int x, int z, long value, ByteBuffer data) {
        if (op < 0 || op > 8) return BAD_ARGUMENT;
        if ((op == 1 || op == 5) && (data == null || !data.isDirect() || data.order() != ByteOrder.LITTLE_ENDIAN
                || op == 5 && data.isReadOnly())) return BAD_ARGUMENT;
        return invoke(35 + op, id, ((long)x << 32) | (z & 0xffffffffL), value,
            op == 1 ? data : null, op == 5 ? data : null);
    }

    public static Result<SyncOffer> syncExport(long sync, Identity peer) {
        var data = header(ARENA.get().reply, SYNC_SHARE);
        int status = (int) invoke(26, sync, peer.pid, peer.created, null, data);
        return new Result<>(status, status == OK ? new SyncOffer(data.position(8)) : null);
    }

    public static long syncImport(SyncOffer offer) {
        var data = header(ARENA.get().args, SYNC_SHARE);
        offer.write(data);
        return invoke(27, 0, 0, 0, data, null);
    }

    public static long syncWrite(long sync, int channel, ByteBuffer payload, int length) {
        return invoke(28, sync, channel, length, payload, null);
    }

    public static long syncRead(long sync, int channel, long lastSeq, ByteBuffer out) {
        return invoke(29, sync, channel, lastSeq, null, out);
    }

    public static int syncWait(long sync, int timeoutMs) {
        return (int) invoke(30, sync, timeoutMs, 0, null, null);
    }

    public static int syncWriteInFlight(long sync, long sampleId, long epoch) {
        long tagged = (1L << 63) | (sampleId & 0x7fffffffffffffffL);
        return (int) invoke(31, sync, tagged, epoch, null, null);
    }

    public static boolean syncReadInFlight(long sync, long[] out) {
        var data = ARENA.get().reply;
        if (invoke(31, sync, 0, 0, null, data) != OK) return false;
        out[0] = data.getLong(0);
        out[1] = data.getLong(8);
        return true;
    }

    public static int syncClose(long sync) {
        return (int) invoke(32, sync, 0, 0, null, null);
    }

    static int retire(long stream) { return (int) invoke(15, stream, 0, 0, null, null); }
    static int closeGl(long stream) { return (int) invoke(16, stream, 0, 0, null, null); }

    private static ByteBuffer header(ByteBuffer buffer, int size) {
        return buffer.clear().putInt(size).putInt(ABI);
    }

    private static long[] longs(ByteBuffer data, int count) {
        long[] values = new long[count];
        for (int i = 0; i < count; i++) values[i] = data.getLong();
        return values;
    }

    private NativeGpuBridge() {}
}
