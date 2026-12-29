package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.BufferUtils;

import java.nio.FloatBuffer;

import static org.lwjgl.opengl.GL11.*;

/** The native highlight is earlier than composition. Draw the selected edges
 * against the composed depth, using the camera that produced that image. */
final class LegacyRayOutline {
    private static final FloatBuffer matrix=BufferUtils.createFloatBuffer(16);
    private LegacyRayOutline() {}

    static void draw(LegacyRays.OutlinedHit hit,CameraFramePacket camera) {
        if (camera==null || camera.transform==null) return;
        int mode=glGetInteger(GL_MATRIX_MODE);
        glPushAttrib(GL_ENABLE_BIT|GL_LINE_BIT|GL_DEPTH_BUFFER_BIT|GL_COLOR_BUFFER_BIT|GL_CURRENT_BIT|GL_VIEWPORT_BIT);
        glMatrixMode(GL_PROJECTION);
        glPushMatrix();
        glMatrixMode(GL_MODELVIEW);
        glPushMatrix();
        try {
            LegacyGl.load(GL_PROJECTION,matrix,camera.transform.projection());
            LegacyGl.load(GL_MODELVIEW,matrix,camera.transform.view());
            glDisable(GL_TEXTURE_2D);
            glDisable(GL_LIGHTING);
            glDisable(GL_ALPHA_TEST);
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(false);
            glDepthFunc(GL_LEQUAL);
            glDepthRange(0,0.999999);
            glLineWidth(2);
            Tessellator batch=Tessellator.getInstance();
            BufferBuilder buffer=batch.getBuilder();
            buffer.begin(GL_LINES,DefaultVertexFormats.POSITION_COLOR);
            for (SpaceMotion.Vector v:hit.outline) {
                buffer.vertex(v.x()-camera.position.x,v.y()-camera.position.y,v.z()-camera.position.z)
                    .color(0,0,0,102).endVertex();
            }
            batch.end();
            Count.SPACE_OUTLINE_DRAW.hit();
        } finally {
            glMatrixMode(GL_MODELVIEW);
            glPopMatrix();
            glMatrixMode(GL_PROJECTION);
            glPopMatrix();
            glMatrixMode(mode);
            glPopAttrib();
        }
    }
}
