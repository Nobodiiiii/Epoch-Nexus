package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ColumnWindow;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneBoxOutline;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import static org.lwjgl.opengl.GL32C.*;

/**
 * Let the game draw each translucent batch once, retaining its textures, light and cutout test.
 * Accumulate premultiplied color over transparent black, with private copies of the opaque Z buffer.
 */
final class LegacyTranslucentPass implements AutoCloseable {
    private final ZoneNativeTarget front = new ZoneNativeTarget(), rear = new ZoneNativeTarget();
    private ZoneBoxOutline split;
    private Vec3 eye;
    private Area nativeArea;
    private int width, height;
    int modelDepth;
    private boolean back, haveRear, depthWrite, blend;
    private int game = -1, src, dst, srcAlpha, dstAlpha, rgbEquation, alphaEquation;
    private boolean red, green, blue, alpha;

    ZoneOpaquePass.Source snapshot(int fbo, CameraFramePacket camera, Area area) {
        return front.snapshot(fbo, camera.width, camera.height, area, true);
    }

    void begin(int fbo, CameraFramePacket camera, Area area, boolean special) {
        eye = camera.eye();
        split = special ? null : boundary(camera, eye);
        back = haveRear = false;
        nativeArea = area;
        width = camera.width;
        height = camera.height;

        depthWrite = GL11.glGetBoolean(GL_DEPTH_WRITEMASK);
        blend = GL30.glIsEnabledi(GL_BLEND, 0);
        src = GL11.glGetInteger(GL_BLEND_SRC_RGB);
        dst = GL11.glGetInteger(GL_BLEND_DST_RGB);
        srcAlpha = GL11.glGetInteger(GL_BLEND_SRC_ALPHA);
        dstAlpha = GL11.glGetInteger(GL_BLEND_DST_ALPHA);
        rgbEquation = GL11.glGetInteger(GL_BLEND_EQUATION_RGB);
        alphaEquation = GL11.glGetInteger(GL_BLEND_EQUATION_ALPHA);
        try (var stack = RenderScratch.open()) {
            ByteBuffer mask = stack.malloc(4);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 0, mask);
            red = mask.get(0) != 0;
            green = mask.get(1) != 0;
            blue = mask.get(2) != 0;
            alpha = mask.get(3) != 0;
        }
        game = fbo;
        try {
            GL30.glColorMaski(0, true, true, true, true);
            front.clearColor();
            GL11.glDepthMask(true);
            GL30.glEnablei(GL_BLEND, 0);
            GL20.glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
            GL14.glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        } catch (RuntimeException | Error failure) {
            restore();
            throw failure;
        }
    }

    private static ZoneBoxOutline boundary(CameraFramePacket camera, Vec3 eye) {
        ZoneBounds terrain = camera.zoneBounds.terrain();
        if (terrain.empty() || terrain.contains(eye.x, eye.y, eye.z)) return null;
        if (!terrain.isBlockBox()) return new ZoneBoxOutline(terrain.minX,terrain.minY,terrain.minZ,
            terrain.maxX,terrain.maxY,terrain.maxZ);
        ZoneBounds nearest = null;
        double best = Double.POSITIVE_INFINITY;
        for (ZoneBounds part : terrain.renderParts()) {
            double distance = part.distanceToBoundary(eye.x, eye.y, eye.z);
            if (distance < best) {
                nearest = part;
                best = distance;
            }
        }
        // Reuse the camera's compact column cover. Generated columns have no
        // vertical entry plane and need no individual ZoneBounds allocation.
        ColumnWindow.Rect selected = null;
        double distance2 = best*best;
        for (var area : camera.generated().rectangles) {
            double dx = Math.max(0,Math.max(area.x()*16-eye.x,eye.x-area.endX()*16));
            double dz = Math.max(0,Math.max(area.z()*16-eye.z,eye.z-area.endZ()*16));
            if (dx*dx+dz*dz < distance2) {
                distance2 = dx*dx+dz*dz;
                selected = area;
            }
        }
        if (selected != null) return new ZoneBoxOutline(selected.x()*16,terrain.minY,selected.z()*16,
            selected.endX()*16,terrain.maxY,selected.endZ()*16,true);
        return nearest == null ? null : ZoneBoxOutline.of(nearest);
    }

    boolean routingSections() { return game >= 0 && split != null; }

    // On a ray through a box, sections wholly on the eye side of any entry plane are in
    // front. The other exterior sections are behind it. Batching renderers without a
    // per-section callback keep the single native accumulation in the first target.
    void section(int x, int y, int z) {
        boolean behind = !eyeSide(eye.x, x, split.minX(), split.maxX())
            && (split.wholeColumn() || !eyeSide(eye.y, y, split.minY(), split.maxY()))
            && !eyeSide(eye.z, z, split.minZ(), split.maxZ());
        if (behind == back) return;
        if (behind && !haveRear) {
            // The original game depth is still untouched. Batched and single-interval paths
            // never need to allocate, blit or clear this second full-resolution target.
            try {
                rear.snapshot(game, width, height, nativeArea, false);
                rear.clearColor();
                haveRear = true;
            } catch (RuntimeException | LinkageError failure) {
                split = null;
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, front.framebuffer());
                throw failure;
            }
        } else {
            GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, (behind ? rear : front).framebuffer());
        }
        back = behind;
    }

    private static boolean eyeSide(double eye, int origin, double low, double high) {
        return eye < low && origin + 16 <= low || eye >= high && origin >= high;
    }

    void restore() {
        if (game < 0) return;
        GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, game);
        GL11.glDepthMask(depthWrite);
        GL14.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
        GL20.glBlendEquationSeparate(rgbEquation, alphaEquation);
        if (blend) GL30.glEnablei(GL_BLEND, 0);
        else GL30.glDisablei(GL_BLEND, 0);
        GL30.glColorMaski(0, red, green, blue, alpha);
        game = -1;
        split = null;
        eye = null;
        nativeArea = null;
    }

    // The shared resolve deliberately discards pixels without a peer contribution.
    // Restore native terrain there at full resolution and leave the game's opaque depth intact.
    void paint(ScreenOverlay screen, int target, int width, int height) {
        if (haveRear) screen.paintScreenTexture(rear.color(), width, height, target);
        screen.paintScreenTexture(front.color(), width, height, target);
    }

    ZoneMainComposite.Local local(ZoneOpaquePass base) {
        return new ZoneMainComposite.Local(base.colorTexture(), base.depthTexture(),
            front.color(), front.depth(), haveRear ? rear.color() : 0, haveRear ? rear.depth() : 0,
            true, modelDepth != 0, modelDepth);
    }

    ZoneNativeTarget first() { return front; }
    ZoneNativeTarget second() { return haveRear ? rear : null; }

    @Override public void close() {
        restore();
        front.close();
        rear.close();
    }
}
