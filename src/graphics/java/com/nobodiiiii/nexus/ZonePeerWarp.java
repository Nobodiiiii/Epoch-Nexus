package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL11.glBindTexture;
import static org.lwjgl.opengl.GL11.glDepthFunc;
import static org.lwjgl.opengl.GL11.glDisable;
import static org.lwjgl.opengl.GL11.glDrawArrays;
import static org.lwjgl.opengl.GL11.glEnable;
import static org.lwjgl.opengl.GL11.glIsEnabled;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL20.glDeleteProgram;
import static org.lwjgl.opengl.GL20.glGetUniformLocation;
import static org.lwjgl.opengl.GL20.glUniform1i;
import static org.lwjgl.opengl.GL20.glUniform2f;
import static org.lwjgl.opengl.GL20.glUniform3f;
import static org.lwjgl.opengl.GL20.glUniform4i;
import static org.lwjgl.opengl.GL20.glUseProgram;

/** Project the original peer sample into the current optical view. Never feed a composite back in. */
final class ZonePeerWarp implements AutoCloseable {
    static final long MAX_AGE = 500_000_000L;
    private static final double MIN_TRACE = 1 + 2 * Math.cos(Math.toRadians(12));

    // Translation needs depth to locate the source texel. Forward-project a
    // guide for each plane. The depth test chooses the nearest seed per tile.
    // No color, visibility or ownership is inferred from this coarse grid.
    private static final String VERTEX = """
        #version 150
        uniform sampler2D peerDepth, peerLayer, peerFragments;
        uniform mat3 projectToView;
        uniform vec3 sourceEye, sourceRay, sourceU, sourceV;
        uniform vec2 sourceRange;
        uniform ivec4 donorRect;
        """ + ZoneTranslucentResolve.DECODE + ZoneFragmentResolve.READER + """
        // A subpixel-width edge can touch the native grid but neither of
        // the two reduced sheets. Use the spare guide lane for a real hit
        // in each 4x4 list cell. This is only an address hint, never color.
        void fragmentSeed(ivec2 origin, inout float z, inout vec2 uv) {
            ivec2 size = donorRect.zw - donorRect.xy;
            if (any(greaterThanEqual(origin,size))) return;
            EpochList q = epochList(size,origin);
            if (q.words < 64 || q.first > q.words) return;
            uint head = fragmentWord(peerFragments,size,q.head);
            if ((head >> 16u) == 0xffffu) return;
            uint index = firstSpill(q,head);
            uint flags = fragmentWord(peerFragments,size,q.tile);
            if ((index | flags) == 0u) return;
            uint best = 0x1000000u, id = 0u;
            for (int i=0; i<q.slots && flags != 0u; ++i, flags >>= 1u) {
                if ((flags & 1u) == 0u) continue;
                int at = q.tile + 1 + 11*i;
                uint depth = fragmentWord(peerFragments,size,at+2);
                if (depth == 0u || depth >= best) continue;
                // Each word covers two rows of the 16x16 mask.
                int shift = origin.x & 15;
                uint lo = fragmentWord(peerFragments,size,at+3+q.maskWord) >> uint(shift);
                uint hi = fragmentWord(peerFragments,size,at+4+q.maskWord) >> uint(shift);
                uint bits = (lo & 15u) | ((lo >> 12u) & 240u)
                          | ((hi & 15u) << 8u) | ((hi >> 4u) & 61440u);
                bits &= ~(head >> 16u);
                if (bits == 0u) continue;
                best = depth;
                id = uint(round(log2(float(bits & (~bits + 1u)))));
            }
            for (int i=0; i<128 && index != 0u; ++i) {
                if (!validSpill(q,index)) return;
                int at = int(index);
                uint tagged = fragmentWord(peerFragments,size,at+2);
                uint pixel = tagged >> 24u, depth = tagged & 0xffffffu;
                if (pixel < 16u && depth > 0u && depth < best && ((head >> 16u) & (1u << pixel)) == 0u) {
                    best = depth;
                    id = pixel;
                }
                index = fragmentWord(peerFragments,size,at+3);
            }
            if (best >= 0x1000000u) return;
            ivec2 p = origin + ivec2(int(id & 3u), int(id >> 2u));
            if (any(greaterThanEqual(p,size))) return;
            z = float(best) * (sourceRange.y / 16777215.0);
            uv = (vec2(donorRect.xy + p) + 0.5) / vec2(textureSize(peerDepth,0));
        }

        void main() {
            gl_PointSize = 1.0;
            gl_Position = vec4(0.0,0.0,2.0,1.0);
            ivec2 size = textureSize(peerDepth,0);
            ivec2 tiles = (size + 3) / 4;
            ivec2 first = donorRect.xy / 4;
            ivec2 span = (donorRect.zw + 3) / 4 - first;
            int count = span.x * span.y;
            int layer = gl_VertexID / count;
            int cell = gl_VertexID % count;
            ivec2 tileOrigin = 4 * ivec2(cell % span.x, cell / span.x);
            ivec2 extent = (donorRect.zw - donorRect.xy) / 2;
            float z = sourceRange.y;
            vec2 uv = vec2(0.0);
            // Keep a thin foreground edge from disappearing between seed
            // points. Check every sheet sample in the tile, at its own centre.
            if (layer == 3) fragmentSeed(tileOrigin,z,uv);
            else for (int i = 0; i < 4; ++i) {
                ivec2 p = 4 * first + tileOrigin + 2 * ivec2(i & 1,i >> 1);
                if (any(lessThan(p,donorRect.xy)) || any(greaterThanEqual(p,donorRect.zw))) continue;
                vec2 coord;
                float candidate;
                if (layer == 0) {
                    p = min(p + 1, donorRect.zw - 1);
                    candidate = abs(texelFetch(peerDepth,p,0).r);
                    coord = (vec2(p) + 0.5) / vec2(size);
                } else {
                    ivec2 q = p/2 - donorRect.xy/2;
                    if (any(greaterThanEqual(q,extent))) continue;
                    ivec2 at = donorRect.xy + ivec2(extent.x,(layer-1)*extent.y) + q;
                    candidate = layerZ(peerLayer,at,sourceRange.y).x;
                    coord = (vec2(p/2) + 0.5) / vec2(size/2);
                }
                if (candidate >= sourceRange.x && candidate < z) {
                    z = candidate;
                    uv = coord;
                }
            }
            if (!(z >= sourceRange.x && z < sourceRange.y)) return;
            vec3 uvz = projectToView * (sourceEye + (sourceRay + uv.x*sourceU + uv.y*sourceV) * z);
            if (!(uvz.z > 0.0)) return;
            vec2 tile = floor((uvz.xy / uvz.z) * vec2(size) * 0.25);
            vec2 lane = vec2(layer & 1, layer >> 1);
            gl_Position = vec4((2.0*tile + lane + 0.5) / vec2(tiles) - 1.0, 2.0*z/sourceRange.y - 1.0, 1.0);
        }
        """;

