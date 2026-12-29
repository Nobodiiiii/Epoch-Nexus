package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.Texture;
import net.minecraft.resources.IReloadableResourceManager;
import net.minecraft.client.renderer.tileentity.ItemStackTileEntityRenderer;
import net.minecraft.client.renderer.model.ItemCameraTransforms;
import net.minecraft.client.renderer.IRenderTypeBuffer;
import net.minecraft.client.renderer.RenderType;
import com.mojang.blaze3d.matrix.MatrixStack;
import com.mojang.blaze3d.vertex.IVertexBuilder;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

import static com.nobodiiiii.nexus.bridge.ItemIconStore.SIZE;
import static org.lwjgl.opengl.GL11.*;

final class LegacyItemIcons extends ItemStackTileEntityRenderer implements ItemIcons.Renderer<ItemStack> {
    static final LegacyItemIcons INSTANCE = new LegacyItemIcons();
    private static final ResourceLocation FALLBACK = new ResourceLocation(ModIdentity.ID, "textures/block/unknown_block.png");
    private final ScreenOverlay target = new ScreenOverlay();
    private final ItemIconPixels pixels = Features.ICONS || Features.MODELS ? new ItemIconPixels() : null;
    private final Texture[] textures = new Texture[ItemIcons.TOTAL_PAGES];
    private final ResourceLocation[] pages = new ResourceLocation[ItemIcons.TOTAL_PAGES];

    static void listen() {
        IReloadableResourceManager resources = (IReloadableResourceManager)Minecraft.getInstance().getResourceManager();
        resources.registerReloadListener((net.minecraft.resources.IResourceManagerReloadListener)manager -> {
            LegacyItems.ICONS.reset(INSTANCE);
            LegacyAppearance.reload();
        });
    }

    static void frame(Minecraft mc) {
        LegacyItems.ICONS.frame(LegacyBindings.hasLevel(mc) && LegacyBindings.clientPlayer(mc) != null, INSTANCE);
    }

    @Override public ItemIconStore.Picture capture(ItemStack stack) {
        if (!Features.ICONS) return ItemIconStore.Picture.label(stack.getHoverName().getString());
        Minecraft mc = Minecraft.getInstance();
        Framebuffer game = mc.getMainRenderTarget();
        int mode = glGetInteger(GL_MATRIX_MODE);
        glMatrixMode(GL_PROJECTION);
        glPushMatrix();
        glLoadIdentity();
        glOrtho(0,16,16,0,0,3000);
        glMatrixMode(GL_MODELVIEW);
        glPushMatrix();
        glLoadIdentity();
        glTranslatef(0,0,-1000);
        try {
            target.startScreen(SIZE, SIZE, glGetInteger(GL_STENCIL_BITS) > 0,
                () -> game.frameBufferId, id -> game.frameBufferId = id);
            mc.getItemRenderer().renderAndDecorateItem(stack,0,0);
            return pixels.read(target.colorTexture(), Features.NAMES ? stack.getHoverName().getString() : "");
        } finally {
            target.restore();
            glMatrixMode(GL_MODELVIEW);
            glPopMatrix();
            glMatrixMode(GL_PROJECTION);
            glPopMatrix();
            glMatrixMode(mode);
        }
    }

    @Override public ItemMesh.Snapshot captureModel(ItemStack stack) {
        return StoredItemModel.capture(stack);
    }

    private int page(int index) {
        if (pages[index] == null) {
            Texture texture = new Texture() {
                @Override public void load(net.minecraft.resources.IResourceManager resources) {}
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

    @Override public void renderByItem(ItemStack stack, ItemCameraTransforms.TransformType type, MatrixStack pose,
                                       IRenderTypeBuffer buffers, int light, int overlay) {
        String key = stack.hasTag() ? stack.getTag().getString(ItemIconStore.TAG) : "";
        ItemModels.View model = !Features.MODELS || ItemMesh.Context.of(type.name()) == null ? null : LegacyItems.ICONS.models.lookup(key);
        if (model != null) {
            drawMesh(model,pose,buffers,light,overlay);
            return;
        }
        ItemIcons.Tile tile = Features.ICONS ? LegacyItems.ICONS.lookup(key) : null;
        ResourceLocation texture = tile == null ? FALLBACK : INSTANCE.pages[tile.page()];
        IVertexBuilder out = buffers.getBuffer(RenderType.entityTranslucent(texture));
        for (int i = 0; i < 4; i++) {
            int x = i == 1 || i == 2 ? 1 : 0, y = i >= 2 ? 1 : 0;
            out.vertex(pose.last().pose(),x,y,.5f).color(255,255,255,255)
                .uv(tile == null ? x : tile.u(x),tile == null ? 1-y : tile.v(y))
                .overlayCoords(overlay).uv2(light).normal(0,1,0).endVertex();
        }
    }

    private static void drawMesh(ItemModels.View view, MatrixStack pose, IRenderTypeBuffer buffers,
                                 int light, int overlay) {
        int batch = -1;
        IVertexBuilder out = null;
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
