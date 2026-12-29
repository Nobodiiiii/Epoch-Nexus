package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.core.BlockPos;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL32C.*;

/** Draws the ordered native transparent geometry into premultiplied offscreen planes. */
final class ZoneTranslucentPass implements AutoCloseable {
    private final Map<Integer, ZoneTranslucentShader> programs = new HashMap<>();
    private final Map<Integer, ZoneTranslucentShader> boxPrograms = new HashMap<>();
    private final ZoneFragmentAtlas fragments = new ZoneFragmentAtlas();
    private final ZoneBatchCapture.DrawState drawState = new ZoneBatchCapture.DrawState();
    private record Section(BlockPos origin, VertexBuffer mesh, boolean models) {}
    private final ArrayList<Section> sections = new ArrayList<>();
    private boolean sectionModels, noSplit;
    private int fragmentTarget;
    private Map<Integer, ZoneTranslucentShader> activePrograms = programs;
    private java.util.function.Function<Integer, ZoneTranslucentShader> newShader = ZoneTranslucentShader::new;
    private final ZoneLayerTargets standalone = new ZoneLayerTargets();
    private ZoneLayerTargets targets;
    private ZoneCameraMath.CameraFramePacket camera;
    private ZoneCameraMath.ScissorRect clip, peerClip;
    private ZoneCameraMath.ScissorRect fullClip;
    private int drawnLayers;
    private boolean foreground;
    private int width, height, depth, peer, preparedProgram, layerCount, modelDepth;
    private ZoneModelPass models;
    private boolean special, particleDepthReady, ownedEncoding, ownedScene;

