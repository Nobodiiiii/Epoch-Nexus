package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneBoxOutline;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.util.ArrayList;

import static org.lwjgl.opengl.GL32C.*;

/** One GL 3.2 path for the tuner and existing boundaries, including the classic LWJGL 2 binding. */
final class LegacyOutlines implements AutoCloseable {
    private static final String VERTEX = """
        #version 150
        uniform mat4 projection, view;
        in vec3 position;
        in vec4 tint;
        out vec4 vertexColor;
        void main() {
            vertexColor = tint;
            gl_Position = projection * view * vec4(position,1);
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        in vec4 vertexColor;
        out vec4 color;
        void main() { color = vertexColor; }
        """;
    private static final int STRIDE = 16;
    private static final int[] TRIANGLES = {0, 1, 2, 2, 3, 0};
    private int program, vao, vbo, projection, view;
    private record Wall(int x, int z, Face face) {}
    private final ArrayList<Wall> walls = new ArrayList<>();
    private ZoneBounds wallShape;
    private int wallX, wallZ, wallDistance;

    private void updateWalls(ZoneBounds terrain, Vec3 eye, int distance) {
        if (terrain == null || terrain.generated().isEmpty()) {
            wallShape = null;
            walls.clear();
            return;
        }
        int cx = ZoneBounds.chunk(eye.x), cz = ZoneBounds.chunk(eye.z);
        if (wallShape != terrain || cx != wallX || cz != wallZ || distance != wallDistance) {
            walls.clear();
            terrain.generated().forEach(cx-distance, cz-distance, cx+distance+1, cz+distance+1, (x,z) -> {
                if (!terrain.wholeColumnAt(x-1,z)) walls.add(new Wall(x,z,Face.WEST));
                if (!terrain.wholeColumnAt(x+1,z)) walls.add(new Wall(x,z,Face.EAST));
                if (!terrain.wholeColumnAt(x,z-1)) walls.add(new Wall(x,z,Face.NORTH));
                if (!terrain.wholeColumnAt(x,z+1)) walls.add(new Wall(x,z,Face.SOUTH));
            });
            wallShape = terrain;
            wallX = cx;
            wallZ = cz;
            wallDistance = distance;
        }
    }

    private void drawWalls(Vec3 eye, int color, Batch batch) {
        float r = (color >> 16 & 255)/255f, g = (color >> 8 & 255)/255f, b = (color & 255)/255f;
        for (var wall : walls) {
            int x = wall.x()*16, z = wall.z()*16;
            batch.face(new ZoneBoxOutline(x,eye.y-4096,z,x+16,eye.y+4096,z+16,true),
                wall.face(),r,g,b,ZoneBoxOverlay.FILL);
        }
    }

