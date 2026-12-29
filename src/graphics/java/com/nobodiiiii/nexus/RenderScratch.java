package com.nobodiiiii.nexus;

import java.nio.*;
import java.util.ArrayList;

/** Scoped, thread-confined native buffers. LWJGL 2 asks for 16 value slots even for a four-value query. */
final class RenderScratch implements AutoCloseable {
    private static final ThreadLocal<RenderScratch> POOL = ThreadLocal.withInitial(RenderScratch::new);
    private final ArrayList<ByteBuffer> buffers = new ArrayList<>();
    private int next;
    private boolean busy;

    static RenderScratch open() {
        var scope = POOL.get();
        if (scope.busy) scope = new RenderScratch();
        scope.busy = true;
        return scope;
    }

    ByteBuffer malloc(int size) {
        int bytes = Math.max(16, size);
        if (next == buffers.size()) buffers.add(null);
        var buffer = buffers.get(next);
        if (buffer == null || buffer.capacity() < bytes) {
            buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
            buffers.set(next, buffer);
        }
        next++;
        return buffer.clear().limit(bytes);
    }

    IntBuffer mallocInt(int size) { return malloc(Math.max(16, size) * 4).asIntBuffer(); }
    FloatBuffer mallocFloat(int size) { return malloc(size * 4).asFloatBuffer().limit(size); }

    static IntBuffer ints(int... data) {
        return ByteBuffer.allocateDirect(data.length * 4).order(ByteOrder.nativeOrder()).asIntBuffer().put(data).flip();
    }

    @Override public void close() { next = 0; busy = false; }
}
