package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import java.util.ArrayDeque;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;

/** Render-thread diagnostics only. The driver receives no extra swaps or waits. */
final class ZoneFullscreenProbe implements AutoCloseable {
    // One fragment per 8x8 tile. Count a control column too, so a suppressed draw
    // cannot be mistaken for an all-black image. No image leaves the GPU.
    private static final String PROBE = """
        #version 150
        uniform sampler2D pixels;
        uniform ivec2 expected;
        out float marker;
        void main() {
            marker = 1.0;
            ivec2 base = ivec2(gl_FragCoord.xy) * 8;
            ivec2 size = textureSize(pixels, 0);
            if (size != expected) discard;
            if (base.x >= size.x) return;
            ivec2 end = min(base + 8, size);
            for (int y = base.y; y < end.y; ++y)
                for (int x = base.x; x < end.x; ++x)
                    if (any(greaterThan(texelFetch(pixels, ivec2(x,y), 0).rgb, vec3(0.0)))) return;
            discard;
        }
        """;
    private record Reading(String key, JsonObject data, int rows, int source, int back) {}
    private final ArrayDeque<Reading> pending = new ArrayDeque<>();
    private int program, expected, vao, copy, target, fbo, width, height;
    private long firstEpoch = -1, activeEpoch = -1, activated, lastSample;
    private int next;
    private static final int[] FOLLOW_MS = {0, 250, 1000, 2000};

    void beforeSwap(long epoch, UiGeometry geometry, ZoneLandingFrame incoming) {
        if (geometry == null) return;
        String phase;
        if (incoming != null && epoch != firstEpoch) {
            firstEpoch = epoch;
            phase = "BeforeFocus";
        } else if (epoch == activeEpoch && next < FOLLOW_MS.length
                && System.nanoTime() - activated >= FOLLOW_MS[next] * 1_000_000L) {
            phase = "Follow" + FOLLOW_MS[next++];
        } else return;
        sample(phase, epoch, geometry, incoming);
    }

    void beforeReswap(long epoch, UiGeometry geometry, ZoneLandingFrame frame) {
        sample("AtFocus", epoch, geometry, frame);
    }

    void arrived(long epoch) {
        activeEpoch = epoch;
        activated = System.nanoTime();
        next = 0;
    }

    private void sample(String phase, long epoch, UiGeometry geometry, ZoneLandingFrame frame) {
        String key = "zoneFullscreen" + phase;
        var data = new JsonObject();
        data.addProperty("epoch", epoch);
        data.addProperty("atMs", System.currentTimeMillis());
        int w = geometry.physicalWidth(), h = geometry.physicalHeight();
        data.addProperty("width", w);
        data.addProperty("height", h);
        try {
            var window = NativeGpuBridge.windowInfo();
            data.addProperty("mode", ZoneWindowHandoff.windowMode());
            var style = NativeGpuBridge.windowStyle();
            if (style != null) data.addProperty("win32", style.toString());
            if (window != null) data.addProperty("foreground", window.foreground());
            if (window == null || !window.visible() || window.iconic() || w <= 0 || h <= 0
                    || w != window.right() - window.left() || h != window.bottom() - window.top()
                    || frame != null && (frame.texture() <= 0 || frame.width() != w || frame.height() != h)) {
                data.addProperty("unavailable", "window_changed");
            } else if (!window.foreground() && frame == null) {
                data.addProperty("unavailable", "not_foreground");
            } else if (pending.size() >= 8 || GL15.glGetQueryi(GL_SAMPLES_PASSED, GL_CURRENT_QUERY) != 0) {
                data.addProperty("unavailable", "query_busy");
            } else {
                lastSample = System.nanoTime();
                issue(key, data, w, h, frame, window.foreground());
                return;
            }
        } catch (RuntimeException | LinkageError failure) {
            data.addProperty("unavailable", failure.toString());
        }
        ZoneRenderSession.diagnostic(key, data);
    }

