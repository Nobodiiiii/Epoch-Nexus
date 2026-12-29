package com.nobodiiiii.nexus;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL33.GL_TIMESTAMP;
import static org.lwjgl.opengl.GL33.glGetQueryObjectui64;
import static org.lwjgl.opengl.GL33.glQueryCounter;

/** Sample the hidden world's GPU timeline without blocking or nesting other mods' elapsed queries. */
final class ZoneRenderTimer implements AutoCloseable {
    private int start, end, frames;
    private boolean recording, pending;
    private ZoneFrameSync.Config measured;

    void begin(ZoneFrameSync.Config config) {
        if (!Features.DETAILS || (frames++ & 15) != 0) return;
        if (start == 0) {
            if (!RenderGl.api.timers()) return;
            start = glGenQueries();
            end = glGenQueries();
        }
        if (pending) {
            if (glGetQueryObjecti(end, GL_QUERY_RESULT_AVAILABLE) == 0) return;
            long elapsed = glGetQueryObjectui64(end, GL_QUERY_RESULT) - glGetQueryObjectui64(start, GL_QUERY_RESULT);
            var sync = ZoneRenderSession.frames();
            if (sync != null) sync.renderTime(measured, elapsed);
            pending = false;
        }
        measured = config;
        glQueryCounter(start, GL_TIMESTAMP);
        recording = true;
    }

    void finish() {
        if (!recording) return;
        glQueryCounter(end, GL_TIMESTAMP);
        pending = true;
        recording = false;
    }

    @Override public void close() {
        if (start != 0) glDeleteQueries(start);
        if (end != 0) glDeleteQueries(end);
        start = end = frames = 0;
        pending = recording = false;
        measured = null;
    }
}