    // Along one live ray the projection into the donor camera is affine in
    // inverse donor Z. This works for roll, asymmetric projections and bobbing.
    static final String GLSL = """
        #ifdef NEXUS_PROJECT
        uniform bool translated;
        uniform mat3 projectToSource;
        uniform vec3 eyeDelta;
        uniform vec2 sourceRange;
        uniform sampler2D depthGuide;
        vec2 directionUV, shiftUV;
        float offsetZ, scaleZ;

        void beginProjection(vec3 ray) {
            vec3 o = projectToSource * eyeDelta;
            vec3 d = projectToSource * ray;
            if (!(d.z > 0.000001)) discard;
            directionUV = d.xy / d.z;
            shiftUV = o.xy - o.z * directionUV;
            offsetZ = o.z;
            scaleZ = 1.0 / d.z;
        }

        float currentZ(float z) { return (z - offsetZ) * scaleZ; }
        vec2 sourceUV(float z) { return directionUV + shiftUV / z; }
        bool inCrop(ivec2 p) {
            return all(greaterThanEqual(p, donorRect.xy)) && all(lessThan(p, donorRect.zw));
        }
        vec2 initialUV(int layer) {
            if (!translated) return directionUV;
            ivec2 at = 2 * (ivec2(gl_FragCoord.xy) / 4) + ivec2(layer & 1,layer >> 1);
            float seed = texelFetch(depthGuide,at,0).r;
            return seed > 0.0 && seed < 1.0 ? sourceUV(seed * sourceRange.y) : directionUV;
        }

        // A seed can be across a cutout or silhouette. Accept only a real
        // texel whose projected footprint covers this target pixel centre.
        float projectedOpaque(vec2 size, out ivec2 source) {
            vec2 uv = initialUV(0);
            for (int i = 0; i < 3; ++i) {
                source = ivec2(floor(uv * size));
                float raw = inCrop(source) ? texelFetch(peerDepth,source,0).r : 0.0;
                float z = abs(raw);
                if (!(z >= sourceRange.x && z < sourceRange.y)) {
                    if (i != 0 || all(equal(uv,directionUV))) break;
                    uv = directionUV;
                    continue;
                }
                vec2 mapped = sourceUV(z) * size;
                if (all(lessThanEqual(abs(mapped - (vec2(source)+0.5)), vec2(0.501)))) {
                    float depth = currentZ(z);
                    if (depth >= nearFar.x && depth < nearFar.y) return raw < 0.0 ? -depth : depth;
                    break;
                }
                uv = mapped / size;
            }
            return 0.0;
        }
        #endif
        """;

    static final class Uniforms {
        final int shader, translation, project, delta, range;

        Uniforms(int shader) {
            this.shader = shader;
            translation = glGetUniformLocation(shader,"translated");
            project = glGetUniformLocation(shader,"projectToSource");
            delta = glGetUniformLocation(shader,"eyeDelta");
            range = glGetUniformLocation(shader,"sourceRange");
        }
    }

    private final ZoneNativeTarget guide = new ZoneNativeTarget(true);
    private final int[] rays = new int[4];
    private int program, project, sourceRange, donorRect, opaque, sheets, fragments;

