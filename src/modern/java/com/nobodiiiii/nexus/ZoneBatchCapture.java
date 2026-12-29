package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.ScissorRect;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;
import static org.lwjgl.opengl.GL33C.glBindSampler;

/**
 * For terrain backends with no per-section draw callback. Keep their draw calls,
 * sorting and depth tests intact. A transparent-black color attachment collects
 * premultiplied RGB and alpha, sharing the native target's depth attachment.
 * Only the nearest written Z survives the backend's own layer resolve.
 */
final class ZoneBatchCapture implements AutoCloseable {
    private static final String PRESENT = """
        #version 150
        uniform sampler2D batch;
        out vec4 color;
        void main() { color = texelFetch(batch, ivec2(gl_FragCoord.xy), 0); }
        """;
    private int width, height, color, fbo, depth, previous = -1, vao, present;
    private ScissorRect area;
    private final DrawState state = new DrawState();

    // Valid only for the contiguous Nexus quad and its sheet resolve. Any
    // externally supplied draw gets a fresh state query in the pass itself.
    static final class DrawState {
        int program, srcRgb, dstRgb, srcAlpha, dstAlpha, eqRgb, eqAlpha;
        boolean depthTest, blend;

        void capture() {
            program = glGetInteger(GL_CURRENT_PROGRAM);
            depthTest = glIsEnabled(GL_DEPTH_TEST);
            blend = glIsEnabledi(GL_BLEND, 0);
            srcRgb = glGetInteger(GL_BLEND_SRC_RGB);
            dstRgb = glGetInteger(GL_BLEND_DST_RGB);
            srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA);
            dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
            eqRgb = glGetInteger(GL_BLEND_EQUATION_RGB);
            eqAlpha = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        }
    }

    boolean redirect(int target, int nativeDepth, int w, int h) {
        return redirect(target, nativeDepth, w, h, null);
    }

    boolean redirect(int target, int nativeDepth, int w, int h, ScissorRect bounds) {
        if (previous >= 0 || nativeDepth <= 0 || w <= 0 || h <= 0
            || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != target) return false;
        try {
            if (width != w || height != h) allocate(w, h);
            else glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
            if (depth != nativeDepth) {
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, nativeDepth, 0);
                if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                    depth = 0;
                    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
                    return false;
                }
                depth = nativeDepth;
            }
            // Round out to complete sheet footprints in bottom-left GL coordinates.
            // The last sample on an odd-sized grid can fetch the final native pixel.
            area = bounds == null ? null : new ScissorRect(bounds.left & ~1, Math.max(0, h - ((h - bounds.top + 1) & ~1)),
                Math.min(w, (bounds.right + 1) & ~1), h - ((h - bounds.bottom) & ~1));
            clear();
            previous = target;
            return true;
        } finally {
            if (previous < 0) glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
        }
    }

    private void allocate(int w, int h) {
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            releaseTarget();
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            color = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
            fbo = ZoneOpaquePass.framebuffer(color);
            width = w;
            height = h;
        } finally {
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private void clear() {
        // Direct texture clears ignore framebuffer masks and scissor. Unbounded
        // backend batches still inherit the renderer's current scissor.
        var caps = org.lwjgl.opengl.GL.getCapabilities();
        if (caps.OpenGL44 || caps.GL_ARB_clear_texture) {
            if (area != null) {
                org.lwjgl.opengl.GL44C.glClearTexSubImage(color, 0, area.left, height - area.bottom, 0,
                    area.right - area.left, area.bottom - area.top, 1, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)null);
                return;
            }
            if (!glIsEnabled(GL_SCISSOR_TEST)) {
                org.lwjgl.opengl.GL44C.glClearTexImage(color, 0, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)null);
                return;
            }
        }
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var mask = memory.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            glColorMaski(0, true, true, true, true);
            try {
                var zero = memory.floats(0, 0, 0, 0);
                clipped(area, false, () -> glClearBufferfv(GL_COLOR, 0, zero));
            } finally {
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
            }
        }
    }

    void restore() {
        if (previous < 0) return;
        // This FBO is private. Keep its depth attachment across batches until
        // the native target changes or the capture is released on reload.
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
        previous = -1;
        area = null;
    }

    boolean finish(ZoneTranslucentPass pass, boolean visible) {
        return finish(pass, visible, false, false);
    }

    boolean finish(ZoneTranslucentPass pass, boolean visible, boolean trusted, boolean alreadyCollected) {
        if (previous < 0) return false;
        // External code can rebind the draw target. Check both sides of the
        // callback, never infer current GL state from the previous batch.
        boolean stillBound = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == fbo;
        var bounds = area;
        restore();
        if (!stillBound) return false;
        // The native actor batch wrote the game's actual depth. Its full-size color
        // belongs in the native foreground, but must not enter the fragment list twice.
        if (visible || !alreadyCollected) resolve(alreadyCollected ? null : pass, color, depth, visible, trusted, bounds);
        return true;
    }

    // Fabulous already owns a transparent target. Read it in place without
    // redirecting or compositing it a second time.
    void resolve(ZoneTranslucentPass pass, int rgba, int windowDepth, boolean visible) {
        resolve(pass, rgba, windowDepth, visible, false);
    }

    void resolve(ZoneTranslucentPass pass, int rgba, int windowDepth, boolean visible, boolean trusted) {
        resolve(pass, rgba, windowDepth, visible, trusted, null);
    }

    private void resolve(ZoneTranslucentPass pass, int rgba, int windowDepth, boolean visible, boolean trusted, ScissorRect bounds) {
        int vertex = glGetInteger(GL_VERTEX_ARRAY_BINDING), active = glGetInteger(GL_ACTIVE_TEXTURE);
        boolean samplerObjects = RenderGl.api.samplers();
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var textures = memory.mallocInt(2);
            var samplers = memory.mallocInt(2);
            int units = pass == null ? 1 : 2;
            for (int i = 0; i < units; i++) {
                glActiveTexture(GL_TEXTURE0 + i);
                textures.put(i, glGetInteger(GL_TEXTURE_BINDING_2D));
                if (samplerObjects) {
                    samplers.put(i, glGetInteger(GL_SAMPLER_BINDING));
                    if (samplers.get(i) != 0) glBindSampler(i, 0);
                }
                glBindTexture(GL_TEXTURE_2D, i == 0 ? rgba : windowDepth);
            }
            try {
                if (vao == 0) vao = glGenVertexArrays();
                glBindVertexArray(vao);
                if (visible) {
                    state.capture();
                    clipped(bounds, true, this::present);
                }
                if (pass != null) pass.drawBatch(trusted, bounds, visible ? state : null);
            } finally {
                glBindVertexArray(vertex);
                for (int i = 0; i < units; i++) {
                    glActiveTexture(GL_TEXTURE0 + i);
                    glBindTexture(GL_TEXTURE_2D, textures.get(i));
                    if (samplerObjects && samplers.get(i) != 0) glBindSampler(i, samplers.get(i));
                }
                glActiveTexture(active);
            }
        }
    }

    private void clipped(ScissorRect bounds, boolean nativeClip, Runnable operation) {
        if (bounds == null) { operation.run(); return; }
        try (var memory = MemoryStack.stackPush()) {
            boolean enabled = glIsEnabled(GL_SCISSOR_TEST);
            var old = memory.mallocInt(4);
            glGetIntegerv(GL_SCISSOR_BOX, old);
            int x = bounds.left, y = height - bounds.bottom, right = bounds.right, top = height - bounds.top;
            if (nativeClip && enabled) {
                x = Math.max(x, old.get(0));
                y = Math.max(y, old.get(1));
                right = Math.min(right, old.get(0) + old.get(2));
                top = Math.min(top, old.get(1) + old.get(3));
            }
            if (right <= x || top <= y) return;
            glEnable(GL_SCISSOR_TEST);
            glScissor(x, y, right-x, top-y);
            try { operation.run(); }
            finally {
                glScissor(old.get(0), old.get(1), old.get(2), old.get(3));
                if (!enabled) glDisable(GL_SCISSOR_TEST);
            }
        }
    }

    // Preserve the live image outside the peer crop as well as pixels rejected
    // by world ownership. Never redraw the geometry or round-trip through the CPU.
    private void present() {
        if (present == 0) present = ZoneOpaquePass.program(PRESENT, "color");
        try {
            glUseProgram(present);
            glDisable(GL_DEPTH_TEST);
            glEnablei(GL_BLEND, 0);
            glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glDrawArrays(GL_TRIANGLES, 0, 3);
        } finally {
            glUseProgram(state.program);
            glBlendEquationSeparate(state.eqRgb, state.eqAlpha);
            glBlendFuncSeparate(state.srcRgb, state.dstRgb, state.srcAlpha, state.dstAlpha);
            if (!state.blend) glDisablei(GL_BLEND, 0);
            if (state.depthTest) glEnable(GL_DEPTH_TEST);
        }
    }

    private void releaseTarget() {
        glDeleteFramebuffers(fbo);
        glDeleteTextures(color);
        width = height = color = fbo = depth = 0;
    }

    @Override public void close() {
        restore();
        releaseTarget();
        glDeleteVertexArrays(vao);
        glDeleteProgram(present);
        vao = present = 0;
    }
}
