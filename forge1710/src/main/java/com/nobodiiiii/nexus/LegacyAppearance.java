package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.AppearanceTint;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.common.util.ForgeDirection;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;

/** Bake public 1.7.10 block geometry on the owning client, including while it observes. */
final class LegacyAppearance {
    private static final Map<String,String> textures=new HashMap<>();
    private static final ThreadLocal<List<Vertex>> CAPTURE=new ThreadLocal<>();
    private LegacyAppearance() {}

    private static final class Vertex {
        final float x,y,z,u,v;
        final int color;
        Vertex(float x,float y,float z,float u,float v,int color) {
            this.x=x; this.y=y; this.z=z; this.u=u; this.v=v; this.color=color;
        }
    }

    private static final class Tess {
        static final Field U=NativeField.find("tessellator u",Tessellator.class,"textureU","field_78403_j");
        static final Field V=NativeField.find("tessellator v",Tessellator.class,"textureV","field_78404_k");
        static final Field COLOR=NativeField.find("tessellator color",Tessellator.class,"color","field_78402_m");
        static final Field HAS_COLOR=NativeField.find("tessellator hasColor",Tessellator.class,"hasColor","field_78399_n");
        static final Field XO=NativeField.find("tessellator xOffset",Tessellator.class,"xOffset","field_78408_v");
        static final Field YO=NativeField.find("tessellator yOffset",Tessellator.class,"yOffset","field_78407_w");
        static final Field ZO=NativeField.find("tessellator zOffset",Tessellator.class,"zOffset","field_78417_x");
        static final Field DRAWING=NativeField.find("tessellator isDrawing",Tessellator.class,"isDrawing","field_78415_z");
        static final Field SPRITES=NativeField.find("texture sprites",TextureMap.class,"mapUploadedSprites","field_94252_e");
        static final Field PASS=NativeField.find("world render pass",ForgeHooksClient.class,"worldRenderPass");
        static final Method RESET=findReset();
        private static Method findReset() {
            for (String name:new String[]{"reset","func_78379_d"}) {
                try {
                    Method m=Tessellator.class.getDeclaredMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {}
            }
            return null;
        }
        static boolean ready() {
            return U!=null && V!=null && XO!=null && YO!=null && ZO!=null && DRAWING!=null && RESET!=null;
        }
    }

    static String describe(Block block,int meta) {
        String registry=LegacyBlocks.name(block);
        int code=(Block.getIdFromBlock(block)<<4)|(meta&15);
        try {
            LegacyPalette.State canonical=LegacyPalette.raw(code);
            SnbtFields fields=SnbtFields.parse(canonical.text());
            fields.put("Native",registry);
            fields.raw("Meta",Integer.toString(meta&15));
            return fields.toString();
        } catch (IOException unmapped) {
            SnbtFields fields=new SnbtFields();
            fields.put("Name",registry);
            fields.raw("Meta",Integer.toString(meta&15));
            return fields.toString();
        }
    }

    static void reload() {
        textures.clear();
        Appearance.reload();
    }
    static void tick() { Appearance.tick(LegacyAppearance::bake); }

    static boolean capturing() { return CAPTURE.get()!=null; }

    static void captureVertex(Object tess,double x,double y,double z) {
        List<Vertex> list=CAPTURE.get();
        if (list==null || !Tess.ready()) return;
        try {
            double u=Tess.U.getDouble(tess),v=Tess.V.getDouble(tess);
            double xo=Tess.XO.getDouble(tess),yo=Tess.YO.getDouble(tess),zo=Tess.ZO.getDouble(tess);
            int color=Tess.HAS_COLOR!=null && Tess.COLOR!=null && Tess.HAS_COLOR.getBoolean(tess)
                ? Tess.COLOR.getInt(tess) : 0xffffffff;
            list.add(new Vertex((float)(x+xo),(float)(y+yo),(float)(z+zo),(float)u,(float)v,color));
        } catch (IllegalAccessException ignored) {}
    }

