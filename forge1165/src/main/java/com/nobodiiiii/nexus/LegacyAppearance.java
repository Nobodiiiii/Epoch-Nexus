package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.Appearance;
import com.nobodiiiii.nexus.bridge.AppearanceTint;
import net.minecraft.block.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.model.BakedQuad;
import net.minecraft.client.renderer.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.IResource;
import net.minecraft.client.resources.data.AnimationMetadataSection;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.RenderTypeLookup;
import net.minecraft.util.Direction;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;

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
        IResource resource=Minecraft.getInstance().getResourceManager().getResource(location);
        try (java.io.Closeable owner=resource) {
            JsonObject animation=null;
            AnimationMetadataSection meta=resource.getMetadata(AnimationMetadataSection.SERIALIZER);
            if (meta!=null) animation=Appearance.legacyAnimation(meta.getFrameWidth(-1),meta.getFrameHeight(-1),
                meta.getDefaultFrameTime(),meta.isInterpolatedFrames(),meta.getFrameCount(),meta::getFrameIndex,meta::getFrameTime);
            return new Appearance.TextureData(Appearance.bytes(resource.getInputStream()),animation);
        }
    }

    private static Appearance.Mesh bake(String text) throws Exception {
        Minecraft mc=Minecraft.getInstance();
        BlockState state=NBTUtil.readBlockState(JsonToNBT.parseTag(text));
        if (state.getBlock()==LegacyBlocks.AIR || state.getBlock()==LegacyContent.PROXY) return null;
        IBakedModel model=mc.getBlockRenderer().getBlockModel(state);
        Appearance.Mesh mesh=new Appearance.Mesh();
        mesh.occludes=state.isSolidRender(mc.level,mc.player==null ? net.minecraft.util.math.BlockPos.ZERO : mc.player.blockPosition());
        int biome=AppearanceTint.forState(text);
        RenderType previous=MinecraftForgeClient.getRenderLayer();
        try {
            for (RenderType layer:RenderType.chunkBufferLayers()) {
                if (!RenderTypeLookup.canRenderInLayer(state,layer)) continue;
                ForgeHooksClient.setRenderLayer(layer);
                Appearance.Layer hint=layer==RenderType.solid() ? Appearance.Layer.SOLID
                    : layer==RenderType.translucent() ? Appearance.Layer.TRANSLUCENT : Appearance.Layer.CUTOUT;
                for (int i=-1;i<6;i++) {
                    Direction side=i<0 ? null : Direction.from3DDataValue(i);
                    for (BakedQuad quad:model.getQuads(state,side,new java.util.Random(42),net.minecraftforge.client.model.data.EmptyModelData.INSTANCE)) {
                        Appearance.Face face=face(quad);
                        face.layer=hint;
                        face.ambientOcclusion=model.isAmbientOcclusion(state);
                        if (quad.isTinted()) {
                            int tint=quad.getTintIndex();
                            int color=biome==0 ? mc.getBlockColors().getColor(state,null,null,tint) : 0xffffff;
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
        ResourceLocation name=sprite.getName();
        String texture=textures.get(name);
        if (texture==null) {
            texture=Appearance.exportTexture(Appearance.instance(),"textures/"+name.getPath()+".png",false,
                path->resource(new ResourceLocation(name.getNamespace(),path)));
            if (!Appearance.isMissingTexture(texture)) textures.put(name,texture);
        }
        face.texture=texture;
        face.directionalShade=quad.isShade();
        Direction normal=quad.getDirection();
        face.nx=normal.getStepX();
        face.ny=normal.getStepY();
        face.nz=normal.getStepZ();
        int[] data=quad.getVertices();
        int stride=data.length/4;
        if (stride<6) throw new IOException("Missing native position or texture coordinates");
        for (int i=0;i<4;i++) {
            for (int j=0;j<3;j++) face.vertices[i*5+j]=Float.intBitsToFloat(data[i*stride+j]);
            face.vertices[i*5+3]=(Float.intBitsToFloat(data[i*stride+4])-sprite.getU0())/(sprite.getU1()-sprite.getU0());
            face.vertices[i*5+4]=(Float.intBitsToFloat(data[i*stride+5])-sprite.getV0())/(sprite.getV1()-sprite.getV0());
        }
        return face;
    }
}
