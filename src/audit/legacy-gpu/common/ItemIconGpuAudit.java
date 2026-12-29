package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ItemIconStore;
import com.nobodiiiii.nexus.bridge.ItemMesh;
import java.nio.ByteBuffer;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

/** Exercise the same icon read and subimage upload on LWJGL 2 and 3. */
final class ItemIconGpuAudit {
    static void verify(int target) {
        ItemIconPixels pixels = new ItemIconPixels();
        int[] owner = {target};
        int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
        int texture = glGenTextures(), framebuffer = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, target);
        try (ScreenOverlay overlay = new ScreenOverlay()) {
            overlay.startScreen(64,64,false, () -> owner[0], id -> owner[0] = id);
            glEnable(GL_SCISSOR_TEST);
            glScissor(0,0,64,16);
            glClearColor(.5f,0,0,.5f);
            glClear(GL_COLOR_BUFFER_BIT);
            glDisable(GL_SCISSOR_TEST);
            ItemIconStore.Picture icon = pixels.read(overlay.colorTexture(), "test");
            overlay.restore();
            if (owner[0] != target || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != target)
                throw new AssertionError("Icon capture did not restore the game target");
            ItemIcons.Tile tile = new ItemIcons.Tile(1023, "test");
            pixels.allocate(texture,tile.page());
            glBindTexture(GL_TEXTURE_2D,texture);
            if (glGetTexLevelParameteri(GL_TEXTURE_2D,0,GL_TEXTURE_WIDTH)!=1024)
                throw new AssertionError("Icon page size");
            glBindTexture(GL_TEXTURE_2D,bound);
            pixels.upload(texture, tile, icon.rgba());
            if (glGetInteger(GL_TEXTURE_BINDING_2D) != bound) throw new AssertionError("Leaked item atlas");
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            ByteBuffer pixel = ByteBuffer.allocateDirect(4);
            glReadPixels(tile.x(), tile.y(), 1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
            if ((pixel.get(0) & 255) < 253 || Math.abs((pixel.get(3) & 255) - 127.5) > .5)
                throw new AssertionError("Icon alpha: read " + (icon.rgba()[0] & 255) + "/" + (icon.rgba()[3] & 255)
                    + ", uploaded " + (pixel.get(0) & 255) + "/" + (pixel.get(3) & 255) + ", GL " + glGetError());
            glReadPixels(tile.x(), tile.y()+63, 1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
            if (pixel.get(3) != 0 || tile.v(1) <= tile.v(0)) throw new AssertionError("Icon orientation");
            int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
            glPixelStorei(GL_UNPACK_ALIGNMENT,8);
            try {
                pixels.allocate(texture,ItemIcons.PAGES);
                byte[] rgba = new byte[3*2*4];
                rgba[1] = 41;
                rgba[12] = 97;
                rgba[15] = (byte)181;
                int x = ItemModels.PAGE_SIZE-3, y = ItemModels.PAGE_SIZE-2;
                pixels.upload(texture,x,y,new ItemMesh.Sprite(3,2,rgba));
                if (glGetInteger(GL_TEXTURE_BINDING_2D)!=bound || glGetInteger(GL_UNPACK_ALIGNMENT)!=8)
                    throw new AssertionError("Mesh atlas leaked texture or alignment state");
                glReadPixels(x,y,1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
                if (pixel.get(1)!=41) throw new AssertionError("Mesh sprite top row");
                glReadPixels(x,y+1,1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
                if (pixel.get(0)!=97 || (pixel.get(3)&255)!=181) throw new AssertionError("Mesh sprite row stride or alpha");
                System.out.println("PASS mesh atlas allocation, odd sprite rows, alpha and pixel-store state");
            } finally {
                glPixelStorei(GL_UNPACK_ALIGNMENT,alignment);
            }
            System.out.println("PASS isolated item texture, straight alpha, atlas tile 1023 and GL restore");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, target);
            glBindTexture(GL_TEXTURE_2D, bound);
            glDeleteFramebuffers(framebuffer);
            glDeleteTextures(texture);
        }
    }
}
