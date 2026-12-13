package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL32C.*;

/** Collects a native cross-boundary Screen on a transparent target. */
public final class ZoneOverlayPass implements AutoCloseable {
    private static ZoneOverlayPass activeScreen;
    private int color, depth, framebuffer, width, height;
    private boolean stencil;
    private int previousDraw = -1, previousRead, program, vao;
    private RenderTarget gameTarget;
    private int gameFramebuffer;
    private int srcRgb, dstRgb, srcAlpha, dstAlpha;
    private final int[] gameViewport = new int[4];

    void start(int width, int height, boolean clear) {
        start(width, height, clear, false);
    }

    void startScreen(RenderTarget game) {
        if (activeScreen != null) throw new IllegalStateException("Nested zone Screen capture");
        start(game.viewWidth, game.viewHeight, true, game.isStencilEnabled());
        gameTarget = game;
        gameFramebuffer = game.frameBufferId;
        glGetIntegerv(GL_VIEWPORT, gameViewport);
        glViewport(0, 0, width, height);
        // Forge overlays and mods can bind the main target again while drawing.
        game.frameBufferId = framebuffer;
        srcRgb = glGetInteger(GL_BLEND_SRC_RGB);
        dstRgb = glGetInteger(GL_BLEND_DST_RGB);
        srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA);
        dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
        activeScreen = this;
        applyBlend(true);
    }

    static boolean capturingScreen() { return activeScreen != null; }

    private void start(int width, int height, boolean clear, boolean stencil) {
        if (previousDraw != -1) throw new IllegalStateException("Nested zone overlay");
        previousDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        previousRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        try {
            if (this.width != width || this.height != height || this.stencil != stencil) {
                releaseTarget();
                allocate(width, height, stencil);
                clear = true;
            }
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            if (clear) clear(stencil);
        } catch (RuntimeException failed) {
            restore();
            throw failed;
        }
    }

    void restore() {
        if (previousDraw == -1) return;
        if (gameTarget != null) {
            if (gameTarget.frameBufferId == framebuffer) gameTarget.frameBufferId = gameFramebuffer;
            gameTarget = null;
            activeScreen = null;
            applyBlend(false);
            glViewport(gameViewport[0], gameViewport[1], gameViewport[2], gameViewport[3]);
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previousDraw);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, previousRead);
        previousDraw = -1;
    }

    public static void blendFunc(int src, int dst) {
        var hud = activeScreen;
        if (hud == null) glBlendFunc(src, dst);
        else hud.setBlend(src, dst, src, dst);
    }

    public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        var hud = activeScreen;
        if (hud == null) glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        else hud.setBlend(srcRgb, dstRgb, srcAlpha, dstAlpha);
    }

    public static void bindFramebuffer(int target, int buffer) {
        glBindFramebuffer(target, buffer);
        var hud = activeScreen;
        if (hud != null && target != GL_READ_FRAMEBUFFER) hud.applyBlend(buffer == hud.framebuffer);
    }

    private void setBlend(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        // Mojang caches the requested state. Restore that state when we leave the Screen target.
        this.srcRgb = srcRgb;
        this.dstRgb = dstRgb;
        this.srcAlpha = srcAlpha;
        this.dstAlpha = dstAlpha;
        applyBlend(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == framebuffer);
    }

    private void applyBlend(boolean hud) {
        if (!hud) {
            glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        } else if (srcRgb == GL_ZERO || srcRgb == GL_DST_COLOR && dstRgb == GL_ZERO) {
            // Destination-only filters need the composed world. They contribute no Screen coverage.
            glBlendFuncSeparate(GL_ZERO, GL_ONE, GL_ZERO, GL_ONE);
        } else if (dstRgb == GL_ONE) {
            // Glint and the nausea overlay add light without replacing the background.
            glBlendFuncSeparate(srcRgb, dstRgb, GL_ZERO, GL_ONE);
        } else {
            boolean premultiplied = srcRgb == GL_ONE && dstRgb == GL_ONE_MINUS_SRC_ALPHA;
            // This also gives the destination-inverting crosshair a normal textured foreground.
            glBlendFuncSeparate(premultiplied ? GL_ONE : GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        }
    }

    int nativeFramebuffer(int targetWidth, int targetHeight) {
        return width == targetWidth && height == targetHeight ? framebuffer : 0;
    }

    void copyToGame() {
        paint(color, width, height);
    }

    boolean paintScreenTexture(int source, int sourceWidth, int sourceHeight, RenderTarget target) {
        if (source == 0 || sourceWidth != target.viewWidth || sourceHeight != target.viewHeight) return false;
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        try {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
            paint(source, sourceWidth, sourceHeight);
            return true;
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
        }
    }

    private void paint(int source, int width, int height) {
        if (program == 0) prepareBlend();
        int original = glGetInteger(GL_CURRENT_PROGRAM), originalVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int unit = glGetInteger(GL_ACTIVE_TEXTURE);
        glActiveTexture(GL_TEXTURE0);
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int srcRgb = glGetInteger(GL_BLEND_SRC_RGB), dstRgb = glGetInteger(GL_BLEND_DST_RGB);
        int srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
        int eqRgb = glGetInteger(GL_BLEND_EQUATION_RGB), eqAlpha = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        boolean blend = glIsEnabledi(GL_BLEND, 0), testing = glIsEnabled(GL_DEPTH_TEST);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST), cull = glIsEnabled(GL_CULL_FACE), stencil = glIsEnabled(GL_STENCIL_TEST);
        boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var mask = memory.malloc(4);
            var viewport = memory.mallocInt(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            glGetIntegerv(GL_VIEWPORT, viewport);
            try {
                glColorMaski(0, true, true, true, true);
                glEnablei(GL_BLEND, 0);
                glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
                glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                glDisable(GL_DEPTH_TEST);
                glDisable(GL_SCISSOR_TEST);
                glDisable(GL_CULL_FACE);
                glDisable(GL_STENCIL_TEST);
                glDisable(GL_FRAMEBUFFER_SRGB);
                glBindVertexArray(vao);
                glUseProgram(program);
                glViewport(0, 0, width, height);
                glBindTexture(GL_TEXTURE_2D, source);
                glDrawArrays(GL_TRIANGLES, 0, 3);
            } finally {
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                if (blend) glEnablei(GL_BLEND, 0);
                else glDisablei(GL_BLEND, 0);
                if (testing) glEnable(GL_DEPTH_TEST);
                if (scissor) glEnable(GL_SCISSOR_TEST);
                else glDisable(GL_SCISSOR_TEST);
                if (cull) glEnable(GL_CULL_FACE);
                if (stencil) glEnable(GL_STENCIL_TEST);
                if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                glBlendEquationSeparate(eqRgb, eqAlpha);
                glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
                glBindVertexArray(originalVao);
                glUseProgram(original);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glBindTexture(GL_TEXTURE_2D, texture);
                glActiveTexture(unit);
            }
        }
    }

    private void allocate(int width, int height, boolean stencil) {
        try {
            color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
            depth = stencil ? texture(GL_DEPTH32F_STENCIL8, GL_DEPTH_STENCIL, GL_FLOAT_32_UNSIGNED_INT_24_8_REV, width, height)
                : texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, width, height);
            framebuffer = ZoneOpaquePass.framebuffer(color);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, stencil ? GL_DEPTH_STENCIL_ATTACHMENT : GL_DEPTH_ATTACHMENT,
                GL_TEXTURE_2D, depth, 0);
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("时区 Screen 深度附件不可用");
            this.width = width;
            this.height = height;
            this.stencil = stencil;
        } catch (RuntimeException failed) {
            releaseTarget();
            throw failed;
        }
    }

    private static int texture(int internal, int format, int type, int width, int height) {
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D), unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            return ZoneOpaquePass.texture(internal, format, type, width, height);
        } finally {
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private static void clear(boolean stencil) {
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var mask = memory.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            boolean scissor = glIsEnabled(GL_SCISSOR_TEST), depthWrite = glGetBoolean(GL_DEPTH_WRITEMASK);
            glDisable(GL_SCISSOR_TEST);
            glColorMaski(0, true, true, true, true);
            glDepthMask(true);
            glClearBufferfv(GL_COLOR, 0, memory.floats(0, 0, 0, 0));
            glClearBufferfv(GL_DEPTH, 0, memory.floats(1));
            if (stencil) {
                int front = glGetInteger(GL_STENCIL_WRITEMASK), back = glGetInteger(GL_STENCIL_BACK_WRITEMASK);
                glStencilMask(-1);
                glClearBufferiv(GL_STENCIL, 0, memory.ints(0));
                glStencilMaskSeparate(GL_FRONT, front);
                glStencilMaskSeparate(GL_BACK, back);
            }
            glDepthMask(depthWrite);
            glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
            if (scissor) glEnable(GL_SCISSOR_TEST);
        }
    }

    private void prepareBlend() {
        String fragment = """
            #version 150
            uniform sampler2D overlay;
            out vec4 color;
            void main() { color = texelFetch(overlay, ivec2(gl_FragCoord.xy), 0); }
            """;
        program = ZoneOpaquePass.program(fragment, "color");
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        glUseProgram(program);
        try {
            glUniform1i(glGetUniformLocation(program, "overlay"), 0);
        } finally { glUseProgram(previous); }
        vao = glGenVertexArrays();
    }

    private void releaseTarget() {
        glDeleteFramebuffers(framebuffer);
        glDeleteTextures(color);
        glDeleteTextures(depth);
        framebuffer = color = depth = width = height = 0;
    }

    @Override public void close() {
        restore();
        releaseTarget();
        glDeleteVertexArrays(vao);
        glDeleteProgram(program);
        vao = program = 0;
    }
}
