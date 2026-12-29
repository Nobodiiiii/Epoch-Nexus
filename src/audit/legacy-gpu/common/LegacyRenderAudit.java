package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL32.GL_CONTEXT_CORE_PROFILE_BIT;
import static org.lwjgl.opengl.GL32.GL_CONTEXT_PROFILE_MASK;

/** Replay the fixed-function state at Forge's translucent boundary and read back actual GPU pixels. */
final class LegacyRenderAudit implements AutoCloseable {
    private final int w, h;
    private final FloatBuffer pixel = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final boolean compatibility = (glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_CORE_PROFILE_BIT) == 0;
    private final int vao = glGenVertexArrays();
    private final ZoneModelGeometry.Model[] none = new ZoneModelGeometry.Model[0];
    private final ZoneModelGeometry.Model[] crossing = {
        new ZoneModelGeometry.Model(1,64,0,null,0,new float[]{.1f,.2f,-1, .5f,.2f,-1, .5f,.8f,-1, .1f,.8f,-1}),
        new ZoneModelGeometry.Model(1,65,0,null,ZoneModelGeometry.TRANSLUCENT,
            new float[]{.3f,.2f,-1, .8f,.2f,-1, .8f,.5f,-1, .3f,.5f,-1})
    };
    ZoneModelGeometry.Model[] models(boolean guest) { return guest ? crossing : none; }
    private final int program = ZoneOpaquePass.program("#version 150\n" +
        "uniform vec4 tint; uniform float depth; out vec4 rgba;\n" +
        "void main() { rgba = tint; gl_FragDepth = depth; }", "rgba");

    LegacyRenderAudit(int width, int height) { w = width; h = height; }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static float depth(float z) { return (float)(128 * (1 - .05 / z) / (128 - .05)); }

