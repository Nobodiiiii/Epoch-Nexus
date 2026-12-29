package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZonePartTree;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL11.glBindTexture;
import static org.lwjgl.opengl.GL11.glDeleteTextures;
import static org.lwjgl.opengl.GL11.glGenTextures;
import static org.lwjgl.opengl.GL11.glGetInteger;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL15.glBufferData;
import static org.lwjgl.opengl.GL15.glBufferSubData;
import static org.lwjgl.opengl.GL15.glDeleteBuffers;
import static org.lwjgl.opengl.GL15.glGenBuffers;
import static org.lwjgl.opengl.GL20.glGetUniformLocation;
import static org.lwjgl.opengl.GL20.glUniform1i;
import static org.lwjgl.opengl.GL20.glUniform3f;
import static org.lwjgl.opengl.GL20.glUniform3i;
import static org.lwjgl.opengl.GL20.glUniform4i;
import static org.lwjgl.opengl.GL31.glTexBuffer;

/** Shared layout addressing for the scene compositor and native translucent meshes. */
final class ZonePartBuffer implements AutoCloseable {
    private static final int UNIT = 14;
    static final String GLSL = """
        uniform vec3 epochPartLow[64], epochPartHigh[64];
        uniform isamplerBuffer epochPartTree;
        uniform ivec3 epochPartBase;
        #ifdef NEXUS_PAGED
        const bool epochPaged = NEXUS_PAGED;
        #else
        uniform bool epochPaged;
        #endif
        uniform vec3 epochPartFraction;
        uniform ivec4 epochPageGrid;

        // A section directory follows the tree and masks. One RGBA texel
        // covers four Y pages, six texels per X/Z column, from Y=-64 to 319.
        ivec2 epochPointRange(vec3 point, vec3 error, int count) {
            ivec2 allParts = ivec2(0,count);
            if (!epochPaged || epochPageGrid.z == 0) return allParts;
            vec3 p = point + epochPartFraction;
            ivec3 section = (ivec3(floor(p)) + epochPartBase) >> 4;
            vec3 local = p - vec3((section << 4) - epochPartBase);
            vec3 pad = error + max(vec3(0.0001), abs(p) * 0.000001);
            if (any(lessThanEqual(min(local, 16.0-local), pad))) return allParts;
            ivec2 col = section.xz - epochPageGrid.xy;
            if (any(lessThan(col,ivec2(0))) || any(greaterThanEqual(col,epochPageGrid.zw))) return ivec2(0);
            int y = section.y + 4;
            if (y < 0 || y >= 24) return allParts;
            int start = textureSize(epochPartTree) - 6 * epochPageGrid.z * epochPageGrid.w;
            int slot = start + 6 * (col.x + col.y * epochPageGrid.z) + (y >> 2);
            int leaf = texelFetch(epochPartTree,slot)[y & 3];
            return leaf < 0 ? allParts : ivec2(max(leaf-1,0),leaf);
        }

        int epochReadPart(int i, int count, out vec3 low, out vec3 high) {
            if (!epochPaged) {
                low = epochPartLow[i];
                high = epochPartHigh[i];
                return 0;
            }
            ivec4 a = texelFetch(epochPartTree, 2 * i);
            ivec4 b = texelFetch(epochPartTree, 2 * i + 1);
            low = vec3(a.xyz - epochPartBase) - epochPartFraction;
            high = vec3(b.xyz - epochPartBase) - epochPartFraction;
            if ((b.w & 3) != 0) low.y = -1e12;
            if ((b.w & 5) != 0) high.y = 1e12;
            return a.w;
        }

        // Cell coordinates remain relative to the integer camera origin until
        // the final integer addition. This is exact even near the world border.
        bool epochBit(int tag, ivec3 cell) {
            ivec3 p = (cell + epochPartBase) & ivec3(15);
            int i = p.x + 16 * p.z + 256 * p.y;
            ivec4 words = texelFetch(epochPartTree, -tag + (i >> 7));
            return (words[(i >> 5) & 3] & (1 << (i & 31))) != 0;
        }

        // The tolerant side accepts any incident voxel. The strict side only
        // rejects an exterior fragment if its entire footprint belongs inside.
        bool epochMasked(int tag, vec3 low, vec3 high, vec3 point, float margin, bool tolerant) {
            vec3 p = point + epochPartFraction;
            ivec3 lo = max(ivec3(floor(p - margin)), ivec3(round(low + epochPartFraction)));
            ivec3 hi = min(ivec3(floor(p + margin)), ivec3(round(high + epochPartFraction)) - 1);
            if (any(greaterThan(lo, hi))) return false;
            for (int y = lo.y; y <= hi.y; ++y) for (int z = lo.z; z <= hi.z; ++z)
                for (int x = lo.x; x <= hi.x; ++x)
                    if (epochBit(tag,ivec3(x,y,z)) == tolerant) return tolerant;
            return !tolerant;
        }

        // Recover the real source cell at a rasterized face. Do not snap an
        // empty voxel to the broad-phase section's bounds.
        bool epochSurface(int tag, vec3 point, vec3 toward, vec3 error, inout vec3 low, inout vec3 high) {
            vec3 p = point + epochPartFraction;
            ivec3 a = max(ivec3(floor(p - error)), ivec3(round(low + epochPartFraction)));
            ivec3 b = min(ivec3(floor(p + error)), ivec3(round(high + epochPartFraction)) - 1);
            if (any(greaterThan(a, b))) return false;
            ivec3 nearCell = clamp(ivec3(floor(p + sign(toward)*error)), a, b);
            if (!epochBit(tag,nearCell)) {
                bool found = false;
                for (int i=0; i<8; ++i) {
                    ivec3 c = ivec3((i&1)==0?a.x:b.x, (i&2)==0?a.y:b.y, (i&4)==0?a.z:b.z);
                    if (epochBit(tag,c)) { nearCell = c; found = true; break; }
                }
                if (!found) return false;
            }
            low = vec3(nearCell) - epochPartFraction;
            high = low + 1.0;
            return true;
        }

        // Walk only the crossed voxels of one mixed 16^3 page. The start/end
        // are the exact slab interval of its occupied bounding box.
        bool epochInterval(int tag, vec3 origin, vec3 ray, inout vec3 low, inout vec3 high,
                           inout float first, inout float last, bool exitFace) {
            ivec3 lo = ivec3(round(low + epochPartFraction));
            ivec3 hi = ivec3(round(high + epochPartFraction)) - 1;
            vec3 eye = origin + epochPartFraction;
            ivec3 cell = clamp(ivec3(floor(eye+ray*first)),lo,hi);
            ivec3 stepCell = ivec3(sign(ray));
            vec3 delta = 1.0/max(abs(ray),vec3(1e-12));
            vec3 boundary = vec3(cell) + step(vec3(0.0),ray);
            vec3 times = mix(vec3(1e30), (boundary-eye)*sign(ray)*delta, greaterThan(abs(ray),vec3(1e-8)));
            bool seen = false;
            // The eye may already be in the first occupied interval. For an
            // entry plane we need the next one after the first empty gap.
            bool skipEye = !exitFace && first == 0.0;
            float t = first;
            for (int i=0; i<48; ++i) {
                float farT = min(last,min(times.x,min(times.y,times.z)));
                if (farT > t) {
                    bool inside = epochBit(tag,cell);
                    if (!inside) skipEye = false;
                    if (inside && !skipEye) {
                        if (!seen) first = t;
                        seen = true;
                        low = vec3(cell) - epochPartFraction;
                        high = low + 1.0;
                        if (!exitFace) return true;
                    } else if (seen) { last = t; return true; }
                }
                if (farT >= last) break;
                ivec3 advance = ivec3(lessThanEqual(times,vec3(farT)));
                cell += advance * stepCell;
                if (any(lessThan(cell,lo)) || any(greaterThan(cell,hi))) break;
                times += delta * vec3(advance);
                t = max(farT,t);
            }
            return seen;
        }
        """;

