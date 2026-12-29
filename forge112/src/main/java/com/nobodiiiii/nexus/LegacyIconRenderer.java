package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntityItemStackRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.item.ItemStack;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;

final class LegacyIconRenderer extends TileEntityItemStackRenderer {
    // In 1.12 the TEISR call immediately follows handlePerspective but has no
    // context argument. Consume the render-thread hint once, including on a miss.
    private static ItemMesh.Context next;
    static void perspective(ItemMesh.Context context) { next = context; }

    static void renderIcon(Minecraft mc, ItemStack stack) {
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        boolean lit = glIsEnabled(GL_LIGHTING), blend = glIsEnabled(GL_BLEND);
        boolean depth = glIsEnabled(GL_DEPTH_TEST), write = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean alpha = glIsEnabled(GL_ALPHA_TEST), cull = glIsEnabled(GL_CULL_FACE);
        try {
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            RenderHelper.enableGUIStandardItemLighting();
            mc.getRenderItem().renderItemAndEffectIntoGUI(stack, 0, 0);
        } finally {
            RenderHelper.disableStandardItemLighting();
            if (lit) GlStateManager.enableLighting();
            if (depth) GlStateManager.enableDepth(); else GlStateManager.disableDepth();
            if (blend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
            if (alpha) GlStateManager.enableAlpha(); else GlStateManager.disableAlpha();
            if (cull) GlStateManager.enableCull(); else GlStateManager.disableCull();
            GlStateManager.depthMask(write);
            GlStateManager.bindTexture(texture);
            GlStateManager.color(1,1,1,1);
        }
    }

    @Override public void renderByItem(ItemStack stack) {
        ItemMesh.Context context = next;
        next = null;
        ItemModels.View model = !Features.MODELS || context == null ? null : LegacyItems.ICONS.models.lookup(LegacyItemIcons.key(stack));
        int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
        boolean lit = glIsEnabled(GL_LIGHTING), cull = glIsEnabled(GL_CULL_FACE);
        try {
            if (model != null) {
                draw(model);
                return;
            }
            ItemIcons.Tile tile = LegacyItemIcons.bind(stack);
            GlStateManager.disableLighting();
            GlStateManager.disableCull();
            Tessellator batch = Tessellator.getInstance();
            BufferBuilder out = batch.getBuffer();
            out.begin(GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            vertex(out, tile, 0,0);
            vertex(out, tile, 1,0);
            vertex(out, tile, 1,1);
            vertex(out, tile, 0,1);
            batch.draw();
        } finally {
            GlStateManager.bindTexture(texture);
            if (lit) GlStateManager.enableLighting();
            if (cull) GlStateManager.enableCull();
        }
    }

    private static void draw(ItemModels.View view) {
        Tessellator batch = Tessellator.getInstance();
        BufferBuilder out = batch.getBuffer();
        boolean blend = glIsEnabled(GL_BLEND), alpha = glIsEnabled(GL_ALPHA_TEST);
        int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
        int srcA = glGetInteger(GL_BLEND_SRC_ALPHA), dstA = glGetInteger(GL_BLEND_DST_ALPHA);
        try {
            GlStateManager.enableAlpha();
            GlStateManager.disableCull();
            int active = -1;
            for (ItemMesh.Face face : view.mesh.faces) {
                ItemModels.Slot slot = view.slots[face.sprite];
                if (active != slot.batch()) {
                    if (active != -1) batch.draw();
                    active = slot.batch();
                    LegacyItemIcons.bindSprite(slot.page);
                    if (slot.layer == ItemModels.Layer.TRANSLUCENT) {
                        GlStateManager.enableBlend();
                        GlStateManager.tryBlendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ZERO);
                    } else GlStateManager.disableBlend();
                    out.begin(GL_QUADS,DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
                }
                float[] p = face.vertices;
                for (int i=0; i<4; i++) {
                    int k = i*5, c = face.colors[i];
                    out.pos(p[k],p[k+1],p[k+2]).tex(slot.u(p[k+3]),slot.v(p[k+4]))
                        .color(c & 255,c >> 8 & 255,c >> 16 & 255,c >>> 24)
                        .normal(face.nx,face.ny,face.nz).endVertex();
                }
            }
            if (active != -1) batch.draw();
        } finally {
            GlStateManager.tryBlendFuncSeparate(src,dst,srcA,dstA);
            if (blend) GlStateManager.enableBlend(); else GlStateManager.disableBlend();
            if (!alpha) GlStateManager.disableAlpha();
            GlStateManager.color(1,1,1,1);
        }
    }

    private static void vertex(BufferBuilder out, ItemIcons.Tile tile, int x, int y) {
        out.pos(x, y, .5).tex(tile == null ? x : tile.u(x), tile == null ? 1-y : tile.v(y)).endVertex();
    }
}
