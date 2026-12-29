package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.util.HashSet;

import static org.lwjgl.opengl.GL32C.*;
import static org.lwjgl.opengl.GL33C.GL_SAMPLER_BINDING;

/**
 * Rasterize position-only evidence in the same projection as the native mesh. This
 * never emits color. Even a quad spanning an alpha hole must match the actual depth
 * winner, and nearer opaque surfaces still win the subsequent two-world resolve.
 */
final class ZoneModelPass implements AutoCloseable {
    private static final String VERTEX = """
        #version 150
        uniform mat3 project;
        uniform vec2 nearFar;
        uniform ivec3 eyeBlock;
        uniform vec3 eyeFraction;
        in ivec3 origin;
        in vec3 vertex;
        out vec3 relative;
        void main() {
            relative = vertex;
            vec3 uvz = project * (vec3(origin - eyeBlock) - eyeFraction + vertex);
            float z = uvz.z;
            float clip = ((nearFar.y + nearFar.x) * z - 2.0 * nearFar.y * nearFar.x) / (nearFar.y - nearFar.x);
            gl_Position = vec4(2.0 * uvz.xy - z, clip, z);
        }
        """;
    static final String MATCH = """
        bool epochMatchesModel(float windowZ, float modelZ, vec2 planes) {
            // Bound projected rounding in both D24 steps and eye space. The same
            // depth delta at the far plane can otherwise represent an entire block.
            float delta = abs(modelZ - windowZ);
            float inv = 1.0 - max(windowZ,modelZ) * (1.0 - planes.x / planes.y);
            return max(windowZ,modelZ) < 1.0 && delta <= 5.0 / 16777216.0
                && delta * planes.x <= inv * inv / 32.0;
        }
        """;
    private static final String FRAGMENT = """
        #version 150
        uniform sampler2D terrain;
        uniform bool checkTerrain;
        uniform vec2 nearFar;
        in vec3 relative;
        """ + MATCH + """
        void main() {
            if (all(greaterThanEqual(relative, vec3(0.0))) && all(lessThanEqual(relative, vec3(1.0)))) discard;
            // Check before the depth test. A nearer transparent texel in a cutout
            // must not hide evidence for another plant visible through its hole.
            if (checkTerrain && !epochMatchesModel(texelFetch(terrain, ivec2(gl_FragCoord.xy), 0).r, gl_FragCoord.z, nearFar)) discard;
        }
        """;
    private static final int[] TRIANGLES = {0, 3, 6, 6, 9, 0};
    private int program, vao, vbo, fbo, depth, width, height;
    private int project, nearFar, checkTerrain, eyeBlock, eyeFraction;
    private ZoneModelGeometry.Model[] uploaded;
    private int opaqueCount, sheetCount;
    private final HashSet<Section> sheetSections = new HashSet<>();

    boolean hasSheet(int x, int y, int z) {
        return sheetSections.contains(new Section(x >> 4, y >> 4, z >> 4));
    }

    // Reuse the same allocation after opaque capture. A zero name disables the
    // consumer entirely when no matching models have been built for this layer.
    int draw(CameraFramePacket camera, Area area, ZoneModelGeometry.Model[] models, boolean translucent,
             int terrainDepth, boolean half) {
        if (!translucent && terrainDepth == 0) return 0;
        if (uploaded != models) {
            uploaded = null;
            sheetSections.clear();
            opaqueCount = sheetCount = 0;
            for (var model : models) {
                if (model.translucent()) {
                    sheetCount += model.vertices().length / 2;
                    sheetSections.add(new Section(model.x() >> 4, model.y() >> 4, model.z() >> 4));
                } else opaqueCount += model.vertices().length / 2;
            }
        }
        int count = translucent ? sheetCount : opaqueCount;
        if (count == 0) return 0;
        int scale = half ? 2 : 1;
        int w = Math.max(1, camera.width / scale), h = Math.max(1, camera.height / scale);
        try (var scratch = RenderScratch.open()) {
            int draw = ZoneNativeTarget.target(), read = GL11.glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            int shader = GL11.glGetInteger(GL_CURRENT_PROGRAM), array = RenderGl.api.vertexArray();
            int buffer = GL11.glGetInteger(GL_ARRAY_BUFFER_BINDING), unpack = GL11.glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            int active = GL11.glGetInteger(GL_ACTIVE_TEXTURE), function = GL11.glGetInteger(GL_DEPTH_FUNC);
            boolean depthTest = GL11.glIsEnabled(GL_DEPTH_TEST), write = GL11.glGetBoolean(GL_DEPTH_WRITEMASK);
            boolean cull = GL11.glIsEnabled(GL_CULL_FACE), stencil = GL11.glIsEnabled(GL_STENCIL_TEST);
            boolean offset = GL11.glIsEnabled(GL_POLYGON_OFFSET_FILL), clip = GL11.glIsEnabled(GL_SCISSOR_TEST);
            var box = scratch.mallocInt(4);
            var viewport = scratch.mallocInt(4);
            RenderGl.api.integers(GL_SCISSOR_BOX, box);
            RenderGl.api.integers(GL_VIEWPORT, viewport);
            GL13.glActiveTexture(GL_TEXTURE0);
            int previous = GL11.glGetInteger(GL_TEXTURE_BINDING_2D);
            boolean samplers = RenderGl.api.samplers();
            int sampler = samplers ? GL11.glGetInteger(GL_SAMPLER_BINDING) : 0;
            try {
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                if (samplers) GL33.glBindSampler(0, 0);
                ensure(w,h);
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
                GL11.glViewport(0,0,w,h);
                GL11.glEnable(GL_SCISSOR_TEST);
                int x = area.left() / scale, y = (camera.height - area.bottom()) / scale;
                GL11.glScissor(x, y, (area.right() + scale-1) / scale - x, (camera.height-area.top()+scale-1) / scale - y);
                GL11.glEnable(GL_DEPTH_TEST);
                GL11.glDepthMask(true);
                GL11.glDepthFunc(GL_LESS);
                GL11.glDisable(GL_POLYGON_OFFSET_FILL);
                GL11.glDisable(GL_CULL_FACE);
                GL11.glDisable(GL_STENCIL_TEST);
                RenderGl.api.clear(GL_DEPTH, scratch.mallocFloat(4).put(1f).put(0).put(0).put(0).flip());
                GL20.glUseProgram(program);
                GL11.glBindTexture(GL_TEXTURE_2D, terrainDepth);
                GL20.glUniform1i(checkTerrain, terrainDepth == 0 ? 0 : 1);
                GL20.glUniform2f(nearFar,camera.nearPlane,camera.farPlane);
                RenderGl.api.matrix3(project, scratch.mallocFloat(9).put(camera.rayProjection()).flip());
                GL30.glBindVertexArray(vao);
                var eye = camera.eye();
                int bx = (int)Math.floor(eye.x), by = (int)Math.floor(eye.y), bz = (int)Math.floor(eye.z);
                GL20.glUniform3i(eyeBlock,bx,by,bz);
                GL20.glUniform3f(eyeFraction,(float)(eye.x-bx),(float)(eye.y-by),(float)(eye.z-bz));
                if (uploaded != models) upload(scratch, models);
                GL11.glDrawArrays(GL_TRIANGLES, translucent ? opaqueCount : 0, count);
                return depth;
            } finally {
                GL30.glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                GL30.glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                GL30.glBindVertexArray(array);
                GL15.glBindBuffer(GL_ARRAY_BUFFER, buffer);
                GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
                GL11.glBindTexture(GL_TEXTURE_2D, previous);
                if (samplers) GL33.glBindSampler(0, sampler);
                GL13.glActiveTexture(active);
                GL20.glUseProgram(shader);
                GL11.glViewport(viewport.get(0),viewport.get(1),viewport.get(2),viewport.get(3));
                GL11.glScissor(box.get(0),box.get(1),box.get(2),box.get(3));
                GL11.glDepthMask(write);
                GL11.glDepthFunc(function);
                ZoneNativeTarget.restore(GL_DEPTH_TEST,depthTest);
                ZoneNativeTarget.restore(GL_SCISSOR_TEST,clip);
                ZoneNativeTarget.restore(GL_STENCIL_TEST,stencil);
                ZoneNativeTarget.restore(GL_CULL_FACE,cull);
                ZoneNativeTarget.restore(GL_POLYGON_OFFSET_FILL,offset);
            }
        }
    }

