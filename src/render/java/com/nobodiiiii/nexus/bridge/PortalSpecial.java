package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.Map;

/** Detached, closed-state models for vanilla blocks whose meshes live in a block entity renderer. */
public final class PortalSpecial {
    private static final String[] COLORS={"white","orange","magenta","light_blue","yellow","lime","pink","gray",
            "light_gray","cyan","purple","blue","brown","green","red","black"};
    private static final int[] DYES={0xf9fffe,0xf9801d,0xc74ebd,0x3ab3da,0xfed83d,0x80c71f,0xf38baa,0x474f52,
            0x9d9d97,0x169c9c,0x8932b8,0x3c44aa,0x835432,0x5e7c16,0xb02e26,0x1d1d21};
    private static final String[] SIDES={"down","up","west","north","east","south"};
    private static final float[] CENTER={8,8,8};
    private final Appearance.Mesh mesh=new Appearance.Mesh();
    private final Appearance.Resources resources;
    private final String instance;
    private final Map<String,String> state;
    private final boolean legacy,classic;
    private float yaw, pitch;
    private boolean skullUv;

    public static Appearance.Mesh bake(String text,String version,Appearance.Resources resources) throws IOException {
        return bake(text,version,resources,Appearance.instance());
    }

    static Appearance.Mesh bake(String text,String version,Appearance.Resources resources,String instance) throws IOException {
        SnbtFields tag=SnbtFields.parse(text);
        String name=tag.get("Name");
        if(!name.startsWith("minecraft:")) return null;
        PortalSpecial model=new PortalSpecial(BlockSemantics.properties(tag),version,resources,instance);
        model.bake(name.substring(10),tag.integer("NexusLegacyMeta",-1));
        return model.mesh.faces.isEmpty() ? null : model.mesh;
    }

    private PortalSpecial(Map<String,String> state,String version,Appearance.Resources resources,String instance) {
        this.state=state;
        this.resources=resources;
        this.instance=instance;
        classic="1.7.10".equals(version);
        legacy=classic || "1.12.2".equals(version);
    }

    private void bake(String name,int metadata) throws IOException {
        if(name.equals("chest") || name.equals("trapped_chest") || name.equals("ender_chest")) {
            chest(name,metadata);
        } else if(name.equals("standing_sign") || name.equals("wall_sign") || name.endsWith("_sign")) {
            sign(name,metadata);
        } else if(name.equals("skull") || name.matches("(skeleton|wither_skeleton)(_wall)?_skull")
                || name.matches("(player|zombie|creeper|dragon|piglin)(_wall)?_head")) {
            head(name,metadata);
        } else if(name.equals("standing_banner") || name.equals("wall_banner") || name.endsWith("_banner")) {
            banner(name);
        } else if(name.equals("shulker_box") || name.endsWith("_shulker_box")) {
            shulker(name);
        } else if(name.equals("bed") || name.endsWith("_bed")) {
            bed(name,metadata);
        } else if(classic && (name.equals("mob_spawner") || name.equals("spawner"))) {
            String texture=texture("blocks/mob_spawner.png");
            cube(texture,0,0,0,16,16,16);
        }
    }

    private String texture(String... alternatives) {
        for(String path:alternatives) {
            try { return Appearance.readTexture(instance,"textures/"+path,legacy,resources); }
            catch(IOException absent) { /* try the version-appropriate fallback */ }
        }
        return Appearance.missingTexture(instance,"textures/"+alternatives[0]);
    }

    private String facing(int metadata) {
        String fallback=metadata==2 ? "north" : metadata==4 ? "west" : metadata==5 ? "east" : "south";
        return state.getOrDefault("facing",fallback);
    }

    private static float yaw(String facing) {
        switch(facing) {
            case "north": return 180;
            case "east": return 90;
            case "west": return -90;
            default: return 0;
        }
    }

    private float rotation(int fallback) {
        String value=state.getOrDefault("rotation","");
        return (value.matches("[0-9]{1,2}") ? Integer.parseInt(value) : fallback)*-22.5f;
    }

    private void chest(String name,int metadata) throws IOException {
        yaw=yaw(facing(metadata));
        String kind=name.equals("ender_chest") ? "ender" : name.equals("trapped_chest") ? "trapped" : "normal";
        String type=kind.equals("ender") ? "single" : state.getOrDefault("type","single");
        boolean left=type.equals("left"),right=type.equals("right");
        String path="entity/chest/"+kind;
        String suffix=left||right ? legacy ? "_double" : "_"+type : "";
        String sprite=texture(path+suffix+".png",path+".png");
        int x0=left?0:1,x1=right?16:15;
        if(legacy && (left||right)) {
            // The old double chest uses one 128 x 64 sheet shared by the two block cells.
            for(int part=0;part<2;part++) {
                int y=part==0?0:10,height=part==0?10:4,v=part==0?19:0;
                box(sprite,x0,y,1,x1-x0,height,14,0,v,128,64,30,height,14,x1-x0,right?15:0,left?"west":"east");
            }
        } else {
            String seam=left?"west":right?"east":"";
            box(sprite,x0,0,1,x1-x0,10,14,0,19,64,64,x1-x0,10,14,x1-x0,0,seam);
            box(sprite,x0,10,1,x1-x0,4,14,0,0,64,64,x1-x0,5,14,x1-x0,0,seam);
        }
        int latchX=left?0:right?15:7;
        entityBox(sprite,latchX,7,15,left||right?1:2,4,1,0,0,legacy&&(left||right)?128:64,64);
    }

