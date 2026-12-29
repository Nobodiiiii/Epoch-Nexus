package com.nobodiiiii.nexus;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

import static org.lwjgl.opengl.GL30.*;

/** Identity of the already-composited incoming fullscreen frame, valid for one swap only. */
record ZoneLandingFrame(int framebuffer, int texture, int width, int height) {
    boolean matches(int currentFbo, int currentTexture, int viewWidth, int viewHeight, int windowWidth, int windowHeight) {
        return framebuffer > 0 && texture > 0 && width > 0 && height > 0
            && framebuffer == currentFbo && texture == currentTexture
            && width == viewWidth && height == viewHeight && width == windowWidth && height == windowHeight;
    }

    void copyTo(int target) {
        int read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        int draw = GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        boolean clipped = GL11.glIsEnabled(GL_SCISSOR_TEST);
        boolean srgb = GL11.glIsEnabled(GL_FRAMEBUFFER_SRGB);
        try {
            if (clipped) GL11.glDisable(GL_SCISSOR_TEST);
            if (srgb) GL11.glDisable(GL_FRAMEBUFFER_SRGB);
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
            GL30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        } finally {
            GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
            if (clipped) GL11.glEnable(GL_SCISSOR_TEST);
            if (srgb) GL11.glEnable(GL_FRAMEBUFFER_SRGB);
        }
    }
}
