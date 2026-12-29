package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.entity.RenderItem;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.IItemRenderer;
import static org.lwjgl.opengl.GL11.*;

final class LegacyIconRenderer implements IItemRenderer {
    static void renderIcon(Minecraft mc, ItemStack stack) {
        glPushAttrib(GL_ENABLE_BIT | GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_TEXTURE_BIT | GL_CURRENT_BIT | GL_LIGHTING_BIT);
        try {
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            RenderHelper.enableGUIStandardItemLighting();
            RenderItem.getInstance().renderItemAndEffectIntoGUI(mc.fontRenderer, mc.getTextureManager(), stack, 0, 0);
        } finally {
            glPopAttrib();
        }
    }

    @Override public boolean handleRenderType(ItemStack stack, ItemRenderType type) {
        return type == ItemRenderType.INVENTORY || type == ItemRenderType.ENTITY
            || type == ItemRenderType.EQUIPPED || type == ItemRenderType.EQUIPPED_FIRST_PERSON;
    }

    @Override public boolean shouldUseRenderHelper(ItemRenderType type, ItemStack stack, ItemRendererHelper helper) {
        if (type == ItemRenderType.INVENTORY) return false;
        if (helper == ItemRendererHelper.ENTITY_ROTATION || helper == ItemRendererHelper.ENTITY_BOBBING)
            return type == ItemRenderType.ENTITY;
        if (!Features.MODELS || (helper != ItemRendererHelper.BLOCK_3D && helper != ItemRendererHelper.EQUIPPED_BLOCK)) return false;
        ItemModels.View view = LegacyItems.ICONS.models.peek(LegacyItemIcons.key(stack));
        return view != null && view.mesh.gui3d;
    }

    @Override public void renderItem(ItemRenderType type, ItemStack stack, Object... args) {
        glPushAttrib(GL_ENABLE_BIT | GL_COLOR_BUFFER_BIT | GL_TEXTURE_BIT | GL_CURRENT_BIT);
        glPushMatrix();
        try {
            glDisable(GL_CULL_FACE);
            glEnable(GL_ALPHA_TEST);
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            glColor4f(1,1,1,1);
            boolean gui = type == ItemRenderType.INVENTORY;
            ItemModels.View view = gui || !Features.MODELS ? null : LegacyItems.ICONS.models.lookup(LegacyItemIcons.key(stack));
            boolean block = view != null && view.mesh.gui3d;
            if (type == ItemRenderType.ENTITY) {
                // Forge already applies the half-size item scale and the native bob/spin.
                if (block) glScalef(.5f,.5f,.5f);
                glTranslatef(-.5f,block ? -.5f : 0,view == null ? 0 : -.5f);
            } else if (view != null && !block) glTranslatef(0,0,-.5f);
            if (view != null) {
                draw(view);
                return;
            }
            ItemIcons.Tile tile = LegacyItemIcons.bind(stack);
            glDisable(GL_LIGHTING);
            Tessellator out = Tessellator.instance;
            out.startDrawingQuads();
            vertex(out, tile, gui, 0,0);
            vertex(out, tile, gui, 1,0);
            vertex(out, tile, gui, 1,1);
            vertex(out, tile, gui, 0,1);
            out.draw();
        } finally {
            glPopMatrix();
            glPopAttrib();
        }
    }

    private static void draw(ItemModels.View view) {
        Tessellator out = Tessellator.instance;
        int active = -1;
        for (ItemMesh.Face face : view.mesh.faces) {
            ItemModels.Slot slot = view.slots[face.sprite];
            if (active != slot.batch()) {
                if (active != -1) out.draw();
                active = slot.batch();
                LegacyItemIcons.bindSprite(slot.page);
                if (slot.layer == ItemModels.Layer.TRANSLUCENT) glEnable(GL_BLEND); else glDisable(GL_BLEND);
                out.startDrawingQuads();
            }
            out.setNormal(face.nx,face.ny,face.nz);
            float[] p = face.vertices;
            for (int i=0; i<4; i++) {
                int k = i*5, c = face.colors[i];
                out.setColorRGBA(c & 255,c >> 8 & 255,c >> 16 & 255,c >>> 24);
                out.addVertexWithUV(p[k],p[k+1],p[k+2],slot.u(p[k+3]),slot.v(p[k+4]));
            }
        }
        if (active != -1) out.draw();
    }

    private static void vertex(Tessellator out, ItemIcons.Tile tile, boolean gui, int x, int y) {
        out.addVertexWithUV(gui ? 16*x : x, gui ? 16*(1-y) : y, 0,
            tile == null ? x : tile.u(x), tile == null ? 1-y : tile.v(y));
    }
}