    private void sign(String name,int metadata) throws IOException {
        boolean wall=name.equals("wall_sign") || name.endsWith("_wall_sign") || name.endsWith("_wall_hanging_sign");
        boolean hanging=name.endsWith("_hanging_sign");
        String wood=name.replaceFirst("(_wall)?(_hanging)?_sign$","");
        if(name.equals("wall_sign") || name.equals("standing_sign")) wood="oak";
        yaw=wall ? yaw(facing(metadata)) : rotation(Math.max(0,metadata)&15);
        String texture=legacy ? texture("entity/sign.png","blocks/planks_oak.png")
                : texture("entity/signs/"+(hanging?"hanging/":"")+wood+".png","entity/signs/"+wood+".png");
        float y=wall||hanging ? 5 : 8,z=wall ? 1 : 7.375f;
        if(hanging) {
            scaledBox(texture,1,y,z,14,10,2,.8f,0,12,64,32);
            if(wall) scaledBox(texture,0,15,z-1,16,2,4,1,0,0,64,32);
            return;
        }
        scaledBox(texture,.5f,y,z,24,12,2,.625f,0,0,64,32);
        if(!wall) scaledBox(texture,7.375f,0,7.375f,2,14,2,.625f,0,14,64,32);
    }

    private void head(String name,int metadata) throws IOException {
        boolean wall=name.contains("_wall_") || state.containsKey("facing") || name.equals("skull") && metadata>=2;
        yaw=wall ? yaw(facing(metadata)) : 180+rotation(0);
        skullUv=true;
        String kind=name.split("_")[0];
        String sprite;
        int height=64;
        switch(kind) {
            case "skull":
            case "skeleton": sprite=texture("entity/skeleton/skeleton.png"); height=32; break;
            case "wither": sprite=texture("entity/skeleton/wither_skeleton.png"); height=32; break;
            case "zombie": sprite=texture("entity/zombie/zombie.png"); break;
            case "creeper": sprite=texture("entity/creeper/creeper.png"); height=32; break;
            case "piglin": sprite=texture("entity/piglin/piglin.png"); break;
            case "dragon":
                sprite=texture("entity/enderdragon/dragon.png");
                scaledBox(sprite,2,wall?4:0,wall?0:1,16,16,16,.75f,112,30,256,256);
                scaledBox(sprite,3.5f,wall?6:2,wall?11:12,12,5,16,.75f,176,44,256,256);
                scaledBox(sprite,3.5f,wall?4:0,wall?11:12,12,4,16,.75f,176,65,256,256);
                return;
            default: sprite=texture("entity/player/wide/steve.png","entity/steve.png"); height=classic?32:64;
        }
        entityBox(sprite,4,wall?4:0,wall?0:4,8,8,8,0,0,64,height);
    }

    private void banner(String name) throws IOException {
        boolean wall=name.endsWith("_wall_banner") || name.equals("wall_banner");
        yaw=wall ? yaw(facing(-1)) : rotation(0);
        String color=name.replaceFirst("(_wall)?_banner$","");
        int dye=0xffffff;
        for(int i=0;i<COLORS.length;i++) if(COLORS[i].equals(color)) dye=DYES[i];
        String sprite=texture("entity/banner_base.png");
        float z=wall?1:7.5f;
        scaledBox(sprite,2,0,z,20,40,1,.6f,0,0,64,64);
        for(Appearance.Face face:mesh.faces) face.color=dye;
        scaledBox(sprite,2,24,z-.3f,20,2,2,.6f,0,42,64,64);
        if(!wall) scaledBox(sprite,7.4f,0,7.4f,2,42,2,.6f,44,0,64,64);
    }

    private void shulker(String name) throws IOException {
        String color=name.replace("_shulker_box","");
        if(legacy && color.equals("light_gray")) color="silver";
        String sprite=texture("entity/shulker/"+(name.equals("shulker_box")?"shulker":"shulker_"+color)+".png",
                "entity/shulker/shulker_purple.png");
        String facing=state.getOrDefault("facing","up");
        yaw=yaw(facing);
        pitch=facing.equals("up") ? 0 : facing.equals("down") ? 180 : 90;
        entityBox(sprite,0,0,0,16,8,16,0,28,64,64);
        entityBox(sprite,0,8,0,16,8,16,0,0,64,64);
    }

