package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;

import static org.lwjgl.opengl.GL32C.*;

/** A texture-backed copy matching the current native depth format, including Forge's packed stencil. */
final class ZoneNativeTarget implements AutoCloseable {
    private final boolean depthOnly;
    private int capture, color, depth, depthFormat, width, height;

    ZoneNativeTarget() { this(false); }
    ZoneNativeTarget(boolean depthOnly) { this.depthOnly = depthOnly; }

    int framebuffer() { return capture; }
    int color() { return color; }
    int depth() { return depth; }

    static int target() { return GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING); }

    static void restore(int name, boolean enabled) {
        if (enabled) GL11.glEnable(name);
        else GL11.glDisable(name);
    }

    /** Restore the full, paired world before the current hand and UI pass. Never copy stencil. */
    void present(int fbo) {
        if (capture == 0 || depthOnly || fbo == capture) throw new IllegalStateException("Invalid paired world");
        int read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING), draw = target();
        boolean clip = GL11.glIsEnabled(GL_SCISSOR_TEST), srgb = GL11.glIsEnabled(GL_FRAMEBUFFER_SRGB);
        try {
            GL11.glDisable(GL_SCISSOR_TEST);
            GL11.glDisable(GL_FRAMEBUFFER_SRGB);
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, capture);
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
            GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height,
                GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT, GL_NEAREST);
        } finally {
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            restore(GL_SCISSOR_TEST, clip);
            restore(GL_FRAMEBUFFER_SRGB, srgb);
        }
    }

    private static int attachment(int fbo, int attachment, int property) {
        if (fbo == 0) return 0;
        return GL30.glGetFramebufferAttachmentParameteri(GL_READ_FRAMEBUFFER, attachment, property);
    }

    private static int depthFormat(int fbo) {
        int bits = fbo == 0 ? GL11.glGetInteger(GL11.GL_DEPTH_BITS)
            : attachment(fbo, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_DEPTH_SIZE);
        int stencil = fbo == 0 ? GL11.glGetInteger(GL11.GL_STENCIL_BITS)
            : attachment(fbo, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_STENCIL_SIZE);
        if (bits == 0) throw new IllegalStateException("The active world target has no depth attachment");
        if (stencil != 0) return bits > 24 ? GL_DEPTH32F_STENCIL8 : GL_DEPTH24_STENCIL8;
        if (bits <= 16) return GL_DEPTH_COMPONENT16;
        if (bits <= 24) return GL_DEPTH_COMPONENT24;
        return fbo != 0 && attachment(fbo, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_COMPONENT_TYPE) == GL_FLOAT
            ? GL_DEPTH_COMPONENT32F : GL_DEPTH_COMPONENT32;
    }

    private void ensure(int w, int h, int format) {
        if (capture != 0 && w == width && h == height && format == depthFormat) return;
        close();
        width = w;
        height = h;
        depthFormat = format;
        boolean packed = format == GL_DEPTH24_STENCIL8 || format == GL_DEPTH32F_STENCIL8;
        int type = format == GL_DEPTH24_STENCIL8 ? GL_UNSIGNED_INT_24_8 :
            format == GL_DEPTH32F_STENCIL8 ? GL_FLOAT_32_UNSIGNED_INT_24_8_REV : GL_FLOAT;
        depth = ZoneOpaquePass.texture(format, packed ? GL_DEPTH_STENCIL : GL_DEPTH_COMPONENT, type, w, h);
        if (depthOnly) {
            int read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            capture = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL_FRAMEBUFFER, capture);
            GL11.glDrawBuffer(GL_NONE);
            GL11.glReadBuffer(GL_NONE);
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        } else {
            color = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
            capture = ZoneOpaquePass.framebuffer(color);
        }
        GL30.glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, packed ? GL_DEPTH_STENCIL_ATTACHMENT : GL_DEPTH_ATTACHMENT,
            GL_TEXTURE_2D, depth, 0);
        checkFbo();
    }

    // Caller owns the draw framebuffer and active texture unit.
    void bindDepth(int w, int h) {
        if (!depthOnly) throw new IllegalStateException("Expected a depth-only target");
        if (capture == 0 || width != w || height != h || depthFormat != GL_DEPTH_COMPONENT32F) {
            int unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            try {
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                ensure(w, h, GL_DEPTH_COMPONENT32F);
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            } finally { GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack); }
        }
        GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, capture);
    }

    static void checkFbo() {
        if (GL30.glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("Incomplete native framebuffer");
    }

    private static void blit(Area area, int h, int mask) {
        int x = area.left(), y = h - area.bottom(), right = area.right(), top = h - area.top();
        GL30.glBlitFramebuffer(x, y, right, top, x, y, right, top, mask, GL_NEAREST);
    }

    /** The color and depth can originate from textures, D24 or D24S8 renderbuffers or the window itself. */
    ZoneOpaquePass.Source snapshot(int fbo, int w, int h, Area area, boolean withColor) {
        int read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING), draw = target();
        boolean clip = GL11.glIsEnabled(GL_SCISSOR_TEST), srgb = GL11.glIsEnabled(GL_FRAMEBUFFER_SRGB);
        try {
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
            int format = depthFormat(fbo);
            if (capture == 0 || w != width || h != height || depthFormat != format) {
                int texture = GL11.glGetInteger(GL_TEXTURE_BINDING_2D), unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
                try {
                    GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                    ensure(w, h, format);
                } finally {
                    GL11.glBindTexture(GL_TEXTURE_2D, texture);
                    GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                }
            }
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, capture);
            GL11.glDisable(GL_SCISSOR_TEST);
            GL11.glDisable(GL_FRAMEBUFFER_SRGB);
            if (withColor) {
                int buffer = GL11.glGetInteger(GL_READ_BUFFER), source = fbo == 0 ? GL_BACK : GL_COLOR_ATTACHMENT0;
                try {
                    if (buffer != source) GL11.glReadBuffer(source);
                    blit(area, h, GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT);
                } finally { if (buffer != source) GL11.glReadBuffer(buffer); }
            } else blit(area, h, GL_DEPTH_BUFFER_BIT);
        } finally {
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            restore(GL_SCISSOR_TEST, clip);
            restore(GL_FRAMEBUFFER_SRGB, srgb);
        }
        return new ZoneOpaquePass.Source(color, depth, width, height);
    }

    /** Reuse the snapshot as a transparent target while retaining the native opaque depth test. */
    void clearColor() {
        boolean clip = GL11.glIsEnabled(GL_SCISSOR_TEST);
        try (var stack = RenderScratch.open()) {
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, capture);
            GL11.glDisable(GL_SCISSOR_TEST);
            RenderGl.api.clear(GL_COLOR, stack.mallocFloat(4).put(0).put(0).put(0).put(0).flip());
        } finally {
            restore(GL_SCISSOR_TEST, clip);
        }
    }

    @Override public void close() {
        if (capture != 0) GL30.glDeleteFramebuffers(capture);
        if (color != 0) GL11.glDeleteTextures(color);
        if (depth != 0) GL11.glDeleteTextures(depth);
        capture = color = depth = 0;
    }
}
