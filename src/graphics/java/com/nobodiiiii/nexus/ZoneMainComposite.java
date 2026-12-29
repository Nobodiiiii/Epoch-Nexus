package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL11.glBindTexture;
import static org.lwjgl.opengl.GL11.glDepthFunc;
import static org.lwjgl.opengl.GL11.glDepthMask;
import static org.lwjgl.opengl.GL11.glDisable;
import static org.lwjgl.opengl.GL11.glDrawArrays;
import static org.lwjgl.opengl.GL11.glEnable;
import static org.lwjgl.opengl.GL11.glGetBoolean;
import static org.lwjgl.opengl.GL11.glGetInteger;
import static org.lwjgl.opengl.GL11.glIsEnabled;
import static org.lwjgl.opengl.GL11.glScissor;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL15.glBeginQuery;
import static org.lwjgl.opengl.GL15.glDeleteQueries;
import static org.lwjgl.opengl.GL15.glEndQuery;
import static org.lwjgl.opengl.GL15.glGenQueries;
import static org.lwjgl.opengl.GL15.glGetQueryi;
import static org.lwjgl.opengl.GL15.glGetQueryObjecti;
import static org.lwjgl.opengl.GL20.glDeleteProgram;
import static org.lwjgl.opengl.GL20.glGetUniformLocation;
import static org.lwjgl.opengl.GL20.glGetProgrami;
import static org.lwjgl.opengl.GL20.glUniform1i;
import static org.lwjgl.opengl.GL20.glUniform2f;
import static org.lwjgl.opengl.GL20.glUniform3f;
import static org.lwjgl.opengl.GL20.glUniform4f;
import static org.lwjgl.opengl.GL20.glUniform4i;
import static org.lwjgl.opengl.GL20.glUseProgram;
import static org.lwjgl.opengl.GL30.glBindFramebuffer;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL30.glColorMaski;
import static org.lwjgl.opengl.GL30.glDeleteVertexArrays;
import static org.lwjgl.opengl.GL30.glDisablei;
import static org.lwjgl.opengl.GL30.glEnablei;
import static org.lwjgl.opengl.GL30.glGenVertexArrays;
import static org.lwjgl.opengl.GL30.glIsEnabledi;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;

final class ZoneMainComposite implements AutoCloseable {
    static final String OWNERSHIP = """
        uniform vec2 vertical;
        uniform vec4 horizontal;
        uniform ivec4 donorRect;
        uniform vec2 columns[64];
        uniform int columnCount;
        uniform bool peerSpecial;

        bool inZone(vec3 point) {
            if (!(point.y >= vertical.x && point.y < vertical.y
                && all(greaterThanEqual(point.xz, horizontal.xy)) && all(lessThan(point.xz, horizontal.zw)))) return false;
            if (columnCount == 0) return true;
            for (int i = 0; i < columnCount; i++) {
                vec2 local = point.xz - columns[i];
                if (all(greaterThanEqual(local, vec2(0.0))) && all(lessThan(local, vec2(16.0)))) return true;
            }
            return false;
        }

        #ifdef NEXUS_BLOCK_BOX
        """ + ZonePartBuffer.GLSL + """
        float rasterMargin(float depth) { return clamp(depth * 0.000002, 0.00005, 0.002); }

        bool boxOwns(vec3 point, float depth, bool special) {
            float margin = rasterMargin(depth);
            ivec2 range = epochPointRange(point,vec3(margin),columnCount);
            for (int i = range.x; i < range.y; ++i) {
                vec3 low, high;
                int skip = epochReadPart(i, columnCount, low, high);
                if (skip > 0) {
                    if (any(lessThan(point, low - margin)) || any(greaterThan(point, high + margin))) i = skip - 1;
                    continue;
                }
                if (special) {
                    if (all(greaterThanEqual(point, low - margin)) && all(lessThanEqual(point, high + margin))
                        && (skip == 0 || epochMasked(skip,low,high,point,margin,true))) return true;
                } else if (all(greaterThan(point, low + margin)) && all(lessThan(point, high - margin))
                    && (skip == 0 || epochMasked(skip,low,high,point,margin,false))) return false;
            }
            return !special;
        }
        #endif
        """;

    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D localColor, localDepth, localFirst, localSecond;
        uniform sampler2D peerColor, peerDepth, peerLayer;
        uniform sampler2D savedColor, savedDepth;
        uniform bool restoreWorld;
        uniform vec3 currentEye, currentRay, currentU, currentV;
        uniform vec2 nearFar;
        uniform bool windowDepth;
        uniform int fragmentProbe, fragmentSources, localLayers;
        out vec4 color;

