package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.lwjgl.opengl.GL32C.*;

/** Retains the native terrain vertex and fragment shaders and adds the eye-space interval test. */
final class ZoneTranslucentShader implements AutoCloseable {
    static final int FAR = 0, NEAR = 1, INSIDE = 2, OUTSIDE = 3;
    static final int DEPTH_UNIT = 12, PEER_DEPTH_UNIT = 13;
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)");
    private static final String CLIP = """

        uniform sampler2D epochOpaqueDepth;
        uniform sampler2D epochPeerDepth;
        uniform int epochUsePeerDepth;
        uniform int epochPass;
        uniform int epochOpaqueParticle;
        uniform vec2 epochOutputSize;
        uniform vec2 epochNearFar;
        uniform vec3 epochRayOrigin;
        uniform vec3 epochRayU;
        uniform vec3 epochRayV;
        uniform vec2 epochColumns[64];
        uniform int epochColumnCount;
        uniform vec2 epochVertical;
        uniform ivec4 epochPeerRect;
        #ifdef NEXUS_BLOCK_BOX
        uniform vec3 epochPartLow[64], epochPartHigh[64];
        #endif

        bool epochSlab(float direction, float low, float high, inout float enter, inout float exit) {
            if (abs(direction) < 1.0e-8) return low <= 0.0 && high > 0.0;
            float a = low / direction;
            float b = high / direction;
            enter = max(enter, min(a, b));
            exit = min(exit, max(a, b));
            return exit > enter;
        }

        void main() {
            ivec2 pixel = ivec2(gl_FragCoord.xy);
            float eye = (epochNearFar.x * epochNearFar.y) /
                (epochNearFar.x + (1.0 - gl_FragCoord.z) * (epochNearFar.y - epochNearFar.x));
            float depth = abs(texelFetch(epochOpaqueDepth, pixel, 0).r);
            if (epochUsePeerDepth != 0 && all(greaterThanEqual(pixel, epochPeerRect.xy)) && all(lessThan(pixel, epochPeerRect.zw)))
                depth = min(depth, texelFetch(epochPeerDepth, pixel, 0).r);
            if (eye > depth) discard;

            vec2 screen = gl_FragCoord.xy / epochOutputSize;
            vec3 ray = epochRayOrigin + screen.x * epochRayU + screen.y * epochRayV;
        #ifdef NEXUS_BLOCK_BOX
            float margin = clamp(eye * 0.000002, 0.00005, 0.002);
            bool strictInside = false, nearSide = true, inPart = false;
            for (int i = 0; i < epochColumnCount; ++i) {
                vec3 low = epochPartLow[i], high = epochPartHigh[i];
                float first = 0.0, last = 3.402823e38;
                if (!epochSlab(ray.y, low.y, high.y, first, last) || !epochSlab(ray.x, low.x, high.x, first, last)
                    || !epochSlab(ray.z, low.z, high.z, first, last)) continue;
                strictInside = strictInside || (eye > first + margin && eye < last - margin);
                nearSide = nearSide && eye <= first + margin;
                inPart = inPart || (eye >= first - margin && eye <= last + margin);
            }
            if (epochPass == 0 && (nearSide || strictInside)) discard;
            if (epochPass == 1 && !nearSide) discard;
            if (epochPass == 2 && !inPart || epochPass == 3 && strictInside) discard;
        #else
            float verticalEnter = 0.0, verticalExit = 3.402823e38;
            bool vertical = epochSlab(ray.y, epochVertical.x, epochVertical.y, verticalEnter, verticalExit);
            float nearest = 3.402823e38;
            bool inSpecial = false;
            if (vertical) for (int i = 0; i < epochColumnCount; ++i) {
                vec2 corner = epochColumns[i];
                float enter = verticalEnter, exit = verticalExit;
                if (epochSlab(ray.x, corner.x, corner.x + 16.0, enter, exit)
                    && epochSlab(ray.z, corner.y, corner.y + 16.0, enter, exit)) {
                    nearest = min(nearest, enter);
                    inSpecial = inSpecial || (eye >= enter && eye <= exit);
                }
            }
            if (epochPass == 0 && (eye < nearest || inSpecial)) discard;
            if (epochPass == 1 && eye >= nearest) discard;
            if (epochPass == 2 && !inSpecial || epochPass == 3 && inSpecial) discard;
        #endif
            epochNativeMain();
        }
        """;

    private record Uniform(int nativeLocation, int clippedLocation, int type) {}

    final int original, program;
    private final boolean blockBox;
    private final List<Uniform> uniforms = new ArrayList<>();
    private final int pass, chunk, output, nearFar, rayOrigin, rayU, rayV, columns, columnCount, vertical, horizontal;
    private final int opaqueDepth, peerDepth, usePeer, peerRect, opaqueParticle;

    ZoneTranslucentShader(int original) {
        this(original, false);
    }

    ZoneTranslucentShader(int original, boolean blockBox) {
        if (original == 0) throw new IllegalArgumentException("时区透明层未找到原生着色器");
        this.original = original;
        this.blockBox = blockBox;
        program = link(original, blockBox);
        try {
            pass = location("epochPass");
            opaqueParticle = location("epochOpaqueParticle");
            chunk = location("ChunkOffset");
            output = location("epochOutputSize");
            nearFar = location("epochNearFar");
            rayOrigin = location("epochRayOrigin");
            rayU = location("epochRayU");
            rayV = location("epochRayV");
            columns = location("epochColumns[0]");
            columnCount = location("epochColumnCount");
            vertical = location(blockBox ? "epochPartHigh[0]" : "epochVertical");
            horizontal = blockBox ? location("epochPartLow[0]") : -1;
            opaqueDepth = location("epochOpaqueDepth");
            peerDepth = location("epochPeerDepth");
            usePeer = location("epochUsePeerDepth");
            peerRect = location("epochPeerRect");
            reflectUniforms();
        } catch (RuntimeException failure) {
            glDeleteProgram(program);
            throw failure;
        }
    }

    private static int link(int original, boolean blockBox) {
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var attached = memory.mallocInt(glGetProgrami(original, GL_ATTACHED_SHADERS));
            var count = memory.mallocInt(1);
            glGetAttachedShaders(original, count, attached);
            int originalFragment = 0;
            for (int i = 0; i < count.get(0); i++) {
                int shader = attached.get(i);
                if (glGetShaderi(shader, GL_SHADER_TYPE) == GL_FRAGMENT_SHADER) originalFragment = shader;
            }
            if (originalFragment == 0) throw new IllegalStateException("原生透明着色器未保留片段源码");
            var main = MAIN.matcher(glGetShaderSource(originalFragment));
            if (!main.find()) throw new IllegalStateException("原生透明着色器缺少 main");
            int colorIndex = glGetFragDataLocation(original, "fragColor");
            String clip = colorIndex < 0 ? CLIP : CLIP.replace("epochNativeMain();",
                "epochNativeMain(); if (epochOpaqueParticle != 0) fragColor.a = 1.0;");
            int fragment = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, main.replaceFirst("void epochNativeMain()")
                + (blockBox ? "\n#define NEXUS_BLOCK_BOX\n" : "") + clip);
            int output = glCreateProgram();
            try {
                glAttachShader(output, fragment);
                for (int i = 0; i < count.get(0); i++) {
                    int shader = attached.get(i);
                    if (shader != originalFragment) glAttachShader(output, shader);
                }
                var size = memory.mallocInt(1);
                var type = memory.mallocInt(1);
                for (int i = 0; i < glGetProgrami(original, GL_ACTIVE_ATTRIBUTES); i++) {
                    String attribute = glGetActiveAttrib(original, i, size, type);
                    int index = glGetAttribLocation(original, attribute);
                    if (index >= 0) glBindAttribLocation(output, index, attribute);
                }
                if (colorIndex >= 0) glBindFragDataLocation(output, colorIndex, "fragColor");
                glLinkProgram(output);
                if (glGetProgrami(output, GL_LINK_STATUS) != GL_TRUE) throw new IllegalStateException(glGetProgramInfoLog(output));
                return output;
            } catch (RuntimeException failure) {
                glDeleteProgram(output);
                throw failure;
            } finally {
                glDeleteShader(fragment);
            }
        }
    }

    private void reflectUniforms() {
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var size = memory.mallocInt(1);
            var type = memory.mallocInt(1);
            for (int i = 0; i < glGetProgrami(original, GL_ACTIVE_UNIFORMS); i++) {
                String name = glGetActiveUniform(original, i, size, type);
                if (size.get(0) == 1) addUniform(name, type.get(0));
                else {
                    if (!name.endsWith("[0]")) throw new IllegalStateException("无法复用原生着色器数组 " + name);
                    String base = name.substring(0, name.length() - 3);
                    for (int index = 0; index < size.get(0); index++) addUniform(base + '[' + index + ']', type.get(0));
                }
            }
        }
    }

    private void addUniform(String name, int type) {
        int source = glGetUniformLocation(original, name), target = location(name);
        if (source >= 0 && target >= 0) uniforms.add(new Uniform(source, target, type));
    }

    void prepare(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect peerClip, boolean peerAvailable) {
        glUseProgram(program);
        try (MemoryStack memory = MemoryStack.stackPush()) {
            var floats = memory.mallocFloat(16);
            for (Uniform field : uniforms) {
                int from = field.nativeLocation(), to = field.clippedLocation();
                switch (field.type()) {
                    case GL_INT, GL_BOOL, GL_SAMPLER_2D, GL_SAMPLER_CUBE, GL_SAMPLER_2D_ARRAY, GL_SAMPLER_2D_SHADOW ->
                        glUniform1i(to, glGetUniformi(original, from));
                    case GL_FLOAT -> glUniform1f(to, glGetUniformf(original, from));
                    case GL_FLOAT_VEC2 -> {
                        glGetUniformfv(original, from, floats);
                        glUniform2f(to, floats.get(0), floats.get(1));
                    }
                    case GL_FLOAT_VEC3 -> {
                        glGetUniformfv(original, from, floats);
                        glUniform3f(to, floats.get(0), floats.get(1), floats.get(2));
                    }
                    case GL_FLOAT_VEC4 -> {
                        glGetUniformfv(original, from, floats);
                        glUniform4f(to, floats.get(0), floats.get(1), floats.get(2), floats.get(3));
                    }
                    case GL_FLOAT_MAT3 -> {
                        glGetUniformfv(original, from, floats);
                        floats.limit(9);
                        glUniformMatrix3fv(to, false, floats);
                        floats.limit(16);
                    }
                    case GL_FLOAT_MAT4 -> {
                        glGetUniformfv(original, from, floats);
                        glUniformMatrix4fv(to, false, floats);
                    }
                    default -> throw new IllegalStateException("未支持的原生透明着色器参数 0x" + Integer.toHexString(field.type()));
                }
            }
        }
        glUniform2f(output, camera.width, camera.height);
        glUniform2f(nearFar, camera.nearPlane, camera.farPlane);
        var base = camera.ray(0, camera.height);
        var right = camera.ray(camera.width, camera.height);
        var top = camera.ray(0, 0);
        vector(rayOrigin, base.x, base.y, base.z);
        vector(rayU, right.x - base.x, right.y - base.y, right.z - base.z);
        vector(rayV, top.x - base.x, top.y - base.y, top.z - base.z);
        var box = camera.zoneBounds;
        var eye = camera.eye();
        if (blockBox) {
            try (MemoryStack memory = MemoryStack.stackPush()) {
                ZoneMainComposite.uploadParts(box, eye, horizontal, vertical, columnCount, memory);
            }
        } else {
            glUniform2f(vertical, (float) (box.minY - eye.y), (float) (box.maxY - eye.y));
            try (MemoryStack memory = MemoryStack.stackPush()) {
                var corners = memory.mallocFloat(box.columns().size() * 2);
                for (var column : box.columns()) corners.put((float) (column.x * 16.0 - eye.x)).put((float) (column.z * 16.0 - eye.z));
                glUniform2fv(columns, corners.flip());
            }
            glUniform1i(columnCount, box.columns().size());
        }
        glUniform1i(opaqueDepth, DEPTH_UNIT);
        glUniform1i(peerDepth, PEER_DEPTH_UNIT);
        glUniform1i(usePeer, peerAvailable ? 1 : 0);
        if (peerClip == null) glUniform4i(peerRect, 0, 0, camera.width, camera.height);
        else glUniform4i(peerRect, peerClip.left, camera.height - peerClip.bottom, peerClip.right, camera.height - peerClip.top);
    }

    void section(int x, int y, int z, ZoneCameraMath.Vec3 origin) {
        vector(chunk, x - origin.x, y - origin.y, z - origin.z);
    }

    void pass(int selected) { glUniform1i(pass, selected); }

    void opaqueParticle(boolean opaque) { glUniform1i(opaqueParticle, opaque ? 1 : 0); }

    private static void vector(int location, double x, double y, double z) {
        glUniform3f(location, (float) x, (float) y, (float) z);
    }

    private int location(String name) { return glGetUniformLocation(program, name); }

    @Override public void close() { glDeleteProgram(program); }
}
