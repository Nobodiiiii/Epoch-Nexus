package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Image;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;
import static org.lwjgl.opengl.GL33C.glBindSampler;

final class ZoneMainComposite implements AutoCloseable {
    private static final int[] DEPTH_UNITS = {1, 5, 7}, PAIRED_DEPTH_UNITS = {1, 5, 7, 8};
    private static final int[] DRAW_UNITS = {0, 1, 2, 3, 4, 5, 6, 7}, PAIRED_DRAW_UNITS = {0, 1, 2, 3, 4, 5, 6, 7, 9};
    private static final int[] MERGE_UNITS = {0, 1, 4, 5};
    private enum Pass { DEPTH, DRAW, PAIR }
    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D localColor, localDepth, localFar, localNear;
        uniform sampler2D peerColor, peerDepth, peerLayer, resolvedDepth;
        uniform vec3 donorEye, donorRay, donorU, donorV;
        uniform vec3 currentEye, currentRay, currentU, currentV;
        uniform mat3 donorProjection;
        uniform vec3 currentForward;
        uniform vec2 nearFar, donorRange, vertical;
        uniform vec4 horizontal;
        uniform ivec4 donorRect;
        uniform vec2 columns[64];
        uniform int columnCount;
        uniform bool peerSpecial, depthOnly, localTransparency, sameView;
        uniform bool buildingPair, havePair;
        uniform sampler2D pairDepth, pairColor;
        uniform mat3 nativeProjection;
        uniform ivec4 nativeRect;
        out vec4 color;
        out vec4 pairedColor;

        vec4 over(vec4 front, vec4 back) {
            return front + (1.0 - front.a) * back;
        }

        bool inside(ivec2 p) {
            return all(greaterThanEqual(p, donorRect.xy)) && all(lessThan(p, donorRect.zw));
        }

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
        uniform vec3 partLow[64], partHigh[64];
        float rasterMargin(float depth) { return clamp(depth * 0.000002, 0.00005, 0.002); }

        bool boxDonor(vec3 point, float depth) {
            float margin = rasterMargin(depth);
            for (int i = 0; i < columnCount; ++i) {
                vec3 low = partLow[i], high = partHigh[i];
                if (peerSpecial) {
                    if (all(greaterThanEqual(point, low - margin)) && all(lessThanEqual(point, high + margin))) return true;
                } else if (all(greaterThan(point, low + margin)) && all(lessThan(point, high - margin))) return false;
            }
            return !peerSpecial;
        }

        // Window depth quantization and raster interpolation are amplified by z² / near
        // when converted back to eye Z. Apply this allowance only along the sampled ray,
        // never to the whole box or to unrelated foreground occluders.
        float depthError(float z, float nearPlane) {
            return min(0.0625, 4.0 / 16777216.0 * z * z / nearPlane);
        }

        vec3 faceError(vec3 sourceRay, float b) {
            // At grazing incidence rasterizing a vertex to the subpixel grid can
            // dominate the depth error normal to the wall.
            vec2 size = vec2(textureSize(peerDepth, 0));
            vec3 pixel = abs(donorU) / size.x + abs(donorV) / size.y;
            return vec3(rasterMargin(b)) + abs(sourceRay) * depthError(b, donorRange.x) + pixel * (b / 256.0);
        }

        bool behindLocal(float z, float localZ) {
            return z > localZ + depthError(z, nearFar.x) + rasterMargin(z);
        }

