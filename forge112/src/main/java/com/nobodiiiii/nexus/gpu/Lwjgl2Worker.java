package com.nobodiiiii.nexus.gpu;

import org.lwjgl.LWJGLException;
import org.lwjgl.opengl.*;
import static org.lwjgl.opengl.GL32.*;

/** Stock Forge 1.12 runs with a Display and LWJGL 2 GLsync objects. */
public final class Lwjgl2Worker implements FrameWorker {
    private final Pbuffer surface;

    public Lwjgl2Worker(Drawable owner) throws LWJGLException {
        surface = new Pbuffer(1, 1, new PixelFormat().withDepthBits(24), owner);
    }

    @Override public void bind() throws LWJGLException { surface.makeCurrent(); }
    @Override public void release() throws LWJGLException { surface.releaseContext(); }
    @Override public void destroy() { surface.destroy(); }

    @Override public Fence insert() { return insertFence(); }
    public static Fence insertFence() {
        final GLSync value = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (value == null) throw new IllegalStateException("GL sync unavailable");
        return new Fence() {
            @Override public void waitGpu() { glWaitSync(value, 0, GL_TIMEOUT_IGNORED); }
            @Override public boolean await(long nanos) { return FrameWorker.signaled(glClientWaitSync(value, 0, nanos)); }
            @Override public void delete() { glDeleteSync(value); }
        };
    }
}
