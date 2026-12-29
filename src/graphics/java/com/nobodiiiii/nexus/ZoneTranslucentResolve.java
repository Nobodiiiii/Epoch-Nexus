package com.nobodiiiii.nexus;

/** Full-resolution resolve shared by the block-box and column compositors (GLSL 150). */
final class ZoneTranslucentResolve {
    static final String DECODE = """
        vec2 layerZ(sampler2D depths, ivec2 p, float farZ) {
            vec4 bytes = round(texelFetch(depths, p, 0) * 255.0);
            return vec2(dot(bytes.rgb, vec3(65536.0, 256.0, 1.0)) * (farZ / 16777215.0), bytes.a);
        }
        """;

    private static final String LOCAL = """
        uniform sampler2D localFirstZ, localSecondZ;
        uniform ivec4 localRect;
        uniform bool peerOwnedLayers, localOwnedLayers;
        uniform sampler2D localModelDepth;
        """ + ZoneModelPass.MATCH + """

        struct Sheet {
            float z;
            vec4 rgba;
        };
        const Sheet emptySheet = Sheet(0.0, vec4(0.0));

        """ + DECODE + """
        // A half-resolution sample can straddle a one-pixel wall or ownership
        // boundary. Classify the actual output ray, not the centre of its tile.
        bool ownsLayer(vec3 point, float z, bool remote) {
            bool special = remote == peerSpecial;
        #ifdef NEXUS_BLOCK_BOX
            return boxOwns(point, z, special);
        #else
            return inZone(point) == special;
        #endif
        }

        // The nearest sample selects a surface. Bilinear weights are renormalized
        // after removing other depths. Do not dilate a foreground edge into empty pixels.
        vec4 filtered(sampler2D colors, sampler2D depths, ivec2 colorBase, ivec2 depthBase,
                      ivec2 extent, vec2 q, vec2 ref, float farZ, float limit, bool provenance) {
            vec2 pos = q - 0.5;
            ivec2 origin = ivec2(floor(pos));
            vec2 f = fract(pos);
            // Fragment overflow and bracketed samples already select an exact
            // texel centre. All three other filter weights are then zero.
            if (all(equal(f, vec2(0.0))) && ref.x > 0.0 && ref.x <= limit)
                return texelFetch(colors, colorBase + clamp(origin, ivec2(0), extent-1), 0);
            vec4 sum = vec4(0.0);
            float total = 0.0;
            float tolerance = max(0.002, ref.x * 0.02);
            for (int i = 0; i < 4; ++i) {
                ivec2 stepAt = ivec2(i & 1, i >> 1);
                ivec2 p = clamp(origin + stepAt, ivec2(0), extent - 1);
                vec2 sampleZ = layerZ(depths, depthBase + p, farZ);
                if (sampleZ.x <= 0.0 || sampleZ.x > limit || abs(sampleZ.x - ref.x) > tolerance
                    || abs(sampleZ.y - ref.y) > 1.0
                    || (provenance && (sampleZ.y >= 128.0) != (ref.y >= 128.0))) continue;
                vec2 w = mix(1.0 - f, f, vec2(stepAt));
                float weight = w.x * w.y;
                sum += weight * texelFetch(colors, colorBase + p, 0);
                total += weight;
            }
            return total > 0.0 ? sum / total : vec4(0.0);
        }

        Sheet localSheet(sampler2D colors, sampler2D depths, vec2 uv, vec3 ray, float limit) {
            // A native separated pass can supply full-resolution premultiplied color and window Z.
            // Keep its original sample instead of reducing it to the transport grid and filtering it back.
            if (windowDepth) {
                ivec2 p = ivec2(gl_FragCoord.xy);
                vec4 rgba = texelFetch(colors, p, 0);
                if (rgba.a <= 0.0) return emptySheet;
                float raw = texelFetch(depths, p, 0).r;
                float z = (nearFar.x * nearFar.y) / (nearFar.x + (1.0 - raw) * (nearFar.y - nearFar.x));
                bool owned = localOwnedLayers && epochMatchesModel(raw, texelFetch(localModelDepth,p,0).r, nearFar);
                if (raw >= 1.0 || z > limit || (!owned && !ownsLayer(currentEye + ray * z, z, false))) return emptySheet;
                return Sheet(z, rgba);
            }
            ivec2 grid = textureSize(colors, 0);
            ivec2 low = min(localRect.xy / 2, grid - 1);
            ivec2 extent = min((localRect.zw + 1) / 2, grid) - low;
            vec2 q = uv * vec2(grid) - vec2(low);
            ivec2 p = clamp(ivec2(floor(q)), ivec2(0), extent - 1);
            vec2 ref = layerZ(depths, low + p, nearFar.y);
            float z = ref.x;
            bool owned = localOwnedLayers && ref.y >= 128.0;
            if (z < nearFar.x || z > limit || (!owned && !ownsLayer(currentEye + ray * z, z, false))) return emptySheet;
            return Sheet(z, filtered(colors, depths, low, low, extent, q, ref, nearFar.y, limit, localOwnedLayers));
        }

        """;

