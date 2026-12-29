package com.nobodiiiii.nexus.protocol;

import java.util.Objects;

/** Describes the viewport and the ordered pixel planes for a half-open crop. */
public final class FrameLayout {
    public static final int MAX_DIMENSION = 8192, MAX_PLANES = 4;
    // Four planes at the same pixel limit as the previous 102 MiB, three-plane SCENE.
    public static final int MAX_FRAME_BYTES = 136 * 1024 * 1024;

    public enum Format {
        RGBA8(1), R32F(2);

        final int code;
        Format(int code) { this.code = code; }

        static Format read(int code) {
            for (Format format : values()) if (format.code == code) return format;
            throw new IllegalArgumentException("Unknown frame plane format");
        }
    }

    public enum ColorSpace {
        UNSPECIFIED(0), LINEAR(1), SRGB(2),
        /** Linear SCENE with an ownership bit in the packed translucent-depth metadata. */
        LINEAR_OWNED_DEPTH(3),
        /** Plane 3 contains the sparse, per-pixel transparent fragment lists for this crop. */
        LINEAR_FRAGMENTS(4);

        final int code;
        ColorSpace(int code) { this.code = code; }

        static ColorSpace read(int code) {
            for (ColorSpace colorSpace : values()) if (colorSpace.code == code) return colorSpace;
            throw new IllegalArgumentException("Unknown frame color space");
        }
    }

    public final int width, height, left, top, right, bottom;
    public final ColorSpace colorSpace;
    private final Format[] formats;

    public FrameLayout(int width, int height, int left, int top, int right, int bottom,
                       ColorSpace colorSpace, Format... formats) {
        requireViewport(width, height);
        if (left < 0 || top < 0 || right <= left || bottom <= top || right > width || bottom > height)
            throw new IllegalArgumentException("Frame crop exceeds the viewport");
        requirePlanes(formats.length);
        this.width = width;
        this.height = height;
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
        this.colorSpace = Objects.requireNonNull(colorSpace);
        this.formats = formats.clone();
        for (Format format : this.formats) Objects.requireNonNull(format);
    }

    public int planeCount() { return formats.length; }
    public Format format(int plane) { return formats[plane]; }
    public int payloadBytes() { return pixelBytes(right - left, bottom - top, planeCount()); }

    public static void requireViewport(int width, int height) {
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION)
            throw new IllegalArgumentException("Invalid frame viewport");
    }

    /** All version 1 planes have four bytes per pixel. */
    public static int pixelBytes(int width, int height, int planes) {
        requirePlanes(planes);
        return Math.multiplyExact(Math.multiplyExact(width, height), 4 * planes);
    }

    private static void requirePlanes(int planes) {
        if (planes < 1 || planes > MAX_PLANES) throw new IllegalArgumentException("Invalid frame plane count");
    }
}
