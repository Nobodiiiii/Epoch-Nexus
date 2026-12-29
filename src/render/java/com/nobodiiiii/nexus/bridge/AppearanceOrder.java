package com.nobodiiiii.nexus.bridge;

import java.util.Comparator;
import java.util.List;
import java.util.function.ToDoubleFunction;

/** Distance ordering shared by detached portal quads and camera-relative placeholder quads. */
public final class AppearanceOrder {
    private AppearanceOrder() {}

    static double distance(float[] v,int offset,int stride,int fourth,double x,double y,double z) {
        double dx=x+center(v,offset,stride,fourth);
        double dy=y+center(v,offset+1,stride,fourth);
        double dz=z+center(v,offset+2,stride,fourth);
        return dx*dx+dy*dy+dz*dz;
    }

    private static double center(float[] v,int i,int stride,int fourth) {
        return (v[i]+v[i+stride]+v[i+2*stride]+v[i+fourth*stride])*.25;
    }

    public static <T> void farToNear(List<T> faces,ToDoubleFunction<T> distance) {
        faces.sort(Comparator.comparingDouble(distance).reversed());
    }
}
