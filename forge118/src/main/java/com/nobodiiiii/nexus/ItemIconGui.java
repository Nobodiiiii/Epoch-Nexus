package com.nobodiiiii.nexus;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import com.mojang.math.Matrix4f;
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
                // These setters only update the render dimensions, leaving GLFW and options alone.
                window.setWidth(SIZE);
                window.setHeight(SIZE);
                window.setGuiScale((double) SIZE / SLOT);
                RenderSystem.disableScissor();
                RenderSystem.setProjectionMatrix(Matrix4f.orthographic(0, SLOT, SLOT, 0, 0, 3000));
                mc.getItemRenderer().renderAndDecorateItem(stack, 0, 0);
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
