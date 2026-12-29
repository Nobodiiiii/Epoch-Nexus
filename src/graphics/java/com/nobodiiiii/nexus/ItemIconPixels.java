package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore.Picture;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL15;
import static com.nobodiiiii.nexus.bridge.ItemIconStore.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING;

/** Only the private 64 x 64 item texture is downloaded. Never sample a window or a game frame. */
final class ItemIconPixels {
    private final ByteBuffer transfer = ByteBuffer.allocateDirect(ItemMesh.MAX_EDGE * ItemMesh.MAX_EDGE * 4);

    Picture read(int texture, String name) {
        transfer.clear().limit(BYTES);
        transfer(texture, 0,0,SIZE,SIZE,true,false);
        byte[] pixels = new byte[BYTES];
        transfer.get(pixels);
        // ScreenOverlay blends onto transparent black. Convert to straight alpha for item shaders.
        boolean visible = false;
        for (int i = 0; i < pixels.length; i += 4) {
            int alpha = pixels[i+3] & 255;
            if (alpha == 0) continue;
            visible = true;
            if (alpha < 255) for (int k = 0; k < 3; k++)
                pixels[i+k] = (byte)Math.min(255, ((pixels[i+k] & 255) * 255 + alpha / 2) / alpha);
        }
        if (!visible) throw new IllegalStateException("Empty native item icon");
        return new Picture(name.substring(0, Math.min(256, name.length())), pixels);
    }

    void upload(int texture, ItemIcons.Tile tile, byte[] data) {
        transfer.clear();
        transfer.put(data).flip();
        transfer(texture, tile.x(),tile.y(),SIZE,SIZE,false,false);
    }

    void upload(int texture, int x, int y, ItemMesh.Sprite sprite) {
        transfer.clear();
        transfer.put(sprite.rgba()).flip();
        transfer(texture,x,y,sprite.width(),sprite.height(),false,false);
    }

    // Allocate on the GPU only. A DynamicTexture would retain a full CPU shadow per page.
    void allocate(int texture, int page) {
        int size = page < ItemIcons.PAGES ? ItemIcons.PAGE_SIZE : ItemModels.PAGE_SIZE;
        transfer(texture,0,0,size,size,false,true);
    }

    private void transfer(int texture, int x, int y, int width, int height, boolean read, boolean allocate) {
        int buffer = read ? GL_PIXEL_PACK_BUFFER : GL_PIXEL_UNPACK_BUFFER;
        int length = read ? GL_PACK_ROW_LENGTH : GL_UNPACK_ROW_LENGTH;
        int rows = read ? GL_PACK_SKIP_ROWS : GL_UNPACK_SKIP_ROWS;
        int columns = read ? GL_PACK_SKIP_PIXELS : GL_UNPACK_SKIP_PIXELS;
        int alignment = read ? GL_PACK_ALIGNMENT : GL_UNPACK_ALIGNMENT;
        int oldBuffer = glGetInteger(read ? GL_PIXEL_PACK_BUFFER_BINDING : GL_PIXEL_UNPACK_BUFFER_BINDING);
        int oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
        int oldLength = glGetInteger(length), oldRows = glGetInteger(rows), oldColumns = glGetInteger(columns);
        int oldAlignment = glGetInteger(alignment);
        try {
            GL15.glBindBuffer(buffer, 0);
            glPixelStorei(length, 0);
            glPixelStorei(rows, 0);
            glPixelStorei(columns, 0);
            glPixelStorei(alignment, 1);
            glBindTexture(GL_TEXTURE_2D, texture);
            if (read) glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, transfer);
            else if (allocate) {
                glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
                glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,width,height,0,GL_RGBA,GL_UNSIGNED_BYTE,(ByteBuffer)null);
            } else glTexSubImage2D(GL_TEXTURE_2D,0,x,y,width,height,GL_RGBA,GL_UNSIGNED_BYTE,transfer);
        } finally {
            glBindTexture(GL_TEXTURE_2D, oldTexture);
            glPixelStorei(length, oldLength);
            glPixelStorei(rows, oldRows);
            glPixelStorei(columns, oldColumns);
            glPixelStorei(alignment,oldAlignment);
            GL15.glBindBuffer(buffer, oldBuffer);
        }
    }
}
