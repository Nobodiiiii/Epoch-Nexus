package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.lwjgl.opengl.GL32C.*;

/** Retains the native terrain vertex and fragment shaders and adds the eye-space interval test. */
final class ZoneTranslucentShader implements AutoCloseable {
    static final int MODEL_UNIT = 11, DEPTH_UNIT = 12, PEER_DEPTH_UNIT = 13;
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void\\s*)?\\)");
    // A batched renderer exposes a resolved color/depth pair instead of individual
    // fragment invocations. Keep the same ownership, early-depth and layer tests.
    private static final String BATCH = """
        #version 150
        uniform sampler2D epochBatchColor, epochBatchDepth;
        out vec4 fragColor;
        """;
    private static final String CLIP = """

        uniform sampler2D epochOpaqueDepth;
        uniform sampler2D epochPeerDepth;
        uniform int epochUsePeerDepth;
        uniform int epochLayer;
        uniform bool epochSpecial;
        uniform ivec4 epochCapture;
        out vec4 epochLayerDepth;
        uniform int epochOpaqueParticle;
        uniform bool epochOwnedEncoding, epochOwnedDraw, epochNoSplit;
        uniform sampler2D epochModelDepth;
        uniform bool epochModels;
        """ + ZoneModelPass.MATCH + """
        uniform vec2 epochOutputSize;
        uniform vec2 epochNearFar;
        uniform vec3 epochRayOrigin;
        uniform vec3 epochRayU;
        uniform vec3 epochRayV;
        uniform vec2 epochColumns[64];
        uniform int epochColumnCount;
        uniform vec2 epochVertical;
        uniform ivec4 epochPeerRect;
        #ifdef NEXUS_FRAGMENTS
        """ + ZoneFragmentAtlas.STORE + """
        #endif
        #ifdef NEXUS_BLOCK_BOX
        """ + ZonePartBuffer.GLSL + """
        #endif
        bool epochSlab(float direction, float low, float high, inout float enter, inout float exit) {
            if (abs(direction) < 1.0e-8) return low <= 0.0 && high > 0.0;
            float a = low / direction;
            float b = high / direction;
            enter = max(enter, min(a, b));
            exit = min(exit, max(a, b));
            return exit > enter;
        }

        bool epochHidden(sampler2D depths, ivec2 p, ivec2 high, float z) {
            // A one-pixel occluder must not erase the other three output samples.
            // Only reject a whole footprint if every covered depth is in front.
            if (z <= abs(texelFetch(depths, p, 0).r)) return false;
            ivec2 q = min(p + 1, high - 1);
            return z > abs(texelFetch(depths, ivec2(q.x, p.y), 0).r)
                && z > abs(texelFetch(depths, ivec2(p.x, q.y), 0).r)
                && z > abs(texelFetch(depths, q, 0).r);
        }

        void main() {
            vec2 screen = gl_FragCoord.xy / epochOutputSize;
            vec2 nativeXY = screen * vec2(textureSize(epochOpaqueDepth, 0));
            ivec2 pixel = clamp(ivec2(floor(nativeXY - 0.5)), epochCapture.xy, epochCapture.zw - 1);
        #ifdef NEXUS_FRAGMENTS
            if (epochLayer < 0) {
                pixel = ivec2(gl_FragCoord.xy);
            }
        #endif
        #ifdef NEXUS_BATCH
            fragColor = texelFetch(epochBatchColor, pixel, 0);
            float windowDepth = texelFetch(epochBatchDepth, pixel, 0).r;
        #else
            float windowDepth = gl_FragCoord.z;
        #endif
            float eye = (epochNearFar.x * epochNearFar.y) /
                (epochNearFar.x + (1.0 - windowDepth) * (epochNearFar.y - epochNearFar.x));
        #ifdef NEXUS_FRAGMENTS
            // Evaluate derivatives before any divergent discard (including
            // native alpha tests). This only chooses storage, never precision.
            float listZ = clamp(round(eye / epochNearFar.y * 16777215.0), 1.0, 16777215.0);
            bool varyingDepth = fwidth(listZ) > 0.0;
            if (epochLayer < 0 && (any(lessThan(pixel, epochCapture.xy)) || any(greaterThanEqual(pixel, epochCapture.zw)))) discard;
        #endif
        #ifdef NEXUS_BATCH
            if (fragColor.a == 0.0) discard;
        #endif
            if (epochLayer < 0) {
                if (eye > abs(texelFetch(epochOpaqueDepth, pixel, 0).r)) discard;
            } else if (epochHidden(epochOpaqueDepth, pixel, epochCapture.zw, eye)) discard;
            if (epochUsePeerDepth != 0) {
                ivec2 p = pixel;
                if (all(greaterThanEqual(p, epochPeerRect.xy)) && all(lessThan(p, epochPeerRect.zw))
                    && epochHidden(epochPeerDepth, p, epochPeerRect.zw, eye)) discard;
            }

            vec3 ray = epochRayOrigin + screen.x * epochRayU + screen.y * epochRayV;
            float split = 3.402823e38;
            bool owned = false;
        #ifdef NEXUS_BLOCK_BOX
            float margin = clamp(eye * 0.000002, 0.00005, 0.002);
        #else
            float margin = 0.0;
        #endif
            // Native fragment lists sort by actual depth. Only pre-blended sheets
            // still need the front/back split when the draw is already owned.
            int parts = epochOwnedDraw && (epochLayer < 0 || epochNoSplit) ? 0 : epochColumnCount;
            for (int i = 0; i < parts; ++i) {
        #ifdef NEXUS_BLOCK_BOX
                vec3 low, high;
                int skip = epochReadPart(i, epochColumnCount, low, high);
        #else
                vec3 low = vec3(epochColumns[i].x, epochVertical.x, epochColumns[i].y);
                vec3 high = vec3(low.x + 16.0, epochVertical.y, low.z + 16.0);
                int skip = 0;
        #endif
                float first = 0.0, last = 3.402823e38;
                if (!epochSlab(ray.y, low.y, high.y, first, last) || !epochSlab(ray.x, low.x, high.x, first, last)
                    || !epochSlab(ray.z, low.z, high.z, first, last)) {
                    if (skip > 0) i = skip - 1;
                    continue;
                }
                if (skip > 0) continue;
        #ifdef NEXUS_BLOCK_BOX
                if (skip < 0) {
                    if (!epochOwnedDraw && eye >= first - margin && eye <= last + margin)
                        owned = owned || epochMasked(skip,low,high,ray*eye,margin,epochSpecial);
                    if (first >= split || !epochInterval(skip,vec3(0.0),ray,low,high,first,last,epochSpecial)) continue;
                }
        #endif
                // Keep the first owned interval separate. Further intervals share the
                // second layer in native draw order. An entry at the eye is not a gap.
                if (epochSpecial) split = min(split, last);
                else if (first > 0.0) split = min(split, first);
        #ifdef NEXUS_BLOCK_BOX
                if (skip == 0) owned = owned || (epochSpecial ? eye >= first - margin && eye <= last + margin
                    : eye > first + margin && eye < last - margin);
        #else
                owned = owned || (eye >= first && eye <= last);
        #endif
            }
            bool trusted = epochOwnedDraw;
            if (epochModels) {
        #ifdef NEXUS_BATCH
                ivec2 modelPixel = pixel;
        #else
                ivec2 modelPixel = epochLayer < 0 ? pixel / 2 : ivec2(gl_FragCoord.xy);
        #endif
                trusted = epochMatchesModel(windowDepth, texelFetch(epochModelDepth, modelPixel, 0).r, epochNearFar);
            }
            if ((!trusted && owned != epochSpecial) || (epochLayer >= 0 && (eye > split + margin) != (epochLayer == 1))) discard;
        #ifndef NEXUS_BATCH
            epochNativeMain();
        #endif
        #ifdef NEXUS_FRAGMENTS
            if (epochLayer < 0) {
                epochStore(pixel, fragColor, uint(listZ), varyingDepth);
                discard;
            }
        #endif
            // Independent, unblended representative depth of the last contributing
            // native fragment. RGB24 is linear eye Z relative to this camera's far plane.
            float code = max(1.0, round(clamp(eye / epochNearFar.y, 0.0, 1.0) * 16777215.0));
            // Equal front depths can still have different background contributions
            // on opposite sides of a thin zone. Keep a coarse log-Z for filtering.
            float boundary = epochOwnedEncoding
                ? min(127.0, round(log2(1.0 + split) * 8.0)) + (trusted ? 128.0 : 0.0)
                : min(255.0, round(log2(1.0 + split) * 16.0));
            epochLayerDepth = vec4(mod(floor(code / vec3(65536.0, 256.0, 1.0)), 256.0), boundary) / 255.0;
        }
        """;

    private record Uniform(int nativeLocation, int clippedLocation, int type) {}

    final int original, program;
    final ZonePartBuffer parts = new ZonePartBuffer();
    private final ZonePartBuffer.Uniforms partUniforms;
    private final boolean blockBox;
    private final List<Uniform> uniforms = new ArrayList<>();
    private final int layer, special, capture, chunk, output, nearFar, rayOrigin, rayU, rayV, columns, columnCount, vertical;
    private final int opaqueDepth, peerDepth, usePeer, peerRect, opaqueParticle, ownedEncoding, ownedDraw;
    private final int modelDepth, models, noSplit;
    private final int atlas, listRect, order, blend;

    ZoneTranslucentShader(int original) {
        this(original, false);
    }

    ZoneTranslucentShader(int original, boolean blockBox) {
        this.original = original;
        this.blockBox = blockBox;
        int candidate = 0;
        if (ZoneFragmentAtlas.supported() && (original == 0 || glGetFragDataLocation(original, "fragColor") >= 0)) {
            try { candidate = original == 0 ? batchProgram(blockBox, true) : link(original, blockBox, true); }
            catch (RuntimeException unsupported) {
                ZoneRenderSession.diagnostic("zoneFragmentShaderFallback", unsupported.toString());
            }
        }
        program = candidate != 0 ? candidate : original == 0 ? batchProgram(blockBox, false) : link(original, blockBox, false);
        try {
            atlas = location("epochAtlas");
            listRect = location("epochListRect");
            order = location("epochOrder");
            blend = location("epochBlend");
            layer = location("epochLayer");
            special = location("epochSpecial");
            capture = location("epochCapture");
            opaqueParticle = location("epochOpaqueParticle");
            ownedEncoding = location("epochOwnedEncoding");
            ownedDraw = location("epochOwnedDraw");
            noSplit = location("epochNoSplit");
            modelDepth = location("epochModelDepth");
            models = location("epochModels");
            chunk = location("ChunkOffset");
            output = location("epochOutputSize");
            nearFar = location("epochNearFar");
            rayOrigin = location("epochRayOrigin");
            rayU = location("epochRayU");
            rayV = location("epochRayV");
            columns = location("epochColumns[0]");
            columnCount = location("epochColumnCount");
            vertical = location("epochVertical");
            partUniforms = blockBox ? new ZonePartBuffer.Uniforms(program) : null;
            opaqueDepth = location("epochOpaqueDepth");
            peerDepth = location("epochPeerDepth");
            usePeer = location("epochUsePeerDepth");
            peerRect = location("epochPeerRect");
            if (original != 0) reflectUniforms();
        } catch (RuntimeException failure) {
            glDeleteProgram(program);
            throw failure;
        }
    }

    private static String enableFragments(String source) {
        int version = source.indexOf("#version");
        int insert = version == -1 ? 0 : source.indexOf('\n', version) + 1;
        return source.substring(0, insert) + ZoneFragmentAtlas.HEADER + source.substring(insert);
    }

    private static int batchProgram(boolean box, boolean fragments) {
        String source = BATCH + "#define NEXUS_BATCH\n" + (box ? "#define NEXUS_BLOCK_BOX\n" : "") + CLIP;
        return ZoneOpaquePass.program(fragments ? enableFragments(source) : source, "fragColor", "epochLayerDepth");
    }

    private static int link(int original, boolean blockBox, boolean fragments) {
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
            String source = main.replaceFirst("void epochNativeMain()")
                + (blockBox ? "\n#define NEXUS_BLOCK_BOX\n" : "")
                + clip;
            int fragment = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, fragments ? enableFragments(source) : source);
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
                glBindFragDataLocation(output, 1, "epochLayerDepth");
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

    void prepare(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect clip, boolean inside,
                 ZoneCameraMath.ScissorRect peerClip, boolean peerAvailable, boolean single) {
        glUseProgram(program);
        if (original == 0) {
            glUniform1i(location("epochBatchColor"), 0);
            glUniform1i(location("epochBatchDepth"), 1);
        }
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
        glUniform2f(output, Math.max(1, camera.width / 2), Math.max(1, camera.height / 2));
        glUniform1i(special, inside ? 1 : 0);
        glUniform1i(noSplit, single ? 1 : 0);
        if (clip == null) glUniform4i(capture, 0, 0, camera.width, camera.height);
        else glUniform4i(capture, clip.left, camera.height - clip.bottom, clip.right, camera.height - clip.top);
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
                try (var scratch = RenderScratch.open()) { parts.upload(partUniforms, box, eye, columnCount, scratch); }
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
        glUniform1i(modelDepth, MODEL_UNIT);
        glUniform1i(peerDepth, PEER_DEPTH_UNIT);
        glUniform1i(usePeer, peerAvailable ? 1 : 0);
        if (peerClip == null) glUniform4i(peerRect, 0, 0, camera.width, camera.height);
        else glUniform4i(peerRect, peerClip.left, camera.height - peerClip.bottom, peerClip.right, camera.height - peerClip.top);
    }

    void section(int x, int y, int z, ZoneCameraMath.Vec3 origin) {
        vector(chunk, x - origin.x, y - origin.y, z - origin.z);
    }

    void layer(int selected) { glUniform1i(layer, selected); }
    void order(int serial) { glUniform1i(order, serial); }

    boolean canStore() { return atlas >= 0; }
    void layerSize(int width, int height) { glUniform2f(output, width, height); }

    void fragments(int unit, ZoneFrameWire.Area area, int width, int height, int serial, int mode) {
        layer(-1);
        layerSize(width, height);
        glUniform1i(atlas, unit);
        glUniform4i(listRect, area.left(), height - area.bottom(), area.width(), area.height());
        glUniform1i(order, serial);
        glUniform1i(blend, mode);
    }

    void opaqueParticle(boolean opaque) { glUniform1i(opaqueParticle, opaque ? 1 : 0); }

    void ownership(boolean encoding, boolean trusted, boolean withModels) {
        glUniform1i(ownedEncoding, encoding ? 1 : 0);
        glUniform1i(ownedDraw, encoding && trusted ? 1 : 0);
        glUniform1i(models, encoding && withModels ? 1 : 0);
    }

    private static void vector(int location, double x, double y, double z) {
        glUniform3f(location, (float) x, (float) y, (float) z);
    }

    private int location(String name) { return glGetUniformLocation(program, name); }

    @Override public void close() { parts.close(); glDeleteProgram(program); }
}