    private static Appearance.TextureData resource(ResourceLocation location) throws IOException {
        IResource resource=Minecraft.getMinecraft().getResourceManager().getResource(location);
        JsonObject animation=null;
        AnimationMetadataSection meta=(AnimationMetadataSection)resource.getMetadata("animation");
        if (meta!=null) animation=Appearance.legacyAnimation(meta.getFrameWidth(),meta.getFrameHeight(),
            meta.getFrameTime(),false,meta.getFrameCount(),meta::getFrameIndex,meta::getFrameTimeSingle);
        return new Appearance.TextureData(Appearance.bytes(resource.getInputStream()),animation);
    }

    private static String exportIcon(String iconName) throws IOException {
        if (iconName==null || iconName.isEmpty()) return Appearance.missingTexture(Appearance.instance(),"textures/blocks/missing.png");
        String cached=textures.get(iconName);
        if (cached!=null) return cached;
        ResourceLocation loc=new ResourceLocation(iconName);
        String texture=Appearance.exportTexture(Appearance.instance(),"textures/blocks/"+loc.getResourcePath()+".png",true,
            path->resource(new ResourceLocation(loc.getResourceDomain(),path)));
        if (!Appearance.isMissingTexture(texture)) textures.put(iconName,texture);
        return texture;
    }

    @SuppressWarnings("unchecked")
    private static List<TextureAtlasSprite> atlasSprites() {
        TextureMap map=Minecraft.getMinecraft().getTextureMapBlocks();
        if (map==null || Tess.SPRITES==null) return Collections.emptyList();
        try {
            Map<String,TextureAtlasSprite> entries=(Map<String,TextureAtlasSprite>)Tess.SPRITES.get(map);
            return entries==null ? Collections.emptyList() : new ArrayList<>(entries.values());
        } catch (IllegalAccessException failed) { return Collections.emptyList(); }
    }

    private static TextureAtlasSprite findSprite(List<TextureAtlasSprite> sprites,float u,float v) {
        TextureAtlasSprite best=null;
        float bestArea=Float.MAX_VALUE;
        for (TextureAtlasSprite sprite:sprites) {
            if (u+1e-5f<sprite.getMinU() || u-1e-5f>sprite.getMaxU()
                    || v+1e-5f<sprite.getMinV() || v-1e-5f>sprite.getMaxV()) continue;
            float area=(sprite.getMaxU()-sprite.getMinU())*(sprite.getMaxV()-sprite.getMinV());
            if (area>0 && area<bestArea) { bestArea=area; best=sprite; }
        }
        return best;
    }

    private static Appearance.Mesh bake(String text) throws Exception {
        SnbtFields fields=SnbtFields.parse(text);
        Block block=null;
        int meta=fields.has("Meta") ? Integer.parseInt(fields.raw("Meta"))&15 : 0;
        if (fields.has("Native")) block=LegacyBlocks.registered(fields.get("Native"));
        if (block==null && fields.has("Name")) block=LegacyBlocks.registered(fields.get("Name"));
        if (block==null) {
            int code=LegacyPalette.project(LegacyPalette.State.parse(text));
            block=Block.getBlockById(code>>>4);
            meta=code&15;
        }
        if (block==null || block==LegacyBlocks.AIR || block==LegacyContent.PROXY) return null;
        Appearance.Mesh mesh=new Appearance.Mesh();
        mesh.occludes=block.isOpaqueCube();
        int biome=AppearanceTint.forState(text);
        List<TextureAtlasSprite> sprites=atlasSprites();
        if (Tess.ready() && !sprites.isEmpty()) renderCaptured(block,meta,biome,sprites,mesh);
        if (mesh.faces.isEmpty()) renderBoxFallback(block,meta,biome,mesh);
        return mesh;
    }

