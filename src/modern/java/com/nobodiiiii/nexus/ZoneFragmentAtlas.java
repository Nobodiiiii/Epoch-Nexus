package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.ScissorRect;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL42C.*;

/**
 * Optional full-resolution fragment storage. The fourth RGBA8 scene texture
 * doubles as an R32UI image during capture. Only plain RGBA8 crosses the bridge.
 * A 16x16 tile shares identical records using exact coverage masks. Per-pixel
 * detail spills to bounded 4x4 lists. A failed allocation invalidates just that pixel.
 */
final class ZoneFragmentAtlas implements AutoCloseable {
    private static final int UNIT = 0;
    static final String HEADER = "#extension GL_ARB_shader_image_load_store : require\n#define NEXUS_FRAGMENTS\n";
    static final String STORE = ZoneFragmentResolve.LAYOUT + """
        layout(r32ui) coherent uniform uimage2D epochAtlas;
        uniform ivec4 epochListRect;
        uniform int epochOrder, epochBlend;

        ivec2 epochWord(int index) {
            return epochListRect.xy + ivec2(index % epochListRect.z, index / epochListRect.z);
        }

        uint epochPackedColor(vec4 rgba) {
            uvec4 c = uvec4(round(clamp(rgba, 0.0, 1.0) * 255.0));
            return c.x | (c.y << 8u) | (c.z << 16u) | (c.w << 24u);
        }

        // A nonzero key word can be claimed only once. There is no spin lock:
        // if two fragments with different keys race, the loser moves on.
        bool epochClaim(int at, uint key) {
            ivec2 pos = epochWord(at);
            uint found = imageLoad(epochAtlas, pos).r;
            if (found == 0u) found = imageAtomicCompSwap(epochAtlas, pos, 0u, key);
            return found == 0u || found == key;
        }

        void epochOverflow(ivec2 head, EpochList q) {
            uint old = imageAtomicOr(epochAtlas, head, epochMissing(q));
            if ((old >> 16u) == 0u) imageAtomicOr(epochAtlas, epochWord(0), 1u);
        }

        bool epochShare(EpochList q, uint order, uint colorWord, uint z) {
            for (int i = 0; i < q.slots; ++i) {
                int at = q.tile + 1 + 11 * i;
                if (!epochClaim(at, order) || !epochClaim(at+1, colorWord) || !epochClaim(at+2, z)) continue;
                uint seen = imageAtomicOr(epochAtlas, epochWord(at+3+q.maskWord), q.bit);
                if ((seen & q.bit) != 0u) return false;
                if (seen == 0u) imageAtomicOr(epochAtlas, epochWord(q.tile), 1u << uint(i));
                return true;
            }
            return false;
        }

        void epochStore(ivec2 p, vec4 rgba, uint z, bool varyingDepth) {
            // 0 = ordinary straight alpha, 1 = premultiplied, 2..4 = additive.
            if (epochBlend == 0 || epochBlend == 2) rgba.rgb *= rgba.a;
            if (epochBlend == 3) rgba.rgb *= rgba.rgb;
            if (epochBlend >= 2) rgba.a = 0.0;
            uint colorWord = epochPackedColor(rgba);
            if (colorWord == 0u) return;
            ivec2 local = p - epochListRect.xy, extent = epochListRect.zw;
            if (any(lessThan(local, ivec2(0))) || any(greaterThanEqual(local, extent))) return;
            EpochList q = epochList(extent, local);
            ivec2 head = epochWord(q.head);
            if (epochOrder > 16383 || gl_PrimitiveID > 65535 || q.first > q.words) {
                epochOverflow(head,q);
                return;
            }
            uint order = uint(epochOrder) * 65536u + uint(gl_PrimitiveID);
            if (!varyingDepth && epochShare(q,order,colorWord,z)) return;
            // Unrelated keys or repeated hits at one pixel retain their own
            // color, depth, draw order and address. Never approximate a tile.
            ivec2 counter = epochWord(q.bucket + 1);
            // Once full, avoid contending for a counter that can no longer
            // allocate anything. Only the atomic result can grant a node.
            uint offset = imageLoad(epochAtlas, counter).r;
            if (offset * uint(q.buckets) < uint((q.words - q.first) / 4))
                offset = imageAtomicAdd(epochAtlas, counter, 1u);
            uint node = epochSpill(q,offset);
            if (offset >= 65535u || node + 3u >= uint(q.words)) {
                if ((imageLoad(epochAtlas,head).r & epochMissing(q)) == 0u) epochOverflow(head,q);
                return;
            }
            uint prev = imageAtomicExchange(epochAtlas, head, offset + 1u);
            // Keep every concurrent overflow bit. The compositor only reads
            // the completed image after the final image-store barrier.
            uint missing = prev & 0xffff0000u;
            if (missing != 0u) imageAtomicOr(epochAtlas, head, missing);
            prev &= 0xffffu;
            int at = int(node);
            imageStore(epochAtlas, epochWord(at), uvec4(order));
            imageStore(epochAtlas, epochWord(at+1), uvec4(colorWord));
            imageStore(epochAtlas, epochWord(at+2), uvec4(z | (q.id << 24u)));
            imageStore(epochAtlas, epochWord(at+3), uvec4(prev == 0u ? 0u : epochSpill(q,prev-1u)));
        }
        """;

    private ZoneLayerTargets targets;
    private int width, height, draws;
    private Area rect;
    private boolean disabled, sealed;
    private int oldName, oldLevel, oldLayered, oldLayer, oldAccess, oldFormat;

