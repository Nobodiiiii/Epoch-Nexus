package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;
import static org.lwjgl.opengl.GL33C.glBindSampler;

/** Copies the native opaque/cutout target and converts window depth to the shared eye-space Z. */
final class ZoneOpaquePass implements AutoCloseable {
    private static final String VERTEX = """
        #version 150
        void main() {
            vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            gl_Position = vec4(2.0 * p - 1.0, 0.0, 1.0);
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D nativeColor, nativeDepth, actorColor, actorDepth;
        uniform vec2 sourcePerOutput, actorsPerOutput;
        uniform vec2 nearFar;
        uniform float noDepth;
        uniform bool hasActors;
        out float zEye;
        out vec4 sceneColor;
        void main() {
            ivec2 pixel = ivec2(gl_FragCoord.xy * sourcePerOutput);
            float zWindow = texelFetch(nativeDepth, pixel, 0).r;
            sceneColor = texelFetch(nativeColor, pixel, 0);
            if (hasActors) {
                ivec2 actorPixel = ivec2(gl_FragCoord.xy * actorsPerOutput);
                vec4 actor = texelFetch(actorColor, actorPixel, 0);
                float zActor = texelFetch(actorDepth, actorPixel, 0).r;
                if (actor.a > 0.0 && zActor <= zWindow) {
                    sceneColor = actor + (1.0 - actor.a) * sceneColor;
                    zWindow = zActor;
                }
            }
            zEye = zWindow >= 1.0 ? noDepth
                : (nearFar.x * nearFar.y) / (nearFar.x + (1.0 - zWindow) * (nearFar.y - nearFar.x));
        }
        """;

    record Source(int color, int depth, int width, int height) {
        Source(RenderTarget target) { this(target.getColorTextureId(), target.getDepthTextureId(), target.viewWidth, target.viewHeight); }
    }

    private final ZoneOpaquePass renderer;
    private int program, vao, color, depth, colorFbo, depthFbo, width, height;
    private int scaleUniform, actorScaleUniform, nearFarUniform, noDepthUniform, actorsUniform;

    ZoneOpaquePass() { renderer = this; }

    // Only the render targets rotate. All slots in a history share one shader and VAO.
    ZoneOpaquePass(ZoneOpaquePass shared) { renderer = shared.renderer; }

    void capture(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect scissor, RenderTarget world, RenderTarget actors) {
        capture(camera, scissor, new Source(world), actors == null ? null : new Source(actors));
    }

