package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.*;

final class ModernVertices {
    private ModernVertices() {}

    static BufferBuilder begin() {
        return Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
    }

    static void end(BufferBuilder out) {
        var mesh = out.build();
        if (mesh != null) BufferUploader.drawWithShader(mesh);
    }

    static void face(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z, float r, float g, float b, float a) {
        out.addVertex(pose.pose(), x, y, z).setColor(r, g, b, a);
    }

    static void line(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z,
                     float r, float g, float b, float nx, float ny, float nz) {
        line(out, pose, x, y, z, r, g, b, .95f, nx, ny, nz);
    }

    static void line(VertexConsumer out, PoseStack.Pose pose, float x, float y, float z,
                     float r, float g, float b, float a, float nx, float ny, float nz) {
        out.addVertex(pose.pose(), x, y, z).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
    }
}