    void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special,
               int depth, int peer, ZoneCameraMath.ScissorRect peerClip) {
        begin(camera, clip, special, depth, peer, peerClip, false);
    }

    void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special,
               int depth, int peer, ZoneCameraMath.ScissorRect peerClip, boolean ownedEncoding) {
        begin(camera,clip,special,depth,peer,peerClip,ownedEncoding,false,standalone,false);
    }

    void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special,
               ZoneOpaquePass view, boolean ownedEncoding, boolean ownedScene) {
        begin(camera,clip,special,view,ownedEncoding,ownedScene,false);
    }

    void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special,
               ZoneOpaquePass view, boolean ownedEncoding, boolean ownedScene, boolean foreground) {
        begin(camera,clip,special,view.depthTexture(),0,null,ownedEncoding,ownedScene,view.layers,foreground);
    }

    private void begin(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean special,
                       int depth, int peer, ZoneCameraMath.ScissorRect peerClip, boolean ownedEncoding, boolean ownedScene,
                       ZoneLayerTargets targets, boolean foreground) {
        this.targets = targets;
        this.foreground = foreground;
        drawnLayers = 0;
        fullClip = clip;
        this.ownedEncoding = ownedEncoding;
        this.ownedScene = ownedScene;
        fragments.reject();
        modelDepth = 0;
        models = null;
        if (depth == 0) throw new IllegalArgumentException("Missing local opaque depth");
        this.camera = camera;
        boolean blockBox = camera.zoneBounds.isBlockBox();
        activePrograms = blockBox ? boxPrograms : programs;
        newShader = blockBox ? id -> new ZoneTranslucentShader(id, true) : ZoneTranslucentShader::new;
        this.clip = clip;
        this.special = special;
        boolean convex = blockBox ? camera.zoneBounds.generated().isEmpty() && camera.zoneBounds.cells().isEmpty() && camera.zoneBounds.terrain().parts().size() <= 1
            : camera.zoneBounds.columns().size() == 1;
        // A ray starting inside a convex region can leave it only once.
        var eye = camera.eye();
        layerCount = convex && (special || camera.zoneBounds.contains(eye.x, eye.y, eye.z)) ? 1 : 2;
        // Outside ownership splits at the first positive entry. A ray
        // starting inside a convex volume has no such entry. A special
        // owner can still have overhang beyond its exit, even if convex.
        noSplit = camera.zoneBounds.empty() || (!special && layerCount == 1);
        this.depth = depth;
        this.peer = peer;
        this.peerClip = peerClip;
        particleDepthReady = false;
        width = Math.max(1, camera.width / 2);
        height = Math.max(1, camera.height / 2);
        beginLayer();
        // The donor must export two initialized sheets. The foreground only
        // exposes layers it drew, and can clear those inside the draw scope.
        if (foreground && targets.matches(camera.width, camera.height)) return;
        try (MemoryStack memory = MemoryStack.stackPush()) {
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), texture = glGetInteger(GL_TEXTURE_BINDING_2D);
            int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            var mask = memory.malloc(4);
            var depthMask = memory.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 1, depthMask);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST);
            var previousScissor = memory.mallocInt(4);
            glGetIntegerv(GL_SCISSOR_BOX, previousScissor);
            try {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                targets.ensure(camera.width, camera.height);
                if (foreground) return;
                glColorMaski(1, true, true, true, true);
                scissor();
                glColorMaski(0, true, true, true, true);
                var transparent = memory.floats(0, 0, 0, 0);
                // Always invalidate both layers, including after a change of ownership.
                for (int i = 0; i < 2; i++) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.framebuffers[i]);
                    glClearBufferfv(GL_COLOR, 0, transparent);
                    glClearBufferfv(GL_COLOR, 1, transparent);
                }
            } finally {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glBindTexture(GL_TEXTURE_2D, texture);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                restoreMask(0, mask);
                restoreMask(1, depthMask);
                restoreScissor(previousScissor, scissoring);
            }
        }
    }

    private static void restoreMask(int index, java.nio.ByteBuffer mask) {
        glColorMaski(index, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
    }

    void beginLayer() { preparedProgram = 0; }

    void collectFragments(com.nobodiiiii.nexus.zone.ZoneFrameWire.Area region, int opaqueColorFbo) {
        fragmentTarget = opaqueColorFbo;
        fragments.begin(targets,camera.width,camera.height,region);
    }

    int fragmentFramebuffer() { return fragments.framebuffer(); }
    int drawnLayers() { return drawnLayers; }
    void modelDepth(int texture, ZoneModelPass models) {
        modelDepth = texture;
        this.models = models;
    }

    void drawParticle(Runnable nativeDraw) {
        prepareParticleDepth();
        // The native program can be reused between particle sheets while their uniforms change.
        beginLayer();
        draw(null, nativeDraw, false, true);
    }

    void draw(BlockPos section, Runnable nativeDraw) {
        draw(section, nativeDraw, false, false);
    }

    // The render thread owns these VBOs until the native section loop
    // releases its shader. Replay only geometry, in submission order per plane.
    void queueSection(BlockPos origin, VertexBuffer mesh) {
        boolean match = modelDepth != 0 && models.hasSheet(origin.getX(),origin.getY(),origin.getZ());
        sections.add(new Section(origin.immutable(), mesh, match));
        sectionModels |= match;
    }

    boolean discardSections() {
        if (sections.isEmpty()) return false;
        sections.clear();
        sectionModels = false;
        return true;
    }

    void flushSections() {
        if (sections.isEmpty()) return;
        int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        try { draw(BlockPos.ZERO, null, false, false); }
        finally {
            discardSections();
            glBindVertexArray(vao);
        }
    }

    private void drawSections(ZoneTranslucentShader shader, int layer, int order) {
        for (int i = 0; i < sections.size(); i++) {
            var section = sections.get(i);
            if (layer >= drawLayers(ownedScene || section.models)) continue;
            if (sectionModels) shader.ownership(ownedEncoding, ownedScene, section.models);
            var pos = section.origin;
            shader.section(pos.getX(), pos.getY(), pos.getZ(), camera.position);
            if (layer < 0) shader.order(order + i);
            ZoneTerrainDraw.replay(section.mesh);
        }
    }

    // Units 0 and 1 hold the renderer's premultiplied color and window depth.
    void drawBatch() { drawBatch(false); }

    void drawBatch(boolean trusted) {
        drawBatch(trusted, null, null);
    }

    void drawBatch(boolean trusted, ZoneCameraMath.ScissorRect bounds, ZoneBatchCapture.DrawState state) {
        var previous = clip;
        if (bounds != null) {
            if (clip != null) bounds = new ZoneCameraMath.ScissorRect(Math.max(clip.left, bounds.left),
                Math.max(clip.top, bounds.top), Math.min(clip.right, bounds.right), Math.min(clip.bottom, bounds.bottom));
            if (bounds.left >= bounds.right || bounds.top >= bounds.bottom) return;
            clip = bounds;
        }
        beginLayer();
        try { draw(BlockPos.ZERO, () -> glDrawArrays(GL_TRIANGLES, 0, 3), true, trusted, state); }
        finally { clip = previous; beginLayer(); }
    }

    private void draw(BlockPos section, Runnable nativeDraw, boolean batch, boolean trusted) {
        draw(section, nativeDraw, batch, trusted, null);
    }

    private void draw(BlockPos section, Runnable nativeDraw, boolean batch, boolean trusted, ZoneBatchCapture.DrawState state) {
        if (state == null) {
            state = drawState;
            state.capture();
        }
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), program = state.program;
        int unit = glGetInteger(GL_ACTIVE_TEXTURE);
        if (!batch && program == 0) throw new IllegalStateException("时区透明层缺少当前原生着色器");
        var shader = activePrograms.computeIfAbsent(batch ? 0 : program, newShader);
        int oldParts = shader.parts.bind(camera, unit);
        // Only crossing sections need an extra interval when the zone is convex.
        boolean queued = nativeDraw == null;
        boolean withModels = queued ? sectionModels : !trusted && section != null && modelDepth != 0
            && (batch || models.hasSheet(section.getX(),section.getY(),section.getZ()));
        // These depth targets have a single mip level. A sampler inherited
        // from a native draw could make even texelFetch read an incomplete texture.
        boolean samplers = RenderGl.api.samplers();
        int oldModel = 0, modelSampler = 0;
        if (withModels) {
            glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.MODEL_UNIT);
            oldModel = glGetInteger(GL_TEXTURE_BINDING_2D);
            if (samplers) modelSampler = suspendSampler(ZoneTranslucentShader.MODEL_UNIT);
            glBindTexture(GL_TEXTURE_2D, modelDepth);
        }
        glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.DEPTH_UNIT);
        int oldDepth = glGetInteger(GL_TEXTURE_BINDING_2D);
        int depthSampler = samplers ? suspendSampler(ZoneTranslucentShader.DEPTH_UNIT) : 0;
        glBindTexture(GL_TEXTURE_2D, depth);
        glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.PEER_DEPTH_UNIT);
        int oldPeer = glGetInteger(GL_TEXTURE_BINDING_2D);
        int peerSampler = samplers ? suspendSampler(ZoneTranslucentShader.PEER_DEPTH_UNIT) : 0;
        glBindTexture(GL_TEXTURE_2D, peer != 0 ? peer : depth);
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var viewport = memory.mallocInt(4);
            var oldScissor = memory.mallocInt(4);
            var mask = memory.malloc(4);
            glGetIntegerv(GL_VIEWPORT, viewport);
            glGetIntegerv(GL_SCISSOR_BOX, oldScissor);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            int srcRgb = state.srcRgb, dstRgb = state.dstRgb;
            int srcAlpha = state.srcAlpha, dstAlpha = state.dstAlpha;
            int eqRgb = state.eqRgb, eqAlpha = state.eqAlpha;
            var depthMask = memory.malloc(4);
            boolean depthBlend = glIsEnabledi(GL_BLEND, 1), dither = glIsEnabled(GL_DITHER);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 1, depthMask);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), blending = state.blend;
            boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB), depthTest = state.depthTest;
            try {
                glDisable(GL_FRAMEBUFFER_SRGB);
                glEnablei(GL_BLEND, 0);
                if (dither) glDisable(GL_DITHER);
                if (depthBlend) glDisablei(GL_BLEND, 1);
                glColorMaski(1, true, true, true, true);
                if (section != null) glDisable(GL_DEPTH_TEST);
                glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
                boolean additive = section == null && blending && eqRgb == GL_FUNC_ADD && dstRgb == GL_ONE
                    && (srcRgb == GL_SRC_ALPHA || srcRgb == GL_SRC_COLOR || srcRgb == GL_ONE);
                if (additive) glBlendFuncSeparate(srcRgb, GL_ONE, GL_ZERO, GL_ONE);
                else glBlendFuncSeparate(batch ? GL_ONE : GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                glColorMaski(0, true, true, true, true);
                glViewport(0, 0, width, height);
                int layers = drawLayers(ownedScene || trusted || withModels);
                if (foreground && layers > drawnLayers) {
                    // A batch may have a narrower clip than a later draw. Clear
                    // the entire visible footprint before first writing a layer.
                    scissor(fullClip);
                    var transparent = memory.floats(0, 0, 0, 0);
                    for (int i = drawnLayers; i < layers; i++) {
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.framebuffers[i]);
                        glClearBufferfv(GL_COLOR, 0, transparent);
                        glClearBufferfv(GL_COLOR, 1, transparent);
                    }
                    drawnLayers = layers;
                }
                scissor();
                if (queued || batch || preparedProgram != program) {
                    shader.prepare(camera, clip, special, peerClip, peer != 0, noSplit);
                    preparedProgram = program;
                } else glUseProgram(shader.program);
                shader.opaqueParticle(section == null && !blending);
                shader.ownership(ownedEncoding, ownedScene || trusted, withModels);
                if (!queued && section != null && !batch) shader.section(section.getX(), section.getY(), section.getZ(), camera.position);
                for (int i = 0; i < layers; i++) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.framebuffers[i]);
                    shader.layer(i);
                    if (queued) drawSections(shader, i, 0);
                    else nativeDraw.run();
                }
                if (fragments.collecting()) {
                    int mode = additive ? (srcRgb == GL_SRC_ALPHA ? 2 : srcRgb == GL_SRC_COLOR ? 3 : 4) : batch ? 1 : 0;
                    fragments.draw(shader, queued ? order -> drawSections(shader, -1, order) : order -> nativeDraw.run(),
                        queued ? sections.size() : 1, fragmentTarget, mode, clip);
                }
            } finally {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glUseProgram(program);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(oldScissor.get(0), oldScissor.get(1), oldScissor.get(2), oldScissor.get(3));
                restoreMask(0, mask);
                restoreMask(1, depthMask);
                if (depthBlend) glEnablei(GL_BLEND, 1);
                if (dither) glEnable(GL_DITHER);
                glBlendEquationSeparate(eqRgb, eqAlpha);
                glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
                if (!blending) glDisablei(GL_BLEND, 0);
                if (depthTest) glEnable(GL_DEPTH_TEST);
                if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                if (scissoring) glEnable(GL_SCISSOR_TEST);
                else glDisable(GL_SCISSOR_TEST);
            }
        } finally {
            ZonePartBuffer.restore(oldParts);
            glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.PEER_DEPTH_UNIT);
            glBindTexture(GL_TEXTURE_2D, oldPeer);
            if (peerSampler != 0) org.lwjgl.opengl.GL33C.glBindSampler(ZoneTranslucentShader.PEER_DEPTH_UNIT, peerSampler);
            glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.DEPTH_UNIT);
            glBindTexture(GL_TEXTURE_2D, oldDepth);
            if (depthSampler != 0) org.lwjgl.opengl.GL33C.glBindSampler(ZoneTranslucentShader.DEPTH_UNIT, depthSampler);
            if (withModels) {
                glActiveTexture(GL_TEXTURE0 + ZoneTranslucentShader.MODEL_UNIT);
                glBindTexture(GL_TEXTURE_2D, oldModel);
                if (modelSampler != 0) org.lwjgl.opengl.GL33C.glBindSampler(ZoneTranslucentShader.MODEL_UNIT, modelSampler);
            }
            glActiveTexture(unit);
        }
    }

    private static int suspendSampler(int unit) {
        int previous = glGetInteger(org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING);
        if (previous != 0) org.lwjgl.opengl.GL33C.glBindSampler(unit, 0);
        return previous;
    }

    int framebuffer(int layer) { return targets.framebuffers[layer]; }
    boolean ownedEncoding() { return ownedEncoding; }

    private int drawLayers(boolean trusted) {
        // Even a single convex zone can have an actor extending beyond its exit
        // plane. Keep that contribution in the rear sheet without repeating terrain.
        return noSplit ? 1 : trusted && ownedEncoding ? 2 : layerCount;
    }

    ZoneMainComposite.Local localPlanes(int color, int opaqueDepth) {
        return new ZoneMainComposite.Local(color, opaqueDepth, targets.colors[0], targets.depths[0], targets.colors[1], targets.depths[1],
            false, ownedEncoding, 0);
    }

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
            for (int i = 0; i < drawLayers(true); i++) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.framebuffers[i]);
                if (targets.particleDepths[i] == 0) {
                    int candidate = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, width, height);
                    glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, candidate, 0);
                    if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
                        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
                        glDeleteTextures(candidate);
                        throw new IllegalStateException("无法创建原生粒子深度目标");
                    }
                    targets.particleDepths[i] = candidate;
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

    private void scissor() { scissor(clip); }

    private void scissor(ZoneCameraMath.ScissorRect clip) {
        if (clip == null) glDisable(GL_SCISSOR_TEST);
        else {
            glEnable(GL_SCISSOR_TEST);
            int x = Math.min(width - 1, clip.left / 2), y = Math.min(height - 1, (camera.height - clip.bottom) / 2);
            glScissor(x, y, (clip.right + 1) / 2 - x, (camera.height - clip.top + 1) / 2 - y);
        }
    }

    private static void restoreScissor(java.nio.IntBuffer previous, boolean enabled) {
        glScissor(previous.get(0), previous.get(1), previous.get(2), previous.get(3));
        if (enabled) glEnable(GL_SCISSOR_TEST);
        else glDisable(GL_SCISSOR_TEST);
    }

    void reload() {
        discardSections();
        fragments.close();
        programs.values().forEach(ZoneTranslucentShader::close);
        programs.clear();
        boxPrograms.values().forEach(ZoneTranslucentShader::close);
        boxPrograms.clear();
        beginLayer();
    }

    @Override public void close() {
        reload();
        targets = null;
        standalone.close();
    }
}
