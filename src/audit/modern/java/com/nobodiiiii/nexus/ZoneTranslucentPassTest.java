package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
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
        int center = SIZE / 2;
        try (var pass = new ZoneTranslucentPass(); var composite = new ZoneMainComposite()) {
            pass.begin(camera, null, false, true, local, 0, null);
            draw(pass, program, camera, 64, 1, 0, 0);
            draw(pass, program, camera, 56, 0, 0, 1);
            draw(pass, program, camera, 40, 0, 1, 1);
            draw(pass, program, camera, 20, 0, 1, 0);
            expect(pass.farFramebuffer(), center, center, 0.25f, 0, 0.50f, 0.75f);
            expect(pass.nearFramebuffer(), center, center, 0, 0.5f, 0, 0.5f);
            expect(pass.farFramebuffer(), 0, 0, 0, 0, 0, 0);
            check(pixel(pass.nearFramebuffer(), 0, 0)[3] > 0.9f, "未命中时区的透明片元保留在主区前层");

            var thin = ZoneBounds.blockBox(-10, 4, 0, -7, 7, 3);
            var overhead = new ZoneCameraMath.CameraFramePacket(9, new ZoneCameraMath.Vec3(-8.5, 14, 1.5), 0, 90, 0,
                90, 0.05f, 300, SIZE, SIZE, 0, 1, 1, 2, thin);
            pass.begin(overhead, null, true, false, boxDepth, 0, null);
            draw(pass, program, overhead, 9, 1, 0, 0);
            draw(pass, program, overhead, 6, 0, 1, 0);
            expect(pass.farFramebuffer(), center, center, 0, .5f, 0, .5f);

            var scissor = ZoneCameraMath.scissor(camera);
            pass.begin(camera, null, false, true, local, peer, scissor);
            draw(pass, program, camera, 60, 1, 0, 0);
            expect(pass.farFramebuffer(), center, center, 0, 0, 0, 0);
            pass.begin(camera, scissor, true, false, local, peer, null);
            draw(pass, program, camera, 55, 0, 0, 1);
            draw(pass, program, camera, 40, 1, 1, 0);
            draw(pass, program, camera, 20, 0, 1, 1);
            expect(pass.farFramebuffer(), center, center, 0.5f, 0.5f, 0, 0.5f);
            expect(pass.farFramebuffer(), 0, 0, 0, 0, 0, 0);
            check(glGetInteger(GL_CURRENT_PROGRAM) == program && glGetError() == GL_NO_ERROR, "透明分段复原原生着色器");
            System.out.println("PASS 逐像素远、近、时区透明分段，预乘 Alpha 与两侧线性深度遮挡");
            // The previous path had no local surface and no exact-sample early depth.
            pass.begin(camera, null, false, true, local, 0, scissor);
            draw(pass, program, camera, 60, 0, 0, 0);
            expect(pass.farFramebuffer(), center, center, 0, 0, 0, .5f);
            var donor = new ZoneCameraMath.CameraFramePacket(7, camera.position, -0.5f, 0, 0, camera.fov,
                camera.nearPlane, camera.farPlane, SIZE, SIZE, 0, 1, 1, 1, camera.zoneBounds);
            var area = new Area(0, 0, SIZE, SIZE);
            int merged = composite.resolve(camera, area, local, peer, donor, area, true);
            pass.begin(camera, null, false, true, merged, 0, scissor);
            draw(pass, program, camera, 60, 0, 0, 0);
            expect(pass.farFramebuffer(), center, center, 0, 0, 0, 0);
            draw(pass, program, camera, 40, 1, 1, 0);
            expect(pass.farFramebuffer(), center, center, 0, 0, 0, 0);
            expect(pass.nearFramebuffer(), center, center, 0, 0, 0, 0);
            draw(pass, program, camera, 20, 0, 1, 0);
            expect(pass.nearFramebuffer(), center, center, 0, 0.5f, 0, 0.5f);
            System.out.println("PASS 无同帧 DEPTH 时，旧路径地下透明覆盖率 0.5，已对齐 SCENE 深度遮挡后为 0，近侧透明保留");
            verifyParticles(pass, program, camera, local, peer);
            verifyBobAndColumns(pass, program, local, peer);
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
        pass.begin(camera, rect, true, false, local, peer, rect);
        draw(pass, program, camera, 56, 0, 0, 1);
        draw(pass, program, camera, 40, 1, 0, 0);
        expect(pass.farFramebuffer(), 5, 16, .5f, 0, 0, .5f);
        expect(pass.farFramebuffer(), 26, 16, .5f, 0, 0, .5f);
        expect(pass.farFramebuffer(), 16, 16, 0, 0, 0, 0);
        var adjacent = new ZoneBounds(List.of(new ChunkKey(-1, 0), new ChunkKey(0, 0)), 0, 16);
        var continuous = new ZoneCameraMath.CameraFramePacket(10, position, 0, 0, 0, 90, n, f, SIZE, SIZE, 0.5f,
            1, 1, 3, adjacent, transform);
        pass.begin(continuous, ZoneCameraMath.scissor(continuous), true, false, local, 0, null);
        draw(pass, program, continuous, 40, 0, 1, 0);
        expect(pass.farFramebuffer(), 16, 16, 0, .5f, 0, .5f);
        expect(pass.farFramebuffer(), 18, 16, 0, .5f, 0, .5f);
        check(adjacent.perimeter().size() == 6 && !adjacent.corner(0, 0), "相邻两列的绿框移除共享边和直线中点");
        System.out.println("PASS 共享摇晃矩阵、相邻跨缝像素、独立列像素、间隙透明与对侧深度遮挡");
    }

    private static void verifyParticles(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera, int local, int peer) {
        int middle = SIZE / 2;
        var overlap = ZoneCameraMath.scissor(camera);
        glEnablei(GL_BLEND, 0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        pass.begin(camera, null, false, true, local, peer, overlap);
        particle(pass, program, camera, 64, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 20, 0, 1, 0, IDENTITY);
        expect(pass.farFramebuffer(), middle, middle, 0, 0, 0, 0);
        expect(pass.nearFramebuffer(), middle, middle, 0, .5f, 0, .5f);

        pass.begin(camera, null, false, true, local, 0, null);
        particle(pass, program, camera, 64, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 56, 1, 0, 0, RED_TO_BLUE);
        expect(pass.farFramebuffer(), middle, middle, .25f, 0, .5f, .75f);

        pass.begin(camera, overlap, true, false, local, peer, overlap);
        particle(pass, program, camera, 52, 1, 0, 0, IDENTITY);
        particle(pass, program, camera, 40, 0, 0, 1, IDENTITY);
        expect(pass.farFramebuffer(), 0, 0, 0, 0, 0, 0);
        expect(pass.farFramebuffer(), middle, middle, 0, 0, .5f, .5f);
        glEnablei(GL_BLEND, 0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE, GL_ONE, GL_ONE);
        particle(pass, program, camera, 38, 1, 0, 0, IDENTITY);
        expect(pass.farFramebuffer(), middle, middle, .5f, 0, .5f, .5f);
        check(glIsEnabledi(GL_BLEND, 0) && glGetInteger(GL_BLEND_DST_RGB) == GL_ONE && glGetError() == GL_NO_ERROR,
            "Scoped particle replay must restore native additive blending");

        pass.begin(camera, null, false, true, local, 0, null);
        glDisablei(GL_BLEND, 0);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        particle(pass, program, camera, 20, 0, 0, 1, IDENTITY);
        particle(pass, program, camera, 26, 1, 0, 0, IDENTITY);
        expect(pass.nearFramebuffer(), middle, middle, 0, 0, 1, 1);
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

    private static void draw(ZoneTranslucentPass pass, int program, ZoneCameraMath.CameraFramePacket camera,
                             float z, float red, float green, float blue) {
        glUseProgram(program);
        glUniform4f(glGetUniformLocation(program, "ColorModulator"), red, green, blue, 0.5f);
        float normalized = (camera.farPlane - camera.nearPlane * camera.farPlane / z) / (camera.farPlane - camera.nearPlane);
        glUniform1f(glGetUniformLocation(program, "WindowDepth"), normalized);
        pass.beginLayer();
        pass.draw(BlockPos.ZERO, () -> glDrawArrays(GL_TRIANGLES, 0, 3));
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