    private int texture, buffer, nodes;
    private boolean indexed;
    private int[] uploaded;
    private ZonePartTree.Planes planes;
    private ZoneBounds layout;
    private com.nobodiiiii.nexus.zone.ColumnWindow window;

    // Each GL program has independent locations. All three passes share
    // one ownership texture, including its incremental edit history.
    static final class Uniforms {
        final int low, high, sampler, base, fraction, paged, grid;

        Uniforms(int program) {
            paged = glGetUniformLocation(program, "epochPaged");
            grid = glGetUniformLocation(program, "epochPageGrid");
            low = glGetUniformLocation(program, "epochPartLow[0]");
            high = glGetUniformLocation(program, "epochPartHigh[0]");
            sampler = glGetUniformLocation(program, "epochPartTree");
            base = glGetUniformLocation(program, "epochPartBase");
            fraction = glGetUniformLocation(program, "epochPartFraction");
        }
    }

    static boolean buffered(ZoneBounds zone) {
        return zone.isBlockBox() && !zone.empty() && (!zone.generated().isEmpty() || !zone.cells().isEmpty()
            || zone.compositeParts().size() > ZonePartTree.DIRECT_LIMIT);
    }

    private void update(int[] data) {
        if (uploaded == null || uploaded.length != data.length) {
            glBufferData(GL_TEXTURE_BUFFER, RenderScratch.ints(data), GL_DYNAMIC_DRAW);
            glTexBuffer(GL_TEXTURE_BUFFER, GL_RGBA32I, buffer);
        } else {
            // Consecutive modified 128-bit texels are uploaded together. OpenGL
            // orders sub-data writes after any preceding draws reading that range.
            int start = -1, end = 0;
            for (int i = 0; i < data.length; i++) if (data[i] != uploaded[i]) {
                if (start >= 0 && i - end > 128) {
                    uploadRange(data,start,end);
                    start = -1;
                }
                if (start < 0) start = i & ~3;
                end = (i + 4) & ~3;
            }
            if (start >= 0) uploadRange(data,start,end);
        }
        uploaded = data;
    }

