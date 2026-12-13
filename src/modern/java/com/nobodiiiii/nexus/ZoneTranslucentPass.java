package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import net.minecraft.core.BlockPos;
import org.lwjgl.system.MemoryStack;

import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL32C.*;

/** Draws the ordered native transparent geometry into premultiplied offscreen planes. */
final class ZoneTranslucentPass implements AutoCloseable {
    private final Map<Integer, ZoneTranslucentShader> programs = new HashMap<>();
    private final Map<Integer, ZoneTranslucentShader> boxPrograms = new HashMap<>();
    private Map<Integer, ZoneTranslucentShader> activePrograms = programs;
    private java.util.function.Function<Integer, ZoneTranslucentShader> newShader = ZoneTranslucentShader::new;
    private final int[] colors = new int[2], framebuffers = new int[2], particleDepths = new int[2];
    private ZoneCameraMath.CameraFramePacket camera;
    private ZoneCameraMath.ScissorRect clip, peerClip;
    private int width, height, depth, peer, preparedProgram;
    private boolean special, active, particleDepthReady;

    void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special, boolean active,
               int depth, int peer, ZoneCameraMath.ScissorRect peerClip) {
        if (depth == 0) throw new IllegalArgumentException("Missing local opaque depth");
        this.camera = camera;
        boolean blockBox = camera.zoneBounds.isBlockBox();
        activePrograms = blockBox ? boxPrograms : programs;
        newShader = blockBox ? id -> new ZoneTranslucentShader(id, true) : ZoneTranslucentShader::new;
        this.clip = clip;
        this.special = special;
        this.active = active;
        this.depth = depth;
        this.peer = peer;
        this.peerClip = peerClip;
        particleDepthReady = false;
        try (MemoryStack memory = MemoryStack.stackPush()) {
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            var mask = memory.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST);
            var previousScissor = memory.mallocInt(4);
            glGetIntegerv(GL_SCISSOR_BOX, previousScissor);
            try {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                resize(camera.width, camera.height, active ? 2 : 1);
                scissor();
                glColorMaski(0, true, true, true, true);
                var transparent = memory.floats(0, 0, 0, 0);
                for (int i = 0; i < (active ? 2 : 1); i++) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[i]);
                    glClearBufferfv(GL_COLOR, 0, transparent);
                }
            } finally {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glBindTexture(GL_TEXTURE_2D, texture);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                restoreScissor(previousScissor, scissoring);
            }
        }
        beginLayer();
    }

    void beginLayer() { preparedProgram = 0; }

    void drawParticle(Runnable nativeDraw) {
        prepareParticleDepth();
        // The native program can be reused between particle sheets while their uniforms change.
        beginLayer();
        draw(null, nativeDraw);
    }

    void draw(BlockPos section, Runnable nativeDraw) {
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), program = glGetInteger(GL_CURRENT_PROGRAM);
        int unit = glGetInteger(GL_ACTIVE_TEXTURE);
        if (program == 0) throw new IllegalStateException("时区透明层缺少当前原生着色器");
        var shader = activePrograms.computeIfAbsent(program, newShader);
        glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.DEPTH_UNIT);
        int oldDepth = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindTexture(GL_TEXTURE_2D, depth);
        glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.PEER_DEPTH_UNIT);
        int oldPeer = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindTexture(GL_TEXTURE_2D, peer != 0 ? peer : depth);
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var viewport = memory.mallocInt(4);
            var oldScissor = memory.mallocInt(4);
            var mask = memory.malloc(4);
            glGetIntegerv(GL_VIEWPORT, viewport);
            glGetIntegerv(GL_SCISSOR_BOX, oldScissor);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            int srcRgb = glGetInteger(GL_BLEND_SRC_RGB), dstRgb = glGetInteger(GL_BLEND_DST_RGB);
            int srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
            int eqRgb = glGetInteger(GL_BLEND_EQUATION_RGB), eqAlpha = glGetInteger(GL_BLEND_EQUATION_ALPHA);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), blending = glIsEnabledi(GL_BLEND, 0);
            boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB), depthTest = glIsEnabled(GL_DEPTH_TEST);
            try {
                glDisable(GL_FRAMEBUFFER_SRGB);
                glEnablei(GL_BLEND, 0);
                if (section != null) glDisable(GL_DEPTH_TEST);
                glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
                boolean additive = section == null && blending && eqRgb == GL_FUNC_ADD && dstRgb == GL_ONE
                    && (srcRgb == GL_SRC_ALPHA || srcRgb == GL_SRC_COLOR || srcRgb == GL_ONE);
                if (additive) glBlendFuncSeparate(srcRgb, GL_ONE, GL_ZERO, GL_ONE);
                else glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                glColorMaski(0, true, true, true, true);
                glViewport(0, 0, width, height);
                scissor();
                if (preparedProgram != program) {
                    shader.prepare(camera, peerClip, peer != 0);
                    preparedProgram = program;
                } else glUseProgram(shader.program);
                shader.opaqueParticle(section == null && !blending);
                if (section != null) shader.section(section.getX(), section.getY(), section.getZ(), camera.position);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[0]);
                if (!active) {
                    shader.pass(special ? ZoneTranslucentShader.INSIDE : ZoneTranslucentShader.OUTSIDE);
                    nativeDraw.run();
                } else if (special) {
                    // Native special transparency lies in front of the exterior along the first owned interval.
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[1]);
                    shader.pass(ZoneTranslucentShader.INSIDE);
                    nativeDraw.run();
                } else {
                    shader.pass(ZoneTranslucentShader.FAR);
                    nativeDraw.run();
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[1]);
                    shader.pass(ZoneTranslucentShader.NEAR);
                    nativeDraw.run();
                }
            } finally {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glUseProgram(program);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(oldScissor.get(0), oldScissor.get(1), oldScissor.get(2), oldScissor.get(3));
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                glBlendEquationSeparate(eqRgb, eqAlpha);
                glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
                if (!blending) glDisablei(GL_BLEND, 0);
                if (depthTest) glEnable(GL_DEPTH_TEST);
                if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                if (scissoring) glEnable(GL_SCISSOR_TEST);
                else glDisable(GL_SCISSOR_TEST);
            }
        } finally {
            glBindTexture(GL_TEXTURE_2D, oldPeer);
            glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.DEPTH_UNIT);
            glBindTexture(GL_TEXTURE_2D, oldDepth);
            glActiveTexture(unit);
        }
    }

    int farFramebuffer() { return framebuffers[0]; }
    int nearFramebuffer() { return framebuffers[1]; }
    int farTexture() { return colors[0]; }
    int nearTexture() { return colors[1]; }

    private void prepareParticleDepth() {
        if (particleDepthReady) return;
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        int[] previousScissor = new int[4];
        glGetIntegerv(GL_SCISSOR_BOX, previousScissor);
        try (MemoryStack memory = MemoryStack.stackPush()) {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            scissor();
            glDepthMask(true);
            var clear = memory.floats(1, 0, 0, 0);
            for (int i = 0; i < (active ? 2 : 1); i++) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffers[i]);
                if (particleDepths[i] == 0) {
                    int candidate = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, width, height);
                    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, candidate, 0);
                    if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
                        glDeleteTextures(candidate);
                        throw new IllegalStateException("无法创建原生粒子深度目标");
                    }
                    particleDepths[i] = candidate;
                }
                glClearBufferfv(GL_DEPTH, 0, clear);
            }
            particleDepthReady = true;
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
            glDepthMask(depthMask);
            glScissor(previousScissor[0], previousScissor[1], previousScissor[2], previousScissor[3]);
            if (scissoring) glEnable(GL_SCISSOR_TEST);
            else glDisable(GL_SCISSOR_TEST);
        }
    }

    private void scissor() {
        if (clip == null) glDisable(GL_SCISSOR_TEST);
        else {
            glEnable(GL_SCISSOR_TEST);
            glScissor(clip.left, height - clip.bottom, clip.right - clip.left, clip.bottom - clip.top);
        }
    }

    private static void restoreScissor(java.nio.IntBuffer previous, boolean enabled) {
        glScissor(previous.get(0), previous.get(1), previous.get(2), previous.get(3));
        if (enabled) glEnable(GL_SCISSOR_TEST);
        else glDisable(GL_SCISSOR_TEST);
    }

    private void resize(int newWidth, int newHeight, int count) {
        if (newWidth != width || newHeight != height) {
            releasePlanes();
            width = newWidth;
            height = newHeight;
        }
        for (int i = 0; i < count; i++) {
            if (framebuffers[i] != 0) continue;
            int color = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
            try { framebuffers[i] = ZoneOpaquePass.framebuffer(color); }
            catch (RuntimeException failure) {
                glDeleteTextures(color);
                throw failure;
            }
            colors[i] = color;
        }
    }

    void reload() {
        programs.values().forEach(ZoneTranslucentShader::close);
        programs.clear();
        boxPrograms.values().forEach(ZoneTranslucentShader::close);
        boxPrograms.clear();
        beginLayer();
    }

    private void releasePlanes() {
        for (int i = 0; i < framebuffers.length; i++) {
            glDeleteFramebuffers(framebuffers[i]);
            glDeleteTextures(colors[i]);
            glDeleteTextures(particleDepths[i]);
            framebuffers[i] = colors[i] = particleDepths[i] = 0;
        }
    }

    @Override public void close() {
        reload();
        releasePlanes();
        width = height = 0;
    }
}