    static boolean supported() {
        var caps = GL.getCapabilities();
        return (caps.OpenGL42 || caps.GL_ARB_shader_image_load_store && caps.GL_ARB_texture_storage)
            && glGetInteger(GL_MAX_FRAGMENT_IMAGE_UNIFORMS) > 0;
    }

    void begin(ZoneLayerTargets targets, int w, int h, Area crop) {
        this.targets = targets;
        width = w;
        height = h;
        rect = !disabled && crop != null && crop.width() * crop.height() >= 64 && supported() ? crop : null;
        draws = 0;
        sealed = false;
    }

    private void ensureAtlas() {
        if (targets.atlasFbo != 0) return;
        int oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D), oldFbo = ZoneNativeTarget.target();
        try {
            targets.atlas = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, targets.atlas);
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width, height);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            if (glGetTexParameteri(GL_TEXTURE_2D, GL_IMAGE_FORMAT_COMPATIBILITY_TYPE) != GL_IMAGE_FORMAT_COMPATIBILITY_BY_SIZE)
                throw new IllegalStateException("RGBA8 atlas does not support R32UI image writes");
            targets.atlasFbo = ZoneOpaquePass.framebuffer(targets.atlas);
        } catch (RuntimeException | LinkageError unsupported) {
            disabled = true;
            rect = null;
            targets.releaseAtlas();
            ZoneRenderSession.diagnostic("zoneFragmentFallback", unsupported.toString());
        } finally {
            glBindTexture(GL_TEXTURE_2D, oldTexture);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldFbo);
        }
    }

    void reject() {
        // A partially captured atlas may immediately be cleared for a batch fallback.
        if (rect != null && draws != 0 && !sealed) glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
        rect = null;
    }

    boolean collecting() { return rect != null && !sealed; }

    // The caller has saved the draw FBO, viewport, scissor, depth test and write masks.
    void draw(ZoneTranslucentShader shader, java.util.function.IntConsumer geometry, int count, int drawTarget, int blend,
              ScissorRect clip) {
        if (!collecting()) return;
        if (!shader.canStore()) { reject(); return; }
        if (draws == 0) {
            ensureAtlas();
            if (rect == null) return;
            // The allocation pool is shared by the whole crop. Only raster
            // coverage is narrowed for a batch, never the word-address space.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.atlasFbo);
            glEnable(GL_SCISSOR_TEST);
            glScissor(rect.left(), height - rect.bottom(), rect.width(), rect.height());
            glColorMaski(0, true, true, true, true);
            try (var stack = MemoryStack.stackPush()) {
                glClearBufferfv(GL_COLOR, 0, stack.floats(0,0,0,0));
            }
            glMemoryBarrier(GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        }
        oldName = glGetIntegeri(GL_IMAGE_BINDING_NAME, UNIT);
        if (oldName != 0) {
            oldLevel = glGetIntegeri(GL_IMAGE_BINDING_LEVEL, UNIT);
            oldLayered = glGetIntegeri(GL_IMAGE_BINDING_LAYERED, UNIT);
            oldLayer = glGetIntegeri(GL_IMAGE_BINDING_LAYER, UNIT);
            oldAccess = glGetIntegeri(GL_IMAGE_BINDING_ACCESS, UNIT);
            oldFormat = glGetIntegeri(GL_IMAGE_BINDING_FORMAT, UNIT);
        }
        boolean stencil = glIsEnabled(GL_STENCIL_TEST);
        try {
            // The compact color targets are half sized. Rasterize the independent
            // list pass on the native grid, with no color, stencil or depth writes.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawTarget);
            glDisable(GL_DEPTH_TEST);
            glDisable(GL_STENCIL_TEST);
            glColorMaski(0, false, false, false, false);
            glColorMaski(1, false, false, false, false);
            glViewport(0, 0, width, height);
            glEnable(GL_SCISSOR_TEST);
            int x = clip == null ? rect.left() : Math.max(rect.left(), clip.left);
            int y = clip == null ? rect.top() : Math.max(rect.top(), clip.top);
            int right = clip == null ? rect.right() : Math.min(rect.right(), clip.right);
            int bottom = clip == null ? rect.bottom() : Math.min(rect.bottom(), clip.bottom);
            glScissor(x, height - bottom, Math.max(0, right - x), Math.max(0, bottom - y));
            glBindImageTexture(UNIT, targets.atlas, 0, false, 0, GL_READ_WRITE, GL_R32UI);
            int first = draws + 1;
            draws += count;
            shader.fragments(UNIT, rect, width, height, first, blend);
            geometry.accept(first);
        } finally {
            if (oldName == 0) glBindImageTexture(UNIT, 0, 0, false, 0, GL_READ_ONLY, GL_R32UI);
            else glBindImageTexture(UNIT, oldName, oldLevel, oldLayered != 0, oldLayer, oldAccess, oldFormat);
            if (stencil) glEnable(GL_STENCIL_TEST);
            shader.layerSize(Math.max(1, width / 2), Math.max(1, height / 2));
        }
    }

    int framebuffer() {
        if (rect == null || draws == 0) return 0;
        if (!sealed) {
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT | GL_TEXTURE_UPDATE_BARRIER_BIT);
            sealed = true;
        }
        return targets.atlasFbo;
    }

    @Override public void close() {
        targets = null;
        rect = null;
        disabled = false;
    }
}
