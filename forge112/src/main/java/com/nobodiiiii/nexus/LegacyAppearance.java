package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.AppearanceTint;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.vertex.VertexFormatElement;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.model.pipeline.LightUtil;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Bake public state descriptions on the owning client, including while it observes. */
final class LegacyAppearance {
    private static final Map<ResourceLocation,String> textures=new HashMap<>();
    private LegacyAppearance() {}

    static void reload() {
        textures.clear();
        Appearance.reload();
    }
    static void tick() { Appearance.tick(LegacyAppearance::bake); }

    private static Appearance.TextureData resource(ResourceLocation location) throws IOException {
        IResource resource=Minecraft.getMinecraft().getResourceManager().getResource(location);
        try (java.io.Closeable owner=resource) {
            JsonObject animation=null;
            AnimationMetadataSection meta=resource.getMetadata("animation");
            if (meta!=null) animation=Appearance.legacyAnimation(meta.getFrameWidth(),meta.getFrameHeight(),
                meta.getFrameTime(),meta.isInterpolate(),meta.getFrameCount(),meta::getFrameIndex,meta::getFrameTimeSingle);
            return new Appearance.TextureData(Appearance.bytes(resource.getInputStream()),animation);
        }
    }

    private static Appearance.Mesh bake(String text) throws Exception {
        Minecraft mc=Minecraft.getMinecraft();
        IBlockState state=NBTUtil.readBlockState(JsonToNBT.getTagFromJson(text));
        if (state.getBlock()==LegacyBlocks.AIR || state.getBlock()==LegacyContent.PROXY) return null;
        IBakedModel model=mc.getBlockRendererDispatcher().getModelForState(state);
        Appearance.Mesh mesh=new Appearance.Mesh();
        mesh.occludes=state.isOpaqueCube();
        int biome=AppearanceTint.forState(text);
        BlockRenderLayer previous=MinecraftForgeClient.getRenderLayer();
        try {
            for (BlockRenderLayer layer:BlockRenderLayer.values()) {
                if (!state.getBlock().canRenderInLayer(state,layer)) continue;
                ForgeHooksClient.setRenderLayer(layer);
                Appearance.Layer hint=layer==BlockRenderLayer.SOLID ? Appearance.Layer.SOLID
                    : layer==BlockRenderLayer.TRANSLUCENT ? Appearance.Layer.TRANSLUCENT : Appearance.Layer.CUTOUT;
                for (int i=-1;i<6;i++) {
                    EnumFacing side=i<0 ? null : EnumFacing.byIndex(i);
                    for (BakedQuad quad:model.getQuads(state,side,42L)) {
                        Appearance.Face face=face(quad);
                        face.layer=hint;
                        face.ambientOcclusion=model.isAmbientOcclusion();
                        if (quad.hasTintIndex()) {
                            int tint=quad.getTintIndex();
                            int color=biome==0 ? mc.getBlockColors().colorMultiplier(state,null,null,tint) : 0xffffff;
                            AppearanceTint.apply(face,tint,biome,color);
                        }
                        mesh.faces.add(face);
                    }
                }
            }
        } finally { ForgeHooksClient.setRenderLayer(previous); }
        return mesh;
    }

    private static Appearance.Face face(BakedQuad quad) throws IOException {
        Appearance.Face face=new Appearance.Face();
        TextureAtlasSprite sprite=quad.getSprite();
        ResourceLocation name=new ResourceLocation(sprite.getIconName());
        String texture=textures.get(name);
        if (texture==null) {
            texture=Appearance.exportTexture(Appearance.instance(),"textures/"+name.getPath()+".png",true,
                path->resource(new ResourceLocation(name.getNamespace(),path)));
            if (!Appearance.isMissingTexture(texture)) textures.put(name,texture);
        }
        face.texture=texture;
        face.directionalShade=quad.shouldApplyDiffuseLighting();
        EnumFacing normal=quad.getFace();
        face.nx=normal.getXOffset();
        face.ny=normal.getYOffset();
        face.nz=normal.getZOffset();
        VertexFormat format=quad.getFormat();
        int position=-1,uv=-1;
        for (int i=0;i<format.getElementCount();i++) {
            VertexFormatElement element=format.getElement(i);
            if (element.getUsage()==VertexFormatElement.EnumUsage.POSITION) position=i;
            if (element.getUsage()==VertexFormatElement.EnumUsage.UV && element.getIndex()==0) uv=i;
        }
        if (position<0 || uv<0) throw new IOException("Missing native position or texture coordinates");
        float[] v=new float[4];
        for (int i=0;i<4;i++) {
            LightUtil.unpack(quad.getVertexData(),v,format,i,position);
            System.arraycopy(v,0,face.vertices,i*5,3);
            LightUtil.unpack(quad.getVertexData(),v,format,i,uv);
            face.vertices[i*5+3]=(v[0]-sprite.getMinU())/(sprite.getMaxU()-sprite.getMinU());
            face.vertices[i*5+4]=(v[1]-sprite.getMinV())/(sprite.getMaxV()-sprite.getMinV());
        }
        return face;
    }
}