        // In-place draws leave the native pixel untouched. Delayed draws read
        // that exact pixel (including weather and window Z) from the paired A.
        bool preserved = false;
        vec4 nativePixel(ivec2 pixel) {
            if (!restoreWorld) discard;
            preserved = true;
            return texelFetch(savedColor, pixel, 0);
        }

        vec4 over(vec4 front, vec4 back) {
            return front + (1.0 - front.a) * back;
        }
        """ + OWNERSHIP + """
        #ifdef NEXUS_BLOCK_BOX

        // Window depth quantization and raster interpolation are amplified by z² / near
        // when converted back to eye Z. Apply this allowance only along the sampled ray,
        // never to the whole box or to unrelated foreground occluders.
        float depthError(float z, float nearPlane) {
            return min(0.0625, 4.0 / 16777216.0 * z * z / nearPlane);
        }

        vec3 faceError(vec3 ray, float b) {
            // At grazing incidence rasterizing a vertex to the subpixel grid can
            // dominate the depth error normal to the wall.
            vec2 size = vec2(textureSize(peerDepth, 0));
            vec3 pixel = abs(currentU) / size.x + abs(currentV) / size.y;
            return vec3(rasterMargin(b)) + abs(ray) * depthError(b, nearFar.x) + pixel * (b / 256.0);
        }

        bool behindLocal(float z, float localZ) {
            return z > localZ + depthError(z, nearFar.x) + rasterMargin(z);
        }

        float boxDepth(vec3 ray, float b, float localZ) {
            float estimate = b;
            vec3 point = currentEye + ray * b;
            float margin = rasterMargin(b);
            vec3 error = faceError(ray, b);
            float incidence = 0.000001;
            bool onFace = false, beyondEdge = false;
            ivec2 range = epochPointRange(point,error,columnCount);
            for (int i = range.x; i < range.y; ++i) {
                vec3 low, high;
                int skip = epochReadPart(i, columnCount, low, high);
                if (any(lessThan(point, low - error)) || any(greaterThan(point, high + error))) {
                    if (skip > 0) i = skip - 1;
                    continue;
                }
                if (skip > 0) continue;
                if (skip < 0 && !epochSurface(skip,point,peerSpecial ? ray : -ray,error,low,high)) continue;
                for (int axis = 0; axis < 3; axis++) {
                    if (abs(ray[axis]) <= incidence) continue;
                    // A visible peer face is an entry into its volume or an exit from ours.
                    float face = (ray[axis] > 0.0) == peerSpecial ? low[axis] : high[axis];
                    if (abs(point[axis] - face) > error[axis]) continue;
                    float z = (face - currentEye[axis]) / ray[axis];
                    vec3 hit = currentEye + ray * z;
                    if (any(lessThan(hit, low - margin)) || any(greaterThan(hit, high + margin))) {
                        beyondEdge = true;
                        continue;
                    }
                    estimate = z;
                    incidence = abs(ray[axis]);
                    onFace = true;
                }
            }
            if (!(estimate >= nearFar.x && estimate < nearFar.y)) return localZ;
            if (onFace) {
                // A coplanar duplicate always has the same winner, even if one depth was
                // rounded towards the camera and the other was rounded away.
                if (behindLocal(estimate, localZ)) return localZ;
                // The face loop already established membership in this leaf.
                // Only an exterior hit can be hidden by a different part.
                if (peerSpecial || (columnCount == 1 && !epochPaged)) return -estimate;
            } else if (beyondEdge || estimate >= localZ || !boxOwns(point, b, peerSpecial)) return localZ;
            return boxOwns(currentEye + ray * estimate, estimate, peerSpecial) ? -estimate : localZ;
        }
        #endif

        #ifndef NEXUS_BLOCK_BOX
        float nearestOpaque(float raw, vec3 ray, float localZ) {
            float z = abs(raw);
            if (!(z >= nearFar.x && z < nearFar.y)) return localZ;
            // Certified actor fragments compete on depth alone. Terrain can have
            // two nearly coplanar copies at a shared boundary.
            if (raw < 0.0) return z < localZ ? -z : localZ;
            if (z >= localZ && (z - localZ > min(0.04, max(0.001, z * 0.0005))
                || inZone(currentEye + ray * localZ) != peerSpecial)) return localZ;
            return inZone(currentEye + ray * z) == peerSpecial ? -z : localZ;
        }
        #endif