    private void prepare() {
        boolean setup = program == 0;
        if (setup) {
            program = ZoneOpaquePass.programWithVertex(VERTEX, FRAGMENT, "color");
            projection = GL20.glGetUniformLocation(program, "projection");
            view = GL20.glGetUniformLocation(program, "view");
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
        }
        GL20.glUseProgram(program);
        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL_ARRAY_BUFFER, vbo);
        if (setup) {
            int position = GL20.glGetAttribLocation(program, "position");
            int tint = GL20.glGetAttribLocation(program, "tint");
            GL20.glEnableVertexAttribArray(position);
            GL20.glEnableVertexAttribArray(tint);
            GL20.glVertexAttribPointer(position, 3, GL_FLOAT, false, STRIDE, 0L);
            GL20.glVertexAttribPointer(tint, 4, GL_UNSIGNED_BYTE, true, STRIDE, 12L);
        }
    }

    void draw(ZoneBounds bounds, ZoneTunerSelection.Preview preview, double x, double y, double z,
              float[] lens, float[] model) {
        var origin = new Vec3(x, y, z);
        draw(bounds, BlockBoxManifest.State.ACTIVE, preview, origin, origin, lens, model);
    }

    void draw(ZoneBounds bounds, BlockBoxManifest.State state, ZoneTunerSelection.Preview preview,
              Vec3 origin, Vec3 eye, float[] lens, float[] model) {
        draw(bounds,state,preview,origin,eye,lens,model,0);
    }

    void draw(ZoneBounds bounds, BlockBoxManifest.State state, ZoneTunerSelection.Preview preview,
              Vec3 origin, Vec3 eye, float[] lens, float[] model, int distance) {
        var terrain = bounds == null ? null : bounds.terrain();
        updateWalls(terrain,eye,distance);
        if (preview == null && walls.isEmpty() && (terrain == null || terrain.renderParts().isEmpty())) return;
        int previous = GL11.glGetInteger(GL_CURRENT_PROGRAM);
        int array = RenderGl.api.vertexArray(), buffer = GL11.glGetInteger(GL_ARRAY_BUFFER_BINDING);
        boolean mask = GL11.glGetBoolean(GL_DEPTH_WRITEMASK), depth = GL11.glIsEnabled(GL_DEPTH_TEST);
        int function = GL11.glGetInteger(GL_DEPTH_FUNC);
        boolean cull = GL11.glIsEnabled(GL_CULL_FACE), blend = GL30.glIsEnabledi(GL_BLEND, 0);
        int src = GL11.glGetInteger(GL_BLEND_SRC_RGB), dst = GL11.glGetInteger(GL_BLEND_DST_RGB);
        int srcAlpha = GL11.glGetInteger(GL_BLEND_SRC_ALPHA), dstAlpha = GL11.glGetInteger(GL_BLEND_DST_ALPHA);
        int rgbOp = GL11.glGetInteger(GL_BLEND_EQUATION_RGB), alphaOp = GL11.glGetInteger(GL_BLEND_EQUATION_ALPHA);
        try (var stack = RenderScratch.open(); var ignored = LegacyGl.Alpha.suspend()) {
            var channels = stack.malloc(4);
            RenderGl.api.mask(GL_COLOR_WRITEMASK, 0, channels);
            try {
                prepare();
                GL11.glEnable(GL_DEPTH_TEST);
                GL11.glDepthFunc(GL_LEQUAL);
                GL11.glDepthMask(false);
                GL11.glDisable(GL_CULL_FACE);
                GL30.glEnablei(GL_BLEND, 0);
                GL20.glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
                GL14.glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
                GL30.glColorMaski(0, true, true, true, false);
                var matrix = stack.mallocFloat(16);
                RenderGl.api.matrix4(projection, matrix.put(lens).flip());
                RenderGl.api.matrix4(view, matrix.clear().put(model).flip());
                var batch = new Batch(stack.malloc(1024 * TRIANGLES.length * STRIDE), origin);
                if (terrain != null) {
                    int color = ZoneBoxOverlay.color(state);
                    for (var part : terrain.renderParts())
                        ZoneBoxOverlay.draw(ZoneBoxOutline.of(part), eye.x, eye.y, eye.z, color, null, ZoneBoxOverlay.FILL, batch);
                    if (!walls.isEmpty()) drawWalls(eye,color,batch);
                }
                if (preview != null) ZoneBoxOverlay.draw(preview.outline(), eye.x, eye.y, eye.z,
                    ZoneBoxOverlay.previewColor(preview.valid()), preview.face(), ZoneBoxOverlay.PREVIEW_FILL, batch);
                batch.flush();
            } finally {
                GL30.glColorMaski(0, channels.get(0) != 0, channels.get(1) != 0, channels.get(2) != 0, channels.get(3) != 0);
                GL20.glBlendEquationSeparate(rgbOp, alphaOp);
                GL14.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
                if (!blend) GL30.glDisablei(GL_BLEND, 0);
                ZoneNativeTarget.restore(GL_CULL_FACE, cull);
                GL11.glDepthFunc(function);
                GL11.glDepthMask(mask);
                ZoneNativeTarget.restore(GL_DEPTH_TEST, depth);
                GL30.glBindVertexArray(array);
                GL15.glBindBuffer(GL_ARRAY_BUFFER, buffer);
                GL20.glUseProgram(previous);
            }
        }
    }

    private record Batch(ByteBuffer data, Vec3 origin) implements ZoneBoxOverlay.Quads {
        @Override public void face(ZoneBoxOutline box, Face face, float r, float g, float b, float a) {
            if (data.remaining() < TRIANGLES.length * STRIDE) flush();
            for (int vertex : TRIANGLES) {
                var p = box.corner(box.faceCorner(face, vertex));
                data.putFloat((float)(p.x() - origin.x)).putFloat((float)(p.y() - origin.y)).putFloat((float)(p.z() - origin.z));
                data.put((byte)(r * 255)).put((byte)(g * 255)).put((byte)(b * 255)).put((byte)(a * 255));
            }
        }

        void flush() {
            if (data.position() == 0) return;
            int vertices = data.position() / STRIDE;
            GL15.glBufferData(GL_ARRAY_BUFFER, data.flip(), GL_STREAM_DRAW);
            GL11.glDrawArrays(GL_TRIANGLES, 0, vertices);
            data.clear();
        }
    }

    @Override public void close() {
        wallShape = null;
        walls.clear();
        if (vao != 0) GL30.glDeleteVertexArrays(vao);
        if (vbo != 0) GL15.glDeleteBuffers(vbo);
        if (program != 0) GL20.glDeleteProgram(program);
        vao = vbo = program = 0;
    }
}
