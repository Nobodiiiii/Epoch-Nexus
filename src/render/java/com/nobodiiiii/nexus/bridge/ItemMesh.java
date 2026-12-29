package com.nobodiiiii.nexus.bridge;

import java.util.*;

/**
 * Static item geometry. No game classes or stack data are needed to replay it.
 * Positions are in item space (the renderer handles centering). UVs are sprite-local,
 * top row first, unlike the bottom-up GUI captures. Matrices are column-major and
 * unmirrored: the receiving renderer applies its own left-hand convention once.
 */
public final class ItemMesh {
    public static final int MAX_EDGE = 128, MAX_SPRITES = 32, MAX_FACES = 1024, MAX_PIXELS = 65536;

    public enum Context {
        GROUND, FIRST_PERSON_LEFT_HAND, FIRST_PERSON_RIGHT_HAND,
        THIRD_PERSON_LEFT_HAND, THIRD_PERSON_RIGHT_HAND, FIXED;

        public static Context of(String name) {
            return BY_NAME.get(name);
        }

        private static final Map<String,Context> BY_NAME = new HashMap<>();
        static { for (Context context : values()) BY_NAME.put(context.name(), context); }
    }

    public final boolean gui3d;
    public final Face[] faces;
    private final float[][] transforms;

    ItemMesh(boolean gui3d, float[][] transforms, Face[] faces) {
        require(faces.length > 0 && faces.length <= MAX_FACES);
        for (float[] m : transforms) {
            require(m.length == 16 && m[3] == 0 && m[7] == 0 && m[11] == 0 && m[15] == 1);
            for (float v : m) require(Math.abs(v) <= 32);
        }
        this.gui3d = gui3d;
        this.transforms = transforms;
        this.faces = faces;
    }

    public float[] transform(Context context) { return transforms[context.ordinal()]; }

    /** Inverse transpose with the uniform scale removed, as in the native pose stack. */
    public float[] normal(Context context) {
        float[] m = transform(context);
        float[] n = new float[9];
        for (int i=0; i<3; i++) {
            int a = ((i+1)%3)*4, b = ((i+2)%3)*4;
            n[3*i] = m[a+1]*m[b+2]-m[a+2]*m[b+1];
            n[3*i+1] = m[a+2]*m[b]-m[a]*m[b+2];
            n[3*i+2] = m[a]*m[b+1]-m[a+1]*m[b];
        }
        float det = m[0]*n[0]+m[1]*n[1]+m[2]*n[2];
        if (Math.abs(det) < 1e-12f) return new float[]{1,0,0,0,1,0,0,0,1};
        float factor = (float)Math.cbrt(Math.abs(det))/det;
        for (int i=0; i<9; i++) n[i] *= factor;
        return n;
    }

    public float groundScale() {
        float[] m = transform(Context.GROUND);
        return (float)Math.sqrt(m[4]*m[4] + m[5]*m[5] + m[6]*m[6]);
    }

    public static final class Face {
        public final int sprite;
        public final float[] vertices; // x y z u v, four times
        public final int[] colors;     // four packed ABGR values
        public final float nx, ny, nz;

        Face(int sprite, float[] vertices, int[] colors) {
            require(sprite >= 0 && sprite < MAX_SPRITES && vertices.length == 20 && colors.length == 4);
            // Baked UVs can extend past a sprite. The destination atlas clamps them to its own slot.
            for (int i=0; i<20; i++) {
                float f = vertices[i];
                require(i%5 < 3 ? Math.abs(f) <= 32 : Float.isFinite(f));
            }
            this.sprite = sprite;
            this.vertices = vertices;
            this.colors = colors;
            // Diagonals also work for triangles encoded with a repeated fourth vertex.
            float ax = vertices[10]-vertices[0], ay = vertices[11]-vertices[1], az = vertices[12]-vertices[2];
            float bx = vertices[15]-vertices[5], by = vertices[16]-vertices[6], bz = vertices[17]-vertices[7];
            float x = ay*bz-az*by, y = az*bx-ax*bz, z = ax*by-ay*bx;
            float length = (float)Math.sqrt(x*x+y*y+z*z);
            nx = length > 0 ? x/length : 0;
            ny = length > 0 ? y/length : 1;
            nz = length > 0 ? z/length : 0;
        }
    }

