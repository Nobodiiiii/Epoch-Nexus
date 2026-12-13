package com.nobodiiiii.nexus;

import com.google.gson.JsonArray;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneBoxOutline;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RenderLevelStageEvent;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.lwjgl.opengl.GL32C.*;

/** Chunk column lines and the local, post-composition box overlay. */
final class ZoneBorder {
    private record Corner(int x, int z) {}
    private record Display(ZoneBounds bounds, List<ZoneBounds.Edge> edges, Set<Corner> corners,
                           Map<ChunkKey, Double> ground, boolean impaired) {}
    private static volatile Display display;
    record Box(UUID zone, long revision, String mode, BlockBoxManifest.State state, List<ZoneBoxOutline> outlines, int color) {
        ZoneBoxOutline outline() { return outlines.get(0); }
    }
    private static volatile Box boxDisplay;
    private static final Face[] FACES = Face.values();
    static final double BOX_PADDING = 1 / 16.0;
    static final double BOX_EDGE_WIDTH = 1 / 16.0;

    static boolean visible(String mode, String phase) {
        if ("ARCHIVED".equals(phase) || "off".equals(mode)) return false;
        return "on".equals(mode) || "ACTIVE".equals(phase) || "CREATING".equals(phase)
            || "DEGRADED".equals(phase) || "UNLOCKING".equals(phase);
    }

