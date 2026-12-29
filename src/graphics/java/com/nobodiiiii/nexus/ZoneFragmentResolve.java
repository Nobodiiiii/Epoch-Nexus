package com.nobodiiiii.nexus;

/** GLSL 150 reader for the optional sparse fourth plane. No image atomics needed on the display side. */
final class ZoneFragmentResolve {
    private ZoneFragmentResolve() {}

    // One allocation counter per bucket. A 4x4 cell has a spill list and a
    // 16x16 tile has up to eight shared records. Both coverage and overflow
    // are per pixel. The layout is derived from the ROI on both sides.
    static final String LAYOUT = """
        struct EpochList {
            int words, buckets, bucket, head, tile, slots, first, maskWord;
            uint bit, id;
        };
        EpochList epochList(ivec2 size, ivec2 pos) {
            EpochList q;
            q.words = size.x * size.y;
            q.buckets = clamp(q.words / 4096, 1, 256);
            ivec2 cells = (size + 3) / 4, tiles = (size + 15) / 16;
            int cell = (pos.y >> 2) * cells.x + (pos.x >> 2);
            q.head = 1 + q.buckets + cell;
            // At 3840 pixels a row used to advance just 192 of 256 buckets.
            // Skew the stride so vertical strips don't collide every fourth row.
            q.bucket = (cell + 37 * (pos.y >> 2)) % q.buckets;
            int start = 1 + q.buckets + cells.x * cells.y;
            int count = tiles.x * tiles.y;
            // Three exact key words and eight coverage words. Leave room for
            // individual fragments even on narrow or partially occupied tiles.
            q.slots = clamp((q.words - start - count) / (16 * count), 0, 8);
            int pitch = 1 + q.slots * 11;
            q.tile = start + ((pos.y >> 4) * tiles.x + (pos.x >> 4)) * pitch;
            q.first = start + count * pitch;
            q.maskWord = (pos.y >> 1) & 7;
            q.bit = 1u << uint((pos.x & 15) + (pos.y & 1) * 16);
            q.id = uint((pos.x & 3) + (pos.y & 3) * 4);
            return q;
        }

        // The low half of a head is a one-based bucket offset. The upper
        // half marks the individual pixels with an incomplete stack.
        uint epochSpill(EpochList q, uint offset) {
            return uint(q.first) + 4u * (offset * uint(q.buckets) + uint(q.bucket));
        }
        uint epochMissing(EpochList q) { return 1u << (16u + q.id); }
        """;

    static final String READER = LAYOUT + """
        // Packed words are little endian, one RGBA8 texel per word. All indices
        // are relative to the transmitted rectangle, never to a previous ROI.
        uint fragmentWord(sampler2D atlas, ivec2 size, int index) {
            ivec2 at = donorRect.xy + ivec2(index % size.x, index / size.x);
            uvec4 v = uvec4(round(texelFetch(atlas, at, 0) * 255.0));
            return v.x | (v.y << 8u) | (v.z << 16u) | (v.w << 24u);
        }

        uint firstSpill(EpochList q, uint head) {
            uint index = head & 0xffffu;
            return index != 0u ? epochSpill(q,index-1u) : 0u;
        }

        bool validSpill(EpochList q, uint index) {
            return index >= uint(q.first) && index <= uint(q.words - 4) && ((int(index)-q.first) & 3) == 0;
        }
        """;

