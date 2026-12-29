package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;

/** Mojang's framebuffer owner changes while a native remote screen is drawn. */
public final class ZoneOverlayPass extends ScreenOverlay {
    void startScreen(RenderTarget game) {
        startScreen(game.viewWidth,game.viewHeight,game.isStencilEnabled(),
            () -> game.frameBufferId, id -> game.frameBufferId = id);
    }

    boolean paintScreenTexture(int source, int width, int height, RenderTarget target) {
        return width == target.viewWidth && height == target.viewHeight && paintScreenTexture(source,width,height,target.frameBufferId);
    }
}
