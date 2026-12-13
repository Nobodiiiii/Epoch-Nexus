package com.nobodiiiii.nexus.bridge;

/** The vanilla face basis and its inverse quarter-turn transform for JSON uvlock variants. */
public final class PortalModelUv {
    private PortalModelUv() {}

    private enum Basis {
        DOWN(0,-1,0, 1,0,0, 0,0,1),
        UP(0,1,0, 1,0,0, 0,0,-1),
        NORTH(0,0,-1, -1,0,0, 0,1,0),
        SOUTH(0,0,1, 1,0,0, 0,1,0),
        WEST(-1,0,0, 0,0,1, 0,1,0),
        EAST(1,0,0, 0,0,-1, 0,1,0);

        final int[] normal,u,v;
        Basis(int nx,int ny,int nz,int ux,int uy,int uz,int vx,int vy,int vz) {
            normal=new int[]{nx,ny,nz}; u=new int[]{ux,uy,uz}; v=new int[]{vx,vy,vz};
        }
    }

    /** Four UV pairs in the same order as the unrotated FaceInfo vertices. */
    public static float[] coordinates(String side,float[] box,int turns,int xDegrees,int yDegrees,boolean locked) {
        float u0=box[0],v0=box[1],u1=box[2],v1=box[3];
        if(locked) {
            if(xDegrees%90!=0 || yDegrees%90!=0) throw new IllegalArgumentException("Invalid model rotation");
            Basis source=Basis.valueOf(side.toUpperCase(java.util.Locale.ROOT));
            int[] normal=rotate(source.normal,xDegrees,yDegrees);
            Basis target=source;
            for(Basis candidate:Basis.values()) if(dot(normal,candidate.normal)==1) { target=candidate; break; }
            int[] u=rotate(source.u,xDegrees,yDegrees),v=rotate(source.v,xDegrees,yDegrees);
            int uu=dot(u,target.u),uv=dot(u,target.v),vu=dot(v,target.u),vv=dot(v,target.v);
            float a=8+uu*(u0-8)+uv*(v0-8), b=8+vu*(u0-8)+vv*(v0-8);
            float c=8+uu*(u1-8)+uv*(v1-8), d=8+vu*(u1-8)+vv*(v1-8);
            boolean preserveU=Math.signum(u1-u0)==Math.signum(c-a), preserveV=Math.signum(v1-v0)==Math.signum(d-b);
            u0=preserveU ? a : c; u1=preserveU ? c : a;
            v0=preserveV ? b : d; v1=preserveV ? d : b;
            int[] directions={1,0,-1,0};
            int i=Math.floorMod(turns,4), cos=directions[i], sin=directions[(i+3)%4];
            int ru=uu*cos+uv*sin, rv=vu*cos+vv*sin;
            turns=-(int)Math.round(Math.atan2(rv,ru)/(Math.PI/2));
        }
        float[] result=new float[8];
        for(int i=0;i<4;i++) {
            int corner=Math.floorMod(i+turns,4);
            result[i*2]=(corner<2 ? u0 : u1)/16;
            result[i*2+1]=(corner==0 || corner==3 ? v0 : v1)/16;
        }
        return result;
    }

    private static int dot(int[] a,int[] b) { return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]; }

    private static int[] rotate(int[] axis,int xDegrees,int yDegrees) {
        int x=axis[0],y=axis[1],z=axis[2];
        for(int i=Math.floorMod(xDegrees/90,4);i>0;i--) { int before=y; y=z; z=-before; }
        for(int i=Math.floorMod(yDegrees/90,4);i>0;i--) { int before=x; x=-z; z=before; }
        return new int[]{x,y,z};
    }
}