    void capture(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect scissor,
                 int source, int sourceDepth, int sourceWidth, int sourceHeight) {
        int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
        int sourceColor = glGetFramebufferAttachmentParameteri(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        capture(camera, scissor, new Source(sourceColor, sourceDepth, sourceWidth, sourceHeight), null);
    }

    void capture(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect scissor, Source world, Source actors) {
        if (world.color <= 0 || world.depth <= 0 || world.width <= 0 || world.height <= 0)
            throw new IllegalArgumentException("Invalid native opaque render target");
        try (MemoryStack memory = MemoryStack.stackPush()) {
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            int vertexArray = glGetInteger(GL_VERTEX_ARRAY_BINDING), shader = glGetInteger(GL_CURRENT_PROGRAM);
            int unit = glGetInteger(GL_ACTIVE_TEXTURE);
            int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            var caps = org.lwjgl.opengl.GL.getCapabilities();
            boolean samplerObjects = caps.OpenGL33 || caps.GL_ARB_sampler_objects;
            int count = actors == null ? 2 : 4;
            var textures = memory.mallocInt(count);
            var samplers = memory.mallocInt(count);
            for (int index = 0; index < count; index++) {
                glActiveTexture(GL_TEXTURE0 + index);
                textures.put(index, glGetInteger(GL_TEXTURE_BINDING_2D));
                if (samplerObjects) {
                    samplers.put(index, glGetInteger(GL_SAMPLER_BINDING));
                    glBindSampler(index, 0);
                }
            }
            var viewport = memory.mallocInt(4);
            var oldScissor = memory.mallocInt(4);
            var colorMask = memory.malloc(4);
            var scenePlaneMask = memory.malloc(4);
            glGetIntegerv(GL_VIEWPORT, viewport);
            glGetIntegerv(GL_SCISSOR_BOX, oldScissor);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, colorMask);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 1, scenePlaneMask);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), blending = glIsEnabledi(GL_BLEND, 0);
            boolean blendingColor = glIsEnabledi(GL_BLEND, 1);
            boolean culling = glIsEnabled(GL_CULL_FACE), testing = glIsEnabled(GL_DEPTH_TEST);
            boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB), stencil = glIsEnabled(GL_STENCIL_TEST);
            try {
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                renderer.ensureProgram();
                ensureSize(camera.width, camera.height);
                glDisable(GL_FRAMEBUFFER_SRGB);
                int left = 0, bottom = 0, right = width, top = height;
                if (scissor != null) {
                    left = scissor.left;
                    bottom = height - scissor.bottom;
                    right = scissor.right;
                    top = height - scissor.top;
                }
                glEnable(GL_SCISSOR_TEST);
                glScissor(left, bottom, right - left, top - bottom);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, depthFbo);
                glViewport(0, 0, width, height);
                glColorMaski(0, true, true, true, true);
                glColorMaski(1, true, true, true, true);
                glDisable(GL_CULL_FACE);
                glDisable(GL_DEPTH_TEST);
                glDisable(GL_STENCIL_TEST);
                glDisablei(GL_BLEND, 0);
                glDisablei(GL_BLEND, 1);
                glBindVertexArray(renderer.vao);
                glUseProgram(renderer.program);
                bindSource(world, 0);
                glUniform2f(renderer.scaleUniform, (float) world.width / width, (float) world.height / height);
                glUniform1i(renderer.actorsUniform, actors == null ? 0 : 1);
                if (actors != null) {
                    bindSource(actors, 2);
                    glUniform2f(renderer.actorScaleUniform, (float) actors.width / width, (float) actors.height / height);
                }
                glUniform2f(renderer.nearFarUniform, camera.nearPlane, camera.farPlane);
                glUniform1f(renderer.noDepthUniform, Float.POSITIVE_INFINITY);
                glDrawArrays(GL_TRIANGLES, 0, 3);
            } finally {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                for (int index = 0; index < count; index++) {
                    glActiveTexture(GL_TEXTURE0 + index);
                    glBindTexture(GL_TEXTURE_2D, textures.get(index));
                    if (samplerObjects) glBindSampler(index, samplers.get(index));
                }
                glActiveTexture(unit);
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                glBindVertexArray(vertexArray);
                glUseProgram(shader);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(oldScissor.get(0), oldScissor.get(1), oldScissor.get(2), oldScissor.get(3));
                glColorMaski(0, colorMask.get(0) != 0, colorMask.get(1) != 0, colorMask.get(2) != 0, colorMask.get(3) != 0);
                glColorMaski(1, scenePlaneMask.get(0) != 0, scenePlaneMask.get(1) != 0, scenePlaneMask.get(2) != 0, scenePlaneMask.get(3) != 0);
                if (blending) glEnablei(GL_BLEND, 0);
                if (blendingColor) glEnablei(GL_BLEND, 1);
                restore(GL_SCISSOR_TEST, scissoring);
                restore(GL_CULL_FACE, culling);
                restore(GL_DEPTH_TEST, testing);
                restore(GL_STENCIL_TEST, stencil);
                restore(GL_FRAMEBUFFER_SRGB, srgb);
            }
        }
    }

    private static void bindSource(Source source, int unit) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, source.color);
        glActiveTexture(GL_TEXTURE0 + unit + 1);
        glBindTexture(GL_TEXTURE_2D, source.depth);
    }

    int colorFramebuffer() { return colorFbo; }
    int depthFramebuffer() { return depthFbo; }
    int depthTexture() { return depth; }
    int colorTexture() { return color; }

    private void ensureProgram() {
        if (program == 0) {
            program = program(FRAGMENT, "zEye", "sceneColor");
            scaleUniform = glGetUniformLocation(program, "sourcePerOutput");
            actorScaleUniform = glGetUniformLocation(program, "actorsPerOutput");
            nearFarUniform = glGetUniformLocation(program, "nearFar");
            noDepthUniform = glGetUniformLocation(program, "noDepth");
            actorsUniform = glGetUniformLocation(program, "hasActors");
            glUseProgram(program);
            String[] names = {"nativeColor", "nativeDepth", "actorColor", "actorDepth"};
            for (int i = 0; i < names.length; i++) glUniform1i(glGetUniformLocation(program, names[i]), i);
            vao = glGenVertexArrays();
        }
    }

    private void ensureSize(int targetWidth, int targetHeight) {
        if (width == targetWidth && height == targetHeight) return;
        releasePlanes();
        try {
            color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, targetWidth, targetHeight);
            depth = texture(GL_R32F, GL_RED, GL_FLOAT, targetWidth, targetHeight);
            colorFbo = framebuffer(color);
            depthFbo = framebuffer(depth);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, color, 0);
            glDrawBuffers(new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
            width = targetWidth;
            height = targetHeight;
        } catch (RuntimeException failure) {
            releasePlanes();
            throw failure;
        }
    }

    static int texture(int internal, int format, int type, int width, int height) {
        int texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexImage2D(GL_TEXTURE_2D, 0, internal, width, height, 0, format, type, (ByteBuffer) null);
        return texture;
    }

    static int framebuffer(int texture) {
        int buffer = glGenFramebuffers();
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, buffer);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        if (status == GL_FRAMEBUFFER_COMPLETE) return buffer;
        glDeleteFramebuffers(buffer);
        throw new IllegalStateException("时区离屏目标创建失败 0x" + Integer.toHexString(status));
    }

    static int program(String source, String... outputs) {
        int vertex = shader(GL_VERTEX_SHADER, VERTEX);
        int fragment = 0, program = 0;
        try {
            fragment = shader(GL_FRAGMENT_SHADER, source);
            program = glCreateProgram();
            glAttachShader(program, vertex);
            glAttachShader(program, fragment);
            for (int i = 0; i < outputs.length; i++) glBindFragDataLocation(program, i, outputs[i]);
            glLinkProgram(program);
            if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) throw new IllegalStateException(glGetProgramInfoLog(program));
            return program;
        } catch (RuntimeException failure) {
            if (program != 0) glDeleteProgram(program);
            throw failure;
        } finally {
            glDeleteShader(vertex);
            glDeleteShader(fragment);
        }
    }

    static int shader(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_TRUE) return shader;
        String error = glGetShaderInfoLog(shader);
        glDeleteShader(shader);
        throw new IllegalStateException(error);
    }

    private static void restore(int cap, boolean enabled) {
        if (enabled) glEnable(cap);
        else glDisable(cap);
    }

    private void releasePlanes() {
        glDeleteFramebuffers(colorFbo);
        glDeleteFramebuffers(depthFbo);
        glDeleteTextures(color);
        glDeleteTextures(depth);
        colorFbo = depthFbo = color = depth = width = height = 0;
    }

    @Override public void close() {
        releasePlanes();
        glDeleteVertexArrays(vao);
        glDeleteProgram(program);
        vao = program = 0;
    }
}
