package com.nobodiiiii.nexus.bridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Camera-relative alpha quads. Emit runs by adjacent texture without changing the depth order. */
public final class AppearanceQueue<T> {
    public static final class Quad<T> {
        public final T texture;
        public final float[] vertices;
        public final int color,alpha,light;
        private double distance;

        Quad(T texture,float[] model,double x,double y,double z,int color,int alpha,int light) {
            this.texture=texture; this.color=color; this.alpha=alpha; this.light=light;
            vertices=model.clone();
            for(int i=0;i<20;i+=5) {
                vertices[i]+=x; vertices[i+1]+=y; vertices[i+2]+=z;
            }
        }
    }
    private final List<Quad<T>> faces=new ArrayList<>();

    public static final class Emitter<T> {
        private final float[] vertices=new float[20];
        private int at;

        public void vertex(AppearanceQueue<T> queue,T texture,double ox,double oy,double oz,
                           float x,float y,float z,float u,float v,int color,int alpha,int light) {
            vertices[at++]=x; vertices[at++]=y; vertices[at++]=z; vertices[at++]=u; vertices[at++]=v;
            if(at==20) {
                queue.add(texture,vertices,ox,oy,oz,color,alpha,light);
                at=0;
            }
        }
    }

    public void add(T texture,float[] vertices,double x,double y,double z,int color,int alpha,int light) {
        faces.add(new Quad<>(texture,vertices,x,y,z,color,alpha,light));
    }

    public boolean isEmpty() { return faces.isEmpty(); }
    public void clear() { faces.clear(); }

    public void draw(Consumer<T> begin,BiConsumer<T,Quad<T>> vertex,Runnable end) {
        draw(0,0,0,begin,vertex,end);
    }

    public void draw(double x,double y,double z,Consumer<T> begin,BiConsumer<T,Quad<T>> vertex,Runnable end) {
        for(Quad<T> face:faces) face.distance=AppearanceOrder.distance(face.vertices,0,5,3,-x,-y,-z);
        AppearanceOrder.farToNear(faces,face->face.distance);
        T active=null;
        try {
            for(Quad<T> face:faces) {
                if(!Objects.equals(active,face.texture)) {
                    if(active!=null) {
                        active=null;
                        end.run();
                    }
                    begin.accept(face.texture);
                    active=face.texture;
                }
                vertex.accept(active,face);
            }
        } finally {
            try { if(active!=null) end.run(); }
            finally { clear(); }
        }
    }
}