    void prepare() {
        if (program != 0) return;
        program = ZoneOpaquePass.programWithVertex(VERTEX, "#version 150\nvoid main() {}");
        opaque = glGetUniformLocation(program,"peerDepth");
        sheets = glGetUniformLocation(program,"peerLayer");
        fragments = glGetUniformLocation(program,"peerFragments");
        project = glGetUniformLocation(program,"projectToView");
        sourceRange = glGetUniformLocation(program,"sourceRange");
        donorRect = glGetUniformLocation(program,"donorRect");
        String[] names = {"sourceEye","sourceRay","sourceU","sourceV"};
        for (int i=0;i<names.length;++i) rays[i] = glGetUniformLocation(program,names[i]);
    }

    static boolean sameView(CameraFramePacket a, CameraFramePacket b) {
        return a.position.x == b.position.x && a.position.y == b.position.y && a.position.z == b.position.z
            && a.fov == b.fov && a.nearPlane == b.nearPlane && a.farPlane == b.farPlane
            && (a.transform != null ? a.transform.sameProjection(b.transform)
                : b.transform == null && a.yaw == b.yaw && a.pitch == b.pitch && a.roll == b.roll);
    }

    // The compositor guards all other state and reserves the last active
    // texture unit for the guide. Keep positions camera-relative in double precision.
    void bind(Uniforms u, CameraFramePacket source, CameraFramePacket target, Area crop, boolean hasFragments,
              RenderScratch stack) {
        var eye = target.eye();
        Vec3 delta = eye.scaledAdd(source.eye(),-1);
        boolean translated = dot(delta,delta) > 0;
        if (translated) {
            prepare();
            int w = (target.width + 3)/4, h = (target.height + 3)/4;
            guide.bindDepth(2*w,2*h);
            glBindTexture(GL_TEXTURE_2D,0);
            glUseProgram(program);
            glUniform1i(opaque,5);
            glUniform1i(sheets,6);
            glUniform1i(fragments,11);
            glUniform4i(donorRect,crop.left(),source.height-crop.bottom(),crop.right(),source.height-crop.top());
            glUniform2f(sourceRange,source.nearPlane,source.farPlane);
            ZoneMainComposite.rays(rays,source,eye);
            RenderGl.api.matrix3(project,stack.mallocFloat(9).put(target.rayProjection()).flip());
            glViewport(0,0,2*w,2*h);
            glDisable(GL_SCISSOR_TEST);
            glDepthFunc(GL_LESS);
            RenderGl.api.clear(GL_DEPTH,stack.mallocFloat(4).put(1).put(1).put(1).put(1).flip());
            boolean points = glIsEnabled(GL_PROGRAM_POINT_SIZE);
            try {
                glEnable(GL_PROGRAM_POINT_SIZE);
                int columns = (crop.right()+3)/4 - crop.left()/4;
                int rows = (source.height-crop.top()+3)/4 - (source.height-crop.bottom())/4;
                glDrawArrays(GL_POINTS,0,(hasFragments ? 4 : 3)*columns*rows);
            } finally {
                if (!points) glDisable(GL_PROGRAM_POINT_SIZE);
            }
            glUseProgram(u.shader);
            glBindTexture(GL_TEXTURE_2D,guide.depth());
        }
        glUniform1i(u.translation,translated ? 1 : 0);
        glUniform2f(u.range,source.nearPlane,source.farPlane);
        glUniform3f(u.delta,(float)delta.x,(float)delta.y,(float)delta.z);
        RenderGl.api.matrix3(u.project,stack.mallocFloat(9).put(source.rayProjection()).flip());
    }

    static boolean withinMotion(CameraFramePacket a, CameraFramePacket b) {
        if (Math.abs(a.fov - b.fov) > 2 || far(a.position,b.position) || far(a.eye(),b.eye())) return false;
        // The trace of the relative camera rotation includes roll and native view effects.
        Vec3 x = right(a), y = up(a), u = right(b), v = up(b);
        return dot(x,u) + dot(y,v) + dot(cross(x,y),cross(u,v)) >= MIN_TRACE;
    }

    private static boolean far(Vec3 a, Vec3 b) {
        Vec3 delta = a.scaledAdd(b,-1);
        return dot(delta,delta) > 9;
    }

    private static Vec3 right(CameraFramePacket c) { return unit(c.ray(c.width,0).scaledAdd(c.ray(0,0),-1)); }
    private static Vec3 up(CameraFramePacket c) { return unit(c.ray(0,0).scaledAdd(c.ray(0,c.height),-1)); }
    private static Vec3 unit(Vec3 a) {
        double length = Math.sqrt(dot(a,a));
        return new Vec3(a.x/length,a.y/length,a.z/length);
    }
    private static double dot(Vec3 a, Vec3 b) { return a.x*b.x + a.y*b.y + a.z*b.z; }
    private static Vec3 cross(Vec3 a, Vec3 b) {
        return new Vec3(a.y*b.z-a.z*b.y, a.z*b.x-a.x*b.z, a.x*b.y-a.y*b.x);
    }

    void resetTargets() { guide.close(); }

    @Override public void close() {
        guide.close();
        if (program != 0) glDeleteProgram(program);
        program = 0;
    }
}
