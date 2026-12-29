package com.nobodiiiii.nexus;

import com.google.gson.JsonArray;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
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
    private static volatile ZoneBorderState.Columns syncedColumns;
    record Box(UUID zone, long revision, String mode, BlockBoxManifest.State state, List<ZoneBoxOutline> outlines, int color) {
        ZoneBoxOutline outline() { return outlines.get(0); }
    }
    private static volatile Box boxDisplay;
    private static volatile ZoneBorderState.Box syncedBox;
    static final double BOX_PADDING = ZoneBoxOverlay.PADDING;
    static final double BOX_EDGE_WIDTH = ZoneBoxOverlay.EDGE_WIDTH;

    static boolean visible(String mode, String phase) {
        return ZoneBorderState.visible(mode, phase);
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
        if (manifest.bounds().terrain().empty() || !visible(mode, manifest.state().name())) return null;
        if (current != null && current.zone.equals(manifest.zoneId()) && current.revision == manifest.geometryRevision()
            && current.state == manifest.state() && current.mode.equals(mode)) return current;
        return new Box(manifest.zoneId(), manifest.geometryRevision(), mode, manifest.state(),
            manifest.bounds().terrain().renderParts().stream().map(ZoneBoxOutline::of).toList(),
            ZoneBoxOverlay.color(manifest.state()));
    }

    static void clearBox() { boxDisplay = null; syncedBox = null; }

    static void clear() { display = null; syncedColumns = null; clearBox(); }

    private static Display syncColumns(Level level) {
        var desired = ZoneBorderState.columns();
        if (desired != syncedColumns) {
            syncedColumns = desired;
            if (desired == null) display = null;
            else set(desired.mode(), desired.phase(), desired.columns(), desired.x(), desired.z(), level);
        }
        return display;
    }

    private static Box syncBox() {
        var desired = ZoneBorderState.box();
        if (desired != syncedBox) {
            syncedBox = desired;
            boxDisplay = desired == null ? null : boxDisplay(boxDisplay, desired.mode(), desired.manifest());
        }
        return boxDisplay;
    }

    static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) return;
        var client = Minecraft.getInstance();
        if (client.level == null || !client.level.dimension().equals(Level.OVERWORLD)) return;
        var outline = syncColumns(client.level);
        if (outline == null) return;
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

    static void renderBoxes(PoseStack worldPose, float partial, Vec3 camera) {
        var client = Minecraft.getInstance();
        var existing = syncBox();
        if (existing == null && (client.player == null || !(client.player.getMainHandItem().getItem() instanceof ZoneTuner))) return;
        if (client.level == null || !client.level.dimension().equals(Level.OVERWORLD) || !ZoneLocalSession.ownsNativePlayer()) return;
        var draft = ZoneTunerClient.preview(client, partial);
        if (existing == null && draft == null) return;
        var live=syncedBox;
        var generated=existing==null || live==null ? List.<Wall>of()
            : walls(live.manifest().bounds(),camera,client.options.getEffectiveRenderDistance());
        if (draft==null && generated.isEmpty() && existing.outlines.isEmpty()) return;
        boolean depth = glIsEnabled(GL_DEPTH_TEST), mask = glGetBoolean(GL_DEPTH_WRITEMASK);
        boolean cull = glIsEnabled(GL_CULL_FACE);
        int depthFunction = glGetInteger(GL_DEPTH_FUNC);
        var shader = RenderSystem.getShader();
        var tint = RenderSystem.getShaderColor();
        float red = tint[0], green = tint[1], blue = tint[2], alpha = tint[3];
        try {
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL_LEQUAL);
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.setShaderColor(1, 1, 1, 1);
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            var vertices = ModernVertices.begin();
            if (existing != null) for (var outline : existing.outlines)
                drawOutline(vertices, worldPose, camera, outline, existing.color, null, ZoneBoxOverlay.FILL);
            for (var wall:generated) drawWall(vertices,worldPose.last(),camera,wall,existing.color);
            if (draft != null) drawOutline(vertices, worldPose, camera, draft.outline(),
                ZoneBoxOverlay.previewColor(draft.valid()), draft.face(), ZoneBoxOverlay.PREVIEW_FILL);
            drawColors(() -> ModernVertices.end(vertices));
        } finally {
            RenderSystem.setShader(() -> shader);
            RenderSystem.setShaderColor(red, green, blue, alpha);
            RenderSystem.depthFunc(depthFunction);
            RenderSystem.depthMask(mask);
            if (!depth) RenderSystem.disableDepthTest();
            if (cull) RenderSystem.enableCull();
        }
    }

    private record Wall(int x,int z,Face face) {}
    private static ZoneBounds wallShape;
    private static int wallX,wallZ,wallDistance;
    private static List<Wall> wallList;
    private static List<Wall> walls(ZoneBounds shape,Vec3 camera,int distance) {
        if (shape.generated().isEmpty()) { wallShape=null; return List.of(); }
        int x=ZoneBounds.chunk(camera.x),z=ZoneBounds.chunk(camera.z);
        if (wallShape==shape && x==wallX && z==wallZ && distance==wallDistance) return wallList;
        var result=new java.util.ArrayList<Wall>();
        shape.generated().forEach(x-distance,z-distance,x+distance+1,z+distance+1,(a,b)->{
            if (!shape.wholeColumnAt(a-1,b)) result.add(new Wall(a,b,Face.WEST));
            if (!shape.wholeColumnAt(a+1,b)) result.add(new Wall(a,b,Face.EAST));
            if (!shape.wholeColumnAt(a,b-1)) result.add(new Wall(a,b,Face.NORTH));
            if (!shape.wholeColumnAt(a,b+1)) result.add(new Wall(a,b,Face.SOUTH));
        });
        wallShape=shape;
        wallX=x;
        wallZ=z;
        wallDistance=distance;
        return wallList=result;
    }

    private static void drawWall(VertexConsumer vertices,PoseStack.Pose pose,Vec3 camera,Wall wall,int color) {
        double x=wall.x*16,z=wall.z*16;
        var outline=new ZoneBoxOutline(x,camera.y-4096,z,x+16,camera.y+4096,z+16,true);
        for (int corner=0;corner<4;corner++) {
            var p=outline.corner(outline.faceCorner(wall.face,corner));
            ModernVertices.face(vertices,pose,(float)(p.x()-camera.x),(float)(p.y()-camera.y),(float)(p.z()-camera.z),
                (color>>16&255)/255f,(color>>8&255)/255f,(color&255)/255f,ZoneBoxOverlay.FILL);
        }
    }

    // This is a tint on a completed world, not a new translucent scene. If the 4.5% face
    // opacity replaces the destination alpha, a later alpha-aware screen blit darkens
    // everything behind the wall. Older shaders can also override the blend factors.
    static void drawColors(Runnable draw) {
        boolean blend = glIsEnabled(GL_BLEND);
        int src = glGetInteger(GL_BLEND_SRC_RGB), dst = glGetInteger(GL_BLEND_DST_RGB);
        int srcAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
        int rgbOp = glGetInteger(GL_BLEND_EQUATION_RGB), alphaOp = glGetInteger(GL_BLEND_EQUATION_ALPHA);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var mask = stack.malloc(4);
            glGetBooleani_v(GL_COLOR_WRITEMASK, 0, mask);
            try {
                RenderSystem.enableBlend();
                glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
                RenderSystem.blendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
                glColorMaski(0, true, true, true, false);
                draw.run();
            } finally {
                glColorMaski(0, mask.get(0) != 0, mask.get(1) != 0, mask.get(2) != 0, mask.get(3) != 0);
                glBlendEquationSeparate(rgbOp, alphaOp);
                RenderSystem.blendFuncSeparate(src, dst, srcAlpha, dstAlpha);
                if (!blend) RenderSystem.disableBlend();
            }
        }
    }

    private static void drawOutline(VertexConsumer vertices, PoseStack stack, Vec3 camera, ZoneBoxOutline bounds,
                                    int color, Face selected, float fill) {
        var pose = MovingPlots.pose(Minecraft.getInstance().level, (int)bounds.minX(), (int)bounds.minZ());
        if (pose == null) {
            drawWrap(vertices, stack.last(), camera, bounds, color, selected, fill);
            return;
        }
        stack.pushPose();
        try {
            pose.rotate(stack);
            drawWrap(vertices, stack.last(), pose.local(camera), bounds, color, selected, fill);
        } finally { stack.popPose(); }
    }

    static void drawWrap(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, ZoneBoxOutline bounds,
                         int color, Face selected, float fill) {
        ZoneBoxOverlay.draw(bounds, camera.x, camera.y, camera.z, color, selected, fill, (box, face, r, g, b, alpha) -> {
            for (int corner = 0; corner < 4; corner++) {
                var point = box.corner(box.faceCorner(face, corner));
                ModernVertices.face(vertices, pose, (float) (point.x() - camera.x), (float) (point.y() - camera.y),
                    (float) (point.z() - camera.z), r, g, b, alpha);
            }
        });
    }

    private static void line(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, boolean impaired,
                             double x0, double y0, double z0, double x1, double y1, double z1) {
        float red = impaired ? 1 : 0.12f, green = impaired ? 0.2f : 1, blue = impaired ? 0.1f : 0.25f;
        line(vertices, pose, camera, red, green, blue, x0, y0, z0, x1, y1, z1);
    }

    private static void line(VertexConsumer vertices, PoseStack.Pose pose, Vec3 camera, float red, float green, float blue,
                             double x0, double y0, double z0, double x1, double y1, double z1) {
        float nx = (float) Math.signum(x1 - x0), ny = (float) Math.signum(y1 - y0), nz = (float) Math.signum(z1 - z0);
        ModernVertices.line(vertices, pose, (float) (x0 - camera.x), (float) (y0 - camera.y), (float) (z0 - camera.z),
            red, green, blue, nx, ny, nz);
        ModernVertices.line(vertices, pose, (float) (x1 - camera.x), (float) (y1 - camera.y), (float) (z1 - camera.z),
            red, green, blue, nx, ny, nz);
    }

    private ZoneBorder() {}
}
