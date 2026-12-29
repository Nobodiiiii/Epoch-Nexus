package com.nobodiiiii.nexus.bridge;

import java.io.IOException;

/** Vanilla fluid surfaces use separate level geometry and sprites rather than the block baked model. */
public final class PortalFluid {
    private static final Appearance.Lru<String,String[]> textures=new Appearance.Lru<>(128);
    private static long generation=-1,remoteGeneration=-1;
    private PortalFluid() {}

    static final class State {
        final String kind;
        final int level;
        final boolean contained;
        State(String kind,int level,boolean contained) {
            this.kind=kind; this.level=level; this.contained=contained;
        }
        float height() { return (8-(level&7))/9f; }
        String appearance() { return "{Name:\"minecraft:"+kind+"\",Properties:{level:\"0\"}}"; }
    }

    static State state(SnbtFields tag) throws IOException {
        String name=tag.get("Name");
        if("minecraft:water".equals(name) || "minecraft:lava".equals(name)
                || "minecraft:flowing_water".equals(name) || "minecraft:flowing_lava".equals(name)) {
            String level=tag.compound("Properties").get("level");
            return new State(name.endsWith("water")?"water":"lava",level.matches("[0-9]|1[0-5]")?Integer.parseInt(level):0,false);
        }
        if("true".equals(tag.compound("Properties").get("waterlogged")) || "minecraft:kelp".equals(name)
                || "minecraft:kelp_plant".equals(name) || "minecraft:seagrass".equals(name)
                || "minecraft:tall_seagrass".equals(name) || "minecraft:bubble_column".equals(name))
            return new State("water",0,true);
        return null;
    }

    public static Appearance.Mesh bake(String text,boolean legacy,Appearance.Resources resources) throws IOException {
        return bake(text,legacy,resources,Appearance.instance());
    }
    static Appearance.Mesh bake(String text,boolean legacy,Appearance.Resources resources,String instance) throws IOException {
        if(!text.contains("minecraft:water") && !text.contains("minecraft:lava")) return null;
        SnbtFields state=SnbtFields.parse(text);
        String id=state.get("Name");
        if(!"minecraft:water".equals(id) && !"minecraft:lava".equals(id)) return null;
        String fluid=id.substring("minecraft:".length());
        String prefix="textures/"+(legacy?"blocks/":"block/")+fluid;
        String[] sprites=textures(instance,prefix,legacy,resources);
        int level=0;
        if(state.has("Properties")) {
            SnbtFields properties=SnbtFields.parse(state.raw("Properties"));
            if(properties.has("level")) level=Integer.parseInt(properties.get("level"));
        }
        float height=new State(fluid,level,false).height();
        Appearance.Mesh mesh=new Appearance.Mesh();
        mesh.layer="water".equals(fluid) ? Appearance.Layer.TRANSLUCENT : Appearance.Layer.SOLID;
        mesh.stillTexture=sprites[0]; mesh.flowTexture=sprites[1];
        mesh.fluid=fluid;
        mesh.fluidHeight=height;
        float[] min={0,0,0},max={16,height*16,16};
        for(String side:new String[]{"west","east","down","up","north","south"}) {
            Appearance.Face face=SourceAppearance.face(side,min,max);
            face.texture=sprites[face.ny!=0?0:1];
            if ("water".equals(fluid))
                AppearanceTint.apply(face,0,AppearanceTint.WATER,legacy ? 0xffffff : 0x3f76e4);
            for(int i=0;i<4;i++) {
                int p=i*5;
                float x=face.vertices[p],y=face.vertices[p+1],z=face.vertices[p+2];
                face.vertices[p+3]=face.nx!=0?z:x;
                face.vertices[p+4]=face.ny!=0?z:1-y;
                if(face.ny==0) { face.vertices[p+3]*=.5f; face.vertices[p+4]*=.5f; }
            }
            mesh.faces.add(face);
        }
        return mesh;
    }

    /** Fluid geometry lives slightly inside the cell so neighboring banks can cover its sides. */
    static Appearance.Face face(Appearance.Mesh mesh,int side,float[] heights,float dx,float dz) {
        float[] min={0,0,0},max={16,16,16};
        Appearance.Face out;
        try { out=SourceAppearance.face(new String[]{"down","up","north","south","west","east"}[side],min,max); }
        catch(IOException impossible) { throw new IllegalArgumentException(impossible); }
        Appearance.Face template=null;
        String flowing=null;
        for(Appearance.Face f:mesh.faces) {
            if(f.ny>.5f) template=f;
            else if(f.ny==0) flowing=f.texture;
        }
        if(template==null) return null;
        if(mesh.flowTexture!=null) flowing=mesh.flowTexture;
        boolean rotated=side==1 && (Math.abs(dx)+Math.abs(dz)>.00001f);
        out.texture=(side>1 || rotated) && flowing!=null ? flowing : template.texture;
        out.layer="water".equals(mesh.fluid) ? Appearance.Layer.TRANSLUCENT : Appearance.Layer.SOLID;
        out.biomeTint=template.biomeTint; out.color=template.color; out.tintReference=template.tintReference;
        out.tintIndex=template.tintIndex;
        double angle=Math.atan2(dz,dx)-Math.PI/2;
        float uSin=(float)Math.sin(angle)*.5f,vCos=(float)Math.cos(angle)*.5f;
        for(int i=0;i<out.vertices.length;i+=5) {
            float x=out.vertices[i],y=out.vertices[i+1],z=out.vertices[i+2];
            float top=heights[(int)x+2*(int)z];
            out.vertices[i]=x-out.nx*.001f;
            out.vertices[i+1]=y==0 ? .001f : Math.max(.002f,top-.001f);
            out.vertices[i+2]=z-out.nz*.001f;
            if(rotated) {
                out.vertices[i+3]=.5f+(x-.5f)*vCos+(z-.5f)*uSin;
                out.vertices[i+4]=.5f+(z-.5f)*vCos-(x-.5f)*uSin;
            } else if(side<2) {
                out.vertices[i+3]=x; out.vertices[i+4]=z;
            } else {
                out.vertices[i+3]=(side==2?1-x:side==3?x:side==4?z:1-z)*.5f;
                out.vertices[i+4]=(1-(y==0?0:top))*.5f;
            }
        }
        return out;
    }
    private static synchronized String[] textures(String instance,String prefix,boolean legacy,Appearance.Resources resources) {
        long local=Appearance.generation(),remote=Appearance.remoteGeneration();
        if(generation!=local || remoteGeneration!=remote) {
            textures.clear();
            generation=local;
            remoteGeneration=remote;
        }
        String key=instance+"/"+prefix;
        String[] cached=textures.get(key);
        if(cached==null) {
            cached=new String[2];
            boolean ready=true;
            for(int i=0;i<2;i++) {
                String path=prefix+(i==0?"_still.png":"_flow.png");
                cached[i]=Appearance.exportTexture(instance,path,legacy,resources);
                ready &= !cached[i].equals(Appearance.missingTexture(instance,path));
            }
            if(ready) textures.put(key,cached);
        }
        return cached;
    }
}
