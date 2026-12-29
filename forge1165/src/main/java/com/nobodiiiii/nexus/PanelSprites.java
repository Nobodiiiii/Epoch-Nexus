package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePanelState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.AbstractGui;
import com.mojang.blaze3d.matrix.MatrixStack;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

import java.util.HashMap;
import java.util.Map;

/** NativeImage stores RGBA in little-endian order. */
final class PanelSprites {
    private static final int SIDE = ZonePanelState.GRID_SIZE * 16;
    private final Map<String, ItemStack> icons = new HashMap<>();
    private DynamicTexture texture;
    private ResourceLocation location;
    private int[] uploaded;

    static void upload(DynamicTexture texture,int[] argb,int side) {
        net.minecraft.client.renderer.texture.NativeImage image=texture.getPixels();
        for (int i=0;i<argb.length;i++) {
            int pixel=argb[i];
            image.setPixelRGBA(i%side,i/side,(pixel&0xff00ff00) | (pixel>>16&255) | (pixel&255)<<16);
        }
        texture.upload();
    }

    void map(MatrixStack pose,int[] argb, int x, int y, int size, int chunks) {
        if (argb == null) return;
        TextureManager textures = Minecraft.getInstance().getTextureManager();
        if (texture == null) {
            texture = new DynamicTexture(SIDE,SIDE,false);
            location = textures.register("nexus_zone_map", texture);
        }
        if (uploaded != argb) {
            upload(texture,argb,SIDE);
            uploaded = argb;
        }
        textures.bind(location);
        RenderSystem.color4f(1, 1, 1, 1);
        int span = chunks * 16;
        float offset = (SIDE - span) / 2f;
        AbstractGui.blit(pose,x,y,size,size,offset,offset,span,span,SIDE,SIDE);
    }

    void icon(String key, int x, int y, int size) {
        ItemStack stack = icons.computeIfAbsent(key, PanelSprites::iconStack);
        if (stack.isEmpty()) return;
        RenderSystem.pushMatrix();
        try {
            RenderSystem.translatef(x, y, 0);
            RenderSystem.scalef(size / 16f, size / 16f, 1f);
            Minecraft.getInstance().getItemRenderer().renderAndDecorateItem(stack,0,0);
        } finally {
            RenderSystem.popMatrix();
        }
    }

    private static ItemStack iconStack(String key) {
        switch (key) {
            case "player": return new ItemStack(Blocks.GRASS_BLOCK);
            case "zone": return new ItemStack(Blocks.PURPUR_BLOCK);
            default: return ItemStack.EMPTY;
        }
    }

    void close() {
        if (location != null) Minecraft.getInstance().getTextureManager().release(location);
        location = null;
        texture = null;
        uploaded = null;
    }
}