    // Pixels only live during capture, asynchronous I/O and atlas upload.
    public record Sprite(int width, int height, byte[] rgba) {
        public Sprite {
            require(width > 0 && width <= MAX_EDGE && height > 0 && height <= MAX_EDGE
                && rgba.length == width*height*4);
        }
    }
    public record Snapshot(ItemMesh mesh, Sprite[] sprites) {}

    @FunctionalInterface public interface Pixels { int abgr(int x, int y); }

    public static final class Builder {
        private final boolean gui3d;
        private final float[][] transforms = new float[Context.values().length][];
        private final List<Face> faces = new ArrayList<>();
        private final Map<Object,Integer> atlas = new IdentityHashMap<>();
        private final List<Sprite> sprites = new ArrayList<>();
        private int pixels;

        public Builder(boolean gui3d) { this.gui3d = gui3d; }

        public void transform(Context context, float[] matrix) {
            transforms[context.ordinal()] = matrix;
        }

        public int spriteIndex(Object token) { return atlas.getOrDefault(token,-1); }

        public int sprite(Object token, int width, int height, Pixels source) {
            Integer known = atlas.get(token);
            if (known != null) return known;
            require(width > 0 && height > 0 && width <= 32768 && height <= 32768 && sprites.size() < MAX_SPRITES);
            int w = Math.min(width, MAX_EDGE), h = Math.min(height, MAX_EDGE);
            pixels += w*h;
            require(pixels <= MAX_PIXELS);
            byte[] rgba = new byte[w*h*4];
            int at = 0;
            for (int y=0; y<h; y++) for (int x=0; x<w; x++) {
                int c = source.abgr((2*x+1)*width/(2*w), (2*y+1)*height/(2*h));
                rgba[at++] = (byte)c;
                rgba[at++] = (byte)(c>>8);
                rgba[at++] = (byte)(c>>16);
                rgba[at++] = (byte)(c>>24);
            }
            int index = sprites.size();
            sprites.add(new Sprite(w,h,rgba));
            atlas.put(token,index);
            return index;
        }

        public int argbSprite(Object token, int width, int height, int[] argb) {
            require(argb.length == (long)width*height);
            return sprite(token,width,height,(x,y) -> {
                int c = argb[y*width+x];
                return (c & 0xff00ff00) | (c >> 16 & 255) | (c & 255) << 16;
            });
        }

        /** Standard baked item layout: XYZ, packed vertex color, UV0 and optional extra data. */
        public void baked(int sprite, int[] data, float u0, float u1, float v0, float v1, int rgb) {
            require(data.length % 4 == 0 && data.length >= 24 && u0 != u1 && v0 != v1);
            float[] points = new float[20];
            int[] colors = new int[4];
            for (int i=0; i<4; ++i) {
                int at = i*(data.length/4);
                for (int k=0; k<3; ++k) points[i*5+k] = Float.intBitsToFloat(data[at+k]);
                points[i*5+3] = (Float.intBitsToFloat(data[at+4])-u0)/(u1-u0);
                points[i*5+4] = (Float.intBitsToFloat(data[at+5])-v0)/(v1-v0);
                colors[i] = tint(data[at+3],rgb);
            }
            face(sprite,points,colors);
        }

        public void face(int sprite, float[] vertices, int rgb) {
            int c = tint(-1,rgb);
            face(sprite,vertices,new int[]{c,c,c,c});
        }

        private void face(int sprite, float[] vertices, int[] colors) {
            require(sprite < sprites.size() && faces.size() < MAX_FACES);
            faces.add(new Face(sprite,vertices,colors));
        }

        public Snapshot build() {
            if (faces.isEmpty()) return null;
            for (int i=0; i<transforms.length; i++) if (transforms[i] == null)
                transforms[i] = new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
            return new Snapshot(new ItemMesh(gui3d,transforms,faces.toArray(new Face[0])),sprites.toArray(new Sprite[0]));
        }
    }

    private static int tint(int abgr, int rgb) {
        int r = (abgr & 255) * (rgb >> 16 & 255) / 255;
        int g = (abgr >> 8 & 255) * (rgb >> 8 & 255) / 255;
        int b = (abgr >> 16 & 255) * (rgb & 255) / 255;
        return (abgr & 0xff000000) | b << 16 | g << 8 | r;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Unsupported item mesh");
    }
}
