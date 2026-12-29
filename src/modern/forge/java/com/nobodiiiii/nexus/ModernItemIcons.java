package com.nobodiiiii.nexus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.ForgeRenderTypes;

import static com.nobodiiiii.nexus.bridge.ItemIconStore.SIZE;

final class ModernItemIcons implements ItemIcons.Renderer<ItemStack> {
    private static final ModernItemIcons INSTANCE = new ModernItemIcons();
    private static final ResourceLocation FALLBACK = new ResourceLocation(ModIdentity.ID, "textures/block/unknown_block.png");
    private final ScreenOverlay target = new ScreenOverlay();
    private final ItemIconPixels pixels = Features.ICONS || Features.MODELS ? new ItemIconPixels() : null;
    private final ResourceLocation[] pages = new ResourceLocation[ItemIcons.TOTAL_PAGES];
    private final AbstractTexture[] textures = new AbstractTexture[ItemIcons.TOTAL_PAGES];

    static void frame() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getOverlay() == null) ItemTransfer.ICONS.frame(mc.level != null && mc.player != null, INSTANCE);
    }

    static void reload() { ItemTransfer.ICONS.reset(INSTANCE); }

    @Override public ItemIconStore.Picture capture(ItemStack stack) {
        if (!Features.ICONS) return ItemIconStore.Picture.label(stack.getHoverName().getString());
        var mc = Minecraft.getInstance();
        var game = mc.getMainRenderTarget();
        var poses = RenderSystem.getModelViewStack();
        var saved = poses.last();
        float[] color = RenderSystem.getShaderColor().clone();
        try (var ignored = PlaceholderLayers.capture()) {
            RenderSystem.backupProjectionMatrix();
            try {
                target.startScreen(SIZE, SIZE, game.isStencilEnabled(),
                    () -> game.frameBufferId, id -> game.frameBufferId = id);
                poses.pushPose();
                poses.setIdentity();
                poses.translate(0, 0, -1000);
                RenderSystem.applyModelViewMatrix();
                RenderSystem.setShaderColor(1,1,1,1);
                RenderSystem.enableDepthTest();
                RenderSystem.depthMask(true);
                StoredItem.renderIcon(mc, stack);
                return pixels.read(target.colorTexture(), Features.NAMES ? stack.getHoverName().getString() : "");
            } finally {
                target.restore();
                while (poses.last() != saved && !poses.clear()) poses.popPose();
                RenderSystem.applyModelViewMatrix();
                RenderSystem.restoreProjectionMatrix();
                RenderSystem.setShaderColor(color[0], color[1], color[2], color[3]);
            }
        }
    }

    @Override public ItemMesh.Snapshot captureModel(ItemStack stack) {
        return StoredItemModel.capture(stack);
    }

    private int page(int index) {
        if (pages[index] == null) {
            AbstractTexture texture = new AbstractTexture() {
                @Override public void load(net.minecraft.server.packs.resources.ResourceManager resources) {}
            };
            ResourceLocation id = new ResourceLocation(ModIdentity.ID, "dynamic/items_" + index);
            pixels.allocate(texture.getId(),index);
            Minecraft.getInstance().getTextureManager().register(id,texture);
            textures[index] = texture;
            pages[index] = id;
        }
        return textures[index].getId();
    }

    @Override public void upload(ItemIcons.Tile tile, byte[] data) {
        pixels.upload(page(tile.page()),tile,data);
    }

    @Override public void uploadSprite(int page, int x, int y, ItemMesh.Sprite sprite) {
        pixels.upload(page(ItemIcons.PAGES+page),x,y,sprite);
    }

    @Override public void release() {
        for (int i = 0; i < pages.length; i++) if (pages[i] != null) {
            Minecraft.getInstance().getTextureManager().release(pages[i]);
            pages[i] = null;
            textures[i] = null;
        }
        target.close();
    }

    static void draw(ItemStack stack, String context, PoseStack pose, MultiBufferSource buffers, int light, int overlay) {
        var tag = Features.ICONS || Features.MODELS ? stack.getTag() : null;
        String key = tag == null ? "" : tag.getString(ItemIconStore.TAG);
        var model = !Features.MODELS || ItemMesh.Context.of(context) == null ? null : ItemTransfer.ICONS.models.lookup(key);
        if (model != null) {
            drawMesh(model,pose,buffers,light,overlay);
            return;
        }
        var tile = Features.ICONS ? ItemTransfer.ICONS.lookup(key) : null;
        var texture = tile == null ? FALLBACK : INSTANCE.pages[tile.page()];
        // The source GUI already shaded this tile. Keep the lightmap and overlay without a second diffuse pass.
        var vertices = buffers.getBuffer(tile != null && "GUI".equals(context)
            ? ForgeRenderTypes.getUnlitTranslucent(texture) : RenderType.entityTranslucent(texture));
        vertex(vertices, pose, tile, 0, 0, light, overlay);
        vertex(vertices, pose, tile, 1, 0, light, overlay);
        vertex(vertices, pose, tile, 1, 1, light, overlay);
        vertex(vertices, pose, tile, 0, 1, light, overlay);
    }

    private static void vertex(VertexConsumer out, PoseStack pose, ItemIcons.Tile tile, int x, int y, int light, int overlay) {
        out.vertex(pose.last().pose(), x, y, .5f).color(255,255,255,255)
            .uv(tile == null ? x : tile.u(x), tile == null ? 1-y : tile.v(y))
            .overlayCoords(overlay).uv2(light).normal(0,1,0).endVertex();
    }

    private static void drawMesh(ItemModels.View view, PoseStack pose, MultiBufferSource buffers,
                                 int light, int overlay) {
        int batch = -1;
        VertexConsumer out = null;
        for (ItemMesh.Face face : view.mesh.faces) {
            ItemModels.Slot slot = view.slots[face.sprite];
            if (batch != slot.batch()) {
                batch = slot.batch();
                ResourceLocation texture = INSTANCE.pages[ItemIcons.PAGES+slot.page];
                out = buffers.getBuffer(slot.layer == ItemModels.Layer.TRANSLUCENT ? RenderType.entityTranslucent(texture)
                    : slot.layer == ItemModels.Layer.CUTOUT ? RenderType.entityCutoutNoCull(texture)
                    : RenderType.entitySolid(texture));
            }
            float[] p = face.vertices;
            for (int i=0; i<4; i++) {
                int k = i*5, c = face.colors[i];
                out.vertex(pose.last().pose(),p[k],p[k+1],p[k+2])
                    .color(c & 255,c >> 8 & 255,c >> 16 & 255,c >>> 24)
                    .uv(slot.u(p[k+3]),slot.v(p[k+4]))
                    .overlayCoords(overlay).uv2(light)
                    .normal(pose.last().normal(),face.nx,face.ny,face.nz).endVertex();
            }
        }
    }
}
