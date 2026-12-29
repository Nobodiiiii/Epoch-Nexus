package com.nobodiiiii.nexus.zone;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Column-major copies of the transforms consumed by the native terrain and entity passes. */
public final class ZoneViewTransform {
    private final float[] projection, view, normal;
    private final double[] clip, inverse;

    public ZoneViewTransform(float[] projection, float[] view, float[] normal) {
        this(projection, view, normal, null);
    }

    private ZoneViewTransform(float[] projection, float[] view, float[] normal, ByteBuffer input) {
        this.projection = checked(projection, 16, input);
        this.view = checked(view, 16, input);
        this.normal = checked(normal, 9, input);
        clip = new double[16];
        for (int column = 0; column < 4; column++) for (int row = 0; row < 4; row++)
            for (int k = 0; k < 4; k++) clip[column * 4 + row] += (double) this.projection[k * 4 + row] * this.view[column * 4 + k];
        inverse = invert(clip);
    }

    /** The fast camera transport owns the buffer, never the transform's arrays. */
    public static ZoneViewTransform read(ByteBuffer input) {
        return new ZoneViewTransform(null, null, null, java.util.Objects.requireNonNull(input));
    }

    public void write(ByteBuffer output) {
        for (float v : projection) output.putFloat(v);
        for (float v : view) output.putFloat(v);
        for (float v : normal) output.putFloat(v);
    }

    public float[] projection() { return projection.clone(); }
    public float[] view() { return view.clone(); }
    public float[] normal() { return normal.clone(); }
    public float[] viewProjection() { return floats(clip); }
    public float[] inverseViewProjection() { return floats(inverse); }

    // Projects a direction from the optical eye to (u * eyeZ, v * eyeZ, eyeZ), with GL's bottom-left origin.
    float[] rayProjection() {
        float[] result = new float[9];
        for (int axis = 0; axis < 3; axis++) {
            double z = clip[axis * 4 + 3];
            result[axis * 3] = (float) ((clip[axis * 4] + z) * 0.5);
            result[axis * 3 + 1] = (float) ((clip[axis * 4 + 1] + z) * 0.5);
            result[axis * 3 + 2] = (float) z;
        }
        return result;
    }

    public boolean sameProjection(ZoneViewTransform other) {
        return other != null && Arrays.equals(projection, other.projection) && Arrays.equals(view, other.view);
    }

    double[] clip(double x, double y, double z) { return multiply(clip, x, y, z, 1); }

    void clip(double x,double y,double z,double[] output) {
        for (int row=0;row<4;row++) output[row] = clip[row]*x + clip[4+row]*y + clip[8+row]*z + clip[12+row];
    }

    public ZoneCameraMath.Vec3 eye() {
        double[] point = multiply(inverse, 0, 0, 1, 0);
        return new ZoneCameraMath.Vec3(point[0] / point[3], point[1] / point[3], point[2] / point[3]);
    }

    ZoneCameraMath.Vec3 corner(double x, double y, double z) {
        double[] point = multiply(inverse, x, y, z, 1);
        if (!(point[3] > 0)) return null;
        return new ZoneCameraMath.Vec3(point[0] / point[3], point[1] / point[3], point[2] / point[3]);
    }

    ZoneCameraMath.Vec3 ray(double x, double y, double near, double far) {
        double[] direction = multiply(inverse, x, y, (far + near) / (far - near), 1);
        return new ZoneCameraMath.Vec3(direction[0], direction[1], direction[2]);
    }

    private static float[] checked(float[] source, int size, ByteBuffer input) {
        if (input != null) source = new float[size];
        else {
            if (source.length != size) throw new IllegalArgumentException("Invalid native view matrix");
            source = source.clone();
        }
        for (int i = 0; i < size; i++) {
            if (input != null) source[i] = input.getFloat();
            if (!Float.isFinite(source[i])) throw new IllegalArgumentException("Invalid native view matrix");
        }
        return source;
    }

    private static float[] floats(double[] matrix) {
        float[] result = new float[matrix.length];
        for (int i = 0; i < matrix.length; i++) result[i] = (float) matrix[i];
        return result;
    }

    private static double[] multiply(double[] matrix, double x, double y, double z, double w) {
        double[] result = new double[4];
        for (int row = 0; row < 4; row++)
            result[row] = matrix[row] * x + matrix[4 + row] * y + matrix[8 + row] * z + matrix[12 + row] * w;
        return result;
    }

    private static double[] invert(double[] matrix) {
        double[][] working = new double[4][8];
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) working[r][c] = matrix[4 * c + r];
            working[r][r + 4] = 1;
        }
        for (int c = 0; c < 4; c++) {
            int pivot = c;
            for (int r = c + 1; r < 4; r++) if (Math.abs(working[r][c]) > Math.abs(working[pivot][c])) pivot = r;
            double[] swap = working[pivot];
            working[pivot] = working[c];
            working[c] = swap;
            double divisor = swap[c];
            if (Math.abs(divisor) < 1e-12) throw new IllegalArgumentException("Singular native view matrix");
            for (int i = 0; i < 8; i++) swap[i] /= divisor;
            for (int r = 0; r < 4; r++) {
                if (r == c) continue;
                double scale = working[r][c];
                for (int i = 0; i < 8; i++) working[r][i] -= scale * swap[i];
            }
        }
        double[] result = new double[16];
        for (int r = 0; r < 4; r++) for (int c = 0; c < 4; c++) result[4 * c + r] = working[r][c + 4];
        return result;
    }
}
