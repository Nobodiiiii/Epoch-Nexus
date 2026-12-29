package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import java.nio.FloatBuffer;
import org.lwjgl.opengl.GL11;

import static org.lwjgl.opengl.GL32C.GL_CONTEXT_CORE_PROFILE_BIT;
import static org.lwjgl.opengl.GL32C.GL_CONTEXT_PROFILE_MASK;

/** Compatibility-profile state that must never leak between Minecraft and the shared GPU passes. */
final class LegacyGl {
    private LegacyGl() {}

    // A zero-alpha output is valid data for depth/addresses and for clearing an empty sheet.
    // Leave the comparison function and reference untouched. Core profiles have no alpha test.
    enum Alpha implements AutoCloseable {
        UNCHANGED, SUSPENDED;

        static Alpha suspend() {
            if ((GL11.glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_CORE_PROFILE_BIT) != 0
                    || !GL11.glIsEnabled(GL11.GL_ALPHA_TEST)) return UNCHANGED;
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            return SUSPENDED;
        }

        @Override public void close() {
            if (this == SUSPENDED) GL11.glEnable(GL11.GL_ALPHA_TEST);
        }
    }

    static void load(int kind, FloatBuffer buffer, float[] values) {
        GL11.glMatrixMode(kind);
        buffer.clear();
        buffer.put(values).flip();
        RenderGl.api.loadMatrix(buffer);
    }

    static void terrainProjection(CameraFramePacket camera, FloatBuffer buffer) {
        int mode = GL11.glGetInteger(GL11.GL_MATRIX_MODE);
        try {
            load(GL11.GL_PROJECTION, buffer, camera.transform.projection());
        } finally {
            GL11.glMatrixMode(mode);
        }
    }
}
