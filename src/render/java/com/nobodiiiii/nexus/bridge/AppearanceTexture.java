package com.nobodiiiii.nexus.bridge;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/** Unmodified source pixels, shared by the ordinary renderer and the slice atlas. */
public final class AppearanceTexture {
    public final int width, height;
    public final boolean translucent, cutout;
    private final int[] argb;

    public AppearanceTexture(byte[] png) throws IOException {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        if (image == null || image.getWidth() > 4096 || image.getHeight() > 4096)
            throw new IOException("Invalid appearance image");
        width = image.getWidth();
        height = image.getHeight();
        argb = image.getRGB(0, 0, width, height, null, 0, width);
        boolean partial = false, transparent = false;
        for (int pixel : argb) {
            int alpha = pixel >>> 24;
            if (alpha != 0 && alpha != 255) partial = true;
            if (alpha != 255) transparent = true;
        }
        translucent = partial;
        cutout = transparent;
    }

    public int argb(int x, int y) { return argb[y * width + x]; }

    public int abgr(int x, int y) {
        int pixel = argb(x, y);
        return (pixel & 0xff00ff00) | (pixel >>> 16 & 255) | (pixel & 255) << 16;
    }

    public void copyTo(int[] pixels) {
        System.arraycopy(argb, 0, pixels, 0, argb.length);
    }
}
