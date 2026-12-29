package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePanelState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import static org.lwjgl.opengl.GL11.*;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

import java.util.HashMap;
import java.util.Map;

/** Legacy DynamicTexture consumes the map's ARGB pixels directly. */
final class PanelSprites {
    private static final int SIDE = ZonePanelState.GRID_SIZE * 16;
    private final Map<String, ItemStack> icons = new HashMap<>();
    private DynamicTexture texture;
    private ResourceLocation location;
    private int[] uploaded;

    void map(int[] argb, int x, int y, int size, int chunks) {
        if (argb == null) return;
        TextureManager textures = Minecraft.getMinecraft().getTextureManager();
        if (texture == null) {
            texture = new DynamicTexture(SIDE, SIDE);
            location = textures.getDynamicTextureLocation("nexus_zone_map", texture);
        }
        if (uploaded != argb) {
            System.arraycopy(argb, 0, texture.getTextureData(), 0, argb.length);
            texture.updateDynamicTexture();
            uploaded = argb;
        }
        textures.bindTexture(location);
        glColor4f(1, 1, 1, 1);
        int span = chunks * 16;
        float offset = (SIDE - span) / 2f;
        Gui.func_152125_a(x, y, offset, offset, span, span, size, size, SIDE, SIDE);
    }

    void icon(String key, int x, int y, int size) {
        ItemStack stack = icons.computeIfAbsent(key, PanelSprites::iconStack);
        if (LegacyStacks.empty(stack)) return;
        glPushMatrix();
        try {
            glTranslatef(x, y, 0);
            glScalef(size / 16f, size / 16f, 1f);
            LegacyIconRenderer.renderIcon(Minecraft.getMinecraft(), stack);
        } finally {
            glPopMatrix();
        }
    }

    private static ItemStack iconStack(String key) {
        switch (key) {
            case "player": return new ItemStack(Blocks.grass);
            case "zone": return new ItemStack(Blocks.quartz_block);
            default: return LegacyStacks.EMPTY;
        }
    }

    void close() {
        if (location != null) Minecraft.getMinecraft().getTextureManager().deleteTexture(location);
        location = null;
        texture = null;
        uploaded = null;
    }
}