    private static void renderCaptured(Block block,int meta,int biome,List<TextureAtlasSprite> sprites,
                                       Appearance.Mesh mesh) throws IOException {
        Tessellator tess=Tessellator.instance;
        try { if (Tess.DRAWING.getBoolean(tess)) return; }
        catch (IllegalAccessException failed) { return; }
        IBlockAccess access=new SingleBlockAccess(block,meta);
        RenderBlocks renderer=new RenderBlocks(access);
        renderer.renderAllFaces=true;
        int previousPass=ForgeHooksClient.getWorldRenderPass();
        for (int pass=0;pass<2;pass++) {
            if (!block.canRenderInPass(pass)) continue;
            Appearance.Layer layer=pass==1 ? Appearance.Layer.TRANSLUCENT
                : block.isOpaqueCube() ? Appearance.Layer.SOLID : Appearance.Layer.CUTOUT;
            List<Vertex> captured=new ArrayList<>();
            CAPTURE.set(captured);
            setPass(pass);
            try {
                tess.startDrawingQuads();
                renderer.renderBlockByRenderType(block,0,0,0);
            } catch (RuntimeException ignored) {
                captured.clear();
            } finally {
                CAPTURE.remove();
                setPass(previousPass);
                try {
                    Tess.DRAWING.setBoolean(tess,false);
                    Tess.RESET.invoke(tess);
                } catch (ReflectiveOperationException ignored) {}
            }
            for (int i=0;i+3<captured.size();i+=4) {
                Appearance.Face face=quad(captured,i,sprites,layer,biome,block,meta,access);
                if (face!=null) mesh.faces.add(face);
            }
        }
    }

    private static void setPass(int pass) {
        if (Tess.PASS==null) return;
        try { Tess.PASS.setInt(null,pass); }
        catch (IllegalAccessException ignored) {}
    }

    private static Appearance.Face quad(List<Vertex> vertices,int base,List<TextureAtlasSprite> sprites,
                                        Appearance.Layer layer,int biome,Block block,int meta,IBlockAccess access) throws IOException {
        Vertex a=vertices.get(base),b=vertices.get(base+1),c=vertices.get(base+2),d=vertices.get(base+3);
        float cu=(a.u+b.u+c.u+d.u)*.25f,cv=(a.v+b.v+c.v+d.v)*.25f;
        TextureAtlasSprite sprite=findSprite(sprites,cu,cv);
        if (sprite==null) return null;
        float du=sprite.getMaxU()-sprite.getMinU(),dv=sprite.getMaxV()-sprite.getMinV();
        if (du<=0 || dv<=0) return null;
        Appearance.Face face=new Appearance.Face();
        face.texture=exportIcon(sprite.getIconName());
        face.layer=layer;
        face.ambientOcclusion=Minecraft.isAmbientOcclusionEnabled();
        face.directionalShade=true;
        float ux=b.x-a.x,uy=b.y-a.y,uz=b.z-a.z;
        float vx=c.x-a.x,vy=c.y-a.y,vz=c.z-a.z;
        float nx=uy*vz-uz*vy,ny=uz*vx-ux*vz,nz=ux*vy-uy*vx;
        float length=(float)Math.sqrt(nx*nx+ny*ny+nz*nz);
        if (length>1e-5f) { face.nx=nx/length; face.ny=ny/length; face.nz=nz/length; }
        Vertex[] quad={a,b,c,d};
        for (int i=0;i<4;i++) {
            Vertex v=quad[i];
            face.vertices[i*5]=v.x;
            face.vertices[i*5+1]=v.y;
            face.vertices[i*5+2]=v.z;
            face.vertices[i*5+3]=(v.u-sprite.getMinU())/du;
            face.vertices[i*5+4]=(v.v-sprite.getMinV())/dv;
        }
        int packed=a.color;
        int r=packed&255,g=(packed>>>8)&255,bl=(packed>>>16)&255;
        if (biome!=0 && (r!=g || g!=bl)) {
            AppearanceTint.apply(face,0,biome,0xffffff);
        } else if (r!=g || g!=bl) {
            int tinted=block.colorMultiplier(access,0,0,0)&0xffffff;
            if (tinted!=0xffffff) AppearanceTint.apply(face,0,0,tinted);
        }
        return face;
    }

