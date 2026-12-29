package com.nobodiiiii.nexus;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

import static com.nobodiiiii.nexus.bridge.ItemIconStore.SIZE;
import static org.lwjgl.opengl.GL11C.*;

final class ItemIconGui {
    private static final int SLOT = 16;

    static void render(Minecraft mc, ItemStack stack) {
        var window = mc.getWindow();
        int width = window.getWidth(), height = window.getHeight();
        double scale = window.getGuiScale();
        try (var memory = MemoryStack.stackPush()) {
            boolean clipped = glIsEnabled(GL_SCISSOR_TEST);
            var box = memory.mallocInt(4);
            glGetIntegerv(GL_SCISSOR_BOX, box);
            try {
                // GuiGraphics converts GUI clips using Window's framebuffer metrics, not GL_VIEWPORT.
                // These setters only update the render dimensions, leaving GLFW and options alone.
                window.setWidth(SIZE);
                window.setHeight(SIZE);
                window.setGuiScale((double) SIZE / SLOT);
                RenderSystem.disableScissor();
                RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(0, SLOT, SLOT, 0, 0, 3000),
                    VertexSorting.ORTHOGRAPHIC_Z);
                var gui = new GuiGraphics(mc, mc.renderBuffers().bufferSource());
                gui.renderItem(stack, 0, 0);
                gui.flush();
            } finally {
                window.setWidth(width);
                window.setHeight(height);
                window.setGuiScale(scale);
                if (clipped) RenderSystem.enableScissor(box.get(0), box.get(1), box.get(2), box.get(3));
                else {
                    RenderSystem.disableScissor();
                    glScissor(box.get(0), box.get(1), box.get(2), box.get(3));
                }
            }
        }
    }
}
