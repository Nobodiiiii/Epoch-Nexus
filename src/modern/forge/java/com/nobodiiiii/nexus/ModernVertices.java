package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.*;

final class ModernVertices {
    private ModernVertices() {}

    static BufferBuilder begin() {
        var out = Tesselator.getInstance().getBuilder();
        out.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        return out;
    }

    static void end(BufferBuilder out) {
        Tesselator.getInstance().end();
    }

    static void face(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z, float r, float g, float b, float a) {
        out.vertex(pose.pose(), x, y, z).color(r, g, b, a).endVertex();
    }

    static void line(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z,
                     float r, float g, float b, float nx, float ny, float nz) {
        line(out, pose, x, y, z, r, g, b, .95f, nx, ny, nz);
    }

    static void line(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z,
                     float r, float g, float b, float a, float nx, float ny, float nz) {
        out.vertex(pose.pose(), x, y, z).color(r, g, b, a).normal(pose.normal(), nx, ny, nz).endVertex();
    }
}
