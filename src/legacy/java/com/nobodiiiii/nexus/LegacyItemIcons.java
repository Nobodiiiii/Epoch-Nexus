package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.IReloadableResourceManager;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import static com.nobodiiiii.nexus.bridge.ItemIconStore.SIZE;
import static org.lwjgl.opengl.GL11.*;

final class LegacyItemIcons implements ItemIcons.Renderer<ItemStack> {
    private static final LegacyItemIcons INSTANCE = new LegacyItemIcons();
    private static final ResourceLocation FALLBACK = new ResourceLocation(ModIdentity.ID, "textures/block/unknown_block.png");
    private final ScreenOverlay target = new ScreenOverlay();
    private final ItemIconPixels pixels = Features.ICONS || Features.MODELS ? new ItemIconPixels() : null;
    private final AbstractTexture[] textures = new AbstractTexture[ItemIcons.TOTAL_PAGES];
    private final ResourceLocation[] pages = new ResourceLocation[ItemIcons.TOTAL_PAGES];

    static void listen() {
        IReloadableResourceManager resources = (IReloadableResourceManager)Minecraft.getMinecraft().getResourceManager();
        resources.registerReloadListener(manager -> LegacyItems.ICONS.reset(INSTANCE));
    }

    static void frame(Minecraft mc) {
        LegacyItems.ICONS.frame(LegacyBindings.hasLevel(mc) && LegacyBindings.clientPlayer(mc) != null, INSTANCE);
    }

    @Override public ItemIconStore.Picture capture(ItemStack stack) {
        if (!Features.ICONS) return ItemIconStore.Picture.label(stack.getDisplayName());
        Minecraft mc = Minecraft.getMinecraft();
        Framebuffer game = mc.getFramebuffer();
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
                () -> game.framebufferObject, id -> game.framebufferObject = id);
            LegacyIconRenderer.renderIcon(mc, stack);
            return pixels.read(target.colorTexture(), Features.NAMES ? stack.getDisplayName() : "");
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

    static final class Frame {
        final int width, height;
        final int[] argb;

        Frame(int width, int height, int[] argb) {
            this.width = width;
            this.height = height;
            this.argb = argb;
        }

        int add(ItemMesh.Builder builder, TextureAtlasSprite sprite) {
            return builder.argbSprite(sprite,width,height,argb);
        }
    }

    // 1.7 discards non-animated sprite frames after stitching. Resolve the same
    // active resource on the source client, never download the whole game atlas.
    static Frame texels(TextureAtlasSprite sprite, String folder) {
        int w = sprite.getIconWidth(), h = sprite.getIconHeight();
        if (sprite.getFrameCount() > 0) {
            int[][] frame = sprite.getFrameTextureData(0);
            if (frame != null && frame.length > 0 && frame[0] != null && frame[0].length == (long)w*h)
                return new Frame(w,h,frame[0]);
        }
        String id = new ResourceLocation(sprite.getIconName()).toString();
        int separator = id.indexOf(':');
        if (w < 1 || h < 1 || w > 4096 || h > 4096 || separator < 1 || id.contains("..") || id.indexOf('\\') >= 0)
            throw new IllegalArgumentException("Invalid item sprite");
        ResourceLocation file = new ResourceLocation(id.substring(0,separator),"textures/"+folder+id.substring(separator+1)+".png");
        try (InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(file).getInputStream()) {
            return decode(in,w,h);
        } catch (IOException unavailable) {
            throw new IllegalArgumentException("No static sprite",unavailable);
        }
    }

    // Subsample while decoding so a high-resolution pack does not allocate a second
    // full-size BufferedImage and int[] just to recover one small sprite.
    static Frame decode(InputStream in, int w, int h) throws IOException {
        ImageReader reader = ImageIO.getImageReadersByFormatName("png").next();
        try (ImageInputStream stream = ImageIO.createImageInputStream(in)) {
            reader.setInput(stream,true,true);
            if (reader.getWidth(0) != w || reader.getHeight(0) < h) throw new IOException("Missing or resized sprite");
            ImageReadParam params = reader.getDefaultReadParam();
            params.setSourceRegion(new Rectangle(0,0,w,h));
            int dx = (w+ItemMesh.MAX_EDGE-1)/ItemMesh.MAX_EDGE, dy = (h+ItemMesh.MAX_EDGE-1)/ItemMesh.MAX_EDGE;
            params.setSourceSubsampling(dx,dy,dx/2,dy/2);
            BufferedImage image = reader.read(0,params);
            int width = image.getWidth(), height = image.getHeight();
            return new Frame(width,height,image.getRGB(0,0,width,height,null,0,width));
        } finally {
            reader.dispose();
        }
    }

    static int sprite(ItemMesh.Builder builder, TextureAtlasSprite sprite, String folder) {
        int index = builder.spriteIndex(sprite);
        return index >= 0 ? index : texels(sprite,folder).add(builder,sprite);
    }

    // Classic RenderBlocks can issue additional draws outside the six face callbacks.
    static ItemMesh.Snapshot isolated(java.util.function.Supplier<ItemMesh.Snapshot> draw) {
        Framebuffer game = Minecraft.getMinecraft().getFramebuffer();
        try {
            INSTANCE.target.startScreen(SIZE,SIZE,glGetInteger(GL_STENCIL_BITS)>0,
                () -> game.framebufferObject, id -> game.framebufferObject = id);
            return draw.get();
        } finally {
            INSTANCE.target.restore();
        }
    }

    private int page(int index) {
        if (pages[index] == null) {
            AbstractTexture texture = new AbstractTexture() {
                @Override public void loadTexture(net.minecraft.client.resources.IResourceManager resources) {}
            };
            ResourceLocation id = new ResourceLocation(ModIdentity.ID, "dynamic/items_" + index);
            pixels.allocate(texture.getGlTextureId(),index);
            Minecraft.getMinecraft().getTextureManager().loadTexture(id,texture);
            textures[index] = texture;
            pages[index] = id;
        }
        return textures[index].getGlTextureId();
    }

    @Override public void upload(ItemIcons.Tile tile, byte[] data) {
        pixels.upload(page(tile.page()),tile,data);
    }

    @Override public void uploadSprite(int page, int x, int y, ItemMesh.Sprite sprite) {
        pixels.upload(page(ItemIcons.PAGES+page),x,y,sprite);
    }

    @Override public void release() {
        for (int i = 0; i < pages.length; i++) if (pages[i] != null) {
            Minecraft.getMinecraft().getTextureManager().deleteTexture(pages[i]);
            pages[i] = null;
            textures[i] = null;
        }
        target.close();
    }

    static String key(ItemStack stack) {
        return stack.hasTagCompound() ? stack.getTagCompound().getString(ItemIconStore.TAG) : "";
    }

    static void bindSprite(int page) {
        Minecraft.getMinecraft().getTextureManager().bindTexture(INSTANCE.pages[ItemIcons.PAGES+page]);
    }

    static ItemIcons.Tile bind(ItemStack stack) {
        ItemIcons.Tile tile = Features.ICONS ? LegacyItems.ICONS.lookup(key(stack)) : null;
        Minecraft.getMinecraft().getTextureManager().bindTexture(tile == null ? FALLBACK : INSTANCE.pages[tile.page()]);
        return tile;
    }
}
