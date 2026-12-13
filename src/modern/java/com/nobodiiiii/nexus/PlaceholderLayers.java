package com.nobodiiiii.nexus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.nobodiiiii.nexus.bridge.Appearance.Layer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import org.lwjgl.opengl.*;

/** Block shaders consume the pre-shaded vertex color and the local lightmap. */
final class PlaceholderLayers extends RenderType {
    private PlaceholderLayers(RenderType base,State state) {
        super("nexus_placeholder",base.format(),base.mode(),256,false,false,
                ()->{ state.save(); base.setupRenderState(); },
                ()->{ try { base.clearRenderState(); } finally { state.restore(); } });
    }

    static RenderType type(ResourceLocation texture,Layer layer) {
        boolean blended=layer==Layer.TRANSLUCENT;
        CompositeState state=CompositeState.builder()
                .setShaderState(blended?RENDERTYPE_TRANSLUCENT_SHADER:layer==Layer.CUTOUT?RENDERTYPE_CUTOUT_SHADER:RENDERTYPE_SOLID_SHADER)
                .setTextureState(new TextureStateShard(texture,false,false))
                .setTransparencyState(blended?TRANSLUCENT_TRANSPARENCY:NO_TRANSPARENCY)
                .setLightmapState(LIGHTMAP)
                .setCullState(layer==Layer.CUTOUT?NO_CULL:CULL)
                .setWriteMaskState(blended?COLOR_WRITE:COLOR_DEPTH_WRITE)
                .createCompositeState(false);
        RenderType base=create("nexus_placeholder_base",DefaultVertexFormat.BLOCK,VertexFormat.Mode.QUADS,256,false,false,state);
        return new PlaceholderLayers(base,new State());
    }

    static State capture() {
        State state=new State();
        state.save();
        return state;
    }

    static final class State implements AutoCloseable {
        private final java.nio.ByteBuffer mask=org.lwjgl.BufferUtils.createByteBuffer(4);
        private boolean depth,write,blend,cull;
        private int depthFunc,src,dst,srcAlpha,dstAlpha,eqRGB,eqAlpha,program,vao,array,unit,base,light,sampler0,sampler2;
        private ShaderInstance shader;

        void save() {
            depth=GL11.glIsEnabled(GL11.GL_DEPTH_TEST); write=GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            blend=GL11.glIsEnabled(GL11.GL_BLEND); cull=GL11.glIsEnabled(GL11.GL_CULL_FACE);
            depthFunc=GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
            src=GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB); dst=GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
            srcAlpha=GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA); dstAlpha=GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            eqRGB=GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB); eqAlpha=GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
            mask.clear(); GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK,mask);
            shader=RenderSystem.getShader(); program=GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            vao=GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING); array=GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            unit=GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE0); base=GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE2); light=GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            GL13.glActiveTexture(unit);
            sampler0=RenderSystem.getShaderTexture(0); sampler2=RenderSystem.getShaderTexture(2);
        }

        void restore() {
            com.mojang.blaze3d.vertex.BufferUploader.reset();
            GL30.glBindVertexArray(vao); GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER,array);
            RenderSystem.activeTexture(GL13.GL_TEXTURE2); RenderSystem.bindTexture(light);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0); RenderSystem.bindTexture(base);
            RenderSystem.activeTexture(unit);
            RenderSystem.setShaderTexture(0,sampler0); RenderSystem.setShaderTexture(2,sampler2);
            RenderSystem.setShader(()->shader); GL20.glUseProgram(program);
            RenderSystem.depthFunc(depthFunc); RenderSystem.depthMask(write);
            RenderSystem.colorMask(mask.get(0)!=0,mask.get(1)!=0,mask.get(2)!=0,mask.get(3)!=0);
            RenderSystem.blendFuncSeparate(src,dst,srcAlpha,dstAlpha);
            GL20.glBlendEquationSeparate(eqRGB,eqAlpha);
            if(depth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if(blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
            if(cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
        }

        @Override public void close() { restore(); }
    }
}