    private static void renderBoxFallback(Block block,int meta,int biome,Appearance.Mesh mesh) throws IOException {
        block.setBlockBoundsForItemRender();
        float x0=(float)block.getBlockBoundsMinX(),y0=(float)block.getBlockBoundsMinY(),z0=(float)block.getBlockBoundsMinZ();
        float x1=(float)block.getBlockBoundsMaxX(),y1=(float)block.getBlockBoundsMaxY(),z1=(float)block.getBlockBoundsMaxZ();
        if (x1<=x0 || y1<=y0 || z1<=z0) { x0=y0=z0=0; x1=y1=z1=1; }
        Appearance.Layer layer=block.getRenderBlockPass()==1 ? Appearance.Layer.TRANSLUCENT
            : block.isOpaqueCube() ? Appearance.Layer.SOLID : Appearance.Layer.CUTOUT;
        int fixed=block.getRenderColor(meta)&0xffffff;
        float[][][] corners={
            {{x0,y0,z1},{x0,y0,z0},{x1,y0,z0},{x1,y0,z1}},
            {{x0,y1,z0},{x0,y1,z1},{x1,y1,z1},{x1,y1,z0}},
            {{x1,y1,z0},{x1,y0,z0},{x0,y0,z0},{x0,y1,z0}},
            {{x0,y1,z1},{x0,y0,z1},{x1,y0,z1},{x1,y1,z1}},
            {{x0,y1,z0},{x0,y0,z0},{x0,y0,z1},{x0,y1,z1}},
            {{x1,y1,z1},{x1,y0,z1},{x1,y0,z0},{x1,y1,z0}}
        };
        float[][] normals={{0,-1,0},{0,1,0},{0,0,-1},{0,0,1},{-1,0,0},{1,0,0}};
        float[][] uv={{0,0},{0,1},{1,1},{1,0}};
        for (int side=0;side<6;side++) {
            IIcon icon=block.getIcon(side,meta);
            if (icon==null) continue;
            Appearance.Face face=new Appearance.Face();
            face.texture=exportIcon(icon.getIconName());
            face.layer=layer;
            face.directionalShade=true;
            face.ambientOcclusion=Minecraft.isAmbientOcclusionEnabled();
            face.nx=normals[side][0]; face.ny=normals[side][1]; face.nz=normals[side][2];
            for (int i=0;i<4;i++) {
                face.vertices[i*5]=corners[side][i][0];
                face.vertices[i*5+1]=corners[side][i][1];
                face.vertices[i*5+2]=corners[side][i][2];
                face.vertices[i*5+3]=uv[i][0];
                face.vertices[i*5+4]=uv[i][1];
            }
            if (biome!=0 || fixed!=0xffffff) AppearanceTint.apply(face,0,biome,fixed);
            mesh.faces.add(face);
        }
    }

    private static final class SingleBlockAccess implements IBlockAccess {
        private final Block block;
        private final int meta;
        SingleBlockAccess(Block block,int meta) { this.block=block; this.meta=meta; }
        @Override public Block getBlock(int x,int y,int z) { return x==0 && y==0 && z==0 ? block : Blocks.air; }
        @Override public TileEntity getTileEntity(int x,int y,int z) { return null; }
        @Override public int getLightBrightnessForSkyBlocks(int x,int y,int z,int min) { return (15<<20)|(Math.max(15,min)<<4); }
        @Override public int getBlockMetadata(int x,int y,int z) { return x==0 && y==0 && z==0 ? meta : 0; }
        @Override public int isBlockProvidingPowerTo(int x,int y,int z,int side) { return 0; }
        @Override public boolean isAirBlock(int x,int y,int z) { return !(x==0 && y==0 && z==0) || block==Blocks.air; }
        @Override public BiomeGenBase getBiomeGenForCoords(int x,int z) { return BiomeGenBase.plains; }
        @Override public int getHeight() { return 256; }
        @Override public boolean extendedLevelsInChunkCache() { return false; }
        @Override public boolean isSideSolid(int x,int y,int z,ForgeDirection side,boolean def) {
            return x==0 && y==0 && z==0 && block.isOpaqueCube();
        }
    }
}