    private void uploadRange(int[] data, int start, int end) {
        try (var scratch = RenderScratch.open()) {
            var words = scratch.mallocInt(end-start);
            words.put(data,start,end-start);
            words.flip();
            glBufferSubData(GL_TEXTURE_BUFFER, (long)start * Integer.BYTES, words);
        }
    }

    /** Call once per draw, even when the shader's other uniforms have already been prepared. */
    int bind(ZoneCameraMath.CameraFramePacket camera, int active) {
        var zone=camera.zoneBounds;
        if (!buffered(zone)) return -1;
        var visible=camera.generated();
        glActiveTexture(GL_TEXTURE0 + UNIT);
        int previous = glGetInteger(GL_TEXTURE_BINDING_BUFFER);
        try {
            if (texture == 0) texture = glGenTextures();
            glBindTexture(GL_TEXTURE_BUFFER, texture);
            if (layout != zone || visible!=window) {
                int bound = glGetInteger(GL_TEXTURE_BUFFER);
                try {
                    if (buffer == 0) buffer = glGenBuffers();
                    glBindBuffer(GL_TEXTURE_BUFFER, buffer);
                    if (window!=visible || planes == null || !planes.patch(layout,zone,uploaded, at -> uploadRange(uploaded,at,at+4))) {
                        var tree = zone.cells().isEmpty() && zone.generated().isEmpty()
                            ? new ZonePartTree(zone.compositeParts()) : ZonePartTree.pages(zone,visible);
                        update(tree.data());
                        nodes = tree.size();
                        indexed = tree.indexed();
                        planes = tree.planes();
                    }
                    window=visible;
                    layout = zone;
                } catch (RuntimeException | Error failure) {
                    // A partially submitted patch cannot serve as a future baseline.
                    planes = null;
                    uploaded = null;
                    layout = null;
                    throw failure;
                } finally { glBindBuffer(GL_TEXTURE_BUFFER, bound); }
            }
            return previous;
        } catch (RuntimeException | Error failure) {
            glBindTexture(GL_TEXTURE_BUFFER, previous);
            throw failure;
        } finally { glActiveTexture(active); }
    }

    // Both callers restore the active unit themselves after all texture bindings.
    static void restore(int previous) {
        if (previous < 0) return;
        glActiveTexture(GL_TEXTURE0 + UNIT);
        glBindTexture(GL_TEXTURE_BUFFER, previous);
    }

    void upload(Uniforms u, ZoneBounds zone, ZoneCameraMath.Vec3 origin, int count, RenderScratch stack) {
        glUniform1i(u.sampler, UNIT);
        boolean useBuffer = buffered(zone);
        glUniform1i(u.paged, useBuffer ? 1 : 0);
        if (useBuffer) {
            int x = (int) Math.floor(origin.x), y = (int) Math.floor(origin.y), z = (int) Math.floor(origin.z);
            glUniform3i(u.base, x, y, z);
            glUniform3f(u.fraction, (float) (origin.x - x), (float) (origin.y - y), (float) (origin.z - z));
            if (u.grid >= 0) glUniform4i(u.grid, zone.minChunkX, zone.minChunkZ,
                indexed ? zone.maxChunkX-zone.minChunkX : 0, zone.maxChunkZ-zone.minChunkZ);
            glUniform1i(count, nodes);
            return;
        }
        if (zone.empty()) { glUniform1i(count,0); return; }
        var parts = zone.compositeParts();
        glUniform1i(count, parts.size());
        var starts = stack.mallocFloat(parts.size() * 3);
        var ends = stack.mallocFloat(parts.size() * 3);
        for (var part : parts) {
            // Camera-relative caps beyond every drawable ray, including above or below the block store.
            float bottom = part.isChunkPart() ? -1e12f : (float) (part.minY - origin.y);
            float top = part.isChunkPart() ? 1e12f : (float) (part.maxY - origin.y);
            starts.put((float) (part.minX - origin.x)).put(bottom).put((float) (part.minZ - origin.z));
            ends.put((float) (part.maxX - origin.x)).put(top).put((float) (part.maxZ - origin.z));
        }
        RenderGl.api.vec3(u.low, starts.flip());
        RenderGl.api.vec3(u.high, ends.flip());
    }

    @Override public void close() {
        if (texture != 0) glDeleteTextures(texture);
        if (buffer != 0) glDeleteBuffers(buffer);
        texture = buffer = nodes = 0;
        window=null;
        layout = null;
        uploaded = null;
        planes = null;
    }
}