    private void issue(String key, JsonObject data, int w, int h, ZoneLandingFrame frame, boolean focused) {
        int read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING), draw = ZoneNativeTarget.target();
        int active = GL11.glGetInteger(GL_ACTIVE_TEXTURE), shader = GL11.glGetInteger(GL_CURRENT_PROGRAM);
        int array = RenderGl.api.vertexArray(), unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        boolean clip = GL11.glIsEnabled(GL_SCISSOR_TEST), cull = GL11.glIsEnabled(GL_CULL_FACE);
        int cols = (w + 7) / 8, rows = (h + 7) / 8;
        try (var scratch = RenderScratch.open()) {
            var viewport = scratch.mallocInt(4);
            RenderGl.api.integers(GL_VIEWPORT, viewport);
            GL13.glActiveTexture(GL_TEXTURE0);
            int texture = GL11.glGetInteger(GL_TEXTURE_BINDING_2D);
            int sampler = RenderGl.api.samplers() ? GL11.glGetInteger(GL_SAMPLER_BINDING) : 0;
            int source = 0, back = 0;
            try {
                if (sampler != 0) GL33.glBindSampler(0, 0);
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                if (program == 0) {
                    program = ZoneOpaquePass.program(PROBE, "marker");
                    expected = GL20.glGetUniformLocation(program, "expected");
                    vao = GL30.glGenVertexArrays();
                }
                if (width != w || height != h) {
                    releaseImages();
                    copy = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
                    target = ZoneOpaquePass.texture(GL_R8, GL_RED, GL_UNSIGNED_BYTE, cols + 1, rows);
                    fbo = ZoneOpaquePass.framebuffer(target);
                    width = w;
                    height = h;
                }
                // Obscured pixels of a window need not be owned by its GL context.
                // Evaluate only the application texture until the foreground changes.
                if (focused) copyBack();
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
                GL11.glDisable(GL_SCISSOR_TEST);
                GL11.glDisable(GL_CULL_FACE);
                GL11.glViewport(0, 0, cols + 1, rows);
                GL20.glUseProgram(program);
                GL20.glUniform2i(expected, w, h);
                GL30.glBindVertexArray(vao);
                if (focused) back = count(copy);
                if (frame != null) source = count(frame.texture());
                data.addProperty("tiles", cols * rows);
                pending.add(new Reading(key, data, rows, source, back));
                source = back = 0;
            } finally {
                if (source != 0) GL15.glDeleteQueries(source);
                if (back != 0) GL15.glDeleteQueries(back);
                GL30.glBindVertexArray(array);
                GL20.glUseProgram(shader);
                GL11.glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                ZoneNativeTarget.restore(GL_CULL_FACE, cull);
                ZoneNativeTarget.restore(GL_SCISSOR_TEST, clip);
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                GL11.glBindTexture(GL_TEXTURE_2D, texture);
                if (sampler != 0) GL33.glBindSampler(0, sampler);
                GL13.glActiveTexture(active);
            }
        }
    }

    private void copyBack() {
        GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
        int buffer = GL11.glGetInteger(GL_READ_BUFFER);
        try {
            if (buffer != GL_BACK) GL11.glReadBuffer(GL_BACK);
            GL11.glBindTexture(GL_TEXTURE_2D, copy);
            GL11.glCopyTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height);
        } finally {
            if (buffer != GL_BACK) GL11.glReadBuffer(buffer);
        }
    }

    private static int count(int texture) {
        GL11.glBindTexture(GL_TEXTURE_2D, texture);
        int query = GL15.glGenQueries();
        GL15.glBeginQuery(GL_SAMPLES_PASSED, query);
        try { GL11.glDrawArrays(GL_TRIANGLES, 0, 3); }
        finally { GL15.glEndQuery(GL_SAMPLES_PASSED); }
        return query;
    }

    void poll() {
        while (!pending.isEmpty()) {
            var reading = pending.getFirst();
            int last = reading.source != 0 ? reading.source : reading.back;
            if (GL15.glGetQueryObjecti(last, GL_QUERY_RESULT_AVAILABLE) == 0) return;
            pending.removeFirst();
            if (reading.back != 0) result(reading, "backLit", reading.back);
            if (reading.source != 0) result(reading, "sourceLit", reading.source);
            ZoneRenderSession.diagnostic(reading.key, reading.data);
        }
        if (copy != 0 && System.nanoTime() - lastSample > 3_000_000_000L) releaseImages();
    }

    private static void result(Reading reading, String field, int query) {
        int value = GL15.glGetQueryObjecti(query, GL_QUERY_RESULT) - reading.rows;
        GL15.glDeleteQueries(query);
        if (value < 0 || value > reading.data.get("tiles").getAsInt()) reading.data.addProperty("unavailable", field);
        else reading.data.addProperty(field, value);
    }

    private void releaseImages() {
        if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        if (copy != 0) GL11.glDeleteTextures(copy);
        if (target != 0) GL11.glDeleteTextures(target);
        width = height = fbo = copy = target = 0;
    }

    @Override public void close() {
        for (var reading : pending) {
            if (reading.back != 0) GL15.glDeleteQueries(reading.back);
            if (reading.source != 0) GL15.glDeleteQueries(reading.source);
        }
        pending.clear();
        releaseImages();
        if (vao != 0) GL30.glDeleteVertexArrays(vao);
        if (program != 0) GL20.glDeleteProgram(program);
    }
}