        float boxDepth(vec3 sourceRay, float b, vec3 ray, float estimate, float localZ) {
            vec3 point = donorEye + sourceRay * b;
            float margin = rasterMargin(b);
            vec3 error = faceError(sourceRay, b);
            float incidence = 0.000001;
            bool onFace = false, beyondEdge = false;
            for (int i = 0; i < columnCount; ++i) {
                vec3 low = partLow[i], high = partHigh[i];
                if (any(lessThan(point, low - error)) || any(greaterThan(point, high + error))) continue;
                for (int axis = 0; axis < 3; axis++) {
                    if (abs(ray[axis]) <= incidence || ray[axis] * sourceRay[axis] <= 0.0) continue;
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
            } else if (beyondEdge || estimate >= localZ || !boxDonor(point, b)) return localZ;
            return boxDonor(currentEye + ray * estimate, estimate) ? -estimate : localZ;
        }
        #endif

        bool slab(float ray, float low, float high, inout float first, inout float last) {
            if (abs(ray) < 1.0e-8) return low <= 0.0 && high > 0.0;
            vec2 edges = vec2(low, high) / ray;
            first = max(first, min(edges.x, edges.y));
            last = min(last, max(edges.x, edges.y));
            return last > first;
        }

        bool beforeGround(vec3 ray, vec2 low, vec2 high, vec2 height, float ground, inout bool intersects) {
            float first = nearFar.x, last = nearFar.y;
            if (!slab(ray.y, height.x - currentEye.y, height.y - currentEye.y, first, last)
                || !slab(ray.x, low.x - currentEye.x, high.x - currentEye.x, first, last)
                || !slab(ray.z, low.y - currentEye.z, high.y - currentEye.z, first, last)) return true;
            intersects = true;
            return last <= ground;
        }

        // The transparent plane has no private depth. Its native pass clips it to the zone;
        // without a verified foreground opaque sample, every possible layer must precede the main surface.
        bool layerVisible(vec3 ray, float ground) {
            if (!peerSpecial) return isinf(ground) || ground >= nearFar.y;
            bool intersects = false;
        #ifdef NEXUS_BLOCK_BOX
            for (int i = 0; i < columnCount; ++i)
                if (!beforeGround(ray, partLow[i].xz, partHigh[i].xz, vec2(partLow[i].y, partHigh[i].y), ground, intersects)) return false;
        #else
            if (columnCount == 0)
                return beforeGround(ray, horizontal.xy, horizontal.zw, vertical, ground, intersects) && intersects;
            for (int i = 0; i < columnCount; i++)
                if (!beforeGround(ray, columns[i], columns[i] + vec2(16.0), vertical, ground, intersects)) return false;
        #endif
            return intersects;
        }

        ivec2 sourcePixel(vec3 projected, vec2 size) {
            vec2 uv = projected.xy / projected.z;
            if (projected.z <= 0.0 || any(lessThan(uv, vec2(0.0))) || any(greaterThanEqual(uv, vec2(1.0))))
                return ivec2(-1);
            return ivec2(size * uv);
        }

        vec3 donorScreen(vec2 uv, vec3 ray, float anchor) {
            if (sameView) return vec3(uv, 1.0);
            return donorProjection * (ray + (currentEye - donorEye) / anchor);
        }

        float nearestOpaque(ivec2 source, vec3 projected, vec3 ray, vec2 size, float localZ, float anchor) {
            float b = texelFetch(peerDepth, source, 0).r;
            if (!(b >= donorRange.x && b < donorRange.y)) return localZ;
            float alongRay = b / projected.z;
            vec3 offset = (donorEye - currentEye) * (1.0 - alongRay / anchor);
            float z = alongRay + dot(currentForward, offset);
            if (!(z >= nearFar.x && z < nearFar.y) || dot(offset, offset) > 0.0625) return localZ;

        #ifndef NEXUS_BLOCK_BOX
            // Coplanar mirror terrain may differ by a depth quantization step or a subpixel sample on a slope.
            if (z >= localZ && (z - localZ > min(0.04, max(0.001, z * 0.0005))
                || inZone(currentEye + ray * localZ) != peerSpecial)) return localZ;
        #endif
            vec2 sourceUv = (vec2(source) + 0.5) / size;
            vec3 sourceRay = donorRay + sourceUv.x * donorU + sourceUv.y * donorV;
        #ifdef NEXUS_BLOCK_BOX
            return boxDepth(sourceRay, b, ray, z, localZ);
        #else
            if (inZone(donorEye + sourceRay * b) != peerSpecial || inZone(currentEye + ray * z) != peerSpecial) return localZ;
            return -z;
        #endif
        }

        #ifdef NEXUS_BLOCK_BOX
        // Merge the two opaque captures at their shared camera time, before any translation.
        // The sign of the linear depth identifies the winner. Keep the original peer surface
        // available as a second layer behind a foreground block that may be uncovered later.
        void mergePair(ivec2 pixel, vec3 ray, vec2 size) {
            ivec2 nativePixel = sourcePixel(nativeProjection * ray, size);
            bool valid = all(greaterThanEqual(nativePixel, nativeRect.xy)) && all(lessThan(nativePixel, nativeRect.zw));
            float a = valid ? texelFetch(localDepth, nativePixel, 0).r : nearFar.y;
            float z = nearestOpaque(pixel, vec3(0.0, 0.0, 1.0), ray, size, a, nearFar.y);
            color = vec4(z, 0.0, 0.0, 0.0);
            pairedColor = z < 0.0 ? texelFetch(peerColor, pixel, 0)
                : valid ? texelFetch(localColor, nativePixel, 0) : vec4(0.0);
        }

        ivec2 atPixel(vec2 p) { return ivec2(floor(p)); }
        float surface(ivec2 p) {
            if (!inside(p)) return donorRange.y;
            return havePair ? texelFetch(pairDepth, p, 0).r : -texelFetch(peerDepth, p, 0).r;
        }

        // For a current ray, the old screen coordinate is origin + slide / oldEyeZ.
        // Test a nearer depth only if it projects back onto the same surface. A single
        // fixed-point lookup otherwise misses the leading edge against a distant backdrop.
        ivec2 warpSource(vec2 origin, vec2 slide, out float signedZ) {
            ivec2 p = atPixel(origin);
            signedZ = surface(p);
            float motion = max(abs(slide.x), abs(slide.y));
            if (motion < 0.0001) return p;
            float nearest = abs(signedZ);
            // Reciprocal distances in blocks. Reject probes beyond the current front
            // surface or below one pixel of parallax before sampling a texture.
            const float distances[4] = float[4](0.0833333, 0.3333333, 1.0, 2.0);
            for (int i = 0; i < 4; ++i) {
                float offset = distances[i];
                if (offset * motion < 1.0 || offset * nearest <= 1.0) continue;
                float testZ = abs(surface(atPixel(origin + slide * offset)));
                if (testZ < nearest * 0.94) {
                    ivec2 candidate = atPixel(origin + slide / testZ);
                    float hit = abs(surface(candidate));
                    if (hit < nearest && abs(1.0 / testZ - 1.0 / hit) * motion <= 1.0) nearest = hit;
                }
            }
            ivec2 q = atPixel(origin + slide / nearest);
            if (!inside(q) && inside(p) && signedZ > 0.0 && signedZ < donorRange.y) return p;
            float z = surface(q);
            if (abs(z) > nearest * 1.10) {
                // Newly exposed background. Never stretch the near silhouette into the gap.
                signedZ = z;
                return q;
            }
            if (abs(z) != nearest) {
                ivec2 refined = atPixel(origin + slide / abs(z));
                float next = surface(refined);
                if (abs(next) <= abs(z) * 1.10) { q = refined; z = next; }
            }
            signedZ = z;
            return q;
        }

        // A three-plane scene is bounded to fewer than 2^24 pixels by FrameLayout.
        // Store the selected texel once so transparency, color and depth cannot drift apart.
        float address(ivec2 p, vec2 size) { return float(p.y * int(size.x) + p.x + 1); }

        // Translation along a grazing wall makes inverse depth iteration unstable. For
        // a flush face the plane is known: project the actual hit, then require evidence
        // of that same plane in the donor. An empty box face must stay transparent.
        vec2 projectFace(vec3 ray, vec3 direction, vec3 delta, vec2 size, float localZ) {
            float nearest = nearFar.y, id = 0.0;
            for (int i = 0; i < columnCount; ++i) {
                vec3 low = partLow[i], high = partHigh[i];
                float first = 0.0, last = nearFar.y;
                if (!slab(ray.x, low.x - currentEye.x, high.x - currentEye.x, first, last)
                    || !slab(ray.y, low.y - currentEye.y, high.y - currentEye.y, first, last)
                    || !slab(ray.z, low.z - currentEye.z, high.z - currentEye.z, first, last)) continue;
                float z = peerSpecial ? first : last;
                if (z < nearFar.x || z >= nearest || behindLocal(z, localZ)) continue;
                vec3 projected = direction * z + delta;
                if (projected.z < donorRange.x || projected.z >= donorRange.y) continue;
                ivec2 p = sourcePixel(projected, size);
                if (!inside(p)) continue;
                vec2 st = (vec2(p) + 0.5) / size;
                vec3 sourceRay = donorRay + st.x * donorU + st.y * donorV;
                vec3 hit = currentEye + ray * z;
                for (int axis = 0; axis < 3; ++axis) {
                    if (ray[axis] * sourceRay[axis] <= 0.0) continue;
                    float face = (ray[axis] > 0.0) == peerSpecial ? low[axis] : high[axis];
                    if (abs(hit[axis] - face) > rasterMargin(z)) continue;
                    // The hit may be inside while its texel centre falls just beyond
                    // the end of this face. Step inward only for that geometric edge,
                    // never across an opening in the middle of the wall.
                    vec3 centre = donorEye + sourceRay * ((face - donorEye[axis]) / sourceRay[axis]);
                    vec3 inward = clamp(centre, low, high) - centre;
                    if (any(greaterThan(abs(inward), vec3(rasterMargin(projected.z))))) {
                        vec3 shift = donorProjection * inward;
                        vec2 offset = (shift.xy - st * shift.z) * size;
                        p += ivec2(round(offset / max(0.000001, max(abs(offset.x), abs(offset.y)))));
                        if (!inside(p)) break;
                        st = (vec2(p) + 0.5) / size;
                        sourceRay = donorRay + st.x * donorU + st.y * donorV;
                    }
                    float b = texelFetch(peerDepth, p, 0).r;
                    if (!(b >= donorRange.x && b < donorRange.y)) break;
                    vec3 point = donorEye + sourceRay * b;
                    vec3 error = faceError(sourceRay, b);
                    if (abs(point[axis] - face) > error[axis] || any(lessThan(point, low - error))
                        || any(greaterThan(point, high + error))) break;
                    nearest = z;
                    id = address(p, size);
                    if (!havePair || surface(p) >= 0.0) id = -id;
                    break;
                }
            }
            return vec2(-nearest, id);
        }

        vec2 warpDepth(vec2 uv, vec3 ray, vec2 size, float a) {
            vec3 direction = sameView ? vec3(uv, 1.0) : donorProjection * ray;
            if (direction.z <= 0.00001) return vec2(a, 0.0);
            vec3 delta = donorProjection * (currentEye - donorEye);
            if (any(notEqual(currentEye, donorEye))) {
                vec2 face = projectFace(ray, direction, delta, size, a);
                if (face.y != 0.0) return face;
            }
            vec2 origin = (direction.xy / direction.z) * size;
            vec2 slide = delta.xy * size - origin * delta.z;
            float signedZ;
            ivec2 p = warpSource(origin, slide, signedZ);
            if (!inside(p)) return vec2(a, 0.0);
            float b = abs(signedZ);
            float z = (b - delta.z) / direction.z;
            float id = havePair ? address(p, size) : -address(p, size);
            if (signedZ >= 0.0) {
                // The live native depth also protects recently changed blocks and actors.
                // Use the paired surface where both agree, and reveal the second layer
                // only where the old local occluder has moved away.
                if (a < nearFar.y && abs(z - a) <= max(0.001, a * 0.0001))
                    return vec2(a, id);
                if (a <= z || b >= donorRange.y) return vec2(a, -id);
                b = texelFetch(peerDepth, p, 0).r;
                if (!(b >= donorRange.x && b < donorRange.y)) return vec2(a, -id);
                p = atPixel(origin + slide / b);
                if (!inside(p)) return vec2(a, 0.0);
                b = texelFetch(peerDepth, p, 0).r;
                z = (b - delta.z) / direction.z;
                id = -address(p, size);
            }
            if (!(b >= donorRange.x && b < donorRange.y)) return vec2(a, -abs(id));
            vec2 st = (vec2(p) + 0.5) / size;
            float depth = boxDepth(donorRay + st.x * donorU + st.y * donorV, b, ray, z, a);
            return vec2(depth, depth < 0.0 ? id : -abs(id));
        }
        #endif

        void main() {
            ivec2 pixel = ivec2(gl_FragCoord.xy);
            vec2 size = vec2(textureSize(localDepth, 0));
            vec2 uv = gl_FragCoord.xy / size;
            vec3 ray = currentRay + uv.x * currentU + uv.y * currentV;
        #ifdef NEXUS_BLOCK_BOX
            if (buildingPair) {
                mergePair(pixel, ray, size);
                return;
            }
        #endif
            float a = texelFetch(localDepth, pixel, 0).r;
            ivec2 source;
            bool fromPair = false;
        #ifdef NEXUS_BLOCK_BOX
            if (depthOnly) {
                color = vec4(warpDepth(uv, ray, size, a), 0.0, 0.0);
                return;
            }
            float id = texelFetch(resolvedDepth, pixel, 0).g;
            if (id == 0.0) discard;
            int index = int(abs(id)) - 1;
            source = ivec2(index % int(size.x), index / int(size.x));
            fromPair = id > 0.0;
        #else
            float anchor = all(equal(currentEye, donorEye)) ? nearFar.y : a;
            vec3 projected = donorScreen(uv, ray, anchor);
            source = sourcePixel(projected, size);
            bool covered = inside(source);
            if (depthOnly) {
                color = vec4(covered ? nearestOpaque(source, projected, ray, size, a, anchor) : a, 0.0, 0.0, 0.0);
                return;
            }
            if (!covered) discard;
        #endif
            float depth = texelFetch(resolvedDepth, pixel, 0).r;
            bool foreground = depth < 0.0;
            vec4 layer = texelFetch(peerLayer, source, 0);
            if (!foreground && any(notEqual(layer, vec4(0.0))) && !layerVisible(ray, a)) layer = vec4(0.0);
            if (!fromPair && !foreground && all(equal(layer, vec4(0.0)))) discard;
            vec4 base = fromPair ? texelFetch(pairColor, source, 0)
                : foreground ? texelFetch(peerColor, source, 0) : texelFetch(localColor, pixel, 0);
            base.a = 1.0;
            if (localTransparency) base = over(texelFetch(localFar, pixel, 0), base);
            color = over(layer, base);
            if (localTransparency) color = over(texelFetch(localNear, pixel, 0), color);
            depth = min(abs(depth), nearFar.y);
            gl_FragDepth = clamp(nearFar.y * (1.0 - nearFar.x / depth) / (nearFar.y - nearFar.x), 0.0, 1.0);
        }
        """;

    record Scene(ZoneFrameSync.Sample sample, Image image, ZoneOpaqueHistory.Entry local) {
        CameraFramePacket camera() { return sample.frame(); }
        Stamp stamp() { return image.stamp(); }
        Area area() { return image.area(); }
    }

    private Scene retained;
    private int program, vao, range, donorRange, peerSide, crop, horizontal, vertical, columns, columnCount;
    private int donorProjection, currentForward, depthOnly, localTransparency, sameView;
    private int buildingPair, havePair, nativeProjection, nativeRect;
    private int pairDepth, pairColor, pairFbo;
    private Stamp paired;
    private boolean hasAddress;
    private int resolved, resolvedFbo, width, height;
    private boolean blockBoxProgram;
    private final int[] currentRays = new int[4], donorRays = new int[4];

    Scene select(CameraFramePacket camera, ZoneFrameSync.Config config, ZoneFrameSync sync, ZoneGpuFrames bridge,
                 ZoneOpaqueHistory history) {
        if (bridge == null || sync == null || !config.matches(camera) || !config.sameTransport(sync.config())) {
            releaseScene();
            return null;
        }
        var current = new Stamp(camera);
        if (retained != null && (!current.sameGeneration(retained.stamp()) || retained.sample.age() > ZoneCameraMath.HYBRID_PAIR_AGE))
            releaseScene();
        long floor = retained == null ? 0 : retained.stamp().cameraSampleId();
        // Always advance to the latest ready scene. If its local capture already rotated
        // out, warp the peer depth alone until a new exact pair arrives.
        var image = bridge.acquireLatest(Lane.SCENE, current, id -> {
            if (id <= floor || id > camera.cameraSampleId) return false;
            var candidate = sync.sample(id);
            return candidate != null && candidate.age() <= ZoneCameraMath.HYBRID_PAIR_AGE;
        });
        if (image != null) {
            var sample = sync.sample(image.stamp().cameraSampleId());
            if (sample == null) image.close();
            else {
                releaseScene();
                retained = new Scene(sample, image, history == null ? null : history.find(image.stamp().cameraSampleId()));
            }
        }
        return retained;
    }

    void releaseScene() {
        if (retained != null) { retained.image.close(); retained = null; }
        paired = null;
    }

    long pairedSample() { return paired == null ? -1 : paired.cameraSampleId(); }

    private void setup(boolean blockBox) {
        if (program != 0 && blockBoxProgram == blockBox) return;
        int previousProgram = program;
        program = ZoneOpaquePass.program(blockBox ? FRAGMENT.replace("#version 150", "#version 150\n#define NEXUS_BLOCK_BOX") : FRAGMENT,
            "color", "pairedColor");
        glDeleteProgram(previousProgram);
        blockBoxProgram = blockBox;
        if (vao == 0) vao = glGenVertexArrays();
        range = uniform("nearFar");
        donorRange = uniform("donorRange");
        peerSide = uniform("peerSpecial");
        crop = uniform("donorRect");
        horizontal = uniform(blockBox ? "partLow[0]" : "horizontal");
        vertical = uniform(blockBox ? "partHigh[0]" : "vertical");
        columns = uniform("columns[0]");
        columnCount = uniform("columnCount");
        donorProjection = uniform("donorProjection");
        currentForward = uniform("currentForward");
        depthOnly = uniform("depthOnly");
        localTransparency = uniform("localTransparency");
        sameView = uniform("sameView");
        buildingPair = uniform("buildingPair");
        havePair = uniform("havePair");
        nativeProjection = uniform("nativeProjection");
        nativeRect = uniform("nativeRect");
        locateRays(currentRays, "current");
        locateRays(donorRays, "donor");
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        glUseProgram(program);
        try {
            String[] names = {"localColor", "localDepth", "localFar", "localNear", "peerColor", "peerDepth", "peerLayer", "resolvedDepth",
                "pairDepth", "pairColor"};
            for (int i = 0; i < names.length; i++) glUniform1i(uniform(names[i]), i);
        } finally { glUseProgram(previous); }
    }

    private int uniform(String name) { return glGetUniformLocation(program, name); }

    private void locateRays(int[] locations, String prefix) {
        locations[0] = uniform(prefix + "Eye");
        locations[1] = uniform(prefix + "Ray");
        locations[2] = uniform(prefix + "U");
        locations[3] = uniform(prefix + "V");
    }

    private static void rays(int[] locations, CameraFramePacket camera, ZoneCameraMath.Vec3 origin) {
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

    static void uploadParts(com.nobodiiiii.nexus.zone.ZoneBounds zone, ZoneCameraMath.Vec3 origin, int low, int high, int count, MemoryStack stack) {
        var starts = stack.mallocFloat(zone.parts().size() * 3);
        var ends = stack.mallocFloat(zone.parts().size() * 3);
        for (var part : zone.parts()) {
            starts.put((float) (part.minX - origin.x)).put((float) (part.minY - origin.y)).put((float) (part.minZ - origin.z));
            ends.put((float) (part.maxX - origin.x)).put((float) (part.maxY - origin.y)).put((float) (part.maxZ - origin.z));
        }
        glUniform3fv(low, starts.flip());
        glUniform3fv(high, ends.flip());
        glUniform1i(count, zone.parts().size());
    }

    private void bounds(CameraFramePacket camera, MemoryStack stack) {
        var zone = camera.zoneBounds;
        var origin = camera.position;
        if (blockBoxProgram) {
            uploadParts(zone, origin, horizontal, vertical, columnCount, stack);
            return;
        }
        glUniform4f(horizontal, (float) (zone.minChunkX * 16.0 - origin.x), (float) (zone.minChunkZ * 16.0 - origin.z),
            (float) (zone.maxChunkX * 16.0 - origin.x), (float) (zone.maxChunkZ * 16.0 - origin.z));
        glUniform2f(vertical, (float) (zone.minY - origin.y), (float) (zone.maxY - origin.y));
        int count = zone.columns().size();
        if ((long) (zone.maxChunkX - zone.minChunkX) * (zone.maxChunkZ - zone.minChunkZ) == count) glUniform1i(columnCount, 0);
        else {
            glUniform1i(columnCount, count);
            var offsets = stack.mallocFloat(count * 2);
            for (var column : zone.columns())
                offsets.put((float) (column.x * 16.0 - origin.x)).put((float) (column.z * 16.0 - origin.z));
            glUniform2fv(columns, offsets.flip());
        }
    }

    void draw(CameraFramePacket camera, Area output, int[] local, Scene scene, int target, boolean peerSpecial) {
        var image = scene.image;
        draw(camera, output, local, new int[]{image.texture(0), image.texture(1), image.texture(2)}, target, scene.camera(), scene.area(), peerSpecial);
    }

    int resolve(CameraFramePacket camera, Area output, int localDepth, Scene scene, boolean peerSpecial) {
        if (scene.local != null)
            return resolvePaired(camera, output, localDepth, scene.local, scene.image.texture(0),
                scene.image.texture(1), scene.camera(), scene.area(), peerSpecial);
        return resolve(camera, output, localDepth, scene.image.texture(1), scene.camera(), scene.area(), peerSpecial);
    }

    int resolvePaired(CameraFramePacket camera, Area area, int localDepth, ZoneOpaqueHistory.Entry captured,
                      int peerColor, int peerDepth, CameraFramePacket donor, Area crop, boolean peerSpecial) {
        var key = new Stamp(donor);
        if (!camera.zoneBounds.isBlockBox() || !key.equals(new Stamp(captured.camera())) || !key.sameGeneration(new Stamp(camera))
            || key.cameraSampleId() > camera.cameraSampleId || !key.viewport().covers(crop)
            || !key.viewport().covers(captured.area()))
            throw new IllegalArgumentException("时区合成帧的相机编号、代次或画幅不匹配");
        ensureResolved(camera.width, camera.height, true);
        int[] peer = {peerColor, peerDepth, 0};
        if (!key.equals(paired)) {
            // Merge in the peer grid to keep its extra coverage on turns. Both projections
            // share an optical centre. The result owns its pixels after the ring advances.
            ensurePair();
            pass(donor, crop, new int[]{captured.color(), captured.depth(), 0, 0}, peer,
                pairFbo, donor, crop, peerSpecial, Pass.PAIR, captured);
            paired = key;
        }
        pass(camera, area, new int[]{0, localDepth, 0, 0}, peer, resolvedFbo, donor, crop,
            peerSpecial, Pass.DEPTH, null);
        return resolved;
    }

    int resolve(CameraFramePacket camera, Area area, int localDepth, int peerDepth,
                CameraFramePacket donor, Area donorArea, boolean peerSpecial) {
        ensureResolved(camera.width, camera.height, camera.zoneBounds.isBlockBox());
        paired = null;
        pass(camera, area, new int[]{0, localDepth, 0, 0}, new int[]{0, peerDepth, 0},
            resolvedFbo, donor, donorArea, peerSpecial, Pass.DEPTH, null);
        return resolved;
    }

    void draw(CameraFramePacket camera, Area area, int[] local, int[] peer,
              int target, CameraFramePacket donor, Area donorArea, boolean peerSpecial) {
        pass(camera, area, local, peer, target, donor, donorArea, peerSpecial, Pass.DRAW, null);
    }

    private void pass(CameraFramePacket camera, Area area, int[] local, int[] peer,
                      int target, CameraFramePacket donor, Area donorArea, boolean peerSpecial, Pass pass,
                      ZoneOpaqueHistory.Entry captured) {
        boolean resolving = pass == Pass.DEPTH;
        boolean pairing = pass == Pass.PAIR;
        int[] units = switch (pass) {
            case PAIR -> MERGE_UNITS;
            case DEPTH -> paired == null ? DEPTH_UNITS : PAIRED_DEPTH_UNITS;
            case DRAW -> paired == null ? DRAW_UNITS : PAIRED_DRAW_UNITS;
        };
        setup(camera.zoneBounds.isBlockBox());
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var viewport = stack.mallocInt(4);
            var scissor = stack.mallocInt(4);
            var mask = stack.malloc(4);
            var mask1 = stack.malloc(4);
            glGetIntegerv(GL_VIEWPORT, viewport);
            glGetIntegerv(GL_SCISSOR_BOX, scissor);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            if (!resolving) glGetBooleani_v(GL_COLOR_WRITEMASK, 1, mask1);
            boolean blend1 = pairing && glIsEnabledi(GL_BLEND, 1);
            int active = glGetInteger(GL_ACTIVE_TEXTURE), vaoBefore = glGetInteger(GL_VERTEX_ARRAY_BINDING);
            int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), shader = glGetInteger(GL_CURRENT_PROGRAM);
            int function = glGetInteger(GL_DEPTH_FUNC);
            boolean scissoring = glIsEnabled(GL_SCISSOR_TEST), depth = glIsEnabled(GL_DEPTH_TEST), depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            boolean culling = glIsEnabled(GL_CULL_FACE), stencil = glIsEnabled(GL_STENCIL_TEST), blend = glIsEnabledi(GL_BLEND, 0);
            boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
            var previousTextures = stack.mallocInt(10);
            var caps = org.lwjgl.opengl.GL.getCapabilities();
            boolean samplerObjects = caps.OpenGL33 || caps.GL_ARB_sampler_objects;
            var samplers = stack.mallocInt(previousTextures.capacity());
            try {
                glUseProgram(program);
                for (int i : units) {
                    glActiveTexture(GL_TEXTURE0 + i);
                    previousTextures.put(i, glGetInteger(GL_TEXTURE_BINDING_2D));
                    if (samplerObjects) {
                        samplers.put(i, glGetInteger(GL_SAMPLER_BINDING));
                        glBindSampler(i, 0);
                    }
                    int texture = switch (i) {
                        case 7 -> resolving ? local[1] : resolved;
                        case 8 -> pairDepth;
                        case 9 -> pairColor;
                        default -> i < local.length ? local[i] : peer[i - local.length];
                    };
                    glBindTexture(GL_TEXTURE_2D, texture);
                }
                glUniform2f(range, camera.nearPlane, camera.farPlane);
                glUniform2f(donorRange, donor.nearPlane, donor.farPlane);
                glUniform1i(peerSide, peerSpecial ? 1 : 0);
                glUniform1i(depthOnly, resolving ? 1 : 0);
                glUniform1i(buildingPair, pairing ? 1 : 0);
                glUniform1i(havePair, paired == null ? 0 : 1);
                if (pairing) {
                    var rect = captured.area();
                    glUniformMatrix3fv(nativeProjection, false, captured.camera().rayProjection());
                    glUniform4i(nativeRect, rect.left(), camera.height - rect.bottom(), rect.right(), camera.height - rect.top());
                }
                glUniform1i(localTransparency, local[2] == 0 ? 0 : 1);
                glUniform1i(sameView, sameView(camera, donor) ? 1 : 0);
                glUniformMatrix3fv(donorProjection, false, donor.rayProjection());
                var projection = camera.rayProjection();
                vector(currentForward, projection[2], projection[5], projection[8]);
                glUniform4i(crop, donorArea.left(), donor.height - donorArea.bottom(), donorArea.right(), donor.height - donorArea.top());
                rays(currentRays, camera, camera.position);
                bounds(camera, stack);
                rays(donorRays, donor, camera.position);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                glViewport(0, 0, camera.width, camera.height);
                glEnable(GL_SCISSOR_TEST);
                glScissor(area.left(), camera.height - area.bottom(), area.width(), area.height());
                glDisable(GL_CULL_FACE);
                glDisable(GL_STENCIL_TEST);
                glDisable(GL_FRAMEBUFFER_SRGB);
                glDisablei(GL_BLEND, 0);
                if (!resolving) glColorMaski(1, pairing, pairing, pairing, pairing);
                if (pairing) glDisablei(GL_BLEND, 1);
                if (resolving || pairing) glDisable(GL_DEPTH_TEST);
                else glEnable(GL_DEPTH_TEST);
                glDepthFunc(GL_ALWAYS);
                glDepthMask(!resolving && !pairing);
                glColorMaski(0, true, true, true, true);
                glBindVertexArray(vao);
                glDrawArrays(GL_TRIANGLES, 0, 3);
            } finally {
                glBindVertexArray(vaoBefore);
                glUseProgram(shader);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(scissor.get(0), scissor.get(1), scissor.get(2), scissor.get(3));
                glDepthFunc(function);
                glDepthMask(depthMask);
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                if (!resolving) {
                    glColorMaski(1, mask1.get(0) != 0, mask1.get(1) != 0, mask1.get(2) != 0, mask1.get(3) != 0);
                    if (blend1) glEnablei(GL_BLEND, 1);
                }
                if (!scissoring) glDisable(GL_SCISSOR_TEST);
                if (depth) glEnable(GL_DEPTH_TEST);
                else glDisable(GL_DEPTH_TEST);
                if (culling) glEnable(GL_CULL_FACE);
                if (stencil) glEnable(GL_STENCIL_TEST);
                if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
                if (blend) glEnablei(GL_BLEND, 0);
                for (int i : units) {
                    glActiveTexture(GL_TEXTURE0 + i);
                    glBindTexture(GL_TEXTURE_2D, previousTextures.get(i));
                    if (samplerObjects) glBindSampler(i, samplers.get(i));
                }
                glActiveTexture(active);
            }
        }
    }

    private static boolean sameView(CameraFramePacket a, CameraFramePacket b) {
        if (a == b) return true;
        if (a.position.x != b.position.x || a.position.y != b.position.y || a.position.z != b.position.z) return false;
        return a.transform == null ? b.transform == null && a.yaw == b.yaw && a.pitch == b.pitch && a.roll == b.roll && a.fov == b.fov
            : a.transform.sameProjection(b.transform);
    }

    private void ensureResolved(int newWidth, int newHeight, boolean address) {
        if (width == newWidth && height == newHeight && hasAddress == address) return;
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        releasePair();
        glDeleteFramebuffers(resolvedFbo);
        glDeleteTextures(resolved);
        resolvedFbo = width = height = 0;
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            resolved = ZoneOpaquePass.texture(address ? GL_RG32F : GL_R32F, address ? GL_RG : GL_RED, GL_FLOAT, newWidth, newHeight);
            resolvedFbo = ZoneOpaquePass.framebuffer(resolved);
            hasAddress = address;
            width = newWidth;
            height = newHeight;
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private void ensurePair() {
        if (pairFbo != 0) return;
        int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            pairDepth = ZoneOpaquePass.texture(GL_R32F, GL_RED, GL_FLOAT, width, height);
            pairColor = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
            pairFbo = ZoneOpaquePass.framebuffer(pairDepth);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, pairColor, 0);
            glDrawBuffers(new int[]{GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1});
            if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                throw new IllegalStateException("时区同帧合成目标不可用");
        } catch (RuntimeException failure) {
            releasePair();
            throw failure;
        } finally {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            glBindTexture(GL_TEXTURE_2D, texture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    private void releasePair() {
        glDeleteFramebuffers(pairFbo);
        glDeleteTextures(pairColor);
        glDeleteTextures(pairDepth);
        pairFbo = pairColor = pairDepth = 0;
        paired = null;
    }

    @Override public void close() {
        releaseScene();
        releasePair();
        glDeleteFramebuffers(resolvedFbo);
        glDeleteTextures(resolved);
        glDeleteVertexArrays(vao);
        glDeleteProgram(program);
    }
}
