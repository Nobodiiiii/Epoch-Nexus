package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;

import static org.lwjgl.opengl.GL32C.*;

/** A local back-buffer clear and a small cached label. Never writes to a game or transport texture. */
final class ZoneBackground implements AutoCloseable {
    private int texture, framebuffer, width, height;
    private String message;
    private long lastEpoch = -1, lastFocusedEpoch = -1;

    // Black-backed notices are real window draws even though they cannot certify a landing.
    void recordCover(String key, ZoneFrameSync sync) {
        if (!Features.FULLSCREEN_PROBE || sync == null || !GpuBridgeLoader.available()) return;
        var config = sync.config();
        var status = sync.localWindow();
        if (config == null || status == null || status.window() == null) return;
        long epoch = config.epoch();
        if (lastFocusedEpoch == epoch || lastEpoch == epoch && !status.window().foreground()) return;
        var info = NativeGpuBridge.windowInfo();
        if (info == null) return;
        lastEpoch = epoch;
        if (info.foreground()) lastFocusedEpoch = epoch;
        ZoneRenderSession.diagnostic(key, java.util.Map.of("epoch", epoch, "atMs", System.currentTimeMillis(),
            "foreground", info.foreground(), "visible", info.visible()));
    }

    void draw(int target, int w, int h, String text) {
        int draw = ZoneNativeTarget.target(), read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        boolean clip = GL11.glIsEnabled(GL_SCISSOR_TEST);
        try (var scratch = RenderScratch.open()) {
            var mask = scratch.malloc(4);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 0, mask);
            try {
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                if (clip) GL11.glDisable(GL_SCISSOR_TEST);
                GL30.glColorMaski(0, true, true, true, true);
                RenderGl.api.clear(GL_COLOR, scratch.mallocFloat(4).put(0, 0).put(1, 0).put(2, 0).put(3, 1));
                if (w < 1 || h < 1 || text == null) return;
                if (!text.equals(message)) label(text);
                if (framebuffer == 0) return;
                double scale = Math.min(Math.max(.5, h / 1800.0), Math.min(1, .9 * w / width));
                int dx = (int)Math.round(width * scale), dy = (int)Math.round(height * scale);
                int left = (w - dx) / 2, bottom = (h - dy) / 2;
                GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
                GL30.glBlitFramebuffer(0, height, width, 0, left, bottom, left + dx, bottom + dy, GL_COLOR_BUFFER_BIT, GL_LINEAR);
            } finally {
                GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                GL30.glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                if (clip) GL11.glEnable(GL_SCISSOR_TEST);
            }
        }
    }

    // No Screen, GUI projection or Minecraft font state is needed at swap time.
    private void label(String text) {
        close();
        message = text;
        try {
            var image = new BufferedImage(1536, 56, BufferedImage.TYPE_INT_RGB);
            var g = image.createGraphics();
            try {
                var font = new Font(Font.SANS_SERIF, Font.PLAIN, 32);
                if (font.canDisplayUpTo(text) >= 0) text = "Background instance. Use the other Minecraft window.";
                g.setFont(font);
                g.setColor(new Color(0xdddddd));
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                var metrics = g.getFontMetrics();
                width = Math.min(image.getWidth(), metrics.stringWidth(text) + 8);
                height = image.getHeight();
                g.drawString(text, 4, (height + metrics.getAscent() - metrics.getDescent()) / 2);
            } finally {
                g.dispose();
            }
            var pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder());
            pixels.asIntBuffer().put(image.getRGB(0, 0, width, height, null, 0, width));
            upload(pixels);
        } catch (RuntimeException | LinkageError | java.awt.AWTError failure) {
            // A missing font provider must never expose the observer's render.
            ZoneRenderSession.diagnostic("zoneBackgroundLabelError", failure.toString());
        }
    }

    private void upload(ByteBuffer pixels) {
        int bound = GL11.glGetInteger(GL_TEXTURE_BINDING_2D);
        int unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int row = GL11.glGetInteger(GL_UNPACK_ROW_LENGTH), align = GL11.glGetInteger(GL_UNPACK_ALIGNMENT);
        int x = GL11.glGetInteger(GL_UNPACK_SKIP_PIXELS), y = GL11.glGetInteger(GL_UNPACK_SKIP_ROWS);
        try {
            GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            GL11.glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            GL11.glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            texture = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
            GL11.glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_BGRA, GL_UNSIGNED_BYTE, pixels);
            framebuffer = ZoneOpaquePass.framebuffer(texture);
        } finally {
            GL11.glBindTexture(GL_TEXTURE_2D, bound);
            GL11.glPixelStorei(GL_UNPACK_ROW_LENGTH, row);
            GL11.glPixelStorei(GL_UNPACK_ALIGNMENT, align);
            GL11.glPixelStorei(GL_UNPACK_SKIP_PIXELS, x);
            GL11.glPixelStorei(GL_UNPACK_SKIP_ROWS, y);
            GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        }
    }

    @Override public void close() {
        if (framebuffer != 0) GL30.glDeleteFramebuffers(framebuffer);
        if (texture != 0) GL11.glDeleteTextures(texture);
        texture = framebuffer = 0;
        message = null;
    }
}
