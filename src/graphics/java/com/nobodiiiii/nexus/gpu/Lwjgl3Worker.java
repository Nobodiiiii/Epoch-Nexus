package com.nobodiiiii.nexus.gpu;

import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL32C.*;

/** Shared fence operations. Context creation is supplied by the active window backend. */
public abstract class Lwjgl3Worker implements FrameWorker {
    protected abstract void current(boolean bind);

    @Override public final void bind() {
        current(true);
        GL.createCapabilities();
    }
    @Override public final void release() {
        GL.setCapabilities(null);
        current(false);
    }

    private record Sync(long value) implements Fence {
        @Override public void waitGpu() { glWaitSync(value, 0, GL_TIMEOUT_IGNORED); }
        @Override public boolean await(long nanos) { return FrameWorker.signaled(glClientWaitSync(value, 0, nanos)); }
        @Override public void delete() { glDeleteSync(value); }
    }
    @Override public Fence insert() { return insertFence(); }
    public static Fence insertFence() {
        long value = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (value == 0) throw new IllegalStateException("GL sync unavailable");
        return new Sync(value);
    }
}