    static void set(String mode, String phase, JsonArray columns, int x, int z, Level level) {
        if (!visible(mode, phase)) {
            clear();
            return;
        }
        int bottom = level.getMinBuildHeight(), top = level.getMaxBuildHeight();
        var bounds = columns == null ? new ZoneBounds(x, x + 1, z, z + 1, bottom, top) : ZoneBounds.read(columns, bottom, top);
        var edges = bounds.perimeter();
        var corners = new HashSet<Corner>();
        for (var edge : edges) {
            if (bounds.corner(edge.x0, edge.z0)) corners.add(new Corner(edge.x0, edge.z0));
            if (bounds.corner(edge.x1, edge.z1)) corners.add(new Corner(edge.x1, edge.z1));
        }
        var ground = new HashMap<ChunkKey, Double>();
        for (ChunkKey start : bounds.columns()) {
            if (ground.containsKey(start)) continue;
            double height = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, start.x * 16 + 8, start.z * 16 + 8) + 0.05;
            var queue = new ArrayDeque<ChunkKey>();
            ground.put(start, height);
            queue.add(start);
            while (!queue.isEmpty()) {
                var next = queue.remove();
                for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                    int nx = next.x + side.getStepX(), nz = next.z + side.getStepZ();
                    if (!bounds.ownsColumn(nx, nz)) continue;
                    var key = new ChunkKey(nx, nz);
                    if (ground.putIfAbsent(key, height) == null) queue.add(key);
                }
            }
        }
        display = new Display(bounds, edges, corners, ground, "DEGRADED".equals(phase));
    }

    static void setBox(String mode, BlockBoxManifest manifest) {
        boxDisplay = boxDisplay(boxDisplay, mode, manifest);
    }

    static Box boxDisplay(Box current, String mode, BlockBoxManifest manifest) {
        if (!visible(mode, manifest.state().name())) return null;
        if (current != null && current.zone.equals(manifest.zoneId()) && current.revision == manifest.geometryRevision()
            && current.state == manifest.state() && current.mode.equals(mode)) return current;
        return new Box(manifest.zoneId(), manifest.geometryRevision(), mode, manifest.state(),
            manifest.bounds().parts().stream().map(ZoneBoxOutline::of).toList(),
            switch (manifest.state()) {
                case CREATING -> 0x59caff;
                case DEGRADED -> 0xff693f;
                case UNLOCKING -> 0xffc261;
                default -> 0x1fff40;
            });
    }

    static void clearBox() { boxDisplay = null; }

    static void clear() { display = null; clearBox(); }

    static void render(RenderLevelStageEvent event) {
        var outline = display;
        if (outline == null || event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) return;
        var client = Minecraft.getInstance();
        if (client.level == null || !client.level.dimension().equals(Level.OVERWORLD)) return;
        var camera = event.getCamera().getPosition();
        var buffers = client.renderBuffers().bufferSource();
        var line = RenderType.lines();
        var vertices = buffers.getBuffer(line);
        var pose = event.getPoseStack().last();
        for (var edge : outline.edges) {
            double ground = outline.ground.get(edge.column);
            for (double y : new double[]{outline.bounds.minY, ground, outline.bounds.maxY})
                line(vertices, pose, camera, outline.impaired, edge.x0, y, edge.z0, edge.x1, y, edge.z1);
        }
        for (var corner : outline.corners)
            line(vertices, pose, camera, outline.impaired, corner.x, outline.bounds.minY, corner.z, corner.x, outline.bounds.maxY, corner.z);
        buffers.endBatch(line);
    }

    static void renderBoxes(PoseStack worldPose, float partial, Camera activeCamera) {
        var client = Minecraft.getInstance();
        var existing = boxDisplay;
        if (existing == null && (client.player == null || !(client.player.getMainHandItem().getItem() instanceof ZoneTuner))) return;
        if (client.level == null || !client.level.dimension().equals(Level.OVERWORLD) || !ZoneLocalSession.ownsNativePlayer()) return;
        var draft = ZoneTunerClient.preview(client, partial);
        if (existing == null && draft == null) return;
        var camera = activeCamera.getPosition();
        var pose = worldPose.last();
        boolean depth = glIsEnabled(GL_DEPTH_TEST), mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean blend = glIsEnabled(GL_BLEND), cull = glIsEnabled(GL_CULL_FACE);
        int depthFunction = glGetInteger(GL_DEPTH_FUNC);
        int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
        int srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
        var shader = RenderSystem.getShader();
        try {
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL_LEQUAL);
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            var mesh = Tesselator.getInstance();
            var vertices = mesh.getBuilder();
            vertices.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            if (existing != null) for (var outline : existing.outlines)
                drawWrap(vertices, pose, camera, outline, existing.color, null, .045f);
            if (draft != null) drawWrap(vertices, pose, camera, draft.outline(), draft.valid() ? 0x6886c5 : 0xff5147, draft.face(), .11f);
            mesh.end();
        } finally {
            RenderSystem.setShader(() -> shader);
            RenderSystem.blendFuncSeparate(src, dst, srcAlpha, dstAlpha);
            RenderSystem.depthFunc(depthFunction);
            RenderSystem.depthMask(mask);
            if (!depth) RenderSystem.disableDepthTest();
            if (!blend) RenderSystem.disableBlend();
            if (cull) RenderSystem.enableCull();
        }
    }

    static void drawWrap(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, ZoneBoxOutline bounds,
                         int color, Face selected, float fill) {
        var wrap = bounds.inflate(BOX_PADDING);
        boolean inside = inside(wrap, camera);
        for (Face face : FACES)
            if (face == selected || inside || outsideFace(wrap, camera, face))
                face(vertices, pose, camera, wrap, face, color, face == selected ? .25f : fill, 1);
        wrap.edgePrisms(BOX_EDGE_WIDTH * 1.5, edge -> stroke(vertices, pose, camera, edge, color, .37f, .98f));
        wrap.edgePrisms(BOX_EDGE_WIDTH, edge -> stroke(vertices, pose, camera, edge, color, 1, 1));
    }

    private static void stroke(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, ZoneBoxOutline edge,
                               int color, float light, float alpha) {
        boolean inside = inside(edge, camera);
        for (Face face : FACES)
            if (inside || outsideFace(edge, camera, face)) face(vertices, pose, camera, edge, face, color, alpha, light);
    }

    private static boolean inside(ZoneBoxOutline b, Vec3 camera) {
        return camera.x >= b.minX() && camera.x <= b.maxX() && camera.y >= b.minY() && camera.y <= b.maxY()
            && camera.z >= b.minZ() && camera.z <= b.maxZ();
    }

    private static boolean outsideFace(ZoneBoxOutline b, Vec3 camera, Face face) {
        return switch (face) {
            case WEST -> camera.x < b.minX();
            case EAST -> camera.x > b.maxX();
            case DOWN -> camera.y < b.minY();
            case UP -> camera.y > b.maxY();
            case NORTH -> camera.z < b.minZ();
            case SOUTH -> camera.z > b.maxZ();
        };
    }

    private static void face(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, ZoneBoxOutline outline,
                             Face face, int color, float alpha, float light) {
        float r = (color >> 16 & 255) / 255f * light, g = (color >> 8 & 255) / 255f * light, b = (color & 255) / 255f * light;
        for (int corner = 0; corner < 4; corner++) {
            var point = outline.corner(outline.faceCorner(face, corner));
            vertices.vertex(pose.pose(), (float) (point.x() - camera.x), (float) (point.y() - camera.y),
                (float) (point.z() - camera.z)).color(r, g, b, alpha).endVertex();
        }
    }

    private static void line(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, boolean impaired,
                             double x0, double y0, double z0, double x1, double y1, double z1) {
        float red = impaired ? 1 : 0.12f, green = impaired ? 0.2f : 1, blue = impaired ? 0.1f : 0.25f;
        line(vertices, pose, camera, red, green, blue, x0, y0, z0, x1, y1, z1);
    }

    private static void line(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, float red, float green, float blue,
                             double x0, double y0, double z0, double x1, double y1, double z1) {
        float nx = (float) Math.signum(x1 - x0), ny = (float) Math.signum(y1 - y0), nz = (float) Math.signum(z1 - z0);
        vertices.vertex(pose.pose(), (float) (x0 - camera.x), (float) (y0 - camera.y), (float) (z0 - camera.z))
            .color(red, green, blue, 0.95f).normal(pose.normal(), nx, ny, nz).endVertex();
        vertices.vertex(pose.pose(), (float) (x1 - camera.x), (float) (y1 - camera.y), (float) (z1 - camera.z))
            .color(red, green, blue, 0.95f).normal(pose.normal(), nx, ny, nz).endVertex();
    }

    private ZoneBorder() {}
}
