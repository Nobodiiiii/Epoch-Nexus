package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import java.nio.IntBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import static com.nobodiiiii.nexus.ZoneNativeTarget.restore;
import static com.nobodiiiii.nexus.ZoneNativeTarget.target;
import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;

/** Convert the native terrain layers to the same cropped RGBA + RGB24 eye-Z planes as modern clients. */
final class LegacySheets implements AutoCloseable {
    private int layerProgram, vao;

    private static final String LAYER = """
        #version 150
        uniform sampler2D nativeColor, nativeDepth;
        uniform vec2 nearFar;
        uniform bool emptyLayer, hasModels;
        uniform sampler2D modelDepth;
        """ + ZoneModelPass.MATCH + """
        out vec4 sheet;
        out vec4 packedZ;
        void main() {
            sheet = vec4(0.0);
            packedZ = vec4(0.0);
            if (emptyLayer) return;
            ivec2 p = ivec2(gl_FragCoord.xy) * 2;
            vec4 rgba = texelFetch(nativeColor, p, 0);
            if (rgba.a <= 0.0) return;
            float z = texelFetch(nativeDepth, p, 0).r;
            if (z >= 1.0) return;
            float eye = (nearFar.x * nearFar.y) / (nearFar.x + (1.0 - z) * (nearFar.y - nearFar.x));
            sheet = rgba;
            float code = clamp(round(eye * (16777215.0 / nearFar.y)), 1.0, 16777215.0);
            float tag = hasModels && !epochMatchesModel(z, texelFetch(modelDepth,p,0).r, nearFar) ? 127.0 : 255.0;
            packedZ = vec4(mod(floor(code / vec3(65536.0, 256.0, 1.0)), 256.0), tag) / 255.0;
        }
        """;

    void pack(CameraFramePacket camera, LegacyTranslucentPass terrain, Area area, ZoneLayerTargets targets) {
        try (var stack = RenderScratch.open()) {
            int w = Math.max(1, camera.width / 2), h = Math.max(1, camera.height / 2);
            int program = GL11.glGetInteger(GL_CURRENT_PROGRAM), draw = target(), vertices = RenderGl.api.vertexArray();
            int active = GL11.glGetInteger(GL_ACTIVE_TEXTURE), unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            int units = terrain.modelDepth == 0 ? 2 : 3;
            IntBuffer saved = stack.mallocInt(units), samplers = stack.mallocInt(units);
            boolean haveSamplers = RenderGl.api.samplers();
            IntBuffer scissor = stack.mallocInt(4);
            RenderGl.api.integers(GL_SCISSOR_BOX, scissor);
            IntBuffer viewport = stack.mallocInt(4);
            RenderGl.api.integers(GL_VIEWPORT, viewport);
            int[] states = {GL_SCISSOR_TEST, GL_FRAMEBUFFER_SRGB, GL_CULL_FACE, GL_STENCIL_TEST, GL_DEPTH_TEST, GL_DITHER};
            boolean[] enable = new boolean[states.length];
            for (int i = 0; i < states.length; i++) {
                enable[i] = GL11.glIsEnabled(states[i]);
                GL11.glDisable(states[i]);
            }
            var first = stack.malloc(4);
            var second = stack.malloc(4);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 0, first);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 1, second);
            boolean a = GL30.glIsEnabledi(GL_BLEND, 0), b = GL30.glIsEnabledi(GL_BLEND, 1);
            for (int i = 0; i < 2; i++) {
                GL30.glDisablei(GL_BLEND, i);
                GL30.glColorMaski(i, true, true, true, true);
            }
            for (int i = 0; i < units; i++) {
                GL13.glActiveTexture(GL_TEXTURE0 + i);
                saved.put(i, GL11.glGetInteger(GL_TEXTURE_BINDING_2D));
                if (haveSamplers) {
                    samplers.put(i, GL11.glGetInteger(GL_SAMPLER_BINDING));
                    GL33.glBindSampler(i, 0);
                }
            }
            try {
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                if (layerProgram == 0) {
                    layerProgram = ZoneOpaquePass.program(LAYER, "sheet", "packedZ");
                    vao = GL30.glGenVertexArrays();
                }
                targets.ensure(camera.width, camera.height);
                GL20.glUseProgram(layerProgram);
                GL30.glBindVertexArray(vao);
                GL20.glUniform1i(GL20.glGetUniformLocation(layerProgram, "nativeColor"), 0);
                GL20.glUniform1i(GL20.glGetUniformLocation(layerProgram, "nativeDepth"), 1);
                GL20.glUniform1i(GL20.glGetUniformLocation(layerProgram, "hasModels"), terrain.modelDepth != 0 ? 1 : 0);
                GL20.glUniform1i(GL20.glGetUniformLocation(layerProgram, "modelDepth"), 2);
                if (terrain.modelDepth != 0) {
                    GL13.glActiveTexture(GL_TEXTURE2);
                    GL11.glBindTexture(GL_TEXTURE_2D, terrain.modelDepth);
                }
                GL20.glUniform2f(GL20.glGetUniformLocation(layerProgram, "nearFar"), camera.nearPlane, camera.farPlane);
                GL11.glViewport(0, 0, w, h);
                GL11.glEnable(GL_SCISSOR_TEST);
                int x = Math.min(w - 1, area.left() / 2);
                int y = Math.min(h - 1, (camera.height - area.bottom()) / 2);
                GL11.glScissor(x, y, Math.min(w, (area.right() + 1) / 2) - x,
                    Math.min(h, (camera.height - area.top() + 1) / 2) - y);
                for (int i = 0; i < 2; i++) {
                    ZoneNativeTarget source = i == 0 ? terrain.first() : terrain.second();
                    GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.framebuffers[i]);
                    GL20.glUniform1i(GL20.glGetUniformLocation(layerProgram, "emptyLayer"), source == null ? 1 : 0);
                    if (source != null) {
                        GL13.glActiveTexture(GL_TEXTURE0);
                        GL11.glBindTexture(GL_TEXTURE_2D, source.color());
                        GL13.glActiveTexture(GL_TEXTURE1);
                        GL11.glBindTexture(GL_TEXTURE_2D, source.depth());
                    }
                    GL11.glDrawArrays(GL_TRIANGLES, 0, 3);
                }
            } finally {
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                GL20.glUseProgram(program);
                GL30.glBindVertexArray(vertices);
                GL11.glScissor(scissor.get(0), scissor.get(1), scissor.get(2), scissor.get(3));
                GL11.glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                for (int i = 0; i < units; i++) {
                    GL13.glActiveTexture(GL_TEXTURE0 + i);
                    GL11.glBindTexture(GL_TEXTURE_2D, saved.get(i));
                    if (haveSamplers) GL33.glBindSampler(i, samplers.get(i));
                }
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                GL13.glActiveTexture(active);
                for (int i = 0; i < states.length; i++) restore(states[i], enable[i]);
                if (a) GL30.glEnablei(GL_BLEND, 0);
                if (b) GL30.glEnablei(GL_BLEND, 1);
                GL30.glColorMaski(0, first.get(0) != 0, first.get(1) != 0, first.get(2) != 0, first.get(3) != 0);
                GL30.glColorMaski(1, second.get(0) != 0, second.get(1) != 0, second.get(2) != 0, second.get(3) != 0);
            }
        }
    }

    @Override public void close() {
        if (layerProgram != 0) GL20.glDeleteProgram(layerProgram);
        if (vao != 0) GL30.glDeleteVertexArrays(vao);
        layerProgram = vao = 0;
    }
}
