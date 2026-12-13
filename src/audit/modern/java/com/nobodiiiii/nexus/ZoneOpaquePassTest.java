package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import org.lwjgl.opengl.GL;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.UUID;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL32C.*;

/** Uses an independent, invisible OpenGL context. No game or desktop input is involved. */
public final class ZoneOpaquePassTest {
    public static void main(String[] args) throws Exception {
        check(ZoneBorder.visible("auto", "ACTIVE"), "激活时区默认显示边框");
        check(ZoneBorder.visible("on", "ACTIVE"), "on 显示激活时区边框");
        check(!ZoneBorder.visible("off", "ACTIVE"), "off 隐藏激活时区边框");
        check(!ZoneBorder.visible("on", "ARCHIVED"), "归档时区清除边框");
        verifyBoxOutline();
        if (!glfwInit()) throw new IllegalStateException("无法启动离屏 OpenGL 夹具");
        long window = 0;
        try {
            glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
            glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 2);
            glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
            window = glfwCreateWindow(8, 8, "Epoch Nexus offscreen opaque fixture", 0, 0);
            check(window != 0, "创建离屏 GL 上下文");
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            verify();
            verifyBorderless(window);
            verifyMovingSurface(64);
            verifyMovingSurface(-48);
            verifyActorAttachments();
            ZoneTransportCompositeTest.verify();
            ZoneTranslucentPassTest.verify();
            verifyOverlay();
            verifyScreenBlending();
        } finally {
            if (window != 0) glfwDestroyWindow(window);
            glfwTerminate();
        }
    }

    private static void applyPlacement(BorderlessWindow.Placement placement) {
        glfwSetWindowMonitor(placement.handle(), placement.monitor(), placement.x(), placement.y(),
            placement.width(), placement.height(), placement.refresh());
        placement.finish();
    }

    private static void verifyBorderless(long handle) {
        if (org.lwjgl.system.Platform.get() != org.lwjgl.system.Platform.WINDOWS) return;
        check(glfwGetWindowAttrib(handle, GLFW_VISIBLE) == GLFW_FALSE, "窗口测试只能使用隐藏的离屏上下文");
        check(BorderlessWindow.startupMonitor(() -> { throw new AssertionError("Exclusive startup"); }).getAsLong() == 0,
            "Forge startup must not request an exclusive monitor");
        var monitor = new com.mojang.blaze3d.platform.Monitor(glfwGetPrimaryMonitor());
        var custom = new com.mojang.blaze3d.platform.VideoMode(640, 480, 8, 8, 8, 60);
        var mode = BorderlessWindow.desktopMode(monitor, java.util.Optional.of(custom));
        check(mode == monitor.getCurrentMode(), "Borderless uses the desktop mode even with a preferred resolution");
        int decor = glfwGetWindowAttrib(handle, GLFW_DECORATED);
        int iconify = glfwGetWindowAttrib(handle, GLFW_AUTO_ICONIFY);
        var saved = new BorderlessWindow.Restore(monitor.getX() + 40, monitor.getY() + 60, 640, 360, false);
        int[] x = new int[1], y = new int[1], w = new int[1], h = new int[1];
        for (int cycle = 0; cycle < 2; cycle++) {
            BorderlessWindow.remember(handle, saved);
            applyPlacement(BorderlessWindow.prepareMonitor(handle, monitor.getMonitor(), 0, 0,
                mode.getWidth(), mode.getHeight(), mode.getRefreshRate()));
            glfwGetWindowPos(handle, x, y);
            glfwGetWindowSize(handle, w, h);
            check(glfwGetWindowMonitor(handle) == 0 && glfwGetWindowAttrib(handle, GLFW_DECORATED) == GLFW_FALSE
                && glfwGetWindowAttrib(handle, GLFW_AUTO_ICONIFY) == GLFW_FALSE && glfwGetWindowAttrib(handle, GLFW_VISIBLE) == GLFW_FALSE
                && x[0] == monitor.getX() && y[0] == monitor.getY() && w[0] == mode.getWidth() && h[0] == mode.getHeight(),
                "隐藏窗口覆盖桌面，保持非独占、无边框和不自动最小化");
            BorderlessWindow.remember(handle, new BorderlessWindow.Restore(x[0], y[0], w[0], h[0], false));
            applyPlacement(BorderlessWindow.prepareMonitor(handle, 0, 0, 0, 800, 600, -1));
            glfwGetWindowPos(handle, x, y);
            glfwGetWindowSize(handle, w, h);
            check(BorderlessWindow.restoreBounds() == null && glfwGetWindowAttrib(handle, GLFW_DECORATED) == decor
                && glfwGetWindowAttrib(handle, GLFW_AUTO_ICONIFY) == iconify && glfwGetWindowAttrib(handle, GLFW_VISIBLE) == GLFW_FALSE
                && x[0] == saved.x() && y[0] == saved.y() && w[0] == saved.width() && h[0] == saved.height(),
                "恢复全屏前的窗口大小、位置和原始属性");
        }
        System.out.println("PASS GLFW 离屏无边框全屏、桌面分辨率及两轮窗口恢复");
    }

    private static void verifyBoxOutline() {
        var bounds = ZoneBounds.blockBox(-1, -17, 5, 0, -14, 7);
        var id = UUID.randomUUID();
        var colors = new HashSet<Integer>();
        ZoneBorder.Box display = null;
        for (var state : BlockBoxManifest.State.values()) {
            var manifest = new BlockBoxManifest(id, bounds, "main-instance", "peer-instance", "1.18.2", state, 1, 3);
            display = ZoneBorder.boxDisplay(display, "auto", manifest);
            if (state == BlockBoxManifest.State.ARCHIVED) {
                check(display == null, "方块盒归档后须立即清理包裹框");
                continue;
            }
            check(display != null && display.state() == state && colors.add(display.color()), "方块盒默认可见且各状态颜色不同");
            check(display.equals(ZoneBorder.boxDisplay(null, "auto", manifest)) && ZoneBorder.boxDisplay(display, "auto", manifest) == display,
                "主、客端同状态同轮廓，重置后可以重新发布");
            check(ZoneBorder.boxDisplay(display, "off", manifest) == null, "关闭方块盒边框应即时生效");
            var wrap = display.outline().inflate(ZoneBorder.BOX_PADDING);
            var strokes = new HashSet<com.nobodiiiii.nexus.zone.ZoneBoxOutline>();
            wrap.edgePrisms(ZoneBorder.BOX_EDGE_WIDTH, strokes::add);
            check(strokes.size() == 12 && wrap.minY() < -17 && wrap.maxY() > -13,
                "1/16 格外扩且粗棱包住准确的盒顶与盒底");
            check(strokes.stream().allMatch(stroke -> stroke.minX() < stroke.maxX() && stroke.minY() < stroke.maxY()
                && stroke.minZ() < stroke.maxZ()), "粗棱以世界体素绘制，全部有厚度");
        }
        System.out.println("PASS 方块盒四个生命周期颜色、双端同轮廓、12 根实体棱及归档清理");
    }

    private static void verifyMovingSurface(int surfaceY) throws Exception {
        if (!RenderSystem.isOnRenderThread()) RenderSystem.initRenderThread();
        RegistryAudit.bootstrap();
        verifyNativeView();
        var mesh = net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.RenderChunk.class
            .getConstructor(net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.class,
                int.class, int.class, int.class, int.class).newInstance(null, 0, 0, surfaceY, 0);
        var origin = mesh.getOrigin().immutable();
        var solid = net.minecraft.client.renderer.RenderType.solid();
        var surface = new net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.CompiledChunk();
        var layers = surface.getClass().getDeclaredField("hasBlocks");
        layers.setAccessible(true);
        @SuppressWarnings("unchecked")
        var drawn = (java.util.Set<net.minecraft.client.renderer.RenderType>) layers.get(surface);
        drawn.add(solid);
        if (surface.hasNoRenderableLayers()) {
            var empty = surface.getClass().getDeclaredField("isCompletelyEmpty");
            empty.setAccessible(true);
            empty.setBoolean(surface, false);
        }
        int w = 96, h = 64;
        int color = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int depth = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, w, h);
        int source = ZoneOpaquePass.framebuffer(color);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
        int vertex = ZoneOpaquePass.shader(GL_VERTEX_SHADER, """
            #version 150
            uniform mat4 projection, view;
            uniform vec3 camera;
            uniform float surfaceY;
            const vec2 ground[6] = vec2[6](vec2(-16,0), vec2(16,0), vec2(16,16),
                                          vec2(-16,0), vec2(16,16), vec2(-16,16));
            void main() {
                vec2 p = ground[gl_VertexID];
                gl_Position = projection * view * vec4(vec3(p.x, surfaceY, p.y) - camera, 1);
            }
            """);
        int fragment = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, """
            #version 150
            out vec4 surface;
            void main() { surface = vec4(0, 1, 0, 1); }
            """);
        int shader = glCreateProgram(), vao = glGenVertexArrays();
        glAttachShader(shader, vertex);
        glAttachShader(shader, fragment);
        glLinkProgram(shader);
        check(glGetProgrami(shader, GL_LINK_STATUS) == GL_TRUE, glGetProgramInfoLog(shader));
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        var bounds = new ZoneBounds(-1, 1, 0, 1, -64, 320);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        try (var capture = new ZoneOpaquePass()) {
            int hits = 0;
            float[] depths = new float[w * h];
            var rgba = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
            for (int frame = 0; frame < 32; frame++) {
                float angle = (float) (.60 + .14 * Math.sin(frame * .55));
                float c = (float) Math.cos(angle), s = (float) Math.sin(angle), near = .05f, far = 128;
                var projection = new float[]{1,0,0,0, 0,1.5f,0,0, .06f * (float) Math.sin(frame),.04f * (float) Math.cos(frame),
                    -(far + near) / (far - near),-1, 0,0,-2 * far * near / (far - near),0};
                var view = new float[]{-1,0,0,0, 0,c,s,0, 0,s,-c,0, 0,0,0,1};
                var pose = new ZoneViewTransform(projection, view, new float[]{-1,0,0, 0,c,s, 0,s,-c});
                var eye = new ZoneCameraMath.Vec3(-2 + frame * .14, surfaceY + 5 + .14 * Math.sin(frame), -2 + frame * .14);
                var camera = new ZoneCameraMath.CameraFramePacket(frame, eye, 0, (float) Math.toDegrees(angle), 0, 70, near, far,
                    w, h, .5f, 3, 1, 1, bounds, pose);
                var rect = ZoneCameraMath.scissor(camera);
                check(rect != null, "移动地表需要有效裁剪矩形");
                glBindFramebuffer(GL_FRAMEBUFFER, source);
                glViewport(0, 0, w, h);
                glDisable(GL_SCISSOR_TEST);
                clear(0, 0, 0, 1);
                var empty = new net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.CompiledChunk();
                mesh.compiled.set(empty);
                if (frame % 2 == 0) mesh.setNotDirty();
                else mesh.setDirty(false);
                check(empty.isEmpty(solid), "原生空编译结果应跳过 solid 绘制");
                ZoneSectionVisibility.prepareMesh(mesh, origin, frame % 2 == 0, true);
                mesh.setNotDirty(); // Native async scheduling clears dirty before the upload completes.
                check(empty != net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.CompiledChunk.UNCOMPILED
                    && !ZoneSectionVisibility.meshReady(mesh, origin), "旧空编译结果在新网格上传前必须拒发");
                capture.capture(camera, rect, source, depth, w, h);
                check(sample(capture.depthFramebuffer(), w / 2, h / 2, GL_RED) == Float.POSITIVE_INFINITY,
                    "未上传网格时缓存的空深度会让主区洞穴赢得选层");
                glUseProgram(shader);
                glBindVertexArray(vao);
                glUniformMatrix4fv(glGetUniformLocation(shader, "projection"), false, projection);
                glUniformMatrix4fv(glGetUniformLocation(shader, "view"), false, view);
                glUniform3f(glGetUniformLocation(shader, "camera"), (float) eye.x, (float) eye.y, (float) eye.z);
                glUniform1f(glGetUniformLocation(shader, "surfaceY"), surfaceY);
                glEnable(GL_SCISSOR_TEST);
                glScissor(rect.left, h - rect.bottom, rect.right - rect.left, rect.bottom - rect.top);
                mesh.compiled.set(surface);
                check(ZoneSectionVisibility.meshReady(mesh, origin) && !mesh.getCompiledChunk().isEmpty(solid), "新编译结果必须恢复地表绘制");
                mesh.setDirty(false);
                ZoneSectionVisibility.prepareMesh(mesh, origin, false, true);
                check(mesh.getCompiledChunk() == surface && mesh.isDirty() && ZoneSectionVisibility.meshReady(mesh, origin),
                    "普通更新必须保留可用地表网格直至替换结果上传");
                mesh.setNotDirty();
                glDrawArrays(GL_TRIANGLES, 0, 6);
                // The same camera can be drawn again after the native render queue uploads the surface.
                capture.capture(camera, rect, source, depth, w, h);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, capture.depthFramebuffer());
                glReadPixels(0, 0, w, h, GL_RED, GL_FLOAT, depths);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, capture.colorFramebuffer());
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
                for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                    var ray = camera.ray(x + .5, h - y - .5);
                    double z = (surfaceY - eye.y) / ray.y;
                    double wx = eye.x + ray.x * z, wz = eye.z + ray.z * z;
                    if (z <= near || z >= 28 || wx <= -15.99 || wx >= 15.99 || wz <= .01 || wz >= 15.99) continue;
                    int top = h - 1 - y;
                    check(x >= rect.left && x < rect.right && top >= rect.top && top < rect.bottom, "地表像素越出共享裁剪矩形");
                    int pixel = y * w + x;
                    float observed = depths[pixel];
                    check(observed < 28 && (rgba.get(4 * pixel + 1) & 255) == 255, "应为绿色地表的像素露出黑色洞穴");
                    check(observed < 28 && Math.abs(observed - z) < .02, "同样本重绘后的地表深度必须胜过主区洞穴");
                    hits++;
                }
            }
            check(hits > 5000 && glGetError() == GL_NO_ERROR, "跨区段移动的地表像素和 OpenGL 状态");
            System.out.printf("PASS Y=%d 32 帧移动、转视角和同样本重绘，闪洞 0，像素校验 %d%n", surfaceY, hits);
        } finally {
            glUseProgram(0);
            mesh.releaseBuffers();
            glDeleteProgram(shader);
            glDeleteVertexArrays(vao);
            glDeleteFramebuffers(source);
            glDeleteTextures(color);
            glDeleteTextures(depth);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_DEPTH_TEST);
        }
    }

    private static void verifyActorAttachments() {
        int[] color = new int[2], depth = new int[2], source = new int[2];
        final int size = 8;
        var camera = camera(size, size);
        glDisable(GL_SCISSOR_TEST);
        glColorMask(true, true, true, true);
        glDepthMask(true);
        try (var capture = new ZoneOpaquePass()) {
            for (int i = 0; i < source.length; i++) {
                color[i] = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, size, size);
                depth[i] = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, size, size);
                source[i] = ZoneOpaquePass.framebuffer(color[i]);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth[i], 0);
            }
            var world = new ZoneOpaquePass.Source(color[0], depth[0], size, size);
            var items = new ZoneOpaquePass.Source(color[1], depth[1], size, size);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source[0]);
            clear(.25f, .25f, .25f, hardwareDepth(camera, 7));
            glEnable(GL_SCISSOR_TEST);
            stampActor(1, new float[]{1, 0, 0, 1}, hardwareDepth(camera, 3));
            stampActor(2, new float[]{0, 0, 1, 1}, hardwareDepth(camera, 5));
            glDisable(GL_SCISSOR_TEST);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source[1]);
            glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
            glClearBufferfv(GL_DEPTH, 0, new float[]{1});
            glEnable(GL_SCISSOR_TEST);
            stampActor(3, new float[]{.5f, 0, 0, .5f}, hardwareDepth(camera, 4));
            stampActor(4, new float[]{1, 0, 0, 1}, hardwareDepth(camera, 9));
            stampActor(5, new float[]{0, 0, 0, 0}, hardwareDepth(camera, 1));
            glDisable(GL_SCISSOR_TEST);

            capture.capture(camera, null, world, items);
            float[] expectedDepth = {7, 3, 5, 4, 7, 7};
            float[] expectedRed = {.25f, 1, 0, .625f, .25f, .25f};
            for (int x = 0; x < expectedRed.length; x++) {
                check(close(sample(capture.depthFramebuffer(), x, 4, GL_RED), expectedDepth[x]), "Actor capture R32F " + x);
                check(Math.abs(sample(capture.colorFramebuffer(), x, 4, GL_RGBA) - expectedRed[x]) < .01f, "Actor capture RGBA8 " + x);
            }
            check(glGetError() == GL_NO_ERROR, "Actor attachment capture must preserve the GL target state");
            System.out.println("PASS 场景采集中的实体、方块实体与 Fabulous 物品层颜色和深度，遮挡及透明像素");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteFramebuffers(source);
            glDeleteTextures(color);
            glDeleteTextures(depth);
        }
    }

    private static void stampActor(int x, float[] color, float depth) {
        glScissor(x, 4, 1, 1);
        glClearBufferfv(GL_COLOR, 0, color);
        glClearBufferfv(GL_DEPTH, 0, new float[]{depth});
    }

    private static void verifyNativeView() throws Exception {
        var bounds = new ZoneBounds(-1, 0, 0, 1, -64, 320);
        float[] projection = {1.1f,0,0,0, 0,1.5f,0,0, .07f,-.03f,-1.01f,-1, .2f,-.1f,-.1f,0};
        float[] view = {0,0,1,0, 0,1,0,0, -1,0,0,0, 0,0,0,1};
        float[] normal = {0,0,1, 0,1,0, -1,0,0};
        var transform = new ZoneViewTransform(projection, view, normal);
        var camera = new ZoneCameraMath.CameraFramePacket(7, new ZoneCameraMath.Vec3(-16.02, 68, .12),
            90, 0, 0, 75, .05f, 512, 96, 64, .99f, 1, 1, 1, bounds, transform);
        var frame = new com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderFrame(
            new com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderLayout(1, 1, 96, 64), bounds, 1, true, false, camera);
        var drawing = ZoneCameraClient.class.getDeclaredField("drawing");
        drawing.setAccessible(true);
        drawing.set(null, frame);
        ZoneRenderCapture.begin(frame);
        try {
            var world = new com.mojang.blaze3d.vertex.PoseStack();
            var nativeProjection = ZoneNativeCamera.projection(new com.mojang.blaze3d.vertex.PoseStack().last().pose());
            ZoneNativeCamera.align(world, nativeProjection);
            check(java.util.Arrays.equals(projection, values(nativeProjection, 16))
                && java.util.Arrays.equals(view, values(world.last().pose(), 16))
                && java.util.Arrays.equals(normal, values(world.last().normal(), 9)),
                "原生地形投影、实体姿态和法线必须与线上的列主序矩阵逐位相同");
            check(ZoneRenderCapture.viewAreaCoordinate(-15.98, 0) == camera.position.x
                && ZoneRenderCapture.viewAreaCoordinate(63, 1) == camera.position.y
                && ZoneRenderCapture.viewAreaCoordinate(-.1, 2) == camera.position.z,
                "跨区段时原生网格中心必须跟随共享相机");
        } finally {
            drawing.set(null, null);
            ZoneRenderCapture.begin(null);
        }
    }

    private static float[] values(Object matrix, int size) throws Exception {
        var values = new float[size];
        if (matrix.getClass().getName().startsWith("org.joml."))
            matrix.getClass().getMethod("get", float[].class).invoke(matrix, values);
        else matrix.getClass().getMethod("store", java.nio.FloatBuffer.class).invoke(matrix, java.nio.FloatBuffer.wrap(values));
        return values;
    }

    private static void verify() {
        int source = glGenFramebuffers();
        int color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE), depth = texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT);
        glBindFramebuffer(GL_FRAMEBUFFER, source);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "源 FBO 验证");
        var camera = camera(128, 96);
        clear(1, 0, 0, 1);
        glEnable(GL_SCISSOR_TEST);
        glScissor(1, 1, 1, 1);
        float windowDepth = hardwareDepth(camera, 4);
        clear(0, 1, 0, windowDepth);
        glViewport(2, 3, 4, 5);
        glEnable(GL_CULL_FACE);
        glEnablei(GL_BLEND, 0);
        glColorMaski(0, false, true, false, true);
        glActiveTexture(GL_TEXTURE3);
        glBindTexture(GL_TEXTURE_2D, color);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
        try (var capture = new ZoneOpaquePass()) {
            long start = System.nanoTime();
            capture.capture(camera, null, source, depth, 4, 4);
            glFinish();
            long full = System.nanoTime() - start;
            int[] viewport = new int[4];
            glGetIntegerv(GL_VIEWPORT, viewport);
            check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == 0 && glGetInteger(GL_READ_FRAMEBUFFER_BINDING) == source
                && glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE3 && glGetInteger(GL_TEXTURE_BINDING_2D) == color
                && glIsEnabled(GL_SCISSOR_TEST) && glIsEnabledi(GL_BLEND, 0) && glIsEnabled(GL_CULL_FACE)
                && viewport[0] == 2 && viewport[1] == 3 && viewport[2] == 4 && viewport[3] == 5, "离屏转换复原原生 GL 状态");
            check(close(sample(capture.depthFramebuffer(), 40, 36, GL_RED), 4),
                "像素中心与 R32F 线性深度一致");
            check(sample(capture.colorFramebuffer(), 40, 36, GL_RGBA) == 0
                && sample(capture.colorFramebuffer(), 104, 72, GL_RGBA) == 1
                && sample(capture.depthFramebuffer(), 104, 72, GL_RED) == Float.POSITIVE_INFINITY, "背景为正无穷且保留主区颜色");

            glDisable(GL_SCISSOR_TEST);
            glColorMaski(0, true, true, true, true);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, source);
            clear(0, 1, 1, hardwareDepth(camera, 7));
            var rect = ZoneCameraMath.scissor(camera);
            check(rect != null && rect.left > 0 && rect.right < camera.width, "时区投影裁剪框");
            start = System.nanoTime();
            capture.capture(camera, rect, source, depth, 4, 4);
            glFinish();
            long clipped = System.nanoTime() - start;
            int y = camera.height - rect.bottom;
            check(close(sample(capture.depthFramebuffer(), rect.left, y, GL_RED), 7)
                && sample(capture.colorFramebuffer(), 104, 72, GL_RGBA) == 1
                && sample(capture.depthFramebuffer(), 104, 72, GL_RED) == Float.POSITIVE_INFINITY, "Scissor Rect 只修改时区输出像素");
            capture.capture(camera(32, 24), null, source, depth, 4, 4);
            check(close(sample(capture.depthFramebuffer(), 30, 22, GL_RED), 7) && glGetError() == GL_NO_ERROR, "缩放后重建 R32F 资源");
            System.out.printf("PASS %s · 深度、背景、Scissor Rect、状态复原、缩放 · full %.3f ms · clipped %.3f ms%n",
                glGetString(GL_RENDERER), full / 1e6, clipped / 1e6);
        } finally {
            glDeleteFramebuffers(source);
            glDeleteTextures(color);
            glDeleteTextures(depth);
        }
    }

    private static float sample(int fbo, int x, int y, int format) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
        float[] pixels = new float[format == GL_RED ? 1 : 4];
        glReadPixels(x, y, 1, 1, format, GL_FLOAT, pixels);
        return pixels[0];
    }

    private static void verifyOverlay() {
        int texture = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, 8, 8);
        int game = ZoneOpaquePass.framebuffer(texture);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, game);
        glViewport(0, 0, 8, 8);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(1, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        try (var overlay = new ZoneOverlayPass()) {
            overlay.start(8, 8, true);
            glEnable(GL_SCISSOR_TEST);
            glScissor(0, 0, 4, 8);
            glClearColor(0, 0, 0.5f, 0.5f);
            glClear(GL_COLOR_BUFFER_BIT);
            overlay.restore();
            overlay.start(8, 8, false);
            glScissor(4, 0, 4, 8);
            glClearColor(0, 0.25f, 0, 0.25f);
            glClear(GL_COLOR_BUFFER_BIT);
            overlay.restore();
            int nativeHud = overlay.nativeFramebuffer(8, 8);
            check(overlay.nativeFramebuffer(16, 16) == 0 && sample(nativeHud, 2, 4, GL_RGBA) == 0
                && sample(nativeHud, 6, 4, GL_RGBA) == 0, "不透明菜单和界面保留独立原生透明平面");
            overlay.copyToGame();
            check(Math.abs(sample(game, 2, 4, GL_RGBA) - 0.5f) < 0.01 && Math.abs(sample(game, 6, 4, GL_RGBA) - 0.75f) < 0.01
                && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == game && glGetError() == GL_NO_ERROR,
                "获权叠加层保留原生帧缓冲并正确合成");
            System.out.println("PASS 独立不透明菜单和原生 Screen 目标与原生画面回退");
        } finally {
            glDeleteFramebuffers(game);
            glDeleteTextures(texture);
        }
    }

    private static int texture(int internal, int format, int type) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, id);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexImage2D(GL_TEXTURE_2D, 0, internal, 4, 4, 0, format, type, (ByteBuffer) null);
        return id;
    }

    private static void verifyScreenBlending() {
        int color = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, 8, 8);
        int game = ZoneOpaquePass.framebuffer(color);
        int program = ZoneOpaquePass.program("""
            #version 150
            uniform vec4 source;
            out vec4 color;
            void main() { color = source; }
            """, "color");
        int vao = glGenVertexArrays();
        var target = new RenderTarget(false) {};
        target.frameBufferId = game;
        target.viewWidth = target.viewHeight = 8;
        if (!RenderSystem.isOnRenderThread()) RenderSystem.initRenderThread();
        try (var overlay = new ZoneOverlayPass()) {
            glViewport(0, 0, 8, 8);
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_CULL_FACE);
            glDisable(GL_SCISSOR_TEST);
            glUseProgram(program);
            glBindVertexArray(vao);
            int tint = glGetUniformLocation(program, "source");
            glEnable(GL_BLEND);
            glBlendEquation(GL_FUNC_ADD);

            clearWorld();
            overlay.start(8, 8, true);
            glBlendFuncSeparate(GL_ZERO, GL_ONE_MINUS_SRC_COLOR, GL_ONE, GL_ZERO);
            drawScreen(tint, 0, 8, .2f, .2f, .2f, 1);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ZERO);
            drawScreen(tint, 1, 1, 0, 0, 1, .5f);
            overlay.restore();
            overlay.copyToGame();
            assertPixel(game, 0, 0, 0, 0, 1, "旧暗角把容器背景之外刷成不透明黑");
            assertPixel(game, 1, .125f, .25f, .875f, 1, "旧容器背景覆盖 Alpha 后局部露出世界");

            clearWorld();
            overlay.startScreen(target);
            check(ZoneOverlayPass.capturingScreen(), "仅 Screen 采集期间改写目标混合状态");
            ZoneOverlayPass.blendFuncSeparate(GL_ZERO, GL_ONE_MINUS_SRC_COLOR, GL_ONE, GL_ZERO);
            drawScreen(tint, 0, 8, .2f, .2f, .2f, 1); // A mod that uses the same multiply blend contributes no Screen pixels.
            ZoneOverlayPass.blendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ZERO);
            drawScreen(tint, 2, 1, 1, 0, 0, 1);
            drawScreen(tint, 1, 2, 0, 0, 1, .5f);
            drawScreen(tint, 3, 2, 0, 1, 0, .5f);
            ZoneOverlayPass.blendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            drawScreen(tint, 4, 1, 0, 0, 1, .5f);
            drawScreen(tint, 3, 1, 0, 1, 0, 1);
            ZoneOverlayPass.blendFuncSeparate(GL_ONE_MINUS_DST_COLOR, GL_ONE_MINUS_SRC_COLOR, GL_ONE, GL_ZERO);
            drawScreen(tint, 5, 1, 1, 1, 1, .5f);
            ZoneOverlayPass.blendFuncSeparate(GL_ONE, GL_ONE, GL_ONE, GL_ONE);
            drawScreen(tint, 6, 1, .25f, 0, 0, 1);

            int hud = target.frameBufferId;
            ZoneOverlayPass.bindFramebuffer(GL_FRAMEBUFFER, game);
            ZoneOverlayPass.blendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ZERO);
            check(glGetInteger(GL_BLEND_DST_ALPHA) == GL_ZERO, "模组自己的 FBO 使用原生 Alpha 状态");
            target.bindWrite(false);
            check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == hud, "模组重新绑定 mainRenderTarget 仍进入 Screen");
            ZoneOverlayPass.bindFramebuffer(GL_FRAMEBUFFER, target.frameBufferId); // The audited native binding bridge.
            check(glGetInteger(GL_BLEND_DST_ALPHA) == GL_ONE_MINUS_SRC_ALPHA, "返回 Screen 时重用正确的混合状态");
            drawScreen(tint, 7, 1, 1, 1, 0, 1);
            overlay.restore();
            check(target.frameBufferId == game && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == game
                && glGetInteger(GL_BLEND_DST_ALPHA) == GL_ZERO && !ZoneOverlayPass.capturingScreen(),
                "离开采集后恢复主目标与 Mojang 缓存匹配的混合状态");
            assertPixel(hud, 0, 0, 0, 0, 0, "未绘制 Screen 像素保持透明");
            assertPixel(hud, 1, 0, 0, .5f, .5f, "半透明容器背景为预乘 Alpha");
            assertPixel(hud, 2, .5f, 0, .5f, 1, "半透明 UI 不降低不透明不透明菜单覆盖率");
            assertPixel(hud, 4, 0, .25f, .5f, .75f, "两个透明 UI 层累积覆盖率");
            overlay.copyToGame();
            assertPixel(game, 0, .25f, .5f, .75f, 1, "世界背景完整可见");
            assertPixel(game, 1, .125f, .25f, .875f, 1, "半透明容器背景正确显示世界");
            assertPixel(game, 2, .5f, 0, .5f, 1, "不透明菜单遮住世界并保留上方半透明 UI");
            assertPixel(game, 3, 0, 1, 0, 1, "不透明 Screen 完整覆盖世界");
            assertPixel(game, 4, .0625f, .375f, .6875f, 1, "堆叠的聊天或菜单背景正确合成");
            assertPixel(game, 5, .625f, .75f, .875f, 1, "准星着色仅覆盖自身像素");
            assertPixel(game, 6, .5f, .5f, .75f, 1, "加法叠层保留世界颜色");
            assertPixel(game, 7, 1, 1, 0, 1, "重绑主目标后的内容正常合成");

            clearWorld();
            glBindFramebuffer(GL_READ_FRAMEBUFFER, hud);
            int hudTexture = glGetFramebufferAttachmentParameteri(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0);
            glEnable(GL_SCISSOR_TEST);
            glScissor(6, 0, 2, 8);
            glEnable(GL_DEPTH_TEST);
            overlay.paintScreenTexture(hudTexture, 8, 8, target);
            check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == 0 && glIsEnabled(GL_SCISSOR_TEST) && glIsEnabled(GL_DEPTH_TEST),
                "叠加独立 Screen 后恢复原目标、场景裁剪和深度状态");
            assertPixel(game, 1, .125f, .25f, .875f, 1, "场景裁剪范围外的容器背景正常显示");
            assertPixel(game, 0, .25f, .5f, .75f, 1, "透明 Screen 保留底下世界");
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_SCISSOR_TEST);
            check(glGetError() == GL_NO_ERROR, "Screen 混合、FBO 和恢复无 OpenGL 错误");
            System.out.println("PASS 复现原版暗角黑屏，修复后世界、半透明容器背景、不透明菜单、不透明 Screen 与 FBO 重绑像素正确");
        } finally {
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteFramebuffers(game);
            glDeleteTextures(color);
        }
    }

    private static void drawScreen(int tint, int x, int width, float r, float g, float b, float a) {
        glEnable(GL_SCISSOR_TEST);
        glScissor(x, 0, width, 8);
        glUniform4f(tint, r, g, b, a);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    private static void clearWorld() {
        glDisable(GL_SCISSOR_TEST);
        glClearColor(.25f, .5f, .75f, 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }

    private static void assertPixel(int fbo, int x, float r, float g, float b, float a, String label) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
        float[] pixel = new float[4];
        glReadPixels(x, 4, 1, 1, GL_RGBA, GL_FLOAT, pixel);
        float[] expected = {r, g, b, a};
        for (int i = 0; i < pixel.length; i++)
            check(Math.abs(pixel[i] - expected[i]) <= .008f, label + " " + java.util.Arrays.toString(pixel));
    }

    private static void clear(float r, float g, float b, float depth) {
        glClearColor(r, g, b, 1);
        glClearDepth(depth);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    }

    private static float hardwareDepth(ZoneCameraMath.CameraFramePacket camera, float z) {
        return (camera.farPlane - camera.nearPlane * camera.farPlane / z) / (camera.farPlane - camera.nearPlane);
    }

    private static ZoneCameraMath.CameraFramePacket camera(int width, int height) {
        return new ZoneCameraMath.CameraFramePacket(1, new ZoneCameraMath.Vec3(-8, 8, -96), 0, 0, 0,
            90, 0.05f, 300, width, height, 0, 1, 1, 1, new ZoneBounds(-1, 0, 0, 1, 0, 16));
    }

    private static boolean close(float observed, float expected) { return Math.abs(observed - expected) < 0.001f; }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