    private void upload(RenderScratch scratch, ZoneModelGeometry.Model[] models) {
        // The two draws reuse a single VBO until a worker changes crossing geometry.
        // Integer origins keep both sub-block precision and the cache during camera motion.
        var data = scratch.malloc((opaqueCount + sheetCount) * 24);
        for (int layer = 0; layer < 2; layer++) {
            for (var model : models) {
                if (model.translucent() != (layer == 1)) continue;
                var p = model.vertices();
                for (int q = 0; q < p.length; q += 12) {
                    for (int v : TRIANGLES) {
                        data.putInt(model.x()).putInt(model.y()).putInt(model.z());
                        data.putFloat(p[q+v]).putFloat(p[q+v+1]).putFloat(p[q+v+2]);
                    }
                }
            }
        }
        GL15.glBindBuffer(GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL_ARRAY_BUFFER, data.flip(), GL_DYNAMIC_DRAW);
        uploaded = models;
    }

    private void ensure(int w, int h) {
        if (program == 0) {
            program = ZoneOpaquePass.programWithVertex(VERTEX,FRAGMENT);
            project = GL20.glGetUniformLocation(program, "project");
            nearFar = GL20.glGetUniformLocation(program, "nearFar");
            eyeBlock = GL20.glGetUniformLocation(program, "eyeBlock");
            eyeFraction = GL20.glGetUniformLocation(program, "eyeFraction");
            checkTerrain = GL20.glGetUniformLocation(program, "checkTerrain");
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL_ARRAY_BUFFER, vbo);
            int origin = GL20.glGetAttribLocation(program, "origin");
            int vertex = GL20.glGetAttribLocation(program, "vertex");
            GL20.glEnableVertexAttribArray(origin);
            GL20.glEnableVertexAttribArray(vertex);
            GL30.glVertexAttribIPointer(origin, 3, GL_INT, 24, 0L);
            GL20.glVertexAttribPointer(vertex, 3, GL_FLOAT, false, 24, 12L);
        }
        // Consumers use texelFetch, so the half-size pass can reuse the lower-left
        // portion of the full-size target after the opaque pass consumed its mask.
        if (width >= w && height >= h) return;
        if (depth != 0) GL11.glDeleteTextures(depth);
        depth = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, w,h);
        if (fbo == 0) fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        GL11.glDrawBuffer(GL_NONE);
        GL11.glReadBuffer(GL_NONE);
        GL30.glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth,0);
        ZoneNativeTarget.checkFbo();
        width = w;
        height = h;
    }

    @Override public void close() {
        uploaded = null;
        sheetSections.clear();
        if (depth != 0) GL11.glDeleteTextures(depth);
        if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        if (program != 0) GL20.glDeleteProgram(program);
        if (vao != 0) GL30.glDeleteVertexArrays(vao);
        if (vbo != 0) GL15.glDeleteBuffers(vbo);
        program = vao = vbo = fbo = depth = width = height = 0;
    }
}
