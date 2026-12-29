package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePanelState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.HashMap;
import java.util.Map;

/** One native texture per open panel. The producer publishes immutable ARGB snapshots. */
final class PanelSprites {
    private static final int SIDE = ZonePanelState.GRID_SIZE * 16;
    private final Map<String, ItemStack> icons = new HashMap<>();
    private DynamicTexture texture;
    private ResourceLocation location;
    private int[] uploaded;

    void map(GuiGraphics gui, int[] argb, int x, int y, int size, int chunks) {
        if (argb == null) return;
        if (texture == null) {
            texture = new DynamicTexture(SIDE, SIDE, false);
            location = Minecraft.getInstance().getTextureManager().register("nexus_zone_map", texture);
        }
        if (uploaded != argb) {
            upload(texture, argb, SIDE);
            uploaded = argb;
        }
        int span = chunks * 16;
        float offset = (SIDE - span) / 2f;
        gui.blit(location, x, y, size, size, offset, offset, span, span, SIDE, SIDE);
    }

    static void upload(DynamicTexture texture, int[] argb, int width) {
        var image = texture.getPixels();
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            // NativeImage's packed RGBA integer has red in the low byte.
            image.setPixelRGBA(i % width, i / width, (p & 0xff00ff00) | (p >>> 16 & 255) | (p & 255) << 16);
        }
        texture.upload();
    }

    void icon(GuiGraphics gui, String key, int x, int y, int size) {
        var stack = icons.computeIfAbsent(key, PanelSprites::iconStack);
        if (stack.isEmpty()) return;
        var pose = gui.pose();
        pose.pushPose();
        try {
            pose.translate(x, y, 0);
            pose.scale(size / 16f, size / 16f, 1f);
            gui.renderItem(stack, 0, 0);
        } finally {
            pose.popPose();
        }
    }

    private static ItemStack iconStack(String key) {
        return switch (key) {
            case "player" -> new ItemStack(Items.GRASS_BLOCK);
            case "zone" -> new ItemStack(Items.AMETHYST_BLOCK);
            default -> ItemStack.EMPTY;
        };
    }

    void close() {
        if (location != null) Minecraft.getInstance().getTextureManager().release(location);
        location = null;
        texture = null;
        uploaded = null;
    }
}
