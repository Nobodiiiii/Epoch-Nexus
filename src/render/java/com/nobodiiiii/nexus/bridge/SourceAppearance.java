package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Geometry shared by the native material exporters. */
final class SourceAppearance {
    private SourceAppearance() {}
    static Appearance.Face face(String side,float[] a,float[] b) throws IOException {
        float x=a[0]/16,y=a[1]/16,z=a[2]/16,X=b[0]/16,Y=b[1]/16,Z=b[2]/16;float[] points;Appearance.Face f=new Appearance.Face();
        switch(side){case "west":points=new float[]{x,Y,z,x,y,z,x,y,Z,x,Y,Z};f.nx=-1;break;case "east":points=new float[]{X,Y,Z,X,y,Z,X,y,z,X,Y,z};f.nx=1;break;case "down":points=new float[]{x,y,Z,x,y,z,X,y,z,X,y,Z};f.ny=-1;break;case "up":points=new float[]{x,Y,z,x,Y,Z,X,Y,Z,X,Y,z};f.ny=1;break;case "north":points=new float[]{X,Y,z,X,y,z,x,y,z,x,Y,z};f.nz=-1;break;case "south":points=new float[]{x,Y,Z,x,y,Z,X,y,Z,X,Y,Z};f.nz=1;break;default:throw new IOException("Unknown model face");}
        for(int i=0;i<4;i++)System.arraycopy(points,i*3,f.vertices,i*5,3);return f;
    }
    static void transform(Appearance.Face face,String axis,float degrees,float[] origin,boolean rescale) throws IOException {
        int fixed="xyz".indexOf(axis);if(fixed<0)throw new IOException("Invalid rotation axis");if(degrees==0)return;
        int u=(fixed+1)%3,v=(fixed+2)%3;double radians=Math.toRadians(degrees),c=Math.cos(radians),s=Math.sin(radians),scale=rescale?1/Math.abs(c):1;
        for(int i=0;i<4;i++){float[] p=face.vertices;double a=p[i*5+u]-origin[u]/16,b=p[i*5+v]-origin[v]/16;p[i*5+u]=(float)((a*c-b*s)*scale+origin[u]/16);p[i*5+v]=(float)((a*s+b*c)*scale+origin[v]/16);}
        float[] n={face.nx,face.ny,face.nz};double a=n[u],b=n[v];n[u]=(float)(a*c-b*s);n[v]=(float)(a*s+b*c);face.nx=n[0];face.ny=n[1];face.nz=n[2];
    }

}
