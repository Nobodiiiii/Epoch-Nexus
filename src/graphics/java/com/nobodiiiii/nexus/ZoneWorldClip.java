package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.ScissorRect;
import static org.lwjgl.opengl.GL11.*;

/** The hidden renderer only needs fragments inside the transmitted region. */
final class ZoneWorldClip implements AutoCloseable {
    private int x, y, width, height;
    private boolean active, enabled;

    void begin(ScissorRect crop, int viewHeight) {
        close();
        try (var scratch = RenderScratch.open()) {
            var old = scratch.mallocInt(4);
            RenderGl.api.integers(GL_SCISSOR_BOX, old);
            x = old.get(0);
            y = old.get(1);
            width = old.get(2);
            height = old.get(3);
        }
        enabled = glIsEnabled(GL_SCISSOR_TEST);
        active = true;
        glEnable(GL_SCISSOR_TEST);
        glScissor(crop.left, viewHeight - crop.bottom, crop.right - crop.left, crop.bottom - crop.top);
    }

    @Override public void close() {
        if (!active) return;
        active = false;
        glScissor(x, y, width, height);
        if (enabled) glEnable(GL_SCISSOR_TEST);
        else glDisable(GL_SCISSOR_TEST);
    }
}
