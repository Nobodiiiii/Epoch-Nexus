package com.nobodiiiii.nexus;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import static org.lwjgl.opengl.GL32C.*;

/** The transparent attachments have exactly the lifetime of their opaque view.
 * A delayed composition can still sample them after the next view has started. */
final class ZoneLayerTargets implements AutoCloseable {
    final int[] colors = new int[2], depths = new int[2], framebuffers = new int[2];
    final int[] particleDepths = new int[2];
    int atlas, atlasFbo;
    private int width, height;

    boolean matches(int w, int h) { return w == width && h == height; }

    // The caller preserves framebuffer, unpack buffer and texture bindings.
    void ensure(int w, int h) {
        if (w == width && h == height) return;
        close();
        try {
            int halfW = Math.max(1, w / 2), halfH = Math.max(1, h / 2);
            for (int i = 0; i < 2; i++) {
                colors[i] = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, halfW, halfH);
                depths[i] = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, halfW, halfH);
                framebuffers[i] = ZoneOpaquePass.framebuffer(colors[i]);
                GL30.glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, depths[i], 0);
                GL20.glDrawBuffers(RenderScratch.ints(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1));
                ZoneNativeTarget.checkFbo();
            }
            width = w;
            height = h;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    void releaseAtlas() {
        if (atlasFbo != 0) GL30.glDeleteFramebuffers(atlasFbo);
        if (atlas != 0) GL11.glDeleteTextures(atlas);
        atlasFbo = atlas = 0;
    }

    @Override public void close() {
        releaseAtlas();
        for (int i = 0; i < 2; i++) {
            if (framebuffers[i] != 0) GL30.glDeleteFramebuffers(framebuffers[i]);
            if (colors[i] != 0) GL11.glDeleteTextures(colors[i]);
            if (depths[i] != 0) GL11.glDeleteTextures(depths[i]);
            if (particleDepths[i] != 0) GL11.glDeleteTextures(particleDepths[i]);
            framebuffers[i] = colors[i] = depths[i] = particleDepths[i] = 0;
        }
        width = height = 0;
    }
}