    private void bed(String name,int metadata) throws IOException {
        yaw=yaw(state.getOrDefault("facing",metadata<0 ? "south" : BlockSemantics.HORIZONTAL.get(((metadata&3)+2)%4)));
        boolean head="head".equals(state.getOrDefault("part",(metadata&8)!=0 && metadata>=0 ? "head" : "foot"));
        if(classic) {
            String part="blocks/bed_"+(head?"head":"feet");
            String top=texture(part+"_top.png"),side=texture(part+"_side.png"),end=texture(part+"_end.png");
            for(String direction:SIDES) {
                String sprite=direction.equals("up")?top:direction.equals("south")||direction.equals("north")?end:side;
                float[] uv=direction.equals("up") ? new float[]{0,0,16,16} : new float[]{0,0,16,9};
                add(direction,sprite,new float[]{0,0,0},new float[]{16,9,16},uv,0);
            }
            return;
        }
        String color=name.equals("bed") ? "red" : name.substring(0,name.length()-4);
        String sprite=texture("entity/bed/"+color+".png","entity/bed/red.png");
        float facing=yaw;
        yaw=0;
        entityBox(sprite,0,0,0,16,16,6,0,head?0:22,64,64);
        for(Appearance.Face face:mesh.faces) {
            float[] points=face.vertices;
            for(int i=0;i<points.length;i+=5) {
                float y=points[i+1];
                points[i]=1-points[i]; points[i+1]=9/16f-points[i+2]; points[i+2]=1-y;
            }
            float ny=face.ny;
            face.nx=-face.nx; face.ny=-face.nz; face.nz=-ny;
            SourceAppearance.transform(face,"y",facing,CENTER,false);
        }
        yaw=facing;
        int z=head?13:0;
        entityBox(sprite,0,0,z,3,3,3,50,0,64,64);
        entityBox(sprite,13,0,z,3,3,3,50,0,64,64);
    }

    private void cube(String texture,float x,float y,float z,float w,float h,float d) throws IOException {
        for(String side:SIDES) add(side,texture,new float[]{x,y,z},new float[]{x+w,y+h,z+d},new float[]{0,0,16,16},0);
    }

    private void entityBox(String texture,float x,float y,float z,float w,float h,float d,
                           int u,int v,int width,int height) throws IOException {
        scaledBox(texture,x,y,z,w,h,d,1,u,v,width,height);
    }

    private void scaledBox(String texture,float x,float y,float z,float w,float h,float d,float scale,
                           int u,int v,int width,int height) throws IOException {
        box(texture,x,y,z,w*scale,h*scale,d*scale,u,v,width,height,w,h,d,w,0,"");
    }

    private void box(String texture,float x,float y,float z,float w,float h,float d,
                     int u,int v,int width,int height,float atlasW,float atlasH,float depth,float atlasPart,
                     float offset,String seam) throws IOException {
        float start=u+depth, middle=start+atlasW, east=middle+depth;
        float v0=v+depth, v1=v0+atlasH;
        float[][] rects={{start+offset,v,start+atlasPart+offset,v0},
                {middle+offset,v0,middle+atlasPart+offset,v},
                {u,v0,start,v1},{start+offset,v0,start+atlasPart+offset,v1},
                {middle,v0,east,v1},{east+offset,v0,east+atlasPart+offset,v1}};
        float[] min={x,y,z},max={x+w,y+h,z+d};
        for(int i=0;i<SIDES.length;i++) {
            String side=SIDES[i];
            if(side.equals(seam)) continue;
            int part=!skullUv ? i : i<2 ? 1-i : i==3 ? 5 : i==5 ? 3 : i;
            float[] uv=rects[part];
            uv[0]*=16f/width; uv[2]*=16f/width;
            uv[1]*=16f/height; uv[3]*=16f/height;
            add(side,texture,min,max,uv,i<2||skullUv?0:2);
        }
    }

    private void add(String side,String texture,float[] min,float[] max,float[] rect,int turn) throws IOException {
        Appearance.Face face=SourceAppearance.face(side,min,max);
        float[] uv=PortalModelUv.coordinates(side,rect,turn,0,0,false);
        for(int i=0;i<4;i++) {
            face.vertices[i*5+3]=uv[i*2];
            face.vertices[i*5+4]=uv[i*2+1];
        }
        SourceAppearance.transform(face,"x",pitch,CENTER,false);
        SourceAppearance.transform(face,"y",yaw,CENTER,false);
        face.texture=texture;
        mesh.faces.add(face);
    }
}
