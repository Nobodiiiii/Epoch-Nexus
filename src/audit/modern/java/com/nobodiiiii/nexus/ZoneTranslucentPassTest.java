package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.ZoneMainComposite.Local;
import com.nobodiiiii.nexus.ZoneMainComposite.Peer;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.List;
import net.minecraft.core.BlockPos;

import java.util.Arrays;

import static org.lwjgl.opengl.GL32C.*;

final class ZoneTranslucentPassTest {
    private static final int SIZE = 32;
    private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    private static final float[] RED_TO_BLUE = {0, 0, 1, 0, 1, 0, 1, 0, 0};
    private static final String VERTEX = """
        #version 150
        uniform float WindowDepth;
        void main() {
            vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            gl_Position = vec4(2.0 * p - 1.0, 2.0 * WindowDepth - 1.0, 1.0);
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        uniform vec4 ColorModulator;
        uniform mat3 NativeColor;
        out vec4 fragColor;
        void main() {
            if (ColorModulator.a == 0.0) discard;
            fragColor = vec4(NativeColor * ColorModulator.rgb, ColorModulator.a);
        }
        """;

    static void verify() {
        int local = depth(Float.POSITIVE_INFINITY), peer = depth(44), boxDepth = depth(8);
        int vao = glGenVertexArrays();
        int vs = ZoneOpaquePass.shader(GL_VERTEX_SHADER, VERTEX);
        int fs = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, FRAGMENT);
        int program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glUseProgram(program);
        glUniformMatrix3fv(glGetUniformLocation(program, "NativeColor"), false, IDENTITY);
        glBindVertexArray(vao);
        var camera = new ZoneCameraMath.CameraFramePacket(8, new ZoneCameraMath.Vec3(-8, 8, -32), 0, 0, 0,
            90, 0.05f, 300, SIZE, SIZE, 0, 1, 1, 1, new ZoneBounds(-1, 0, 0, 1, 0, 16));
        int center = SIZE / 4;
        try (var pass = new ZoneTranslucentPass(); var composite = new ZoneMainComposite()) {
            verifyOwnedSheets(pass, composite, program, local, vao);
            verifyOffsetSheets(pass, composite, program, local, vao);
            pass.begin(camera, null, false, local, 0, null);
            draw(pass, program, camera, 64, 1, 0, 0);
            draw(pass, program, camera, 56, 0, 0, 1);
            draw(pass, program, camera, 40, 0, 1, 1);
            draw(pass, program, camera, 20, 0, 1, 0);
            expect(pass.framebuffer(1), center, center, 0.25f, 0, 0.50f, 0.75f);
            expect(pass.framebuffer(0), center, center, 0, 0.5f, 0, 0.5f);
            expect(pass.framebuffer(1), 0, 0, 0, 0, 0, 0);
            check(pixel(pass.framebuffer(0), 0, 0)[3] > 0.9f, "未命中时区的透明片元保留在主区前层");

            var thin = ZoneBounds.blockBox(-10, 4, 0, -7, 7, 3);
            var overhead = new ZoneCameraMath.CameraFramePacket(9, new ZoneCameraMath.Vec3(-8.5, 14, 1.5), 0, 90, 0,
                90, 0.05f, 300, SIZE, SIZE, 0, 1, 1, 2, thin);
            pass.begin(overhead, null, true, boxDepth, 0, null);
            draw(pass, program, overhead, 9, 1, 0, 0);
            draw(pass, program, overhead, 6, 0, 1, 0);
            expect(pass.framebuffer(0), center, center, 0, .5f, 0, .5f);

            var scissor = ZoneCameraMath.scissor(camera);
            pass.begin(camera, null, false, local, peer, scissor);
            draw(pass, program, camera, 60, 1, 0, 0);
            expect(pass.framebuffer(1), center, center, 0, 0, 0, 0);
            var outside = pixel(pass.framebuffer(0), 0, 0);
            pass.begin(camera, scissor, true, local, peer, null);
            draw(pass, program, camera, 55, 0, 0, 1);
            draw(pass, program, camera, 40, 1, 1, 0);
            draw(pass, program, camera, 20, 0, 1, 1);
            expect(pass.framebuffer(0), center, center, 0.5f, 0.5f, 0, 0.5f);
            expect(pass.framebuffer(0), 0, 0, outside);
            check(glGetInteger(GL_CURRENT_PROGRAM) == program && glGetError() == GL_NO_ERROR, "透明分段复原原生着色器");
            System.out.println("PASS 逐像素远、近、时区透明分段，预乘 Alpha 与两侧线性深度遮挡");
            // Compare the local transparent pass before and after exact peer depth is available.
            pass.begin(camera, null, false, local, 0, scissor);
            draw(pass, program, camera, 60, 0, 0, 0);
            expect(pass.framebuffer(1), center, center, 0, 0, 0, .5f);
            pass.begin(camera, null, false, local, peer, scissor);
            draw(pass, program, camera, 60, 0, 0, 0);
            expect(pass.framebuffer(1), center, center, 0, 0, 0, 0);
            draw(pass, program, camera, 40, 1, 1, 0);
            expect(pass.framebuffer(1), center, center, 0, 0, 0, 0);
            expect(pass.framebuffer(0), center, center, 0, 0, 0, 0);
            draw(pass, program, camera, 20, 0, 1, 0);
            expect(pass.framebuffer(0), center, center, 0, 0.5f, 0, 0.5f);
            verifyParticles(pass, program, camera, local, peer);
            verifyBobAndColumns(pass, program, local, peer);
            verifyWaterAtBank(pass, program, local);
            verifyExteriorWater(pass, program, local);
            verifyUpsampling(pass, program, local);
            verifyFourLayers(pass, program, local);
            verifyBatch(pass, program, camera, local);
        } finally {
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteShader(vs);
            glDeleteShader(fs);
            glDeleteVertexArrays(vao);
            glDeleteTextures(local);
            glDeleteTextures(peer);
            glDeleteTextures(boxDepth);
        }
    }

    private static void verifyBatch(ZoneTranslucentPass pass, int program,
                                    ZoneCameraMath.CameraFramePacket camera, int sky) {
        int oldDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int oldProgram = glGetInteger(GL_CURRENT_PROGRAM), oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        int oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int[] view = new int[4];
        glGetIntegerv(GL_VIEWPORT, view);
        boolean blend = glIsEnabled(GL_BLEND), test = glIsEnabled(GL_DEPTH_TEST), mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
        int srcA = glGetInteger(GL_BLEND_SRC_ALPHA), dstA = glGetInteger(GL_BLEND_DST_ALPHA);
        int z = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, SIZE, SIZE);
        try (var target = new TestPlane(); var batch = new ZoneBatchCapture()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.fbo);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, z, 0);
            glViewport(0, 0, SIZE, SIZE);
            glDisable(GL_SCISSOR_TEST);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            glEnable(GL_BLEND);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            glUseProgram(program);
            glUniformMatrix3fv(glGetUniformLocation(program, "NativeColor"), false, IDENTITY);
            glUniform4f(glGetUniformLocation(program, "ColorModulator"), 1, 0, 0, .5f);
            float window = (camera.farPlane - camera.nearPlane * camera.farPlane / 40)
                / (camera.farPlane - camera.nearPlane);
            glUniform1f(glGetUniformLocation(program, "WindowDepth"), window);
            int center = SIZE / 4;
            for (boolean visible : new boolean[]{true, false}) {
                glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 1, 1});
                glClearBufferfv(GL_DEPTH, 0, new float[]{1});
                pass.begin(camera, null, true, sky, 0, null);
                check(!batch.redirect(0, z, SIZE, SIZE), "Do not hijack a foreign render target");
                check(batch.redirect(target.fbo, z, SIZE, SIZE), "Expected a complete batched target");
                glDrawArrays(GL_TRIANGLES, 0, 3);
                check(batch.finish(pass, visible), "Lost native batch");
                check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == target.fbo
                        && glGetInteger(GL_CURRENT_PROGRAM) == program && glGetInteger(GL_VERTEX_ARRAY_BINDING) == oldVao
                        && glIsEnabled(GL_BLEND) && glIsEnabled(GL_DEPTH_TEST)
                        && glGetInteger(GL_BLEND_SRC_RGB) == GL_SRC_ALPHA && glGetInteger(GL_BLEND_SRC_ALPHA) == GL_ONE,
                    "Batch capture leaked FBO, shader, VAO, blend or depth state");
                expect(target.fbo, center, center, visible ? .5f : 0, 0, visible ? .5f : 1, 1);
                expect(pass.framebuffer(0), center, center, .5f, 0, 0, .5f);
                expect(pass.framebuffer(1), center, center, 0, 0, 0, 0);
                expect(pass.framebuffer(0), 0, 0, 0, 0, 0, 0);
                pass.reload();
            }
            // The native entity draw is both visible and independently captured.
            // Re-adding its preblend would turn 50% coverage into 75%.
            glClearBufferfv(GL_COLOR, 0, new float[]{0,0,1,1});
            glClearBufferfv(GL_DEPTH, 0, new float[]{1});
            pass.begin(camera, null, true, sky, 0, null, true);
            check(batch.redirect(target.fbo,z,SIZE,SIZE), "Missing actor batch");
            pass.drawParticle(() -> glDrawArrays(GL_TRIANGLES,0,3));
            glDrawArrays(GL_TRIANGLES,0,3);
            check(batch.finish(pass,true,true,true), "Lost native actor layer");
            expect(target.fbo,center,center,.5f,0,.5f,1);
            expect(pass.framebuffer(0),center,center,.5f,0,0,.5f);
            expect(pass.framebuffer(1),center,center,0,0,0,0);
            check(batch.redirect(target.fbo, z, SIZE, SIZE), "Batch reuse failed");
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.fbo);
            check(!batch.finish(pass, false), "A renderer that rebinds the target must not publish an empty batch");
            check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == target.fbo && glGetError() == GL_NO_ERROR,
                "Interrupted batch must release the native depth and restore the live target");
            System.out.println("PASS batched terrain: shared depth, premultiplied color, ownership, restore + reload");
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldDraw);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
            glDeleteTextures(z);
            glBindTexture(GL_TEXTURE_2D, oldTexture);
            glUseProgram(oldProgram);
            glViewport(view[0], view[1], view[2], view[3]);
            glBlendFuncSeparate(src, dst, srcA, dstA);
            glDepthMask(mask);
            if (!blend) glDisable(GL_BLEND);
            if (!test) glDisable(GL_DEPTH_TEST);
            if (scissor) glEnable(GL_SCISSOR_TEST);
        }
    }

    static ZoneBounds dispersed(ZoneBounds shape) {
        var cells = shape.cells();
        for (int i = 0; i < 96; i++) cells = cells.with(com.nobodiiiii.nexus.zone.ZoneCells.pack(32, i, 1), true);
        return shape.withCells(cells);
    }

    private static final class TestPlane implements AutoCloseable {
        final int texture = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        final int fbo = ZoneOpaquePass.framebuffer(texture);

        int pack(ZoneTranslucentPass pass, Area area) {
            int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            try {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
                ZoneGpuFrames.packTransparency(pass.framebuffer(0), pass.framebuffer(1), area, SIZE);
                return texture;
            } finally { glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous); }
        }

        @Override public void close() {
            glDeleteFramebuffers(fbo);
            glDeleteTextures(texture);
        }
    }

    private static void verifyFourLayers(ZoneTranslucentPass peer, int program, int sky) {
        var boxes = ZoneBounds.union(List.of(ZoneBounds.blockBox(-4, 60, 2, 3, 66, 3),
            ZoneBounds.blockBox(-4, 60, 6, 3, 66, 7)));
        var camera = new ZoneCameraMath.CameraFramePacket(501, new ZoneCameraMath.Vec3(0, 63, 0),
            0, 0, 0, 70, .05f, 384, SIZE, SIZE, 0, 1, 1, 1, boxes);
        var area = new Area(0, 0, SIZE, SIZE);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int wall = depth(10);
        try (var composite = new ZoneMainComposite(); var local = new ZoneTranslucentPass();
             var atlas = new TestPlane(); var black = new TestPlane(); var output = new TestPlane()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, black.fbo);
            glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 1});
            peer.begin(camera, null, true, sky, 0, null);
            draw(peer, program, camera, 7, 0, 0, 1);
            draw(peer, program, camera, 3, 0, 1, 0);
            local.begin(camera, null, false, wall, 0, null);
            draw(local, program, camera, 5, 1, 0, 0);
            draw(local, program, camera, 1, 1, 0, 0);
            composite.compose(camera, area, local.localPlanes(black.texture, wall),
                new Peer(black.texture, sky, atlas.pack(peer, area)), output.fbo, area, true);
            // Back to front over black: blue, red, green, red, all at 50% alpha.
            expect(output.fbo, SIZE / 2, SIZE / 2, .625f, .25f, .0625f, 1);
            check(glGetError() == GL_NO_ERROR, "Four-layer GL state");
            System.out.println("PASS exact premultiplied output for four alternating layers across two regions");
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glDeleteTextures(wall);
        }
    }

    private static void verifyUpsampling(ZoneTranslucentPass pass, int program, int sky) {
        var bounds = ZoneBounds.blockBox(-8, 55, 4, 0, 70, 7);
        var camera = new ZoneCameraMath.CameraFramePacket(500, new ZoneCameraMath.Vec3(0, 63, 0),
            0, 0, 0, 90, .05f, 384, SIZE, SIZE, 0, 1, 1, 1, bounds);
        var clip = new ZoneCameraMath.ScissorRect(3, 4, 30, 29);
        var area = new Area(clip);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int red = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int output = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int wall = depth(9);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 16, 16, 1, 1, GL_RED, GL_FLOAT, new float[]{3});
        int source = ZoneOpaquePass.framebuffer(red), target = ZoneOpaquePass.framebuffer(output);
        try (var composite = new ZoneMainComposite(); var atlas = new TestPlane()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source);
            glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
            for (boolean continuous : new boolean[]{false, true}) for (int early : new int[]{0, wall}) {
                pass.begin(camera, clip, true, sky, early, clip);
                for (int i = 0; i < 2; i++) {
                    int left = i * SIZE / 4;
                    float z = i == 0 || continuous ? 5 : 7;
                    glUseProgram(program);
                    glUniform4f(glGetUniformLocation(program, "ColorModulator"), 0, i, 1 - i, .5f);
                    glUniform1f(glGetUniformLocation(program, "WindowDepth"), camera.farPlane *
                        (1 - camera.nearPlane / z) / (camera.farPlane - camera.nearPlane));
                    pass.beginLayer();
                    pass.draw(BlockPos.ZERO, () -> {
                        int[] viewport = new int[4];
                        glGetIntegerv(GL_VIEWPORT, viewport);
                        check(viewport[2] == SIZE / 2 && viewport[3] == SIZE / 2, "Half-resolution native replay");
                        glScissor(left, 0, SIZE / 4, SIZE / 2);
                        glDrawArrays(GL_TRIANGLES, 0, 3);
                    });
                }
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
                composite.compose(camera, area, new Local(red, wall),
                    new Peer(red, sky, atlas.pack(pass, area)), target, area, true);
                // Each pair shares a half-size texel. Ownership and occlusion must still differ.
                expect(target, 12, 16, 1, 0, 0, 1);
                expect(target, 13, 16, .5f, 0, .5f, 1);
                expect(target, 15, 16, .5f, continuous ? .125f : 0, continuous ? .375f : .5f, 1);
                expect(target, 16, 16, 1, 0, 0, 1);
                expect(target, 17, 16, .5f, .5f, 0, 1);
            }
            check(glGetError() == GL_NO_ERROR, "Half-resolution crop GL state");
            System.out.println("PASS odd crop, bilinear continuity, depth separation, one-pixel wall and ownership edge");
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glDeleteFramebuffers(source);
            glDeleteFramebuffers(target);
            glDeleteTextures(red);
            glDeleteTextures(wall);
            glDeleteTextures(output);
        }
    }

    private static void verifyExteriorWater(ZoneTranslucentPass pass, int program, int sky) {
        // The camera is in A. The exterior has no opaque hit, so the wall and
        // the water in front of it come from different native frames.
        var a = ZoneBounds.blockBox(-3, 60, -2, 2, 65, 1);
        var b = ZoneBounds.blockBox(-3, 60, 6, 2, 65, 7);
        var c = ZoneBounds.blockBox(-3, 60, 11, 2, 65, 12);
        var two = ZoneBounds.union(List.of(a, b));
        var shape = ZoneBounds.union(List.of(c, a, b));
        var small = ZoneBounds.union(List.of(c, a)).withCells(ZoneCells.EMPTY.with(ZoneCells.pack(-1, 63, 6), true));
        var area = new Area(0, 0, SIZE, SIZE);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int red = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int exterior = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int output = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int source = ZoneOpaquePass.framebuffer(red), remote = ZoneOpaquePass.framebuffer(exterior);
        int target = ZoneOpaquePass.framebuffer(output);
        try (var composite = new ZoneMainComposite(); var atlas = new TestPlane(); var local = new ZoneTranslucentPass()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source);
            glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
            int id = 200;
            for (var boxes : List.of(two, shape, small, dispersed(shape))) for (int variant = 0; variant < 2; variant++) {
                boolean moved = variant != 0;
                // Exterior layer depth, local wall depth, expected water visibility.
                for (var test : new float[][]{{4, 6, 1}, {4, 5.99996f, 1}, {4, 6.00004f, 1},
                    {4, 1, 0}, {9, 6, 0}, {9, 11, 1}, {14, 11, 0},
                    {4, 6, 2}, {4, 11, 3}}) {
                    if (boxes == two && test[1] == 11) continue;
                    var camera = new ZoneCameraMath.CameraFramePacket(++id, new ZoneCameraMath.Vec3(0, 63, 0),
                        moved ? 2 : 0, 0, 0, moved ? 90 : 70, .05f, 384, SIZE, SIZE, 0, 1, 1, 1, boxes);
                    int wall = depth(test[1]);
                    try {
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, remote);
                        glClearBufferfv(GL_COLOR, 0, new float[]{0, 1, 0, 1});
                        pass.begin(camera, null, false, sky, 0, null);
                        // Green at 9 must not leak through the wall at 6. Moving the wall to
                        // 11 exposes green behind a local red layer and the nearer blue layer.
                        if (test[2] >= 2) draw(pass, program, camera, 9, 0, 1, 0);
                        drawExterior(pass, program, camera, test[0]);
                        try {
                            expect(pass.framebuffer(test[0] > 6 ? 1 : 0), SIZE / 4, SIZE / 4, 0, 0, .5f, .5f);
                        } catch (AssertionError badLayer) {
                            throw new AssertionError("Wrong water layer: variant=" + variant + " cells="
                                + boxes.cells().size() + " samples=" + java.util.Arrays.toString(test), badLayer);
                        }
                        expect(remote, SIZE / 2, SIZE / 2, 0, 1, 0, 1);
                        local.begin(camera, null, true, wall, 0, null);
                        if (test[2] == 3) draw(local, program, camera, 6.5f, 1, 0, 0);
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                        glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
                        composite.compose(camera, area, local.localPlanes(red, wall),
                            new Peer(exterior, sky, atlas.pack(pass, area)), target, area, false);
                        if (test[2] == 3) expect(target, SIZE / 2, SIZE / 2, .375f, .125f, .5f, 1);
                        else if (test[2] != 0) expect(target, SIZE / 2, SIZE / 2, .5f, 0, .5f, 1);
                        else expect(target, SIZE / 2, SIZE / 2, 1, 0, 0, 1);
                    } finally {
                        glDeleteTextures(wall);
                    }
                }
            }
            var back = new ZoneCameraMath.CameraFramePacket(++id, new ZoneCameraMath.Vec3(0, 63, 0),
                0, 0, 0, 70, .05f, 384, SIZE, SIZE, 0, 1, 1, 1, shape);
            pass.begin(back, null, false, sky, 0, null);
            for (int i = 0; i < 2; i++) {
                expect(pass.framebuffer(i), SIZE / 4, SIZE / 4, 0, 0, 0, 0);
                glReadBuffer(GL_COLOR_ATTACHMENT1);
                expect(pass.framebuffer(i), SIZE / 4, SIZE / 4, 0, 0, 0, 0);
                glReadBuffer(GL_COLOR_ATTACHMENT0);
            }
            check(glGetError() == GL_NO_ERROR, "Exterior water GL state");
            System.out.println("PASS two half-resolution layers, opaque wall between sheets, interleaved local/peer color, two views and sparse tree");
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glDeleteFramebuffers(source);
            glDeleteFramebuffers(remote);
            glDeleteFramebuffers(target);
            glDeleteTextures(red);
            glDeleteTextures(exterior);
            glDeleteTextures(output);
        }
    }

    private static void drawExterior(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket donor, float z) {
        boolean blend = glIsEnabledi(GL_BLEND, 1);
        var mask = java.nio.ByteBuffer.allocateDirect(4);
        glGetBooleani_v(GL_COLOR_WRITEMASK, 1, mask);
        try {
            glEnablei(GL_BLEND, 1);
            glColorMaski(1, true, false, true, false);
            draw(pass, program, donor, z, 0, 0, 1);
            var restored = java.nio.ByteBuffer.allocateDirect(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 1, restored);
            check(glIsEnabledi(GL_BLEND, 1) && restored.get(0) != 0 && restored.get(1) == 0
                && restored.get(2) != 0 && restored.get(3) == 0, "Restore secondary output state");
        } finally {
            if (!blend) glDisablei(GL_BLEND, 1);
            glColorMaski(1, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
        }
    }

    private static void verifyWaterAtBank(ZoneTranslucentPass pass, int program, int sky) {
        var shape = ZoneBounds.blockBox(-3, 60, 4, 2, 65, 7);
        verifyWaterAtBank(pass, program, sky, shape);
        verifyWaterAtBank(pass, program, sky, dispersed(shape));
    }

    private static void verifyWaterAtBank(ZoneTranslucentPass pass, int program, int sky, ZoneBounds box) {
        var area = new Area(0, 0, SIZE, SIZE);
        int red = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int output = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, SIZE, SIZE);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int source = ZoneOpaquePass.framebuffer(red), target = ZoneOpaquePass.framebuffer(output);
        try (var composite = new ZoneMainComposite(); var atlas = new TestPlane()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source);
            glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
            int id = 100;
            // The same wall at the box exit rounds in opposite directions in a 24-bit depth target.
            for (float z : new float[]{7.99996f, 8.00004f, 9, 3}) {
                var camera = new ZoneCameraMath.CameraFramePacket(++id, new ZoneCameraMath.Vec3(0, 63, 0),
                    0, 0, 0, 70, .05f, 384, SIZE, SIZE, 0, 1, 1, 1, box);
                int bank = depth(z);
                try {
                    pass.begin(camera, null, true, sky, 0, null);
                    draw(pass, program, camera, 5, 0, 0, 1);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                    glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 0, 1});
                    composite.compose(camera, area, new Local(red, bank),
                        new Peer(red, sky, atlas.pack(pass, area)), target, area, true);
                    if (z == 3) expect(target, SIZE / 2, SIZE / 2, 1, 0, 0, 1);
                    else expect(target, SIZE / 2, SIZE / 2, .5f, 0, .5f, 1);
                } finally { glDeleteTextures(bank); }
            }
            check(glGetError() == GL_NO_ERROR, "No GL errors in the sparse transparent pass");
            System.out.println("PASS water over a flush bank, both depth rounding directions and foreground occlusion, parts=" + box.parts().size());
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glDeleteFramebuffers(source);
            glDeleteFramebuffers(target);
            glDeleteTextures(red);
            glDeleteTextures(output);
        }
    }

    private static void verifyBobAndColumns(ZoneTranslucentPass pass, int program, int local, int peer) {
        float n = .05f, f = 300;
        float[] projection = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, -(f + n) / (f - n), -1,
            4, 0, -2 * f * n / (f - n), 0};
        float[] view = {-1, 0, 0, 0, 0, 1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1};
        var transform = new ZoneViewTransform(projection, view, new float[]{-1, 0, 0, 0, 1, 0, 0, 0, -1});
        var scattered = new ZoneBounds(List.of(new ChunkKey(-2, 0), new ChunkKey(1, 0)), 0, 16);
        var position = new ZoneCameraMath.Vec3(0, 8, -32);
        var camera = new ZoneCameraMath.CameraFramePacket(9, position, 0, 0, 0, 90, n, f, SIZE, SIZE, 0.5f,
            1, 1, 2, scattered, transform);
        var rect = ZoneCameraMath.scissor(camera);
        check(rect != null && rect.left == 0 && rect.right == SIZE, "摇晃后的多列投影保留边缘余量");
        pass.begin(camera, rect, true, local, peer, rect);
        draw(pass, program, camera, 56, 0, 0, 1);
        draw(pass, program, camera, 40, 1, 0, 0);
        expect(pass.framebuffer(0), 2, 8, .5f, 0, 0, .5f);
        expect(pass.framebuffer(0), 13, 8, .5f, 0, 0, .5f);
        expect(pass.framebuffer(0), 8, 8, 0, 0, 0, 0);
        var adjacent = new ZoneBounds(List.of(new ChunkKey(-1, 0), new ChunkKey(0, 0)), 0, 16);
        var continuous = new ZoneCameraMath.CameraFramePacket(10, position, 0, 0, 0, 90, n, f, SIZE, SIZE, 0.5f,
            1, 1, 3, adjacent, transform);
        pass.begin(continuous, ZoneCameraMath.scissor(continuous), true, local, 0, null);
        draw(pass, program, continuous, 40, 0, 1, 0);
        expect(pass.framebuffer(0), 8, 8, 0, .5f, 0, .5f);
        expect(pass.framebuffer(0), 9, 8, 0, .5f, 0, .5f);
        // A half-sized texel at 8 samples full-resolution texel 16, with no camera remapping.
        var depthClip = new ZoneCameraMath.ScissorRect(16, 0, 17, SIZE);
        int foreground = depth(8);
        try {
            pass.begin(continuous, null, true, local, foreground, depthClip);
            draw(pass, program, continuous, 40, 0, 1, 0);
            expect(pass.framebuffer(0), 8, 8, 0, 0, 0, 0);
            expect(pass.framebuffer(0), 9, 8, 0, .5f, 0, .5f);
        } finally { glDeleteTextures(foreground); }
        check(adjacent.perimeter().size() == 6 && !adjacent.corner(0, 0), "相邻两列的绿框移除共享边和直线中点");
        System.out.println("PASS 共享摇晃矩阵、相邻跨缝像素、独立列像素、间隙透明与对侧深度遮挡");
    }

    private static void verifyParticles(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera, int local, int peer) {
        int middle = SIZE / 4;
        var overlap = ZoneCameraMath.scissor(camera);
        glEnablei(GL_BLEND, 0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        pass.begin(camera, null, false, local, peer, overlap);
        particle(pass, program, camera, 64, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 20, 0, 1, 0, IDENTITY);
        expect(pass.framebuffer(1), middle, middle, 0, 0, 0, 0);
        expect(pass.framebuffer(0), middle, middle, 0, .5f, 0, .5f);

        pass.begin(camera, null, false, local, 0, null);
        particle(pass, program, camera, 64, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 56, 1, 0, 0, RED_TO_BLUE);
        expect(pass.framebuffer(1), middle, middle, .25f, 0, .5f, .75f);

        var outside = pixel(pass.framebuffer(0), 0, 0);
        pass.begin(camera, overlap, true, local, peer, overlap);
        particle(pass, program, camera, 52, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 40, 0, 0, 1, IDENTITY);
        expect(pass.framebuffer(0), 0, 0, outside);
        expect(pass.framebuffer(0), middle, middle, 0, 0, .5f, .5f);
        glEnablei(GL_BLEND, 0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE, GL_ONE, GL_ONE);
        particle(pass, program, camera, 38, 1, 0, 0, IDENTITY);
        expect(pass.framebuffer(0), middle, middle, .5f, 0, .5f, .5f);
        check(glIsEnabledi(GL_BLEND, 0) && glGetInteger(GL_BLEND_DST_RGB) == GL_ONE && glGetError() == GL_NO_ERROR,
            "Scoped particle replay must restore native additive blending");

        pass.begin(camera, null, false, local, 0, null);
        glDisablei(GL_BLEND, 0);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        particle(pass, program, camera, 20, 0, 0, 1, IDENTITY);
        particle(pass, program, camera, 26, 1, 0, 0, IDENTITY);
        expect(pass.framebuffer(0), middle, middle, 0, 0, 1, 1);
        check(glIsEnabled(GL_DEPTH_TEST) && glGetBoolean(GL_DEPTH_WRITEMASK) && glGetError() == GL_NO_ERROR,
            "Opaque particle sheets preserve native depth ordering and keep the original depth state");
        glDisable(GL_DEPTH_TEST);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        System.out.println("PASS 粒子三段合成、跨侧不透明遮挡、不透明粒子深度、原生批次矩阵与加色混合");
    }

    private static void particle(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera,
                                 float z, float red, float green, float blue, float[] colorMatrix) {
        glUseProgram(program);
        glUniformMatrix3fv(glGetUniformLocation(program, "NativeColor"), false, colorMatrix);
        glUniform4f(glGetUniformLocation(program, "ColorModulator"), red, green, blue, .5f);
        float normalized = (camera.farPlane - camera.nearPlane * camera.farPlane / z) / (camera.farPlane - camera.nearPlane);
        glUniform1f(glGetUniformLocation(program, "WindowDepth"), normalized);
        pass.drawParticle(() -> glDrawArrays(GL_TRIANGLES, 0, 3));
    }

    private static void verifyOffsetSheets(ZoneTranslucentPass pass, ZoneMainComposite composite,
                                           int program, int sky, int vao) {
        var area = new Area(0,0,SIZE,SIZE);
        var empty = ZoneBounds.emptyBox(0,63,2);
        var cell = empty.withCells(ZoneCells.EMPTY.with(ZoneCells.pack(0,63,2),true));
        var camera = new ZoneCameraMath.CameraFramePacket(77,new ZoneCameraMath.Vec3(.5,63.5,0),0,0,0,
            70,.05f,128,SIZE,SIZE,0,1,1,1,cell);
        var removed = new ZoneCameraMath.CameraFramePacket(78,camera.position,0,0,0,70,.05f,128,SIZE,SIZE,0,1,1,1,empty);
        var model = new ZoneModelGeometry.Model(0,63,2,null,ZoneModelGeometry.TRANSLUCENT,
            new float[]{0,0,1.5f, 1,0,1.5f, 1,1,1.5f, 0,1,1.5f});
        int back = depth(5), wall = depth(2);
        try (var mask = new ZoneModelPass(); var atlas = new TestPlane(); var output = new TestPlane(); var red = new TestPlane()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,red.fbo);
            glClearBufferfv(GL_COLOR,0,new float[]{1,0,0,1});
            glBindVertexArray(vao);
            int witness = mask.draw(camera,area,new ZoneModelGeometry.Model[]{model},true,0,true);
            pass.begin(camera,null,true,sky,0,null,true);
            pass.modelDepth(witness,mask);
            check(mask.hasSheet(0,48,0) && !mask.hasSheet(0,0,0),"Only the source section can use the sheet");
            draw(pass,program,camera,4,0,1,0,new BlockPos(0,48,0));
            expect(pass.framebuffer(1),SIZE/4,SIZE/4,0,0,0,0);
            draw(pass,program,camera,3.5f,0,0,1,new BlockPos(0,48,0));
            expect(pass.framebuffer(1),SIZE/4,SIZE/4,0,0,.5f,.5f);
            expect(pass.framebuffer(1),1,1,0,0,0,0);
            int sheet = atlas.pack(pass,area);
            for (int depth : new int[]{sky,wall}) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER,output.fbo);
                glClearBufferfv(GL_COLOR,0,new float[]{1,0,0,1});
                composite.compose(camera,area,new Local(red.texture,depth),new Peer(0,sky,sheet,true),output.fbo,area,true);
                if (depth==sky) expect(output.fbo,SIZE/2,SIZE/2,.5f,0,.5f,1);
                else expect(output.fbo,SIZE/2,SIZE/2,1,0,0,1);
            }
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,atlas.fbo);
            glClearBufferfv(GL_COLOR,0,new float[4]);
            composite.compose(camera,area,pass.localPlanes(red.texture,sky),
                new Peer(red.texture,back,atlas.texture),output.fbo,area,false);
            expect(output.fbo,SIZE/2,SIZE/2,.5f,0,.5f,1);
            pass.begin(removed,null,true,sky,0,null,true);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER,output.fbo);
            glClearBufferfv(GL_COLOR,0,new float[]{1,0,0,1});
            composite.compose(removed,area,new Local(red.texture,sky),new Peer(0,sky,atlas.pack(pass,area),true),output.fbo,area,true);
            expect(output.fbo,SIZE/2,SIZE/2,1,0,0,1);
            pass.begin(camera,null,true,sky,0,null,true);
            draw(pass,program,camera,3.5f,0,0,1);
            expect(pass.framebuffer(1),SIZE/4,SIZE/4,0,0,0,0);
            check(glGetError()==GL_NO_ERROR,"Translucent model left a GL error");
            System.out.println("PASS translucent overhang in local and peer sheets, wall, depth mismatch, removal and reset");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            glDeleteTextures(wall);
            glDeleteTextures(back);
        }
    }

    private static void verifyOwnedSheets(ZoneTranslucentPass pass, ZoneMainComposite composite,
                                          int program, int sky, int vao) {
        var area = new Area(0, 0, SIZE, SIZE);
        int color = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,SIZE,SIZE);
        int output = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,SIZE,SIZE);
        int colorFbo = ZoneOpaquePass.framebuffer(color), target = ZoneOpaquePass.framebuffer(output);
        int wall = depth(2);
        try (var atlas = new TestPlane()) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, colorFbo);
            glClearBufferfv(GL_COLOR,0,new float[]{1,0,0,1});
            for (var box : List.of(ZoneBounds.blockBox(10, 60, 0, 13, 66, 9), ZoneBounds.blockBox(0, 63, 2, 0, 63, 2),
                    ZoneBounds.emptyBox(0, 63, 4))) for (boolean trusted : new boolean[]{false,true}) {
                boolean behind = box.ownsBlock(0, 63, 2);
                var retired = box.empty() ? ZoneCells.EMPTY.with(ZoneCells.pack(0, 63, 4), true) : ZoneCells.EMPTY;
                var camera = new ZoneCameraMath.CameraFramePacket(71, new ZoneCameraMath.Vec3(.5, 63.5, 0), 0, 0, 0,
                    70, .05f, 128, SIZE, SIZE, 0, 1, 1, 1, box.withCells(retired), null, box);
                glBindVertexArray(vao);
                pass.begin(camera,null,true,sky,0,null,true);
                if (trusted) {
                    glUseProgram(program);
                    glUniformMatrix3fv(glGetUniformLocation(program,"NativeColor"),false,IDENTITY);
                    glUniform4f(glGetUniformLocation(program,"ColorModulator"),0,0,1,.5f);
                    float window = (camera.farPlane - camera.nearPlane * camera.farPlane / 4.5f) / (camera.farPlane - camera.nearPlane);
                    glUniform1f(glGetUniformLocation(program,"WindowDepth"),window);
                    glEnable(GL_BLEND);
                    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
                    pass.drawParticle(() -> glDrawArrays(GL_TRIANGLES,0,3));
                    glDisable(GL_BLEND);
                    expect(pass.framebuffer(behind ? 1 : 0),SIZE/4,SIZE/4,0,0,.5f,.5f);
                } else draw(pass,program,camera,4.5f,0,0,1);
                int sheet = atlas.pack(pass,area);
                for (boolean encoded : new boolean[]{false,true}) for (boolean occluded : new boolean[]{false,true}) {
                    int localDepth = occluded ? wall : sky;
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER,target);
                    glClearBufferfv(GL_COLOR,0,new float[]{1,0,0,1});
                    composite.compose(camera,area,new Local(color,localDepth),new Peer(0,sky,sheet,encoded),target,area,true);
                    if ((box.empty() || trusted && encoded) && !occluded) expect(target,SIZE/2,SIZE/2,.5f,0,.5f,1);
                    else expect(target,SIZE/2,SIZE/2,1,0,0,1);
                }
            }
            System.out.println("PASS held cells admit ordinary translucent geometry, with native depth and certified overhang");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            glUseProgram(program);
            glBindVertexArray(vao);
            glDeleteTextures(wall); glDeleteTextures(color); glDeleteTextures(output);
            glDeleteFramebuffers(colorFbo); glDeleteFramebuffers(target);
        }
    }

    private static void draw(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera,
                             float z, float red, float green, float blue) {
        draw(pass,program,camera,z,red,green,blue,BlockPos.ZERO);
    }

    private static void draw(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera,
                             float z, float red, float green, float blue, BlockPos section) {
        glUseProgram(program);
        glUniform4f(glGetUniformLocation(program, "ColorModulator"), red, green, blue, 0.5f);
        float normalized = (camera.farPlane - camera.nearPlane * camera.farPlane / z) / (camera.farPlane - camera.nearPlane);
        glUniform1f(glGetUniformLocation(program, "WindowDepth"), normalized);
        pass.beginLayer();
        pass.draw(section, () -> glDrawArrays(GL_TRIANGLES, 0, 3));
    }

    private static int depth(float value) {
        int texture = ZoneOpaquePass.texture(GL_R32F, GL_RED, GL_FLOAT, SIZE, SIZE);
        var pixels = new float[SIZE * SIZE];
        Arrays.fill(pixels, value);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, SIZE, SIZE, GL_RED, GL_FLOAT, pixels);
        return texture;
    }

    private static float[] pixel(int fbo, int x, int y) {
        float[] pixel = new float[4];
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
        glReadPixels(x, y, 1, 1, GL_RGBA, GL_FLOAT, pixel);
        return pixel;
    }

    private static void expect(int fbo, int x, int y, float... expected) {
        float[] actual = pixel(fbo, x, y);
        for (int i = 0; i < expected.length; i++)
            check(Math.abs(expected[i] - actual[i]) < 0.01, "透明分段像素 " + Arrays.toString(actual) + " 应为 " + Arrays.toString(expected));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private ZoneTranslucentPassTest() {}
}