    static final String GLSL = LOCAL + """
        // A sheet may float in front of the opaque sample or over clear
        // sky. Locate it with its own eye depth, independently for both layers.
        Sheet remoteSheet(int index, vec3 ray, vec2 uv, vec2 grid, float limit) {
            ivec2 extent = (donorRect.zw - donorRect.xy) / 2;
            if (any(lessThan(extent, ivec2(1)))) return emptySheet;
            ivec2 colors = donorRect.xy + ivec2(0, index * extent.y);
            ivec2 depths = colors + ivec2(extent.x, 0);
        #ifdef NEXUS_PROJECT
            uv = initialUV(1 + index);
            float farZ = sourceRange.y;
        #else
            float farZ = nearFar.y;
        #endif
            vec2 origin = vec2(donorRect.xy / 2);
            vec2 q = uv * grid - origin;
            ivec2 p = clamp(ivec2(floor(q)), ivec2(0), extent - 1);
            vec2 ref = layerZ(peerLayer, depths + p, farZ);
            float z = ref.x;
            float sourceLimit = limit;
        #ifdef NEXUS_PROJECT
            if (translated) {
                bool bracketed = false;
                for (int i = 0; i < 2; ++i) {
                    vec2 mapped = (ref.x >= sourceRange.x ? sourceUV(ref.x) : directionUV) * grid - origin;
                    ivec2 next = ivec2(floor(mapped));
                    if (all(equal(next,p))) break;
                    if (any(lessThan(next,ivec2(0))) || any(greaterThanEqual(next,extent))) return emptySheet;
                    vec2 other = layerZ(peerLayer, depths + next, farZ);
                    // Both neighbouring samples must exist, share the same
                    // provenance and project back across their common edge.
                    // Never fill a hole by stretching an isolated sheet.
                    if (ref.x >= sourceRange.x && other.x >= sourceRange.x
                        && all(lessThanEqual(abs(next-p),ivec2(1))) && abs(other.y-ref.y) <= 1.0
                        && (!peerOwnedLayers || (ref.y >= 128.0) == (other.y >= 128.0))
                        && abs(other.x-ref.x) <= max(0.002,min(other.x,ref.x)*0.02)) {
                        vec2 back = sourceUV(other.x) * grid - origin;
                        if (all(equal(ivec2(floor(back)),p))) {
                            if (distance(back,vec2(next)+0.5) < distance(mapped,vec2(p)+0.5)) {
                                p = next;
                                ref = other;
                            }
                            bracketed = true;
                            break;
                        }
                    }
                    p = next;
                    ref = other;
                }
                q = bracketed ? vec2(p) + 0.5 : sourceUV(max(ref.x,sourceRange.x)) * grid - origin;
            }
            if (!(ref.x >= sourceRange.x && ref.x < farZ)) return emptySheet;
            if (any(greaterThan(abs(q - vec2(p) - 0.5),vec2(0.501)))) return emptySheet;
            z = currentZ(ref.x);
            sourceLimit = limit / scaleZ + offsetZ;
            if ((fragmentSources & 2) != 0) q = vec2(p) + 0.5;
        #endif
            bool owned = peerOwnedLayers && ref.y >= 128.0;
            if (z < nearFar.x || z > limit || (!owned && !ownsLayer(currentEye + ray * z, z, true))) return emptySheet;
            return Sheet(z, filtered(peerLayer, peerLayer, colors, depths, extent, q, ref,
                                     farZ, sourceLimit, peerOwnedLayers));
        }

        void farFirst(inout Sheet a, inout Sheet b) {
            if (a.z < b.z) { Sheet tmp = a; a = b; b = tmp; }
        }

        """ + ZoneFragmentResolve.GLSL + """
        vec4 composeLayers(vec4 base, vec2 uv, vec3 ray, ivec2 pixel, float ground, bool needBase) {
            float limit = ground + max(0.00005, nearFar.y / 16777215.0);
            if (fragmentSources != 0)
                return fragmentColor(base, uv, ray, pixel, limit, needBase);
            vec2 grid = vec2(textureSize(peerLayer, 0) / 2);
            Sheet a = remoteSheet(0, ray, uv, grid, limit);
            Sheet b = remoteSheet(1, ray, uv, grid, limit);
            // Preserve the native full-resolution output wherever the peer contributes nothing.
            if (!needBase && a.z == 0.0 && b.z == 0.0) return nativePixel(pixel);
            Sheet c = emptySheet, d = emptySheet;
            if (localLayers >= 1) c = localSheet(localFirst, localFirstZ, uv, ray, limit);
            if (localLayers >= 2) d = localSheet(localSecond, localSecondZ, uv, ray, limit);
            if (c.z == 0.0 && d.z == 0.0) {
                farFirst(a,b);
                return over(b.rgba,over(a.rgba,base));
            }
            if (a.z == 0.0 && b.z == 0.0) {
                farFirst(c,d);
                return over(d.rgba,over(c.rgba,base));
            }
            farFirst(a, b); farFirst(c, d);
            farFirst(a, c); farFirst(b, d);
            farFirst(b, c);
            return over(d.rgba, over(c.rgba, over(b.rgba, over(a.rgba, base))));
        }
        """;

    private ZoneTranslucentResolve() {}
}