    void background(boolean guest) {
        glDepthMask(true);
        glClearDepth(guest ? 1 : depth(40));
        glClearColor(0, 0, guest ? 0 : 1, 1);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        if (guest) {
            glEnable(GL_SCISSOR_TEST);
            glScissor(0, 0, w / 2, h);
            glClearColor(1, 0, 0, 1);
            glClearDepth(depth(8));
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            glDisable(GL_SCISSOR_TEST);
        }
        if (compatibility) {
            glEnable(GL_ALPHA_TEST);
            glAlphaFunc(GL_GREATER, .1f);
        }
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDepthMask(false);
        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ZERO);
    }

    CameraFramePacket actors(LegacySurface surface, CameraFramePacket view, boolean activeSpecial) {
        // Keep one retired cell throughout the GPU run, independent of shader warmup.
        ZoneBounds scene = view.liveBounds.withCells(ZoneCells.EMPTY.with(ZoneCells.pack(0, 65, -1), true));
        CameraFramePacket camera = new CameraFramePacket(view.cameraSampleId, view.position, view.yaw, view.pitch,
            view.roll, view.fov, view.nearPlane, view.farPlane, w, h, view.partialTick, view.activeOwnerEpoch,
            view.resourceEpoch, view.borderRev, scene, view.transform, view.liveBounds);
        glDepthMask(true);
        glEnable(GL_SCISSOR_TEST);
        // The zone starts three blocks from the eye. Of three identical foreground
        // strips, only the one written by the actor stage should reach the peer.
        glClearColor(1, 0, 1, 1);
        glClearDepth(depth(2));
        glScissor(0, h / 4, w / 4, h / 8);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        surface.beginActors(camera, activeSpecial);
        glScissor(0, 3 * h / 4, w / 4, h / 8);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        surface.endActors(camera);
        glClearDepth(depth(1));
        glScissor(0, 3 * h / 4, w / 4, h / 16);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        glDisable(GL_SCISSOR_TEST);
        int game = LegacySurface.target();
        surface.beginParticles(camera, activeSpecial);
        if (surface.capturingParticles()) {
            check(LegacySurface.target() != game, "Expected private native particle depth");
            glEnable(GL_SCISSOR_TEST);
            glScissor(0, h / 16, w / 4, h / 8);
            glClearDepth(depth(2));
            glClearColor(0, 1, 1, 1);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            glDisable(GL_SCISSOR_TEST);
            surface.endParticles();
            check(LegacySurface.target() == game, "Particle pass changed the native target");
        }
        glDepthMask(false);
        return camera;
    }

    void checkState(int game) {
        check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == game && glGetInteger(GL_READ_FRAMEBUFFER_BINDING) == game,
            "Lost the native world framebuffer");
        check(!glGetBoolean(GL_DEPTH_WRITEMASK) && glIsEnabled(GL_DEPTH_TEST) && glGetInteger(GL_DEPTH_FUNC) == GL_LEQUAL,
            "Leaked depth state");
        check(glIsEnabled(GL_BLEND) && glGetInteger(GL_BLEND_SRC_RGB) == GL_SRC_ALPHA
            && glGetInteger(GL_BLEND_DST_RGB) == GL_ONE_MINUS_SRC_ALPHA && glGetInteger(GL_BLEND_SRC_ALPHA) == GL_ONE
            && glGetInteger(GL_BLEND_DST_ALPHA) == GL_ZERO, "Leaked blend state");
        if (compatibility) check(glIsEnabled(GL_ALPHA_TEST) && glGetInteger(GL_ALPHA_TEST_FUNC) == GL_GREATER
            && Math.abs(glGetFloat(GL_ALPHA_TEST_REF) - .1f) < .0001f, "Leaked legacy alpha test");
        int error = glGetError();
        check(error == GL_NO_ERROR, "Legacy terrain GL error 0x" + Integer.toHexString(error));
        glDepthMask(true);
    }

    private void layer(int left, float z, float r, float g, float b, float a) {
        layer(left,0,w-left,h,z,r,g,b,a);
    }

    private void layer(int left, int bottom, int width, int height, float z, float r, float g, float b, float a) {
        if (compatibility) check(glIsEnabled(GL_ALPHA_TEST), "Native cutout test disabled");
        glEnable(GL_SCISSOR_TEST);
        glScissor(left,bottom,width,height);
        glUseProgram(program);
        glBindVertexArray(vao);
        glUniform1f(glGetUniformLocation(program, "depth"), depth(z));
        glUniform4f(glGetUniformLocation(program, "tint"), r, g, b, a);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        glBindVertexArray(0);
        glUseProgram(0);
        glDisable(GL_SCISSOR_TEST);
    }

    void draw(LegacySurface surface, boolean guest) {
        if (guest) {
            layer(w / 4, 5, 0, 1, 0, .5f);
            layer(0,9*h/16,w/4,h/8,2,0,1,0,.5f);
        } else if (surface.routingSections()) {
            surface.section(0, 64, 16);
            layer(w / 4, 23, 1, 1, 0, .5f);
            surface.section(0, 64, -16);
            layer(3 * w / 4, 2, 1, 0, 0, .5f);
        }
    }

    private void expect(int x, int y, float r, float g, float b, float a) {
        pixel.clear();
        glReadPixels(x, y, 1, 1, GL_RGBA, GL_FLOAT, pixel);
        if (Math.abs(pixel.get(0)-r) > .018f || Math.abs(pixel.get(1)-g) > .018f
            || Math.abs(pixel.get(2)-b) > .018f || Math.abs(pixel.get(3)-a) > .018f)
            throw new AssertionError("Pixel " + x + "," + y + " expected " + r + "," + g + "," + b + "," + a
                + " got " + pixel.get(0) + "," + pixel.get(1) + "," + pixel.get(2) + "," + pixel.get(3));
    }

    void checkComposite() {
        expect(w / 8, h / 2, 1, 0, 0, 1);                 // peer opaque
        expect(w / 8, h / 8, 0, 1, 1, 1);             // debris in front of the remaining zone
        expect(w / 8, 5 * h / 16, 0, 0, 1, 1);         // unowned terrain
        expect(7*w/32,5*h/16,1,0,1,1);                 // opaque overhang in the same strip
        expect(3*w/16,10*h/16,.5f,.5f,0,1);            // translucent model on a different process
        expect(w/16,10*h/16,1,0,0,1);                  // equally deep unowned portion stays cropped
        expect(w / 8, 25 * h / 32, 0, 0, 1, 1);        // new depth after actors
        expect(w / 8, 27 * h / 32, 1, 0, 1, 1);        // actor outside the box
        expect(3 * w / 8, h / 2, .5f, .5f, 0, 1);        // rear terrain occluded by peer opaque
        expect(5 * w / 8, h / 2, .25f, .75f, .25f, 1);   // green at 5 over yellow at 23
        expect(7 * w / 8, h / 2, .625f, .375f, .125f, 1); // red at 2 over green at 5 over yellow at 23
    }

    void checkLayers(int game, CameraFramePacket camera) {
        checkModels(game, camera);
        Area full = new Area(0, 0, w, h);
        try (LegacyTranslucentPass capture = new LegacyTranslucentPass(); LegacySheets atlas = new LegacySheets(); ZoneLayerTargets targets = new ZoneLayerTargets();
             ScreenOverlay screen = new ScreenOverlay()) {
            for (int frame = 0; frame < 2; ++frame) {
                background(false);
                capture.snapshot(game, camera, full);
                capture.begin(game, camera, full, false);
                check(capture.routingSections(), "No exterior section split");
                if (frame == 0) {
                    capture.section(0, 64, 16);
                    layer(0, 45, 1, 0, 0, 1); // behind the native wall
                    layer(0, 23, 0, 1, 0, .5f);
                    capture.section(0, 64, -16);
                    layer(0, 2, 1, 0, 0, .5f);
                    layer(0, 1.5f, 0, 0, 1, .5f);
                    if (compatibility) layer(0, 1, 1, 1, 1, .05f); // rejected by native alpha test
                }
                capture.restore();
                try (LegacyGl.Alpha ignored = LegacyGl.Alpha.suspend()) {
                    atlas.pack(camera, capture, full, targets);
                    capture.paint(screen, game, w, h);
                }
                checkState(game);
                // When the compositor discards a pixel, the full-resolution local result must already be intact.
                if (frame == 0) expect(w/2, h/2, .25f, .125f, .625f, 1);
                else expect(w/2, h/2, 0, 0, 1, 1);
                glReadPixels(w/2, h/2, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, pixel);
                check(Math.abs(pixel.get(0) - depth(40)) < 1e-6f, "Native opaque depth was overwritten");
                for (int i = 0; i < 2; ++i) {
                    glBindFramebuffer(GL_READ_FRAMEBUFFER, targets.framebuffers[i]);
                    glReadBuffer(GL_COLOR_ATTACHMENT0);
                    if (frame == 1) expect(w/4, h/4, 0, 0, 0, 0);
                    else if (i == 0) expect(w/4, h/4, .25f, 0, .5f, .75f);
                    else expect(w/4, h/4, 0, .5f, 0, .5f);
                    glReadBuffer(GL_COLOR_ATTACHMENT1);
                    glReadPixels(w/4, h/4, 1, 1, GL_RGBA, GL_FLOAT, pixel);
                    float z = (Math.round(pixel.get(0)*255)*65536 + Math.round(pixel.get(1)*255)*256
                        + Math.round(pixel.get(2)*255)) * (128f/16777215);
                    check(Math.abs(z - (frame == 1 ? 0 : i == 0 ? 1.5f : 23)) < .002f, "Stale/incorrect layer depth " + z);
                }
                glBindFramebuffer(GL_READ_FRAMEBUFFER, game);
            }
        }
        System.out.println("PASS native RGBA and opaque Z, occlusion, RGB24 layer depths, empty next frame");
    }

    private void checkModels(int game, CameraFramePacket camera) {
        Area full = new Area(0,0,w,h);
        float[] vertices = {-1,-1,-.25f, 1,-1,-.25f, 1,1,-.25f, -1,1,-.25f};
        ZoneModelGeometry.Model[] models = {
            new ZoneModelGeometry.Model(0,65,0,null,0,vertices),
            new ZoneModelGeometry.Model(0,65,0,null,ZoneModelGeometry.TRANSLUCENT,vertices)
        };
        try (ZoneModelPass mask = new ZoneModelPass(); ZoneActorDepth actors = new ZoneActorDepth();
             ZoneOpaquePass base = new ZoneOpaquePass(); LegacyTranslucentPass capture = new LegacyTranslucentPass();
             LegacySheets atlas = new LegacySheets(); ZoneLayerTargets targets = new ZoneLayerTargets()) {
            background(false);
            glDepthMask(true);
            glClearDepth(depth(2.75f));
            glClear(GL_DEPTH_BUFFER_BIT);
            glDepthMask(false);
            actors.begin(game,camera,full);
            actors.end(game,camera);
            ZoneActorDepth.Range range = actors.range(game,camera,full);
            try (LegacyGl.Alpha ignored = LegacyGl.Alpha.suspend()) {
                int evidence = mask.draw(camera,full,models,false,range.before(),false);
                base.capture(camera,null,capture.snapshot(game,camera,full),null,range,evidence);
                glBindFramebuffer(GL_READ_FRAMEBUFFER,base.depthFramebuffer());
                glReadPixels(w/2,h/2,1,1,GL_RED,GL_FLOAT,pixel);
                check(Math.abs(pixel.get(0)+2.75f)<.001f,"Native opaque model depth");
                glReadPixels(1,1,1,1,GL_RED,GL_FLOAT,pixel);
                check(Math.abs(pixel.get(0)-2.75f)<.001f,"Unrelated terrain inherited model ownership");
                glBindFramebuffer(GL_READ_FRAMEBUFFER,game);
                capture.modelDepth = mask.draw(camera,full,models,true,0,false);
            }
            checkState(game);
            background(false);
            capture.snapshot(game,camera,full);
            capture.begin(game,camera,full,true);
            layer(0,2.75f,0,1,0,.5f);
            capture.restore();
            try (LegacyGl.Alpha ignored = LegacyGl.Alpha.suspend()) { atlas.pack(camera,capture,full,targets); }
            checkState(game);
            glBindFramebuffer(GL_READ_FRAMEBUFFER,targets.framebuffers[0]);
            glReadBuffer(GL_COLOR_ATTACHMENT1);
            glReadPixels(w/4,h/4,1,1,GL_RGBA,GL_FLOAT,pixel);
            check(pixel.get(3)>.99f,"Native translucent model lost the ownership bit");
            glReadPixels(1,1,1,1,GL_RGBA,GL_FLOAT,pixel);
            check(Math.abs(pixel.get(3)-127f/255)<.01f,"Unrelated translucent terrain inherited ownership");
            glBindFramebuffer(GL_READ_FRAMEBUFFER,game);
        }
        System.out.println("PASS legacy opaque and translucent overhang, identical depth outside stays untrusted");
    }

    private static float[] perspective(int width, int height, float far) {
        float scale = (float)(1 / Math.tan(Math.toRadians(35)));
        return new float[] {scale * height / width, 0, 0, 0, 0, scale, 0, 0,
            0, 0, -(far + .05f)/(far - .05f), -1, 0, 0, -.1f * far/(far - .05f), 0};
    }

    void checkProjection() {
        checkDisplay();
        try (ZoneRenderTimer timer = new ZoneRenderTimer(); ZoneWorldClip clip = new ZoneWorldClip()) {
            ZoneFrameSync.Config config = new ZoneFrameSync.Config(
                new com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderLayout(1,1,w,h),
                ZoneBounds.blockBox(-1,60,-1,1,64,1),1,0,null,1,1);
            boolean enabled = glIsEnabled(GL_SCISSOR_TEST);
            java.nio.IntBuffer old = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asIntBuffer();
            RenderGl.api.integers(GL_SCISSOR_BOX, old);
            clip.begin(new ZoneCameraMath.ScissorRect(5,7,53,68),h);
            java.nio.IntBuffer box = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asIntBuffer();
            RenderGl.api.integers(GL_SCISSOR_BOX, box);
            check(glIsEnabled(GL_SCISSOR_TEST) && box.get(0)==5 && box.get(1)==h-68 && box.get(2)==48 && box.get(3)==61,
                "Wrong donor scissor");
            for (int i=0;i<33;i++) {
                timer.begin(config);
                timer.finish();
                if (i == 0) glFinish();
            }
            clip.close();
            RenderGl.api.integers(GL_SCISSOR_BOX, box);
            check(glIsEnabled(GL_SCISSOR_TEST)==enabled && old.equals(box), "Leaked donor scissor");
        }
        check(glGetError()==GL_NO_ERROR, "Shared donor query failed");
        if (!compatibility) return;
        float[] view = {-1,0,0,0, 0,1,0,0, 0,0,-1,0, 0,0,0,1};
        float[] normal = {-1,0,0,0,1,0,0,0,-1};
        float[] projection = perspective(2560, 1440, 768);
        ZoneBounds box = ZoneBounds.blockBox(-192, 0, 560, -177, 255, 575);
        CameraFramePacket camera = new CameraFramePacket(1, new ZoneCameraMath.Vec3(-184, 70, 568),
            0, 0, 0, 70, .05f, 768, 2560, 1440, .5f, 2, 1, 1, box, new ZoneViewTransform(projection, view, normal));
        LegacyGl.load(GL_PROJECTION, pixel, camera.transform.projection());
        LegacyGl.load(GL_MODELVIEW, pixel, view);
        // Legacy sky and cloud paths overwrite the shared perspective with their own far plane.
        for (float far : new float[]{384, (float)(192 * Math.sqrt(2))}) {
            LegacyGl.load(GL_PROJECTION, pixel, perspective(2560, 1440, far));
        }
        glMatrixMode(GL_MODELVIEW);
        LegacyGl.terrainProjection(camera, pixel);
        check(glGetInteger(GL_MATRIX_MODE) == GL_MODELVIEW, "Projection restore changed matrix mode");
        float[] actual = new float[16];
        pixel.clear();
        RenderGl.api.getMatrix(GL_MODELVIEW_MATRIX, pixel);
        pixel.get(actual);
        check(Arrays.equals(actual, view), "Second eye offset");
        pixel.clear();
        RenderGl.api.getMatrix(GL_PROJECTION_MATRIX, pixel);
        pixel.get(actual);
        check(Arrays.equals(actual, camera.transform.projection()), "Lost wire projection");
        double marker = 1280 + 800 * (double)actual[0] / projection[0];
        check(Math.abs(marker - 2080) < .001, "Stationary terrain moved to " + marker);
        glMatrixMode(GL_PROJECTION);
        glLoadIdentity();
        glMatrixMode(GL_MODELVIEW);
        glLoadIdentity();
        check(glGetError() == GL_NO_ERROR, "Projection GL error");
        System.out.println("PASS native projection after sky and cloud reset, stationary x=2080");
    }

    private static void checkDisplay() {
        ZoneBounds box = ZoneBounds.blockBox(-16, 0, 32, -1, 255, 47);
        ZoneCameraMath.Vec3 eye = new ZoneCameraMath.Vec3(-10, 84, 36);
        try (LegacySurface surface = new LegacySurface()) {
            for (int yaw : new int[]{-120,-16,0,16,120}) {
                CameraFramePacket live = new CameraFramePacket(1, eye, yaw, 0, 0, 80, .05f, 768, 3840, 2001, .5f, 2, 1, 1, box);
                ZoneExteriorView.Coverage visible = ZoneExteriorView.coverage(live, true);
                check(visible != null && new ZoneFrameWire.Area(visible.capture()).equals(new ZoneFrameWire.Stamp(live).viewport()),
                    "Interior turn requires the entire native pixel grid at " + yaw);
                surface.start();
                check(surface.holdDisplay(live), "Missing scene exposed the native void");
                check(!surface.holdDisplay(null), "Menu must remain usable while waiting for a pair");
            }
        }
        System.out.println("PASS full viewport on interior turns, missing pair and menu");
    }

    @Override public void close() {
        glDeleteProgram(program);
        glDeleteVertexArrays(vao);
    }
}