        """ + ZonePeerWarp.GLSL + ZoneTranslucentResolve.GLSL + """
        void main() {
            ivec2 pixel = ivec2(gl_FragCoord.xy);
            if (fragmentProbe > 0) {
                // One rotating pixel per 8x8 tile. A samples-passed query
                // counts capacity failures, with all framebuffer writes masked.
                int phase = fragmentProbe - 1;
                ivec2 p = min(donorRect.zw-1, donorRect.xy + pixel*8 + ivec2(phase & 7, phase >> 3));
                if (((fragmentSources & 1) == 0 || readFragments(localFragments,p,nearFar.y,0,!peerSpecial,0) >= 0)
                    && ((fragmentSources & 2) == 0 || readFragments(peerFragments,p,nearFar.y,8,peerSpecial,0) >= 0)) discard;
                color = vec4(1.0);
                gl_FragDepth = 1.0;
                return;
            }
            if (restoreWorld && (any(lessThan(pixel, localRect.xy)) || any(greaterThanEqual(pixel, localRect.zw)))) {
                color = texelFetch(savedColor, pixel, 0);
                gl_FragDepth = texelFetch(savedDepth, pixel, 0).r;
                return;
            }
            vec2 size = vec2(textureSize(localDepth, 0));
            vec2 uv = gl_FragCoord.xy / size;
            vec3 ray = currentRay + uv.x * currentU + uv.y * currentV;
            float a = texelFetch(localDepth, pixel, 0).r;
            // Exact views keep integer sampling. All paths resolve the same
            // ownership, common depth, transparent contributions and window Z.
            ivec2 source = pixel;
          #ifdef NEXUS_PROJECT
            beginProjection(ray);
            float raw = projectedOpaque(size, source);
          #else
            float raw = texelFetch(peerDepth,pixel,0).r;
          #endif
            float depth = a;
          #ifdef NEXUS_BLOCK_BOX
            float b = abs(raw);
            if (b >= nearFar.x && b < nearFar.y) {
                depth = raw < 0.0 ? (b < a ? -b : a) : boxDepth(ray, b, a);
            }
          #else
            depth = nearestOpaque(raw, ray, a);
        #endif
            bool foreground = depth < 0.0;
            vec4 base = foreground ? texelFetch(peerColor, source, 0) : texelFetch(localColor, pixel, 0);
            base.a = 1.0;
            color = composeLayers(base, uv, ray, pixel, abs(depth), foreground);
            if (preserved) {
                gl_FragDepth = texelFetch(savedDepth, pixel, 0).r;
                return;
            }
            depth = min(abs(depth), nearFar.y);
            gl_FragDepth = clamp(nearFar.y * (1.0 - nearFar.x / depth) / (nearFar.y - nearFar.x), 0.0, 1.0);
        }
        """;

    record Local(int color, int depth, int firstColor, int firstZ, int secondColor, int secondZ, boolean windowDepth,
                 boolean ownedLayers, int modelDepth, int fragments) {
        Local(int color, int depth, int firstColor, int firstZ, int secondColor, int secondZ, boolean windowDepth,
              boolean ownedLayers, int modelDepth) {
            this(color, depth, firstColor, firstZ, secondColor, secondZ, windowDepth, ownedLayers, modelDepth, 0);
        }
        Local(int color, int depth) { this(color, depth, 0, 0, 0, 0); }
        Local(int color, int depth, int firstColor, int firstZ, int secondColor, int secondZ) {
            this(color, depth, firstColor, firstZ, secondColor, secondZ, false);
        }
        Local(int color, int depth, int firstColor, int firstZ, int secondColor, int secondZ, boolean windowDepth) {
            this(color, depth, firstColor, firstZ, secondColor, secondZ, windowDepth, false, 0);
        }
    }

    record Peer(int color, int depth, int atlas, boolean ownedLayers, int fragments) {
        Peer(int color, int depth, int atlas) { this(color, depth, atlas, false, 0); }
        Peer(int color, int depth, int atlas, boolean ownedLayers) { this(color, depth, atlas, ownedLayers, 0); }
    }

    private final ZonePartBuffer parts = new ZonePartBuffer();
    private final ZonePeerWarp warp = new ZonePeerWarp();
    private int vao;

    private static final class Shader {
        final int program;
        final ZonePartBuffer.Uniforms mask;
        final int range, peerSide, crop, horizontal, vertical, columns, columnCount;
        final int localLayers, windowDepth, localRect, peerOwnedLayers, localOwnedLayers;
        final int fragmentSources, fragmentProbe, restoreWorld;
        final ZonePeerWarp.Uniforms projection;
        final int[] currentRays = new int[4];

        Shader(int program, boolean box, boolean projected) {
            this.program = program;
            ZoneOpaquePass.checkLink(program);
            projection = projected ? new ZonePeerWarp.Uniforms(program) : null;
            range = uniform("nearFar");
            peerSide = uniform("peerSpecial");
            crop = uniform("donorRect");
            mask = box ? new ZonePartBuffer.Uniforms(program) : null;
            horizontal = uniform("horizontal");
            vertical = uniform("vertical");
            columns = uniform("columns[0]");
            columnCount = uniform("columnCount");
            peerOwnedLayers = uniform("peerOwnedLayers");
            localOwnedLayers = uniform("localOwnedLayers");
            fragmentSources = uniform("fragmentSources");
            fragmentProbe = uniform("fragmentProbe");
            restoreWorld = uniform("restoreWorld");
            localLayers = uniform("localLayers");
            windowDepth = uniform("windowDepth");
            localRect = uniform("localRect");
            locateRays(currentRays, "current");
            int previous = glGetInteger(GL_CURRENT_PROGRAM);
            glUseProgram(program);
            try {
                String[] names = {"localColor", "localDepth", "localFirst", "localSecond", "peerColor", "peerDepth", "peerLayer",
                    "localFirstZ", "localSecondZ", "localModelDepth", "localFragments", "peerFragments", "depthGuide"};
                for (int i = 0; i < names.length; i++) glUniform1i(uniform(names[i]), i);
                glUniform1i(uniform("savedColor"), 12);
                glUniform1i(uniform("savedDepth"), 13);
            } finally { glUseProgram(previous); }
        }

        private int uniform(String name) { return glGetUniformLocation(program, name); }

        private void locateRays(int[] locations, String prefix) {
            locations[0] = uniform(prefix + "Eye");
            locations[1] = uniform(prefix + "Ray");
            locations[2] = uniform(prefix + "U");
            locations[3] = uniform(prefix + "V");
        }
    }

    // Reserve zero for the column compositor. Submit both layout paths up
    // front so that the first placement or last removal never creates a
    // program. A fixed mask mode lets the driver eliminate the unused path.
    private final int[] links = new int[3];
    private final int[] projectedLinks = new int[links.length];
    private final Shader[] shaders = new Shader[links.length], projections = new Shader[links.length];
    private boolean parallel;
    private int fragmentQuery, pendingSamples, phase, draws;
    private long sampled, fallback;
    long fragmentSamples() { return sampled; }
    long fallbackSamples() { return fallback; }

    // The scene already has its color and depth. Query a small read-only grid
    // occasionally, and poll the result on a later frame. Never read back images
    // or nest an occlusion query inside the game's own visibility queries.
    private void sampleFragments(Shader s, Area crop) {
        if ((draws++ & 31) != 0) return;
        if (pendingSamples > 0) {
            if (glGetQueryObjecti(fragmentQuery, GL_QUERY_RESULT_AVAILABLE) == 0) return;
            fallback += glGetQueryObjecti(fragmentQuery, GL_QUERY_RESULT);
            sampled += pendingSamples;
            pendingSamples = 0;
        }
        if (glGetQueryi(GL_SAMPLES_PASSED, GL_CURRENT_QUERY) != 0) return;
        if (fragmentQuery == 0) fragmentQuery = glGenQueries();
        int w = (crop.width()+7)/8, h = (crop.height()+7)/8;
        glViewport(0,0,w,h);
        glScissor(0,0,w,h);
        glColorMaski(0,false,false,false,false);
        glDepthMask(false);
        glDisable(GL_DEPTH_TEST);
        glUniform1i(s.fragmentProbe, 1 + ((phase++ * 23) & 63));
        glBeginQuery(GL_SAMPLES_PASSED, fragmentQuery);
        try {
            glDrawArrays(GL_TRIANGLES,0,3);
            pendingSamples = w*h;
        } finally {
            glEndQuery(GL_SAMPLES_PASSED);
            glUniform1i(s.fragmentProbe, 0);
        }
    }

    // Run before opening any shared lanes. Even after an asynchronous
    // link finishes, first use may stall every context in the share group.
    // Compile out all parallax lookups and candidate storage on exact views.
    boolean prepare(boolean box) {
        int first = box ? 1 : 0, last = box ? 2 : 0;
        if (shaders[first] != null && projections[first] != null
                && shaders[last] != null && projections[last] != null) return true;
        if (links[first] == 0 || projectedLinks[first] == 0) parallel = RenderGl.api.prepareLinks();
        for (int i = first; i <= last; ++i) {
            submit(i, false);
            submit(i, true);
        }
        warp.prepare();
        if (parallel) for (int i = first; i <= last; ++i) {
            if (linking(links[i]) || linking(projectedLinks[i])) return false;
        }
        for (int i = first; i <= last; ++i) {
            activate(i, false);
            activate(i, true);
        }
        return true;
    }

    boolean prepareBox() { return prepare(true); }

    private static boolean linking(int program) {
        return glGetProgrami(program, org.lwjgl.opengl.ARBParallelShaderCompile.GL_COMPLETION_STATUS_ARB) == GL_FALSE;
    }

    private void submit(int index, boolean projected) {
        int[] programs = projected ? projectedLinks : links;
        if (programs[index] != 0) return;
        String header = "#version 150";
        if (index != 0) header += "\n#define NEXUS_BLOCK_BOX\n#define NEXUS_PAGED " + (index == 1);
        if (projected) header += "\n#define NEXUS_PROJECT";
        programs[index] = ZoneOpaquePass.linkProgram(FRAGMENT.replace("#version 150", header), "color");
    }

    private Shader activate(int index, boolean projected) {
        Shader[] group = projected ? projections : shaders;
        if (group[index] != null) return group[index];
        if (vao == 0) vao = glGenVertexArrays();
        int[] programs = projected ? projectedLinks : links;
        submit(index, projected);
        try {
            return group[index] = new Shader(programs[index], index != 0, projected);
        } catch (RuntimeException | Error failure) {
            glDeleteProgram(programs[index]);
            programs[index] = 0;
            throw failure;
        }
    }

    static void rays(int[] locations, CameraFramePacket camera, ZoneCameraMath.Vec3 origin) {
        var eye = camera.eye();
        var bottom = camera.ray(0, camera.height);
        var right = camera.ray(camera.width, camera.height);
        var top = camera.ray(0, 0);
        vector(locations[0], eye.x - origin.x, eye.y - origin.y, eye.z - origin.z);
        vector(locations[1], bottom.x, bottom.y, bottom.z);
        vector(locations[2], right.x - bottom.x, right.y - bottom.y, right.z - bottom.z);
        vector(locations[3], top.x - bottom.x, top.y - bottom.y, top.z - bottom.z);
    }

    private static void vector(int location, double x, double y, double z) {
        glUniform3f(location, (float) x, (float) y, (float) z);
    }

    private void bounds(Shader s, CameraFramePacket camera, ZoneBounds zone, RenderScratch stack) {
        var origin = camera.position;
        if (s.mask != null) {
            parts.upload(s.mask, zone, origin, s.columnCount, stack);
            return;
        }
        glUniform4f(s.horizontal, (float) (zone.minChunkX * 16.0 - origin.x), (float) (zone.minChunkZ * 16.0 - origin.z),
            (float) (zone.maxChunkX * 16.0 - origin.x), (float) (zone.maxChunkZ * 16.0 - origin.z));
        glUniform2f(s.vertical, (float) (zone.minY - origin.y), (float) (zone.maxY - origin.y));
        int count = zone.columns().size();
        if ((long) (zone.maxChunkX - zone.minChunkX) * (zone.maxChunkZ - zone.minChunkZ) == count) glUniform1i(s.columnCount, 0);
        else {
            glUniform1i(s.columnCount, count);
            var offsets = stack.mallocFloat(count * 2);
            for (var column : zone.columns())
                offsets.put((float) (column.x * 16.0 - origin.x)).put((float) (column.z * 16.0 - origin.z));
            RenderGl.api.vec2(s.columns, offsets.flip());
        }
    }

    /** Both images must be rasterized on this exact camera grid. Matching is owned by ZoneFramePairs. */
    void compose(CameraFramePacket camera, Area area, Local local, Peer peer, int target, Area donorArea, boolean peerSpecial) {
        project(camera, area, local, peer, target, donorArea, peerSpecial, null);
    }

    void project(CameraFramePacket camera, Area area, Local local, Peer peer, int target, Area donorArea,
                 boolean peerSpecial, CameraFramePacket source) {
        draw(camera, area, local, peer, target, donorArea, peerSpecial, source, null);
    }

    void presentPair(CameraFramePacket camera, Area area, Local local, Peer peer, int target, Area donorArea,
                     boolean peerSpecial, ZoneNativeTarget saved) {
        draw(camera, area, local, peer, target, donorArea, peerSpecial, null, saved);
    }

    private void draw(CameraFramePacket camera, Area area, Local local, Peer peer, int target, Area donorArea,
                      boolean peerSpecial, CameraFramePacket source, ZoneNativeTarget saved) {
        if (!donorArea.covers(area)) throw new IllegalArgumentException("Incomplete paired view");
        var zone = camera.zoneBounds;
        int index = !zone.isBlockBox() ? 0 : ZonePartBuffer.buffered(zone) ? 1 : 2;
        Shader s = activate(index, source != null);
        int units = saved != null ? 14 : source != null ? 13
            : local.fragments != 0 || peer.fragments != 0 ? 12 : local.modelDepth == 0 ? 9 : 10;
        try (RenderScratch stack = RenderScratch.open()) {
            var viewport = stack.mallocInt(4);
            var scissor = stack.mallocInt(4);
            var mask = stack.malloc(4);
            var mask1 = stack.malloc(4);
            RenderGl.api.integers(GL_VIEWPORT, viewport);
            RenderGl.api.integers(GL_SCISSOR_BOX, scissor);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 0, mask);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 1, mask1);
            int active = glGetInteger(GL_ACTIVE_TEXTURE), vaoBefore = RenderGl.api.vertexArray();
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), shader = glGetInteger(GL_CURRENT_PROGRAM);
            int function = glGetInteger(GL_DEPTH_FUNC);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), depth = glIsEnabled(GL_DEPTH_TEST), depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            boolean culling = glIsEnabled(GL_CULL_FACE), stencil = glIsEnabled(GL_STENCIL_TEST), blend = glIsEnabledi(GL_BLEND, 0);
            boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
            boolean offset = source != null && glIsEnabled(GL_POLYGON_OFFSET_POINT);
            var previousTextures = stack.mallocInt(units);
            boolean samplerObjects = RenderGl.api.samplers();
            var samplers = stack.mallocInt(previousTextures.capacity());
            int previousParts = parts.bind(camera, active);
            int bound = 0;
            try {
                glUseProgram(s.program);
                for (int i = 0; i < units; i++) {
                    int texture = switch (i) {
                        case 0 -> local.color;
                        case 1 -> local.depth;
                        case 2 -> local.firstColor;
                        case 3 -> local.secondColor;
                        case 4 -> peer.color;
                        case 5 -> peer.depth;
                        case 6 -> peer.atlas;
                        case 7 -> local.firstZ;
                        case 8 -> local.secondZ;
                        case 9 -> local.modelDepth;
                        case 10 -> local.fragments;
                        case 11 -> peer.fragments;
                        case 12 -> saved == null ? 0 : saved.color();
                        case 13 -> saved.depth();
                        default -> throw new IllegalStateException("Unknown compositor texture unit " + i);
                    };
                    // Only the projection guide needs a temporary empty binding.
                    // Absent sheets and fragment lists are disabled by uniforms.
                    if (texture == 0 && (i == 2 || i == 3 || i == 7 || i == 8 || i == 10 || i == 11
                            || i == 9 && !(local.windowDepth && local.ownedLayers))) continue;
                    glActiveTexture(GL_TEXTURE0 + i);
                    previousTextures.put(i, glGetInteger(GL_TEXTURE_BINDING_2D));
                    if (samplerObjects) {
                        int sampler = glGetInteger(GL_SAMPLER_BINDING);
                        samplers.put(i, sampler);
                        if (sampler != 0) glBindSampler(i, 0);
                    }
                    bound |= 1 << i;
                    glBindTexture(GL_TEXTURE_2D, texture);
                }
                glUniform2f(s.range, camera.nearPlane, camera.farPlane);
                glUniform1i(s.peerSide, peerSpecial ? 1 : 0);
                glUniform1i(s.peerOwnedLayers, peer.ownedLayers ? 1 : 0);
                glUniform1i(s.localOwnedLayers, local.ownedLayers ? 1 : 0);
                glUniform1i(s.fragmentSources, (local.fragments == 0 ? 0 : 1) | (peer.fragments == 0 ? 0 : 2));
                glUniform1i(s.localLayers, local.firstColor == 0 ? 0 : local.secondColor == 0 ? 1 : 2);
                glUniform1i(s.windowDepth, local.windowDepth ? 1 : 0);
                glUniform1i(s.restoreWorld, saved == null ? 0 : 1);
                glUniform4i(s.localRect, area.left(), camera.height - area.bottom(), area.right(), camera.height - area.top());
                glUniform4i(s.crop, donorArea.left(), camera.height - donorArea.bottom(), donorArea.right(), camera.height - donorArea.top());
                rays(s.currentRays, camera, camera.position);
                bounds(s, camera, zone, stack);
                glDisable(GL_CULL_FACE);
                if (offset) glDisable(GL_POLYGON_OFFSET_POINT);
                glDisable(GL_STENCIL_TEST);
                glDisable(GL_FRAMEBUFFER_SRGB);
                glDisablei(GL_BLEND, 0);
                glColorMaski(1, false, false, false, false);
                glEnable(GL_DEPTH_TEST);
                glDepthMask(true);
                glColorMaski(0, true, true, true, true);
                glBindVertexArray(vao);
                if (source != null) warp.bind(s.projection, source, camera, donorArea, peer.fragments != 0, stack);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                glViewport(0, 0, camera.width, camera.height);
                glEnable(GL_SCISSOR_TEST);
                if (saved == null) glScissor(area.left(), camera.height - area.bottom(), area.width(), area.height());
                else glScissor(0, 0, camera.width, camera.height);
                glDepthFunc(GL_ALWAYS);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                if (peer.fragments != 0 || local.fragments != 0) sampleFragments(s, donorArea);
            } finally {
                glBindVertexArray(vaoBefore);
                glUseProgram(shader);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(scissor.get(0), scissor.get(1), scissor.get(2), scissor.get(3));
                glDepthFunc(function);
                glDepthMask(depthMask);
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                glColorMaski(1, mask1.get(0) != 0, mask1.get(1) != 0, mask1.get(2) != 0, mask1.get(3) != 0);
                ZoneNativeTarget.restore(GL_SCISSOR_TEST, scissoring);
                if (depth) glEnable(GL_DEPTH_TEST);
                else glDisable(GL_DEPTH_TEST);
                if (culling) glEnable(GL_CULL_FACE);
                if (offset) glEnable(GL_POLYGON_OFFSET_POINT);
                if (stencil) glEnable(GL_STENCIL_TEST);
                if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                if (blend) glEnablei(GL_BLEND, 0);
                for (int i = 0; i < units; i++) {
                    if ((bound & (1 << i)) == 0) continue;
                    glActiveTexture(GL_TEXTURE0 + i);
                    glBindTexture(GL_TEXTURE_2D, previousTextures.get(i));
                    if (samplerObjects && samplers.get(i) != 0) glBindSampler(i, samplers.get(i));
                }
                ZonePartBuffer.restore(previousParts);
                glActiveTexture(active);
            }
        }
    }

    // The part mask is tied to the negotiated scene. Programs live for the GL context.
    void resetTargets() { parts.close(); warp.resetTargets(); }

    @Override public void close() {
        parts.close();
        warp.close();
        if (fragmentQuery != 0) glDeleteQueries(fragmentQuery);
        fragmentQuery = pendingSamples = phase = draws = 0;
        sampled = fallback = 0;
        glDeleteVertexArrays(vao);
        for (int program : links) if (program != 0) glDeleteProgram(program);
        for (int program : projectedLinks) if (program != 0) glDeleteProgram(program);
        java.util.Arrays.fill(links, 0);
        java.util.Arrays.fill(projectedLinks, 0);
        java.util.Arrays.fill(shaders, null);
        java.util.Arrays.fill(projections, null);
        parallel = false;
        vao = 0;
    }
}