    static final String GLSL = READER + """
        uniform sampler2D localFragments, peerFragments;
        // The two sides use separate eight-entry ranges until both lists have
        // passed validation. A damaged, long or exhausted list falls back as a
        // whole. Never mix a partial prefix and a pre-blended copy of that prefix.
        vec4 fragColors[16];
        uvec2 fragKeys[16];
        #ifdef NEXUS_PROJECT
        // A transparent stack can move by a different number of pixels
        // at every depth. Visit each candidate donor address at most once.
        ivec2 candidates[8];
        // A reverse edge is evidence only for the very same native draw and primitive.
        uvec2 incoming[8];
        float residual[8];
        int addresses, reading, priorRecords;
        bool exhausted;
        int locate(ivec2 p) {
            if (!inCrop(p)) return -1;
            for (int i=0; i<addresses; ++i) if (all(equal(candidates[i],p))) return i;
            if (addresses >= 8) { exhausted = true; return -1; }
            candidates[addresses] = p;
            incoming[addresses] = uvec2(0u);
            return addresses++;
        }

        #endif
        int readRecord(sampler2D atlas, ivec2 size, int at, uint depth, float limit,
                       int base, int count, bool special) {
            if (depth == 0u || depth > 16777215u) return -1;
        #ifdef NEXUS_PROJECT
            bool project = base == 8 && fragmentProbe == 0;
            float sourceDepth = float(depth) * ((project ? sourceRange.y : nearFar.y) / 16777215.0);
            float z = project ? currentZ(sourceDepth) : sourceDepth;
        #else
            float z = float(depth) * (nearFar.y / 16777215.0);
        #endif
            if (z < nearFar.x || z > limit) return count;
            ivec2 q = donorRect.xy + ivec2((at+1) % size.x, (at+1) / size.x);
            uint order = fragmentWord(atlas, size, at);
            if (order == 0u || order >= 0x40000000u) return -1;
            int slot = count;
        #ifdef NEXUS_PROJECT
            if (project) {
                if (sourceDepth < sourceRange.x) return count;
                if (translated) {
                    vec2 mapped = sourceUV(sourceDepth) * vec2(textureSize(peerDepth,0));
                    ivec2 p = ivec2(floor(mapped)), here = candidates[reading];
                    if (any(notEqual(p,here))) {
                        int next = locate(p);
                        if (next < 0 || any(greaterThan(abs(p-here),ivec2(1)))) return count;
                        // Sloped surfaces can oscillate between two adjacent texels.
                        // Require both real samples to point back to one another.
                        if (next > reading && (incoming[next].x == 0u || order < incoming[next].x))
                            incoming[next] = uvec2(order,uint(reading));
                        if (any(notEqual(incoming[reading],uvec2(order,uint(next))))) return count;
                    }
                    vec2 error = mapped - (vec2(here) + 0.5);
                    float distance2 = dot(error,error);
                    // Conversely a compressed surface can hit the same pixel
                    // twice. Keep the closer sample. Repeated hits *within*
                    // a native texel retain their original multiplicity.
                    for (int i = 0; i < priorRecords; ++i) {
                        if ((fragKeys[8+i].y & 0x3fffffffu) != order) continue;
                        float other = float(fragKeys[8+i].x) * (nearFar.y / 16777215.0);
                        if (abs(other-z) > max(0.002,min(other,z)*0.02)) continue;
                        if (distance2 >= residual[i]) return count;
                        slot = i;
                        break;
                    }
                    if (slot >= 8) return -1;
                    residual[slot] = distance2;
                }
                depth = uint(round(clamp(z / nearFar.y, 0.0, 1.0) * 16777215.0));
            }
        #endif
            if (slot >= 8) return -1;
            fragColors[base + slot] = texelFetch(atlas, q, 0);
            fragKeys[base + slot] = uvec2(depth, order | (special ? 0u : 0x40000000u));
            return max(count, slot + 1);
        }

        int readFragments(sampler2D atlas, ivec2 pixel, float limit, int base, bool special, int count) {
            ivec2 size = donorRect.zw - donorRect.xy;
            ivec2 pos = pixel - donorRect.xy;
            if (any(lessThan(pos, ivec2(0))) || any(greaterThanEqual(pos, size))) return -1;
            EpochList q = epochList(size, pos);
            if (q.words < 64 || q.first > q.words) return -1;
            uint head = fragmentWord(atlas, size, q.head);
            if ((head & epochMissing(q)) != 0u) return -1;
            uint index = firstSpill(q,head);
            uint flags = fragmentWord(atlas, size, q.tile);
            if ((index | flags) == 0u) return count;
            for (int i = 0; i < q.slots && flags != 0u; i++, flags >>= 1u) {
                if ((flags & 1u) == 0u) continue;
                int at = q.tile + 1 + i*11;
                if ((fragmentWord(atlas, size, at + 3 + q.maskWord) & q.bit) == 0u) continue;
                count = readRecord(atlas, size, at, fragmentWord(atlas, size, at+2), limit, base, count, special);
                if (count < 0) return -1;
            }
            if (flags != 0u) return -1;
            // Even a corrupt or cyclic list must finish in bounded time.
            for (int stepAt = 0; stepAt < 128 && index != 0u; stepAt++) {
                if (!validSpill(q,index)) return -1;
                int at = int(index);
                uint tagged = fragmentWord(atlas, size, at+2);
                if ((tagged >> 24u) == q.id) {
                    count = readRecord(atlas, size, at, tagged & 0xffffffu, limit, base, count, special);
                    if (count < 0) return -1;
                }
                index = fragmentWord(atlas, size, at+3);
            }
            return index == 0u ? count : -1;
        }

        #ifdef NEXUS_PROJECT
        int projectedRecords(float limit) {
            vec2 size = vec2(textureSize(peerDepth,0));
            addresses = 0;
            exhausted = false;
            locate(ivec2(floor(initialUV(1)*size)));
            if (translated) {
                locate(ivec2(floor(initialUV(2)*size)));
                locate(ivec2(floor(initialUV(3)*size)));
                locate(ivec2(floor(directionUV*size)));
            }
            int count = 0;
            for (reading=0; reading<addresses; ++reading) {
                priorRecords = count;
                count = readFragments(peerFragments,candidates[reading],limit,8,peerSpecial,count);
                if (count < 0 || exhausted) return -1;
            }
            return count;
        }

        #endif
        int addSheetAt(int slot, Sheet s, bool special) {
            if (s.z == 0.0) return 0;
            fragColors[slot] = s.rgba;
            fragKeys[slot] = uvec2(uint(round(s.z * (16777215.0 / nearFar.y))), special ? 0u : 0x40000000u);
            return 1;
        }

        vec4 fragmentColor(vec4 base, vec2 uv, vec3 ray, ivec2 pixel, float limit, bool needBase) {
        #ifdef NEXUS_PROJECT
            int b = (fragmentSources & 2) != 0 ? projectedRecords(limit) : -1;
        #else
            int b = (fragmentSources & 2) != 0 ? readFragments(peerFragments, pixel, limit, 8, peerSpecial, 0) : -1;
        #endif
            if (b < 0) {
                vec2 grid = vec2(textureSize(peerLayer, 0) / 2);
                // On overflow use both pre-blended sheets from one native sample.
                // Mixing independently filtered sheets across an interval split
                // counts the same pane twice when it changes sheet at the edge.
                vec2 at = (fragmentSources & 2) != 0 ? (floor(uv * grid) + .5) / grid : uv;
                b = addSheetAt(8, remoteSheet(1, ray, at, grid, limit), peerSpecial);
                b += addSheetAt(8+b, remoteSheet(0, ray, at, grid, limit), peerSpecial);
            }
            if (!needBase && b == 0) return nativePixel(pixel);
            int a = (fragmentSources & 1) != 0 ? readFragments(localFragments, pixel, limit, 0, !peerSpecial, 0) : -1;
            if (a < 0) {
                a = 0;
                vec2 at = uv;
                if (localLayers > 0 && (fragmentSources & 1) != 0) {
                    vec2 grid = vec2(textureSize(localFirst, 0));
                    at = (floor(uv * grid) + .5) / grid;
                }
                if (localLayers >= 2) a = addSheetAt(0, localSheet(localSecond, localSecondZ, at, ray, limit), !peerSpecial);
                if (localLayers >= 1) a += addSheetAt(a, localSheet(localFirst, localFirstZ, at, ray, limit), !peerSpecial);
            }
            if (a+b == 0) return base;
            int first = a == 0 ? 8 : 0;
            if (a+b == 1) return over(fragColors[first],base);
            if (a+b == 2) {
                int second = a == 1 ? 8 : first+1;
                uvec2 l = fragKeys[first], r = fragKeys[second];
                if (l.x > r.x || (l.x == r.x && l.y <= r.y))
                    return over(fragColors[second],over(fragColors[first],base));
                return over(fragColors[first],over(fragColors[second],base));
            }
            // Insertion sort on a bounded, usually tiny set. Equal depth follows
            // source identity, then native draw/primitive order, never arrival order.
            for (int i = 0; i < a+b; ++i) {
                int from = i < a ? i : 8+i-a;
                uvec2 key = fragKeys[from];
                vec4 rgba = fragColors[from];
                int j = i;
                while (j > 0) {
                    uvec2 prior = fragKeys[j-1];
                    if (prior.x > key.x || (prior.x == key.x && prior.y <= key.y)) break;
                    fragKeys[j] = prior;
                    fragColors[j] = fragColors[j-1];
                    --j;
                }
                fragKeys[j] = key;
                fragColors[j] = rgba;
            }
            for (int i = 0; i < a+b; ++i) base = over(fragColors[i], base);
            return base;
        }
        """;
}
