package com.nobodiiiii.nexus.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Fixed-width v1 JNI marshalling. The GL and polling threads each reuse their own direct buffers. */
public final class NativeGpuBridge {
    public static final int ABI = 1;
    public static final int OK = 0, PENDING = 1, BUSY = 2, BAD_ABI = -1, BAD_ARGUMENT = -2,
        UNSUPPORTED = -3, WRONG_ADAPTER = -4, DEVICE_LOST = -5, PEER_GONE = -6, STALE = -7, DRIVER_ERROR = -8;
    public static final int EXT = 1, WGL = 2, RGBA8 = 1, R32F = 2, DEPTH = 1, SCENE = 2, FINAL = 3;
    public static final int WINDOW_ALIGN = 1, WINDOW_ALLOW = 2, WINDOW_RAISE = 3, WINDOW_PARK = 4;
    public static final int WGL_COPY = 2, WGL_DIRECT_REGISTERED = 4;
    public static final int SLOTS = 3;
    private static final int DESC = 64, SHARE = 240, MAX = 4;
    private static final int SHARE_TAG = 0x3153474e;
    private static final ThreadLocal<Buffers> ARENA = ThreadLocal.withInitial(Buffers::new);

    private static final class Buffers {
        final ByteBuffer args = ByteBuffer.allocateDirect(SHARE).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer reply = ByteBuffer.allocateDirect(SHARE).order(ByteOrder.LITTLE_ENDIAN);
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

    public static boolean windowTransfer(WindowInfo peer, int action) {
        return invoke(19, peer.hwnd, peer.pid, action, null, null) == OK;
    }

    public static boolean windowKeyDown(int scan) { return invoke(20, 0, scan, 0, null, null) == 1; }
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

    static Result<View> begin(long stream, int slot, long cycle, boolean writer) {
        var data = header(ARENA.get().reply, 48);
        int status = (int) invoke(writer ? 6 : 9, stream, slot, cycle, null, data);
        if (status != OK) return new Result<>(status, null);
        int[] textures = new int[data.getInt(12)];
        for (int i = 0; i < textures.length; i++) textures[i] = data.getInt(16 + i * 4);
        return new Result<>(OK, new View(data.getInt(8), data.getLong(32), data.getLong(40), textures));
    }

    static int end(long stream, int slot, long cycle, boolean writer, boolean publish) {
        return (int) invoke(writer ? publish ? 7 : 8 : 10, stream, slot, cycle, null, null);
    }

    static int drop(long stream, int slot, long cycle) { return (int) invoke(11, stream, slot, cycle, null, null); }

    static Result<Completion> poll(long stream, boolean gl) {
        var data = header(ARENA.get().reply, 96);
        int status = (int) invoke(gl ? 13 : 12, stream, 0, 0, null, data);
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
