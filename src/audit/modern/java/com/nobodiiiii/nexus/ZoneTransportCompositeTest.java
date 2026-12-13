package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneRenderSchedule;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opengl.GL32C.*;

/** Draws the production compositor and native-pixel overlay in the hidden GL audit context. */
final class ZoneTransportCompositeTest {
    static void verify() throws Exception {
        budgets();
        var release = new java.util.concurrent.CompletableFuture<Void>();
        check(!ZoneFramePresenter.released(release, System.nanoTime()) && !release.isDone(),
            "Shutdown has a deadline and cannot destroy an in-use worker context");
        release.complete(null);
        check(ZoneFramePresenter.released(release, 0), "A completed worker can be reclaimed without blocking");
        verifyFrameSync();
        verifyMirrorUntilScene();
        verifyScenePixels(true);
        verifyScenePixels(false);
        verifyWorldMotion(true);
        verifyWorldMotion(false);
        verifyBoxFaces();
        verifyBoxInteriorTurns();
        verifyPairedMotion();
        verifyNativePixels(3840, 2001);
        verifyNativePixels(3840, 2160);
        verifyNativePixels(19, 11);
    }

    private static void verifyMirrorUntilScene() {
        var layout = new ZoneFrameWire.RenderLayout(7, 9, 16, 16);
        var bounds = view(1, 0, 180, 3, 16, 16).zoneBounds;
        var target = new TextureTarget(16, 16, false, false);
        var pixel = org.lwjgl.BufferUtils.createByteBuffer(4);
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, target.frameBufferId);
            glDisable(GL_SCISSOR_TEST);
            for (boolean special : new boolean[] {false, true}) {
                int mirrorX = special ? 2 : -2;
                int nativeX = -mirrorX;
                for (boolean active : new boolean[]{true, false}) {
                    var frame = new ZoneFrameWire.RenderFrame(layout, bounds, 3, special, active, null);
                    check(ZoneRenderCapture.drawsColumn(frame, nativeX, 64, 8), "Both roles draw their own terrain");
                    glClearBufferfv(GL_COLOR, 0, new float[] {0, 1, 0, 1});
                    if (ZoneRenderCapture.drawsColumn(frame, mirrorX, 64, 8)) {
                        glEnable(GL_SCISSOR_TEST);
                        glScissor(4, 4, 8, 8);
                        glClearBufferfv(GL_COLOR, 0, new float[] {1, 0, 0, 1});
                        glDisable(GL_SCISSOR_TEST);
                    }
                    glReadPixels(8, 8, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
                    check((pixel.get(0) & 255) == (active ? 255 : 0), "Only the active world retains the native mirror");
                }
            }
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            target.destroyBuffers();
        }
        System.out.println("PASS 双向前台保留地表镜像，后台仅供本侧场景");
    }

    private static void verifyScenePixels(boolean peerSpecial) {
        int w = 96, h = 64;
        var viewport = new Area(0, 0, w, h);
        var roi = new Area(3, 3, w - 3, h - 3);
        double base = peerSpecial ? 0 : -2;
        int entityX = peerSpecial ? 15 : 71;
        int wallX = peerSpecial ? 5 : 88;
        int[] textures = new int[8], fbos = new int[8];
        int depth = 0;
        float[][] clear = {{.8f,.2f,0,1}, {4,0,0,0}, {0,0,0,0}, {0,0,0,0},
            {0,1,0,1}, {3,0,0,0}, {0,0,0,0}, {.8f,.2f,0,1}};
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(viewport.bytes(1));
        try (var composite = new ZoneMainComposite()) {
            glDisable(GL_SCISSOR_TEST);
            glColorMask(true, true, true, true);
            for (int i = 0; i < textures.length; i++) {
                boolean r32f = i == 1 || i == 5;
                textures[i] = ZoneOpaquePass.texture(r32f ? GL_R32F : GL_RGBA8, r32f ? GL_RED : GL_RGBA,
                    r32f ? GL_FLOAT : GL_UNSIGNED_BYTE, w, h);
                fbos[i] = ZoneOpaquePass.framebuffer(textures[i]);
                glClearBufferfv(GL_COLOR, 0, clear[i]);
            }
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[7]);
            depth = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, w, h);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);

            glEnable(GL_SCISSOR_TEST);
            // A one-pixel staircase follows a moving entity's diagonal silhouette.
            for (int y = 22; y < 36; y++) {
                glScissor(entityX + (y - 22) / 2, y, 9, 1);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[4]);
                glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 1, 1});
            }
            for (int y = roi.top(); y < h - roi.top(); y++) {
                glScissor(roi.left(), y, roi.width(), 1);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[5]);
                glClearBufferfv(GL_COLOR, 0, new float[]{3 + .01f * (y - 3), 0, 0, 0});
            }
            glScissor(wallX, 23, 6, 13);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[1]);
            glClearBufferfv(GL_COLOR, 0, new float[]{1.5f, 0, 0, 0});
            glDisable(GL_SCISSOR_TEST);

            int[] local = Arrays.copyOf(textures, 4), peer = Arrays.copyOfRange(textures, 4, 7);
            int ground = rgba(.8f, .2f, 0), entity = rgba(1, 0, 1), underground = rgba(0, 1, 0);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, fbos[7]);
            for (int i = 0; i < 32; i++) {
                var donor = view(11 + i, base + .003 * i, 180 + .04f * i, 3, w, h);
                var current = view(12 + i, base + .003 * i, 180 + .04f * i, 3, w, h);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[7]);
                glClearBufferfv(GL_COLOR, 0, clear[7]);
                glClearBufferfv(GL_DEPTH, 0, new float[]{1});
                glViewport(1, 2, 11, 13);
                glEnable(GL_SCISSOR_TEST);
                glScissor(2, 3, 5, 7);
                glEnable(GL_CULL_FACE);
                glDepthFunc(GL_GEQUAL);
                composite.resolve(current, roi, local[1], peer[1], donor, roi, peerSpecial);
                composite.draw(current, roi, local, peer, fbos[7], donor, roi, peerSpecial);
                int[] scissor = new int[4], glView = new int[4];
                glGetIntegerv(GL_SCISSOR_BOX, scissor);
                glGetIntegerv(GL_VIEWPORT, glView);
                check(Arrays.equals(scissor, new int[]{2, 3, 5, 7}) && Arrays.equals(glView, new int[]{1, 2, 11, 13})
                    && glGetInteger(GL_DEPTH_FUNC) == GL_GEQUAL && glIsEnabled(GL_CULL_FACE), "Compositor restores native GL state");
                glDisable(GL_SCISSOR_TEST);
                glDisable(GL_CULL_FACE);
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                int foundEntity = 0;
                for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                    int pixel = rgb(pixels, w, x, y);
                    int silhouette = entityX + (y - 22) / 2;
                    boolean shape = y >= 22 && y < 36 && x >= silhouette && x < silhouette + 9;
                    boolean behindGround = x >= wallX && x < wallX + 6 && y >= 23 && y < 36;
                    boolean inCrop = x >= 3 && x < w - 3 && y >= 3 && y < h - 3;
                    double z = 3 + .01f * (y - 3);
                    boolean owns = ownsPixel(donor, x, y, z) == peerSpecial && ownsPixel(current, x, y, z) == peerSpecial;
                    check(pixel == (inCrop && owns && !behindGround ? shape ? entity : underground : ground),
                        "Unexpected pixel for equal camera poses " + x + "," + y + " frame=" + i + " peerSpecial=" + peerSpecial);
                    if (pixel == entity) foundEntity++;
                }
                check(foundEntity == 9 * 14, "The complete entity silhouette must survive every moving frame");
            }
            check(glGetError() == GL_NO_ERROR, "Composite GL state");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteFramebuffers(fbos);
            glDeleteTextures(textures);
            glDeleteTextures(depth);
            glDepthFunc(GL_LEQUAL);
        }
        System.out.println("PASS " + (peerSpecial ? "区内→区外" : "区外→区内") + " 连续 32 帧逐像素合成，地表遮挡正确，实体轮廓 126/126 像素");
    }

    private static boolean ownsPixel(CameraFramePacket camera, int x, int y, double z) {
        var eye = camera.eye();
        var ray = camera.ray(x + .5, camera.height - y - .5);
        return camera.zoneBounds.owns(eye.x + ray.x * z, eye.z + ray.z * z)
            && camera.zoneBounds.loadsHeight(eye.y + ray.y * z);
    }

    private static final int SKY = rgba(.10f, .25f, .50f), MIRROR = rgba(.20f, .40f, .20f),
        SURFACE = rgba(.25f, .55f, .25f), CAVE = rgba(.05f, .85f, .85f), ACTOR = rgba(1, 0, 1), WALL = rgba(.75f, .35f, .1f);

    private static void verifyWorldMotion(boolean peerSpecial) {
        int w = 320, h = 200;
        int direction = peerSpecial ? 1 : -1;
        float yaw = peerSpecial ? 0 : 180;
        var bounds = new ZoneBounds(0, 1, 0, 1, -64, 320);
        var donor = camera(1, new Vec3(8, 72, -9 * direction), yaw, 25, w, h, bounds);
        var output = new Area(12, 12, w - 12, h - 12);
        var donorArea = new Area(ZoneRenderCapture.captureArea(donor, ZoneCameraMath.peerArea(donor, !peerSpecial)));
        var cropped = new Area(w / 2, donorArea.top(), donorArea.right(), donorArea.bottom());
        var expected = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        var rendered = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        var target = new TextureTarget(w, h, true, false);
        var source = new TextureTarget(w, h, true, false);
        int empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glDeleteFramebuffers(emptyFbo);
        int program = worldProgram();
        int vao = glGenVertexArrays();
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass(); var composite = new ZoneMainComposite()) {
            for (int i = 0; i < 4; i++) {
                boolean missingRoof = i == 3;
                var current = camera(2 + i, new Vec3(8 + (i == 0 ? 0 : .12), 72, -9 * direction), yaw + 12, 36, w, h, bounds);
                Area crop = i == 2 ? cropped : donorArea;

                beginWorld(program, vao, target, current);
                worldTerrain(program, direction, SURFACE, true, true);
                quad(program, WALL, 3, 64, -3 * direction, 5, 74, -3 * direction);
                read(target, expected);

                beginWorld(program, vao, source, donor);
                worldTerrain(program, direction, SURFACE, !missingRoof, !missingRoof);
                peer.capture(donor, new ZoneCameraMath.ScissorRect(crop.left(), crop.top(), crop.right(), crop.bottom()), source, null);

                beginWorld(program, vao, target, current);
                quad(program, MIRROR, .3f, 63, .3f * direction, 15.7f, 63, 15.7f * direction);
                quad(program, WALL, 3, 64, -3 * direction, 5, 74, -3 * direction);
                local.capture(current, null, target, null);
                int[] nativePlanes = {local.colorTexture(), local.depthTexture(), empty, empty};
                int[] sharedPlanes = {peer.colorTexture(), peer.depthTexture(), empty};
                composite.resolve(current, output, nativePlanes[1], sharedPlanes[1], donor, crop, peerSpecial);
                composite.draw(current, output, nativePlanes, sharedPlanes, target.frameBufferId, donor, crop, peerSpecial);
                read(target, rendered);

                int surface = 0, mirror = 0, actorCore = 0;
                for (int y = 12; y < h - 12; y++) for (int x = 12; x < w - 12; x++) {
                    int reference = rgb(expected, w, x, y), actual = rgb(rendered, w, x, y);
                    if (reference == WALL) check(actual == WALL, "The local wall must occlude the shared scene");
                    if (reference == SURFACE) {
                        check(actual == SURFACE || actual == MIRROR || actual == ACTOR,
                            "The visible roof must stay continuous, including at the capture edge " + x + "," + y);
                        if (actual == SURFACE) surface++;
                        if (actual == MIRROR) mirror++;
                    }
                    if (i < 2 && reference == ACTOR && rgb(expected, w, x - 2, y) == ACTOR
                        && rgb(expected, w, x + 2, y) == ACTOR && rgb(expected, w, x, y - 2) == ACTOR
                        && rgb(expected, w, x, y + 2) == ACTOR) {
                        check(actual == ACTOR, "Aligned scene must retain the interior of the donor entity");
                        actorCore++;
                    }
                }
                if (i < 2) check(actorCore > 30 && surface > 1000, "Rotation must show live donor terrain and the entity");
                if (i == 2) check(mirror > 500 && surface > 100, "A partial crop must mix valid donor pixels with native terrain");
                if (missingRoof) check(mirror > 3000 && surface == 0, "An incomplete peer cannot paint the cave over the native roof");
                if (i < 2) verifyCloudDepth(target, rendered, expected, output, i == 1);
            }
            check(glGetError() == GL_NO_ERROR, "World and cloud fixtures leave no GL errors");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        System.out.println("PASS " + (peerSpecial ? "区外看区内" : "区内看区外")
            + " 12° yaw、11° pitch 与 0.12 格平移，地表连续、实体内部无空洞、缺顶洞穴不叠画，Fast/Fancy 云层与建筑遮挡正确");
    }

    private static int worldProgram() {
        int vertex = ZoneOpaquePass.shader(GL_VERTEX_SHADER, """
            #version 150
            uniform mat4 projection, view;
            uniform vec3 eye, low, high;
            const vec2 corners[6] = vec2[6](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,0), vec2(1,1), vec2(0,1));
            void main() {
                vec2 uv = corners[gl_VertexID];
                vec3 p = mix(low, high, low.x == high.x ? vec3(0, uv.x, uv.y) : vec3(uv.x, uv.y, uv.y));
                gl_Position = projection * view * vec4(p - eye, 1.0);
            }
            """);
        int fragment = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, """
            #version 150
            uniform vec3 rgb;
            out vec4 color;
            void main() { color = vec4(rgb, 1.0); }
            """);
        int program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        check(glGetProgrami(program, GL_LINK_STATUS) == GL_TRUE, glGetProgramInfoLog(program));
        return program;
    }

    private static void verifyBoxFaces() {
        int w = 96, h = 80;
        var box = ZoneBounds.blockBox(4, 60, 4, 7, 63, 7);
        var area = new Area(0, 0, w, h);
        var layout = new ZoneFrameWire.RenderLayout(7, 9, w, h);
        var special = new ZoneFrameWire.RenderFrame(layout, box, 3, true, false, null);
        var main = new ZoneFrameWire.RenderFrame(layout, box, 3, false, false, null);
        check(ZoneRenderCapture.drawsColumn(special, 0, 48, 0) && ZoneRenderCapture.drawsColumn(main, 0, 48, 0)
            && !ZoneRenderCapture.drawsColumn(special, 0, 64, 0) && ZoneRenderCapture.drawsColumn(main, 0, 64, 0),
            "混合区段必须保留两端实际拥有的网格");
        var one = ZoneBounds.blockBox(4, 63, 4, 7, 64, 7);
        check(ZoneSectionVisibility.firstSectionY(one) == 48 && ZoneSectionVisibility.afterLastSectionY(one) == 80,
            "两格薄盒跨两个原生 Section");

        float[][] faces = {
            {-1,62,6, -90,0, 4,60,4, 4,64,8},
            {13,62,6, 90,0, 8,60,4, 8,64,8},
            {6,55,6, 0,-90, 4,60,4, 8,60,8},
            {6,69,6, 0,90, 4,64,4, 8,64,8},
            {6,62,-1, 0,0, 4,60,4, 8,64,4},
            {6,62,13, 180,0, 4,60,8, 8,64,8}
        };
        var target = new TextureTarget(w, h, true, false);
        var source = new TextureTarget(w, h, true, false);
        var reference = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        var rendered = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        int empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glDeleteFramebuffers(emptyFbo);
        int program = worldProgram(), vao = glGenVertexArrays();
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass(); var composite = new ZoneMainComposite()) {
            for (int index = 0; index < faces.length; index++) {
                var f = faces[index];
                var donor = camera(1, new Vec3(f[0], f[1], f[2]), f[3], f[4], w, h, box);
                for (int variant = 0; variant < (index == 3 ? 3 : 2); variant++) {
                    boolean moved = variant == 1;
                    var current = moved
                        ? camera(2, new Vec3(f[0] + .12, f[1], f[2]), f[3] + 12, f[4], w, h, box) : donor;
                    beginWorld(program, vao, source, donor);
                    quad(program, SURFACE, f[5], f[6], f[7], f[8], f[9], f[10]);
                    peer.capture(donor, null, source, null);
                    beginWorld(program, vao, target, current);
                    if (index == 3) {
                        quad(program, CAVE, 4, 59, 4, 8, 59, 8);
                        quad(program, ACTOR, 3.0f, 66, 5.6f, 5.2f, 66, 6.4f);
                    }
                    local.capture(current, null, target, null);
                    composite.resolve(current, area, local.depthTexture(), peer.depthTexture(), donor, area, true);
                    composite.draw(current, area, new int[]{local.colorTexture(), local.depthTexture(), empty, empty},
                        new int[]{peer.colorTexture(), peer.depthTexture(), empty}, target.frameBufferId, donor, area, true);
                    read(target, rendered);
                    check(rgb(rendered, w, w / 2, h / 2) == SURFACE, "精确边界面未显示 " + index + " move=" + moved);
                    for (int y = h / 2 - 4; y <= h / 2 + 4; y++) for (int x = w / 2 - 4; x <= w / 2 + 4; x++)
                        check(rgb(rendered, w, x, y) == SURFACE, "薄盒内部出现白线或地下覆盖 " + index);
                    if (index == 3 && !moved) {
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
                        glEnable(GL_DEPTH_TEST);
                        glDepthMask(true);
                        glDepthFunc(GL_LEQUAL);
                        verifyCloudDepth(target, rendered, reference, new Area(16, 12, w - 16, h - 12), variant == 2);
                    }
                }
            }
            var split = ZoneBounds.union(java.util.List.of(ZoneBounds.blockBox(-4, 60, 4, -2, 63, 7),
                ZoneBounds.blockBox(1, 60, 4, 3, 63, 7)));
            var view = camera(4, new Vec3(0, 62, -1), 0, 0, w, h, split);
            beginWorld(program, vao, source, view);
            quad(program, SURFACE, -4, 60, 4, 4, 64, 4);
            peer.capture(view, null, source, null);
            beginWorld(program, vao, target, view);
            quad(program, CAVE, -10, 50, 9, 10, 74, 9);
            local.capture(view, null, target, null);
            composite.resolve(view, area, local.depthTexture(), peer.depthTexture(), view, area, true);
            composite.draw(view, area, new int[]{local.colorTexture(), local.depthTexture(), empty, empty},
                new int[]{peer.colorTexture(), peer.depthTexture(), empty}, target.frameBufferId, view, area, true);
            read(target, rendered);
            check(rgb(rendered, w, w / 2, h / 2) == CAVE && rgb(rendered, w, w / 2 - 22, h / 2) == SURFACE
                && rgb(rendered, w, w / 2 + 22, h / 2) == SURFACE, "两个时区同时可见，间隙保留主世界像素");
            check(glGetError() == GL_NO_ERROR, "方块盒合成无 OpenGL 错误");
        } finally {
            glUseProgram(0);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        System.out.println("PASS 方块盒六面、4 格薄盒、盒顶/底、12° 旋转加平移及云遮挡");
    }

    private static void verifyBoxInteriorTurns() {
        int w = 192, h = 120;
        var box = ZoneBounds.blockBox(-2, 60, -2, 1, 64, 1);
        var area = new Area(0, 0, w, h);
        var eye = new Vec3(0, 62, 1.75);
        var target = new TextureTarget(w, h, true, false);
        var source = new TextureTarget(w, h, true, false);
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        int empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glDeleteFramebuffers(emptyFbo);
        int program = worldProgram(), vao = glGenVertexArrays();
        try (var local = new ZoneOpaquePass(); var priorLocal = new ZoneOpaquePass();
             var peer = new ZoneOpaquePass(); var composite = new ZoneMainComposite()) {
            for (float[] turn : new float[][]{{0, 0}, {10, 0}, {-10, 0}, {0, 10}, {0, -10}, {7, -4}}) {
                var coverage = new ZoneExteriorView();
                float yaw = turn[0], pitch = turn[1];
                var prior = camera(1, eye, -yaw / 2, -pitch / 2, w, h, box);
                var nativeView = camera(2, eye, 0, 0, w, h, box);
                var original = nativeView.transform.projection();
                check(coverage.supply(prior, 0) == prior, "First box frame must use the native viewport");
                var donor = coverage.supply(nativeView, 16_000_000L);
                check(Arrays.equals(original, nativeView.transform.projection())
                    && new ZoneFrameWire.Stamp(donor).equals(new ZoneFrameWire.Stamp(nativeView)),
                    "Exterior coverage must preserve the foreground and transport dimensions");
                check(coverage.supply(nativeView, 96_000_000L) == nativeView, "Stationary view returns to native sampling");
                beginWorld(program, vao, source, donor);
                quad(program, SURFACE, -180, -120, 40, 180, 220, 40);
                peer.capture(donor, null, source, null);
                beginWorld(program, vao, target, nativeView);
                quad(program, WALL, -.08f, 61.92f, 1.95f, .08f, 62.08f, 1.95f);
                priorLocal.capture(nativeView, null, target, null);
                var priorCapture = new ZoneOpaqueHistory.Entry(nativeView, area, priorLocal.colorTexture(), priorLocal.depthTexture());
                composite.releaseScene();
                for (boolean paired : new boolean[]{false, true}) for (double dx : new double[]{0, .12}) {
                    var current = camera(3, new Vec3(dx, eye.y, eye.z), yaw, pitch, w, h, box);
                    beginWorld(program, vao, target, current);
                    // The active world is void outside the box, with one native occluder.
                    quad(program, ACTOR, -.08f, 61.92f, 1.95f, .08f, 62.08f, 1.95f);
                    local.capture(current, null, target, null);
                    if (paired) composite.resolvePaired(current, area, local.depthTexture(), priorCapture,
                        peer.colorTexture(), peer.depthTexture(), donor, area, false);
                    else composite.resolve(current, area, local.depthTexture(), peer.depthTexture(), donor, area, false);
                    composite.draw(current, area, new int[]{local.colorTexture(), local.depthTexture(), empty, empty},
                        new int[]{peer.colorTexture(), peer.depthTexture(), empty}, target.frameBufferId, donor, area, false);
                    read(target, pixels);
                    int holes = 0, actor = 0, pairedPixels = 0;
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                        int pixel = rgb(pixels, w, x, y);
                        if (pixel == WALL) pairedPixels++;
                        else if (pixel == ACTOR) actor++;
                        else if (pixel != SURFACE) holes++;
                    }
                    if (paired && yaw == 0 && pitch == 0 && dx == 0)
                        check(pairedPixels > 500 && actor == 0, "Opaque color must come from the same sample as peer color");
                    check(holes == 0 && actor + pairedPixels > 500, "Box interior lost exterior pixels or native occlusion: yaw="
                        + yaw + " pitch=" + pitch + " dx=" + dx + " paired=" + paired + " holes=" + holes + " actor=" + actor);
                }
            }
            verifyFlushFaces(program, vao, target, source, local, priorLocal, peer, composite, empty, pixels, area);
            check(glGetError() == GL_NO_ERROR, "Box interior turns left GL errors");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        System.out.println("PASS 方块盒内近边界水平、俯仰和斜向转头，远景无空洞且本地遮挡保留");
    }

    private static void verifyFlushFaces(int program, int vao, TextureTarget target, TextureTarget source,
                                         ZoneOpaquePass local, ZoneOpaquePass prior, ZoneOpaquePass peer,
                                         ZoneMainComposite composite, int empty, ByteBuffer pixels, Area area) {
        int w = area.width(), h = area.height(), sample = 10;
        for (boolean peerSpecial : new boolean[]{true, false}) {
            var box = peerSpecial ? ZoneBounds.blockBox(0, 50, -16, 15, 74, 15)
                : ZoneBounds.blockBox(-16, 50, -16, -1, 74, 15);
            for (double distance : new double[]{.35, 5, 9, 14}) {
                for (int i = 0; i < 4; ++i) {
                    float yaw = -70 + i * 2;
                    var donor = camera(++sample, new Vec3(-distance, 62, 0), yaw, 0, w, h, box, 3, 256);
                    var current = i == 0 ? donor : camera(++sample,
                        new Vec3(-distance + .04, 62, .025), yaw - 1.25f, 0, w, h, box, 3, 256);
                    beginWorld(program, vao, source, donor);
                    quad(program, SURFACE, 0, 50, -16, 0, 75, 16);
                    peer.capture(donor, null, source, null);
                    // Alternate sky and a differently colored coplanar surface behind
                    // the boundary. A nearer local slab covers only the upper half.
                    for (var view : new CameraFramePacket[]{donor, current}) {
                        beginWorld(program, vao, target, view);
                        if (i % 2 == 1) quad(program, MIRROR, 0, 50, -16, 0, 75, 16);
                        quad(program, WALL, -.0625f, 62, -16, -.0625f, 75, 16);
                        if (view == donor) prior.capture(donor, null, target, null);
                    }
                    local.capture(current, null, target, null);
                    if (i == 3) composite.resolve(current, area, local.depthTexture(), peer.depthTexture(), donor, area, peerSpecial);
                    else composite.resolvePaired(current, area, local.depthTexture(),
                        new ZoneOpaqueHistory.Entry(donor, area, prior.colorTexture(), prior.depthTexture()),
                        peer.colorTexture(), peer.depthTexture(), donor, area, peerSpecial);
                    composite.draw(current, area, new int[]{local.colorTexture(), local.depthTexture(), empty, empty},
                        new int[]{peer.colorTexture(), peer.depthTexture(), empty}, target.frameBufferId, donor, area, peerSpecial);
                    read(target, pixels);
                    int wrong = 0;
                    for (int y = h / 2 - 12; y < h / 2 + 12; ++y) for (int x = w / 2 - 16; x < w / 2 + 16; ++x)
                        if (rgb(pixels, w, x, y) != (y < h / 2 ? SURFACE : WALL)) wrong++;
                    check(wrong == 0, "Flush box face leaked or covered a nearer slab, peerSpecial=" + peerSpecial
                        + " distance=" + distance + " variant=" + i + " wrong=" + wrong);
                }
            }
        }
        System.out.println("PASS 方块与边界共面的双向斜视、移动、同深度归属和前景遮挡");
    }

    private static void verifyPairedMotion() {
        int w = 640, h = 360;
        var box = ZoneBounds.blockBox(-2, 60, -2, 1, 64, 1);
        var area = new Area(0, 0, w, h);
        var target = new TextureTarget(w, h, true, false);
        var reference = org.lwjgl.BufferUtils.createByteBuffer(w * 4);
        var actual = org.lwjgl.BufferUtils.createByteBuffer(w * 4);
        int empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glDeleteFramebuffers(emptyFbo);
        int program = worldProgram(), vao = glGenVertexArrays();
        try (var history = new ZoneOpaqueHistory(); var peer = new ZoneOpaquePass(); var composite = new ZoneMainComposite()) {
            var donor = camera(1, new Vec3(0, 62, 0), 0, 0, w, h, box);
            beginWorld(program, vao, target, donor);
            quad(program, SURFACE, -100, -80, 36, 100, 200, 36);
            quad(program, ACTOR, -.5f, 61, 4, .5f, 63, 4);
            peer.capture(donor, null, target, null);
            beginWorld(program, vao, target, donor);
            history.next(new ZoneFrameWire.Stamp(donor)).capture(donor, null, target, null);
            history.captured(donor, area);
            var captured = history.find(1);
            check(captured != null && history.find(2) == null, "Only exact sample matches are usable");
            int slots = ZoneOpaqueHistory.capacity(w, h);
            check(slots >= 4 && ZoneOpaqueHistory.capacity(3840, 2160) < slots, "Limit high-resolution history storage");
            for (int i = 1; i <= slots + 1; ++i) {
                var current = camera(i + 1, new Vec3((i % 2 == 0 ? -1 : 1) * i * .072, 62, 0), 0, 0, w, h, box);
                beginWorld(program, vao, target, current);
                quad(program, SURFACE, -100, -80, 36, 100, 200, 36);
                quad(program, ACTOR, -.5f, 61, 4, .5f, 63, 4);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
                glReadPixels(0, h / 2, w, 1, GL_RGBA, GL_UNSIGNED_BYTE, reference);
                beginWorld(program, vao, target, current);
                var local = history.next(new ZoneFrameWire.Stamp(current));
                local.capture(current, null, target, null);
                history.captured(current, area);
                check((history.find(1) == null) == (i >= slots), "Local samples expire on ring wrap");
                if (i == 1) {
                    try {
                        composite.resolvePaired(current, area, local.depthTexture(), history.find(2),
                            peer.colorTexture(), peer.depthTexture(), donor, area, false);
                        throw new AssertionError("Different camera samples cannot form a pair");
                    } catch (IllegalArgumentException expected) {
                        check(composite.pairedSample() == -1, "Do not cache a mismatched pair");
                    }
                }
                composite.resolvePaired(current, area, local.depthTexture(), captured,
                    peer.colorTexture(), peer.depthTexture(), donor, area, false);
                check(composite.pairedSample() == 1, "Reuse the complete pair after its local slot has rotated");
                composite.draw(current, area, new int[]{local.colorTexture(), local.depthTexture(), empty, empty},
                    new int[]{peer.colorTexture(), peer.depthTexture(), empty}, target.frameBufferId, donor, area, false);
                glReadPixels(0, h / 2, w, 1, GL_RGBA, GL_UNSIGNED_BYTE, actual);
                int different = 0;
                for (int x = w / 4; x < w * 3 / 4; x++) {
                    check(rgb(actual, w, x, 0) != SKY, "Lateral motion exposed a hole at " + x);
                    if (rgb(actual, w, x, 0) != rgb(reference, w, x, 0)) different++;
                }
                check(different <= 2, "Near silhouette lagged by " + different + " pixels on sample " + i);
            }
            var next = camera(20, donor.position, 0, 0, w, h, box, 4, 64);
            history.next(new ZoneFrameWire.Stamp(next));
            check(history.find(slots + 2) == null, "Ownership changes must invalidate local samples");
            check(glGetError() == GL_NO_ERROR, "Paired motion left GL errors");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            target.destroyBuffers();
        }
        System.out.println("PASS 方块盒双向横移近柱与远墙遮挡、同帧复用和历史淘汰");
    }

    private static void beginWorld(int program, int vao, TextureTarget target, CameraFramePacket camera) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
        glViewport(0, 0, camera.width, camera.height);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDepthFunc(GL_LEQUAL);
        var sky = channels(SKY);
        glClearBufferfv(GL_COLOR, 0, new float[]{sky[0], sky[1], sky[2], 1});
        glClearBufferfv(GL_DEPTH, 0, new float[]{1});
        glBindVertexArray(vao);
        glUseProgram(program);
        glUniformMatrix4fv(glGetUniformLocation(program, "projection"), false, camera.transform.projection());
        glUniformMatrix4fv(glGetUniformLocation(program, "view"), false, camera.transform.view());
        glUniform3f(glGetUniformLocation(program, "eye"), (float) camera.position.x, (float) camera.position.y, (float) camera.position.z);
    }

    private static void worldTerrain(int program, int direction, int color, boolean roof, boolean actor) {
        quad(program, CAVE, .4f, 59, .4f * direction, 15.6f, 59, 15.6f * direction);
        if (roof) quad(program, color, .3f, 63, .3f * direction, 15.7f, 63, 15.7f * direction);
        if (actor) quad(program, ACTOR, 7, 63, 6 * direction, 9, 66, 6 * direction);
    }

    private static float[] channels(int rgb) {
        return new float[]{(rgb & 255) / 255.0f, ((rgb >> 8) & 255) / 255.0f, (rgb >> 16) / 255.0f};
    }

    private static void quad(int program, int color, float x, float y, float z, float endX, float endY, float endZ) {
        glUniform3fv(glGetUniformLocation(program, "rgb"), channels(color));
        glUniform3f(glGetUniformLocation(program, "low"), x, y, z);
        glUniform3f(glGetUniformLocation(program, "high"), endX, endY, endZ);
        glDrawArrays(GL_TRIANGLES, 0, 6);
    }

    private static void read(TextureTarget target, ByteBuffer pixels) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
        glReadPixels(0, 0, target.viewWidth, target.viewHeight, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    }

    private static void verifyCloudDepth(TextureTarget target, ByteBuffer before, ByteBuffer after, Area output, boolean fancy) {
        int clouds = ZoneOpaquePass.program("""
            #version 150
            out vec4 color;
            void main() {
                gl_FragDepth = 0.9995;
                color = vec4(1.0, 1.0, 1.0, 0.5);
            }
            """, "color");
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            glUseProgram(clouds);
            glEnable(GL_BLEND);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            if (fancy) {
                glColorMask(false, false, false, false);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                glColorMask(true, true, true, true);
            }
            glDrawArrays(GL_TRIANGLES, 0, 3);
            read(target, after);
            int inside = 0, outside = 0, occluded = 0;
            int w = target.viewWidth, h = target.viewHeight;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int initial = rgb(before, w, x, y), actual = rgb(after, w, x, y);
                if (initial == SKY) {
                    check((actual & 255) >= 139 && (actual & 255) <= 142, "Clouds must cover native sky across the entire framebuffer");
                    if (x >= output.left() && x < output.right() && y >= output.top() && y < output.bottom()) inside++;
                    else outside++;
                } else {
                    check(actual == initial, "Native and donor terrain must obscure clouds behind them");
                    occluded++;
                }
            }
            check(inside > 100 && outside > 100 && occluded > 1000, "Both sky regions and foreground occlusion were exercised");
        } finally {
            glDisable(GL_BLEND);
            glUseProgram(previous);
            glDeleteProgram(clouds);
        }
    }

    private static int rgba(float r, float g, float b) {
        return Math.round(r * 255) | Math.round(g * 255) << 8 | Math.round(b * 255) << 16;
    }

    private static int rgb(ByteBuffer pixels, int width, int x, int y) {
        int offset = (y * width + x) * 4;
        return (pixels.get(offset) & 255) | (pixels.get(offset + 1) & 255) << 8 | (pixels.get(offset + 2) & 255) << 16;
    }

    private static CameraFramePacket view(long key, double move, float yaw, long epoch, int w, int h) {
        return camera(key, new Vec3(1 + move, -40, 8), yaw, 0, w, h, new ZoneBounds(-1, 0, 0, 1, -64, 320), epoch, 32);
    }

    private static CameraFramePacket camera(long key, Vec3 position, float yaw, float pitch, int w, int h, ZoneBounds bounds) {
        return camera(key, position, yaw, pitch, w, h, bounds, 3, 64);
    }

    private static CameraFramePacket camera(long key, Vec3 position, float yaw, float pitch, int w, int h, ZoneBounds bounds,
                                             long epoch, float far) {
        float near = .05f;
        double angle = Math.toRadians(yaw - 180);
        float s = (float) Math.sin(angle), c = (float) Math.cos(angle);
        float sp = (float) Math.sin(Math.toRadians(pitch)), cp = (float) Math.cos(Math.toRadians(pitch));
        var rotation = new float[]{c,sp*s,-cp*s,0, 0,cp,sp,0, s,-sp*c,cp*c,0, 0,0,0,1};
        var projection = new float[]{(float) h / w,0,0,0, 0,1,0,0, 0,0,-(far + near) / (far - near),-1, 0,0,-2 * far * near / (far - near),0};
        return new CameraFramePacket(key, position, yaw, pitch, 0, 90, near, far, w, h, 1, epoch, 7, 9, bounds,
            new ZoneViewTransform(projection, rotation, new float[]{c,sp*s,-cp*s, 0,cp,sp, s,-sp*c,cp*c}));
    }

    private static void verifyFrameSync() throws Exception {
        int port;
        try (var reserve = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = reserve.getLocalPort(); }
        var previous = System.setProperty("nexus.hubPort", Integer.toString(port));
        var connections = new AtomicInteger();
        var bounds = view(1, 0, 180, 3, 3840, 2001).zoneBounds;
        var layout = new ZoneFrameWire.RenderLayout(7, 9, 3840, 2001);
        var dpi = new ZoneFrameWire.UiGeometry(3840, 2001, 3840, 2001, 3840, 2001, 3840, 2001, 2560, 1334,
            1.5f, 1.5f, 8, 480, 251);
        var smallerScale = new ZoneFrameWire.UiGeometry(3840, 2001, 3840, 2001, 3840, 2001, 3840, 2001, 2560, 1334,
            1.5f, 1.5f, 4, 960, 501);
        try (var host = new ZoneFrameSync(null);
             var hub = new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, data, id) -> {
                 throw new AssertionError("FrameSync must never use one-shot RPC");
             })) {
            hub.frameControl((lease, link) -> {
                connections.incrementAndGet();
                host.connect(link, () -> hub.active(lease));
            });
            var instance = new LoopbackHub.Instance("frame-fixture", "1.18.2", "Frame fixture", LoopbackHub.Status.MENU);
            byte[] proof = LoopbackHub.secret();
            LoopbackHub.discover(instance, proof);
            check(host.connectedLease() == null, "Discovery cannot authorize the native bridge");
            hub.approve(instance.id(), new com.google.gson.JsonObject());
            check(host.connectedLease() == null, "Wait for the paired frame connection before loading the native bridge");
            host.configure(layout, bounds, 3, false, dpi, 1, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
            check(!ZoneFramePresenter.canPresentDuringEdit(host.config(), null), "区块列换帧保护");
            try (var hidden = new ZoneFrameSync(LoopbackHub.discover(instance, proof))) {
                await(() -> host.interactionPeer() && hidden.config() != null);
                check(host.connectedLease() != null && hidden.connectedLease() != null, "Both endpoints have a verified frame lease");
                check(hidden.camera(hidden.config()) == null, "A fresh session starts with no donor camera");
                host.localPaused(true);
                await(hidden::pausedByPeer);
                host.localPaused(false);
                await(() -> !hidden.pausedByPeer());
                host.configure(layout, bounds, 3, false, dpi, 2, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                var camera = host.publish(view(0, 0, 180, 3, 3840, 2001), 0, 64, 0, 0);
                await(() -> hidden.config().uiEpoch() == 2 && hidden.camera(hidden.config()) != null);
                check(ZoneFramePresenter.drawsHiddenWorld(hidden.decision(), hidden.config().gpuBackend()),
                    "The first visible camera starts the peer renderer on the existing event stream");
                check(hidden.config().geometry().equals(dpi) && hidden.config().layout().width == 3840,
                    "The negotiated world and UI have the same native dimensions");
                int peerPid = Math.toIntExact(ProcessHandle.current().pid());
                var foreground = new com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo(1, peerPid, 5, 0, 0, 3840, 2001);
                var background = new com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo(1, peerPid, 1, 0, 0, 3840, 2001);
                var confirmed = new ZoneWindowHandoff.Status(foreground, dpi, true, 3, 3, 7, null,
                    new BorderlessWindow.Restore(-1430, 120, 1280, 720, false));
                var pending = new ZoneWindowHandoff.Status(background, dpi, false, -1, 3, 7, null, null);
                check(ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, false, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), true, false, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, true, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, false, foreground)
                    && !ZoneWindowHandoff.mayPark(pending, hidden.config(), false, false, background),
                    "Only the rear window with a confirmed replacement may be hidden");
                host.window(confirmed);
                await(() -> confirmed.equals(hidden.peerWindow()));
                host.window(pending);
                await(() -> pending.equals(hidden.peerWindow()));
                check(ZoneWindowHandoff.Status.focused(confirmed, hidden.config())
                    && !ZoneWindowHandoff.Status.focused(pending, hidden.config()),
                    "A native frame and aligned rectangle without Win32 foreground do not settle a window handoff");
                host.configure(layout, bounds, 3, false, smallerScale, 3, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                await(() -> hidden.config().uiEpoch() == 3);
                check(hidden.config().geometry().equals(smallerScale) && hidden.camera(hidden.config()).cameraSampleId == camera.cameraSampleId,
                    "A scale-only change keeps a matching camera");
                check(host.ownsAuthority(host.config()) && !hidden.ownsAuthority(hidden.config()), "Exterior owns the first camera");
                check(hidden.publish(view(0, 0, 180, 3, 3840, 2001), 0, 64, 0, 0) == null, "A peer cannot publish the camera");
                host.configure(layout, bounds, 4, true, smallerScale, 3, 0);
                await(() -> hidden.ownsAuthority(hidden.config()));
                check(!host.ownsAuthority(host.config()) && host.camera(host.config()) == null, "Old view is fenced on both sides");
                for (int i = 0; i < 64; i++) hidden.publish(view(0, -.002 * i, 180 + .1f * i, 4, 3840, 2001), 0, 64, 0, 0);
                await(() -> {
                    var newest = host.camera(host.config());
                    return newest != null && newest.cameraSampleId == 64;
                });
                check(host.camera(host.config()).activeOwnerEpoch == 4 && connections.get() == 1,
                    "A writer on either endpoint can immediately publish the latest camera on the existing connection");

                hidden.localPaused(true);
                await(host::pausedByPeer);
                var box = ZoneBounds.blockBox(-4, 63, 1, 1, 65, 4);
                host.configure(new ZoneFrameWire.RenderLayout(8, 10, 3840, 2001), box, 5, false, dpi, 4,
                    com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                var oldComposite = new ZoneFrameWire.RenderFrame(host.config().layout(), box, 5, false, true, null);
                check(ZoneFramePresenter.canPresentDuringEdit(host.config(), null)
                    && !ZoneFramePresenter.canPresentDuringEdit(host.config(), oldComposite), "迁移中主端持续显示原生画面，丢弃旧合成帧");
                check(!host.pausedByPeer(), "上一任玩家的暂停不得影响新一代主端玩家");
                await(() -> hidden.config().epoch() == 5);
                hidden.localPaused(false);
                host.localPaused(true);
                await(hidden::pausedByPeer);
                host.localPaused(false);
                await(() -> !hidden.pausedByPeer());
                check(hidden.config().bounds().writeGeometry().equals(box.writeGeometry())
                    && hidden.config().bounds().ownsBlock(-4, 63, 1) && !hidden.config().bounds().ownsBlock(-4, 66, 1)
                    && connections.get() == 1, "方块盒控制消息必须完整传递半开三轴坐标");
                var high = new CameraFramePacket(0, new Vec3(0, 65, 2), 180, 0, 0, 90, .05f, 64,
                    3840, 2001, 1, 5, 8, 10, box);
                host.publish(high, 0, 96, 2, 0);
                await(() -> hidden.camera(hidden.config()) != null);
                Thread.sleep(520);
                host.publish(high, 0, 96, 2, 0);
                await(() -> hidden.parkWindow(hidden.config()));
                host.publish(high, 0, 70, 2, 0);
                await(() -> !hidden.parkWindow(hidden.config()));
                host.prewarmLanding(new com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point(0, 65, 2));
                await(() -> hidden.warmLanding() != null && hidden.warmLanding().x == 0);
                host.localMaster(.45f);
                await(() -> hidden.peerMaster(hidden.config()) == .45f);
                verifyEnvironment(host, hidden, 75000);
                host.configure(new ZoneFrameWire.RenderLayout(8, 10, 3840, 2001), box, 6, true, dpi, 4,
                    com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                await(() -> hidden.config().epoch() == 6);
                check(!ZoneFramePresenter.canPresentDuringEdit(hidden.config(), null), "迁移中不提前放行客端画面");
                check(!host.parkWindow(host.config()) && !hidden.parkWindow(hidden.config()),
                    "Changing owners restores both windows before the first native frame");
                hidden.prewarmLanding(new com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point(-2, 64, 2));
                await(() -> host.warmLanding() != null && host.warmLanding().x == -1);
                check(hidden.peerMaster(hidden.config()) < 0, "切换后旧前台音量应失效");
                hidden.localMaster(.25f);
                await(() -> host.peerMaster(host.config()) == .25f);
                verifyEnvironment(host, hidden, 1000);
                hidden.localMaster(0);
                await(() -> host.peerMaster(host.config()) == 0);
                System.out.println("PASS 方块盒环境始终来自主端，音量随玩家切换并支持静音");
                var eye = new Vec3(0, 64, 2);
                for (float yaw : new float[]{179, -176}) {
                    var pose = camera(0, eye, yaw, 0, 3840, 2001, box).transform;
                    var nativeView = hidden.publish(new CameraFramePacket(0, eye, yaw, 0, 0, 90, .05f, 64,
                        3840, 2001, 1, 6, 8, 10, box, pose), 0, 64, 2, 0);
                    check(nativeView.transform == pose, "Box authority retains its native projection");
                    if (yaw == 179) continue;
                    var scene = hidden.sample(nativeView.cameraSampleId).frame();
                    await(() -> host.camera(host.config()) != null
                        && host.camera(host.config()).cameraSampleId == nativeView.cameraSampleId);
                    check(!scene.transform.sameProjection(pose)
                        && host.camera(host.config()).transform.sameProjection(scene.transform),
                        "Across the yaw seam, the main renderer and compositor must agree on exterior coverage");
                }
                System.out.println("PASS 暂停与继续经双向控制连接传播，交接后旧暂停失效");
            }
        } finally {
            if (previous == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", previous);
        }
        System.out.println("PASS ZoneFrameSync 事件推送、同一连接双向写权反转、4K 几何与 guiScale 代次");
    }

    private static void verifyEnvironment(ZoneFrameSync host, ZoneFrameSync hidden, long dayTime) throws Exception {
        var value = new ZoneBoxEnvironment(new ZoneFrameWire.Environment(1234, dayTime, .75f, .25f, true, false),
            123, 456, 0, 2, true, 10, 42);
        hidden.publishEnvironment(hidden.config(), value);
        host.publishEnvironment(host.config(), value);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        ZoneBoxEnvironment received;
        while ((received = hidden.takeEnvironment(hidden.config())) == null && System.nanoTime() < deadline) Thread.sleep(5);
        check(received != null && received.json().equals(value.json()) && hidden.takeEnvironment(hidden.config()) == null
            && host.takeEnvironment(host.config()) == null, "主世界环境应单向送达，每份样本只应用一次");
    }

    private static void await(java.util.function.BooleanSupplier ready) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
        check(ready.getAsBoolean(), "FrameSync did not relay the expected sample or layout");
    }

    private static void verifyNativePixels(int width, int height) {
        var area = new Area(0, 0, width, height);
        int source = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
        var output = new TextureTarget(width, height, false, false);
        var original = MemoryUtil.memAlloc(area.bytes(1));
        var actual = MemoryUtil.memAlloc(area.bytes(1));
        try (var overlay = new ZoneOverlayPass()) {
            nativePattern(original, width, height);
            glBindTexture(GL_TEXTURE_2D, source);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, original);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, output.frameBufferId);
            glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
            check(!overlay.paintScreenTexture(source, width - 1, height, output)
                && overlay.paintScreenTexture(source, width, height, output), "Screen uses only matching physical pixels");
            glBindFramebuffer(GL_READ_FRAMEBUFFER, output.frameBufferId);
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, actual);
            int mismatch = original.mismatch(actual);
            check(mismatch == -1, width + "x" + height + " differs at byte " + mismatch);
            check(glGetError() == GL_NO_ERROR, "Native pixel tests leave no GL errors");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            output.destroyBuffers();
            glDeleteTextures(source);
            MemoryUtil.memFree(original);
            MemoryUtil.memFree(actual);
        }
        System.out.println("PASS " + width + "x" + height + " 跨界 Screen 预乘色和 Alpha 逐字节一致");
    }

    private static void nativePattern(ByteBuffer pixels, int width, int height) {
        pixels.clear();
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int glyph = (x + 3 * y) & 31;
            int alpha = glyph == 0 || x == width - 1 ? 255 : glyph == 1 ? 128 : 0;
            pixels.put((byte) (alpha * (x & 255) / 255)).put((byte) (alpha * (y & 255) / 255))
                .put((byte) (alpha * ((x ^ y) & 255) / 255)).put((byte) alpha);
        }
        pixels.flip();
    }

    private static void budgets() {
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 0) == 1, "EXT preferred on matching adapters");
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 1) == 2, "WGL follows an EXT fault");
        var hybrid = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.ACTIVE_HYBRID, 1);
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 3) == 0 && ZoneGpuFrames.negotiate(3, 3, 9, 10, 0) == 0
            && ZoneGpuFrames.negotiate(0, 3, 9, 9, 0) == 0
            && !ZoneFramePresenter.drawsHiddenWorld(hybrid, 0), "Unavailable extensions and different adapters use the local native scene");
        check(ZoneGpuFrames.supportsSize(3840, 2001) && ZoneGpuFrames.supportsSize(3840, 2160)
            && !ZoneGpuFrames.supportsSize(7680, 4320), "Viewport budget is for three native planes");
        var clock = new AtomicLong();
        var budget = new ZonePrewarm.Step(clock::get, 2);
        var queue = new ArrayDeque<Runnable>();
        for (int i = 0; i < 4; i++) queue.offer(() -> clock.addAndGet(300_000));
        budget.upload(queue);
        check(budget.uploads() == 2 && queue.size() == 2, "Upload consumes at most two runnables");
        check(budget.submit(() -> clock.addAndGet(500_000)) && !budget.submit(() -> { }), "One over-budget operation stops the turn");
        var next = new ZonePrewarm.Step(clock::get, 1);
        check(next.submit(() -> {}) && !next.submit(() -> {}), "A reduced turn caps even cheap submissions");
    }

    private static void check(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
