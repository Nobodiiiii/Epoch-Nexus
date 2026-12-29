package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.ZoneMainComposite.Local;
import com.nobodiiiii.nexus.ZoneMainComposite.Peer;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneEnvironmentWire;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneRenderSchedule;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opengl.GL32C.*;

/** Draws the production compositor and native-pixel overlay in the hidden GL audit context. */
final class ZoneTransportCompositeTest {
    static void verify() throws Exception {
        budgets();
        var release = new java.util.concurrent.CompletableFuture<Void>();
        check(!ZoneFramePresenter.released(release, System.nanoTime()) && !release.isDone(),
            "Shutdown has a deadline and cannot destroy an in-use worker context");
        release.complete(null);
        check(ZoneFramePresenter.released(release, 0), "A completed worker can be reclaimed without blocking");
        verifyFrameSync();
        ZonePairedSceneTest.verify();
        verifyNativePairMotion();
        verifyHandoffView();
        verifyMirrorUntilScene();
        verifyScenePixels(true);
        verifyScenePixels(false);
        verifyOwnedOverhang();
        verifyOffsetModel();
        verifyBoxFaces();
        verifyPageDirectory();
        ZoneWindowAudit.main(new String[0]);
        verifyNativePixels(3840, 2001);
        verifyNativePixels(3840, 2160);
        verifyNativePixels(19, 11);
        if (Boolean.getBoolean("nexus.bench.ownership")) measureOwnership();
    }

    /** The extra out-of-view column forces traversal without changing any
     * visible owner. Compare every color byte on and between page borders. */
    private static void verifyPageDirectory() {
        int w = 160, h = 112;
        var area = new Area(0,0,w,h);
        var emptyZone = ZoneBounds.emptyBox(0,0,0);
        var bits = checkerboard(-16,-48,48);
        var indexed = emptyZone.withCells(bits);
        var sparse = emptyZone.withCells(bits.with(ZoneCells.pack(10000,2,2),true));
        check(com.nobodiiiii.nexus.zone.ZonePartTree.pages(indexed).indexed()
            && !com.nobodiiiii.nexus.zone.ZonePartTree.pages(sparse).indexed(), "distinct lookup paths");
        var target = new TextureTarget(w,h,true,false);
        var source = new TextureTarget(w,h,true,false);
        var reference = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        var rendered = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        int vao = glGenVertexArrays(), program = worldProgram();
        int empty = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,w,h);
        int fbo = ZoneOpaquePass.framebuffer(empty);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        glDeleteFramebuffers(fbo);
        long sample = 0;
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass();
             var composite = new ZoneMainComposite()) {
            for (boolean guest : new boolean[]{true,false}) for (int y : new int[]{-16,0,15})
                for (float z : new float[]{-1,0,1,3.75f}) for (var shape : java.util.List.of(sparse,indexed)) {
                    var current = camera(++sample,new Vec3(.05,y-.1,-7),1.4f,.5f,w,h,shape);
                    beginWorld(program,vao,source,current);
                    quad(program,SURFACE,-16,-48,z,16,48,z);
                    peer.capture(current,null,ZoneRenderCapture.source(source),null);
                    beginWorld(program,vao,target,current);
                    quad(program,CAVE,-60,-60,20,60,60,20);
                    local.capture(current,null,ZoneRenderCapture.source(target),null);
                    composite.compose(current,area,new Local(local.colorTexture(),local.depthTexture()),
                        new Peer(peer.colorTexture(),peer.depthTexture(),empty),target.frameBufferId,area,guest);
                    read(target,shape==sparse ? reference : rendered);
                    if (shape==indexed) {
                        check(reference.equals(rendered), "page lookup mismatch guest=" + guest + " y=" + y + " z=" + z);
                        if (z==3.75f) {
                            int front = 0, back = 0;
                            for (int row=0;row<h;row++) for (int col=0;col<w;col++) {
                                int color = rgb(rendered,w,col,row);
                                if (color==SURFACE) front++;
                                if (color==CAVE) back++;
                            }
                            check(front>100 && back>100, "empty paired page fixture " + guest + " " + front + "/" + back);
                        }
                    }
                }
            check(glGetError()==GL_NO_ERROR,"page directory GL failure");
        } finally {
            glDeleteTextures(empty);
            glUseProgram(0);
            glBindVertexArray(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        System.out.println("PASS 24 paired full pixel comparisons, section index vs traversal, both sides and Y seams");
    }

    /** Opt-in timings. The moving opaque planes intentionally expose both writers.
     * Only the paired merge, depth reconstruction and final composite are timed. */
    private static void measureOwnership() {
        check(RenderGl.api.timers(), "GPU timing requires ARB_timer_query");
        int w = 1920, h = 1080;
        var area = new Area(0,0,w,h);
        var box = ZoneBounds.blockBox(0,48,0,15,79,15);
        var parts = new java.util.ArrayList<ZoneBounds>();
        for (int y=48; y<80; y+=8) for (int x=0; x<16; x+=4) for (int z=0; z<16; z+=4)
            parts.add(ZoneBounds.blockBox(x,y,z,x+3,y+7,z+3));
        var cells = checkerboard(0,48,80);
        var dense = checkerboard(-112,-64,320);
        check(cells.size() == 4096 && dense.size() == 3145728, "wrong benchmark volume");
        var outside = ZoneBounds.emptyBox(0,48,0);
        var cases = new ZoneBounds[]{box, ZoneBounds.union(parts), box.withCells(cells,cells),
            outside.withCells(cells), outside.withCells(dense)};
        String[] labels = {"region", "64-regions", "inverse", "placed", "64-column-checker"};
        int warm = 80, runs = 100;
        System.out.println("GPU ownership " + glGetString(GL_RENDERER) + " " + glGetString(GL_VERSION)
            + " paired " + w + "x" + h + " warm=" + warm + " measured=" + runs);
        var target = new TextureTarget(w,h,true,false);
        var source = new TextureTarget(w,h,true,false);
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        int vao = glGenVertexArrays(), program = worldProgram();
        int empty = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,w,h);
        int fbo = ZoneOpaquePass.framebuffer(empty);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        glDeleteFramebuffers(fbo);
        int[] queries = new int[runs];
        glGenQueries(queries);
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass();
             var composite = new ZoneMainComposite()) {
            int timer = org.lwjgl.opengl.GL33C.GL_TIME_ELAPSED;
            for (int layout=0; layout<cases.length; layout++) {
                var shape = cases[layout];
                for (int i=-warm; i<runs; i++) {
                    long key = 1L + (warm+runs)*layout + warm+i;
                    var current = movingView(key+1,i+1,shape,w,h);
                    beginWorld(program,vao,source,current);
                    quad(program,SURFACE,0,48,4,16,80,4);
                    peer.capture(current,null,ZoneRenderCapture.source(source),null);
                    beginWorld(program,vao,target,current);
                    quad(program,CAVE,-60,10,20,80,120,20);
                    local.capture(current,null,ZoneRenderCapture.source(target),null);
                    if (i>=0) glBeginQuery(timer,queries[i]);
                    try {
                        composite.compose(current,area,new Local(local.colorTexture(),local.depthTexture()),
                            new Peer(peer.colorTexture(),peer.depthTexture(),empty),target.frameBufferId,area,true);
                    } finally {
                        if (i>=0) glEndQuery(timer);
                    }
                }
                long[] ns = new long[runs];
                for (int i=0; i<runs; i++)
                    ns[i] = org.lwjgl.opengl.GL33C.glGetQueryObjectui64(queries[i], GL_QUERY_RESULT);
                Arrays.sort(ns);
                read(target,pixels);
                int front = 0, back = 0;
                for (int y=0; y<h; y+=8) for (int x=0; x<w; x+=8) {
                    int color = rgb(pixels,w,x,y);
                    if (color == SURFACE) front++;
                    if (color == CAVE) back++;
                }
                check(front > 1000 && back > 1000 && ns[0]>0 && glGetError()==GL_NO_ERROR,
                    "Empty or invalid ownership measurement " + labels[layout] + " front/back=" + front + "/" + back);
                System.out.printf(java.util.Locale.ROOT,"GPU %s P50=%.3f P95=%.3f P99=%.3f ms front/back=%d/%d%n",
                    labels[layout],ns[49]*1e-6,ns[94]*1e-6,ns[98]*1e-6,front,back);
            }
        } finally {
            glDeleteQueries(queries);
            glDeleteTextures(empty);
            glUseProgram(0);
            glBindVertexArray(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            target.destroyBuffers();
            source.destroyBuffers();
        }
    }

    private static ZoneCells checkerboard(int edge,int bottom,int top) {
        var cells = new ZoneCells.Builder();
        for (int y=bottom;y<top;y++) for (int z=edge;z<16;z++)
            for (int x=edge+((y^z)&1);x<16;x+=2) cells.set(ZoneCells.pack(x,y,z),true);
        return cells.build();
    }

    private static CameraFramePacket movingView(long key,int frame,ZoneBounds shape,int w,int h) {
        double phase = frame*(2*Math.PI/100);
        var eye = new Vec3(8+Math.sin(phase),64+.4*Math.cos(phase),-3);
        return camera(key,eye,(float)(6*Math.sin(phase)),(float)(2*Math.cos(phase)),w,h,shape);
    }

    private static void verifyMirrorUntilScene() {
        var layout = new ZoneFrameWire.RenderLayout(7, 9, 16, 16);
        var bounds = view(1, 0, 180, 3, 16, 16).zoneBounds;
        var target = new TextureTarget(16, 16, false, false);
        var pixel = org.lwjgl.BufferUtils.createByteBuffer(4);
        try {
            glBindFramebuffer(GL_FRAMEBUFFER, target.frameBufferId);
            glDisable(GL_SCISSOR_TEST);
            for (boolean special : new boolean[] {false, true}) {
                int mirrorX = special ? 2 : -2;
                int nativeX = -mirrorX;
                for (boolean active : new boolean[]{true, false}) {
                    var frame = new ZoneFrameWire.RenderFrame(layout, bounds, 3, special, active, null);
                    check(ZoneRenderCapture.drawsColumn(frame, nativeX, 64, 8), "Both roles draw their own terrain");
                    glClearBufferfv(GL_COLOR, 0, new float[] {0, 1, 0, 1});
                    if (ZoneRenderCapture.drawsColumn(frame, mirrorX, 64, 8)) {
                        glEnable(GL_SCISSOR_TEST);
                        glScissor(4, 4, 8, 8);
                        glClearBufferfv(GL_COLOR, 0, new float[] {1, 0, 0, 1});
                        glDisable(GL_SCISSOR_TEST);
                    }
                    glReadPixels(8, 8, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
                    check((pixel.get(0) & 255) == (active ? 255 : 0), "Only the active world retains the native mirror");
                }
            }
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            target.destroyBuffers();
        }
        System.out.println("PASS 双向前台保留地表镜像，后台仅供本侧场景");
    }

    private static void verifyScenePixels(boolean peerSpecial) {
        int w = 96, h = 64;
        var viewport = new Area(0, 0, w, h);
        var roi = new Area(3, 3, w - 3, h - 3);
        double base = peerSpecial ? 0 : -2;
        int entityX = peerSpecial ? 15 : 71;
        int wallX = peerSpecial ? 5 : 88;
        int[] textures = new int[8], fbos = new int[8];
        int depth = 0;
        float[][] clear = {{.8f,.2f,0,1}, {4,0,0,0}, {0,0,0,0}, {0,0,0,0},
            {0,1,0,1}, {3,0,0,0}, {0,0,0,0}, {.8f,.2f,0,1}};
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(viewport.bytes(1));
        try (var composite = new ZoneMainComposite()) {
            glDisable(GL_SCISSOR_TEST);
            glColorMask(true, true, true, true);
            for (int i = 0; i < textures.length; i++) {
                boolean r32f = i == 1 || i == 5;
                textures[i] = ZoneOpaquePass.texture(r32f ? GL_R32F : GL_RGBA8, r32f ? GL_RED : GL_RGBA,
                    r32f ? GL_FLOAT : GL_UNSIGNED_BYTE, w, h);
                fbos[i] = ZoneOpaquePass.framebuffer(textures[i]);
                glClearBufferfv(GL_COLOR, 0, clear[i]);
            }
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[7]);
            depth = ZoneOpaquePass.texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT, w, h);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth, 0);

            glEnable(GL_SCISSOR_TEST);
            // A one-pixel staircase follows a moving entity's diagonal silhouette.
            for (int y = 22; y < 36; y++) {
                glScissor(entityX + (y - 22) / 2, y, 9, 1);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[4]);
                glClearBufferfv(GL_COLOR, 0, new float[]{1, 0, 1, 1});
            }
            for (int y = roi.top(); y < h - roi.top(); y++) {
                glScissor(roi.left(), y, roi.width(), 1);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[5]);
                glClearBufferfv(GL_COLOR, 0, new float[]{3 + .01f * (y - 3), 0, 0, 0});
            }
            glScissor(wallX, 23, 6, 13);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[1]);
            glClearBufferfv(GL_COLOR, 0, new float[]{1.5f, 0, 0, 0});
            glDisable(GL_SCISSOR_TEST);

            var local = new Local(textures[0], textures[1]);
            var peer = new Peer(textures[4], textures[5], textures[6]);
            int ground = rgba(.8f, .2f, 0), entity = rgba(1, 0, 1), underground = rgba(0, 1, 0);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, fbos[7]);
            for (int i = 0; i < 32; i++) {
                var current = view(12 + i, base + .003 * i, 180 + .04f * i, 3, w, h);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[7]);
                glClearBufferfv(GL_COLOR, 0, clear[7]);
                glClearBufferfv(GL_DEPTH, 0, new float[]{1});
                glViewport(1, 2, 11, 13);
                glEnable(GL_SCISSOR_TEST);
                glScissor(2, 3, 5, 7);
                glEnable(GL_CULL_FACE);
                glDepthFunc(GL_GEQUAL);
                composite.compose(current, roi, local, peer, fbos[7], roi, peerSpecial);
                int[] scissor = new int[4], glView = new int[4];
                glGetIntegerv(GL_SCISSOR_BOX, scissor);
                glGetIntegerv(GL_VIEWPORT, glView);
                check(Arrays.equals(scissor, new int[]{2, 3, 5, 7}) && Arrays.equals(glView, new int[]{1, 2, 11, 13})
                    && glGetInteger(GL_DEPTH_FUNC) == GL_GEQUAL && glIsEnabled(GL_CULL_FACE), "Compositor restores native GL state");
                glDisable(GL_SCISSOR_TEST);
                glDisable(GL_CULL_FACE);
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                int foundEntity = 0;
                for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                    int pixel = rgb(pixels, w, x, y);
                    int silhouette = entityX + (y - 22) / 2;
                    boolean shape = y >= 22 && y < 36 && x >= silhouette && x < silhouette + 9;
                    boolean behindGround = x >= wallX && x < wallX + 6 && y >= 23 && y < 36;
                    boolean inCrop = x >= 3 && x < w - 3 && y >= 3 && y < h - 3;
                    double z = 3 + .01f * (y - 3);
                    boolean owns = ownsPixel(current, x, y, z) == peerSpecial;
                    check(pixel == (inCrop && owns && !behindGround ? shape ? entity : underground : ground),
                        "Unexpected pixel for equal camera poses " + x + "," + y + " frame=" + i + " peerSpecial=" + peerSpecial);
                    if (pixel == entity) foundEntity++;
                }
                check(foundEntity == 9 * 14, "The complete entity silhouette must survive every moving frame");
            }
            check(glGetError() == GL_NO_ERROR, "Composite GL state");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteFramebuffers(fbos);
            glDeleteTextures(textures);
            glDeleteTextures(depth);
            glDepthFunc(GL_LEQUAL);
        }
        System.out.println("PASS " + (peerSpecial ? "区内→区外" : "区外→区内") + " 连续 32 帧逐像素合成，地表遮挡正确，实体轮廓 126/126 像素");
    }

    private static boolean ownsPixel(CameraFramePacket camera, int x, int y, double z) {
        var eye = camera.eye();
        var ray = camera.ray(x + .5, camera.height - y - .5);
        return camera.zoneBounds.owns(eye.x + ray.x * z, eye.z + ray.z * z)
            && camera.zoneBounds.loadsHeight(eye.y + ray.y * z);
    }

    private static final int SKY = rgba(.10f, .25f, .50f), MIRROR = rgba(.20f, .40f, .20f),
        SURFACE = rgba(.25f, .55f, .25f), CAVE = rgba(.05f, .85f, .85f), ACTOR = rgba(1, 0, 1), WALL = rgba(.75f, .35f, .1f);

    // The source and foreground move independently in these tests. Compare the displayed sample
    // to a single native draw of both sets of geometry, including the pixels outside the peer ROI.
    private static void verifyNativePairMotion() {
        int w = Integer.getInteger("nexus.audit.motionWidth",1920);
        int h = Integer.getInteger("nexus.audit.motionHeight",1080);
        check(w>=320 && h>=180 && ZoneGpuFrames.supportsSize(w,h), "unsupported motion test viewport");
        var target = new TextureTarget(w, h, true, false);
        var expected = org.lwjgl.BufferUtils.createByteBuffer(w*h*4);
        var actual = org.lwjgl.BufferUtils.createByteBuffer(w*h*4);
        var expectedDepth = org.lwjgl.BufferUtils.createFloatBuffer(w*h);
        var actualDepth = org.lwjgl.BufferUtils.createFloatBuffer(w*h);
        int program = worldProgram(), vao = glGenVertexArrays();
        int empty = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,w,h);
        int clear = ZoneOpaquePass.framebuffer(empty);
        glDisable(GL_SCISSOR_TEST);
        glClearBufferfv(GL_COLOR,0,new float[4]);
        glDeleteFramebuffers(clear);
        long id = 0;
        try (var queue = new ZoneFramePairs(() -> 1_000_000L); var peer = new ZoneOpaquePass();
             var compositor = new ZoneMainComposite()) {
            for (int scene=0;scene<5;scene++) {
                boolean interior = scene==4;
                var region = switch (scene) {
                    case 0,1 -> ZoneBounds.blockBox(-4,40,1,4,90,5);
                    case 2 -> ZoneBounds.blockBox(-24,40,5,-1,90,7);
                    case 3 -> new ZoneBounds(-2,0,0,2,0,128);
                    default -> ZoneBounds.blockBox(-3,60,-3,3,68,3);
                };
                float[] turns = interior ? new float[]{0,3,-3,6,-6,10,-10,16,-16,45,-45,90,-90,180,1,-1} : new float[]{0,0,0};
                for (int step=0;step<turns.length;step++) {
                    double offset = interior ? 0 : (scene<2 ? .10 : .12) * (step == 2 ? -1 : step);
                    var eye = new Vec3(-offset,64,0);
                    var view = camera(++id,eye,turns[step],0,w,h,region,3,256,step>=14?80:70);
                    var live = camera(id+1,new Vec3(.25,64,-.2),turns[step]-18,4,w,h,region,3,256,80);
                    var plan = ZoneExteriorView.coverage(view,interior);
                    var area = new Area(plan.visible());
                    var crop = new Area(plan.capture());
                    beginWorld(program,vao,target,view);
                    pairedGeometry(program,scene,true);
                    pairedGeometry(program,scene,false);
                    read(target,expected);
                    glReadPixels(0,0,w,h,GL_DEPTH_COMPONENT,GL_FLOAT,expectedDepth);
                    beginWorld(program,vao,target,view);
                    pairedGeometry(program,scene,true);
                    peer.capture(view,plan.capture(),ZoneRenderCapture.source(target),null);
                    beginWorld(program,vao,target,view);
                    pairedGeometry(program,scene,false);
                    var sample = new ZoneFrameSync.Sample(view,ZoneCells.EMPTY,1,0,0,0,64,0,0);
                    var base = queue.begin(sample,9,area,crop,id);
                    base.capture(view,null,ZoneRenderCapture.source(target),null);
                    queue.capture(target.frameBufferId);
                    beginWorld(program,vao,target,live);
                    glClearBufferfv(GL_COLOR,0,new float[]{1,0,1,1});
                    check(queue.compose(compositor,live,new ZoneFrameWire.Stamp(view),crop,
                        new Peer(peer.colorTexture(),peer.depthTexture(),empty),target.frameBufferId,
                        !interior,1_000_000L),"lost motion pair "+id);
                    read(target,actual);
                    glReadPixels(0,0,w,h,GL_DEPTH_COMPONENT,GL_FLOAT,actualDepth);
                    int sky = 0, errors = 0, first = -1;
                    for(int i=0;i<w*h;i++) {
                        if (actualDepth.get(i)==1) sky++;
                        if (expected.getInt(i*4)!=actual.getInt(i*4)
                                || Math.abs(expectedDepth.get(i)-actualDepth.get(i))>0.000001f) {
                            if (first<0) first=i;
                            errors++;
                        }
                    }
                    if (errors != 0) throw new AssertionError("scene="+scene+" step="+step+" errors="+errors
                        +" first="+first%w+","+first/w+" reference="+Integer.toHexString(expected.getInt(first*4))
                        +"/"+expectedDepth.get(first)+" output="+Integer.toHexString(actual.getInt(first*4))+"/"+actualDepth.get(first));
                    if (scene<2) {
                        check(sky>0 && sky<w*h,"cutout must retain real sky and visible geometry");
                        if (step==1) check(rgb(actual,w,w/2,h/2)==(scene==0?SKY:CAVE),"hidden second cutout in old silhouette");
                    } else check(sky==0,"uncovered pixels in a closed scene");
                }
            }
            check(glGetError()==GL_NO_ERROR,"paired motion GL state");
            System.out.println("PASS v3 "+w+"x"+h+" motion RGB and Z, two cutouts, real sky, box and column seams, "
                +"interior turns +/-3..180 and FOV, pixels="+id*w*h);
        } finally {
            glUseProgram(0);
            glBindVertexArray(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            target.destroyBuffers();
        }
    }

    private static void pairedGeometry(int program, int scene, boolean remote) {
        if (scene<2) {
            if (!remote) return;
            quad(program,CAVE,-.28f,44,5,-.22f,84,5);
            if (scene==1) quad(program,CAVE,-.11f,44,5,-.09f,84,5);
            quad(program,rgba(.02f,.03f,.02f),-.05f,44,2,.01f,84,2);
            glUniform1i(glGetUniformLocation(program,"cutout"),1);
            quad(program,SURFACE,-1.2f,44,2,-.42f,84,2);
            glUniform1i(glGetUniformLocation(program,"cutout"),0);
        } else if(scene<4) {
            if (remote) quad(program,rgba(0,1,0),-20,44,6,0,84,6);
            else quad(program,rgba(1,0,0),0,44,6,20,84,6);
        } else if (remote) {
            // A closed ring of differently colored walls makes a stale heading detectable.
            quad(program,WALL,-32,0,32,32,128,32);
            quad(program,CAVE,-32,0,-32,32,128,-32);
            quad(program,SURFACE,32,0,-32,32,128,32);
            quad(program,MIRROR,-32,0,-32,-32,128,32);
        }
    }

    private static int worldProgram() {
        int vertex = ZoneOpaquePass.shader(GL_VERTEX_SHADER, """
            #version 150
            uniform mat4 projection, view;
            uniform vec3 eye, low, high;
            const vec2 corners[6] = vec2[6](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,0), vec2(1,1), vec2(0,1));
            void main() {
                vec2 uv = corners[gl_VertexID];
                vec3 p = mix(low, high, low.x == high.x ? vec3(0, uv.x, uv.y) : vec3(uv.x, uv.y, uv.y));
                gl_Position = projection * view * vec4(p - eye, 1.0);
            }
            """);
        int fragment = ZoneOpaquePass.shader(GL_FRAGMENT_SHADER, """
            #version 150
            uniform vec3 rgb;
            uniform bool cutout;
            out vec4 color;
            void main() {
                if (cutout && mod(floor(gl_FragCoord.x) + floor(gl_FragCoord.y), 5.0) < 2.0) discard;
                color = vec4(rgb, 1.0);
            }
            """);
        int program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        check(glGetProgrami(program, GL_LINK_STATUS) == GL_TRUE, glGetProgramInfoLog(program));
        return program;
    }

    private static void verifyBoxFaces() throws Exception {
        int w = 96, h = 80;
        var box = ZoneBounds.blockBox(4, 60, 4, 7, 63, 7);
        var area = new Area(0, 0, w, h);
        var layout = new ZoneFrameWire.RenderLayout(7, 9, w, h);
        var special = new ZoneFrameWire.RenderFrame(layout, box, 3, true, false, null);
        var main = new ZoneFrameWire.RenderFrame(layout, box, 3, false, false, null);
        check(ZoneRenderCapture.drawsColumn(special, 0, 48, 0) && ZoneRenderCapture.drawsColumn(main, 0, 48, 0)
            && !ZoneRenderCapture.drawsColumn(special, 0, 64, 0) && ZoneRenderCapture.drawsColumn(main, 0, 64, 0),
            "混合区段必须保留两端实际拥有的网格");
        var one = ZoneBounds.blockBox(4, 63, 4, 7, 64, 7);
        check(ZoneSectionVisibility.firstSectionY(one) == 48 && ZoneSectionVisibility.afterLastSectionY(one) == 80,
            "两格薄盒跨两个原生 Section");

        float[][] faces = {
            {-1,62,6, -90,0, 4,60,4, 4,64,8},
            {13,62,6, 90,0, 8,60,4, 8,64,8},
            {6,55,6, 0,-90, 4,60,4, 8,60,8},
            {6,69,6, 0,90, 4,64,4, 8,64,8},
            {6,62,-1, 0,0, 4,60,4, 8,64,4},
            {6,62,13, 180,0, 4,60,8, 8,64,8}
        };
        var target = new TextureTarget(w, h, true, false);
        var source = new TextureTarget(w, h, true, false);
        var reference = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        var rendered = org.lwjgl.BufferUtils.createByteBuffer(w * h * 4);
        int empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w, h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glDeleteFramebuffers(emptyFbo);
        int program = worldProgram(), vao = glGenVertexArrays();
        var links = ZoneMainComposite.class.getDeclaredField("links");
        links.setAccessible(true);
        int[] prepared;
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass(); var composite = new ZoneMainComposite()) {
            int bound = glGetInteger(GL_CURRENT_PROGRAM);
            var caps = org.lwjgl.opengl.GL.getCapabilities();
            int hint = org.lwjgl.opengl.ARBParallelShaderCompile.GL_MAX_SHADER_COMPILER_THREADS_ARB;
            boolean canHint = caps.GL_ARB_parallel_shader_compile || caps.GL_KHR_parallel_shader_compile;
            int threads = canHint ? glGetInteger(hint) : 0;
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!composite.prepareBox()) {
                check(System.nanoTime() < limit, "Timed out preparing box programs");
                Thread.sleep(1);
            }
            prepared = ((int[]) links.get(composite)).clone();
            composite.resetTargets();
            check(composite.prepareBox(), "GPU negotiation must keep prepared shaders");
            check(prepared[0] == 0 && prepared[1] != prepared[2] && prepared.length == 3
                && Arrays.stream(prepared,1,3).allMatch(p -> glIsProgram(p) && glGetProgrami(p,GL_LINK_STATUS) == GL_TRUE),
                "Both box paths must link before any edits");
            check(bound == glGetInteger(GL_CURRENT_PROGRAM) && (!canHint || glGetInteger(hint) == threads),
                "Preparing box shaders changed the native GL state");
            for (int index = 0; index < faces.length; index++) {
                var f = faces[index];
                var donor = camera(1, new Vec3(f[0], f[1], f[2]), f[3], f[4], w, h, box);
                for (int variant = 0; variant < (index == 3 ? 3 : 2); variant++) {
                    boolean moved = variant == 1;
                    var current = moved
                        ? camera(2, new Vec3(f[0] + .12, f[1], f[2]), f[3] + 12, f[4], w, h, box) : donor;
                    beginWorld(program, vao, source, current);
                    quad(program, SURFACE, f[5], f[6], f[7], f[8], f[9], f[10]);
                    peer.capture(current, null, ZoneRenderCapture.source(source), null);
                    beginWorld(program, vao, target, current);
                    if (index == 3) {
                        quad(program, CAVE, 4, 59, 4, 8, 59, 8);
                        quad(program, ACTOR, 3.0f, 66, 5.6f, 5.2f, 66, 6.4f);
                    }
                    local.capture(current, null, ZoneRenderCapture.source(target), null);
                    composite.compose(current, area, new Local(local.colorTexture(), local.depthTexture()),
                        new Peer(peer.colorTexture(), peer.depthTexture(), empty), target.frameBufferId, area, true);
                    read(target, rendered);
                    check(rgb(rendered, w, w / 2, h / 2) == SURFACE, "精确边界面未显示 " + index + " move=" + moved);
                    for (int y = h / 2 - 4; y <= h / 2 + 4; y++) for (int x = w / 2 - 4; x <= w / 2 + 4; x++)
                        check(rgb(rendered, w, x, y) == SURFACE, "薄盒内部出现白线或地下覆盖 " + index);
                    if (index == 3 && !moved) {
                        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
                        glEnable(GL_DEPTH_TEST);
                        glDepthMask(true);
                        glDepthFunc(GL_LEQUAL);
                        verifyCloudDepth(target, rendered, reference, new Area(16, 12, w - 16, h - 12), variant == 2);
                    }
                }
            }
            // Same native height, different authority. Only the left part has no Y faces.
            // Exercise the direct uniforms and the sparse layout's GPU tree on both sides of the world.
            var column = ZoneBounds.nativeColumn(new com.nobodiiiii.nexus.bridge.ChunkKey(-1, 0),
                "1.12.2", java.util.UUID.randomUUID());
            var mixed = ZoneBounds.union(java.util.List.of(column, ZoneBounds.blockBox(0, 0, 0, 15, 255, 15)));
            for (var shape : java.util.List.of(mixed, ZoneTranslucentPassTest.dispersed(mixed))) {
                for (int y : new int[]{-4096, 4096}) {
                    var view = camera(3, new Vec3(0, y, -1), 0, 0, w, h, shape);
                    beginWorld(program, vao, source, view);
                    quad(program, SURFACE, -4, y - 2, 4, 4, y + 2, 4);
                    peer.capture(view, null, ZoneRenderCapture.source(source), null);
                    beginWorld(program, vao, target, view);
                    quad(program, CAVE, -10, y - 10, 9, 10, y + 10, 9);
                    local.capture(view, null, ZoneRenderCapture.source(target), null);
                    composite.compose(view, area, new Local(local.colorTexture(), local.depthTexture()),
                        new Peer(peer.colorTexture(), peer.depthTexture(), empty), target.frameBufferId, area, true);
                    read(target, rendered);
                    int left = rgb(rendered, w, w / 2 - 18, h / 2), right = rgb(rendered, w, w / 2 + 18, h / 2);
                    check(left == CAVE && right == SURFACE && glGetError() == GL_NO_ERROR,
                        "Only a whole column should composite outside build height, y=" + y + ", parts=" + shape.parts().size()
                            + ", samples=" + left + "/" + right);
                }
            }
            var split = ZoneBounds.union(java.util.List.of(ZoneBounds.blockBox(-4, 60, 4, -2, 63, 7),
                ZoneBounds.blockBox(1, 60, 4, 3, 63, 7)));
            var sparse = com.nobodiiiii.nexus.zone.ZoneCells.EMPTY;
            for (int x = -4; x <= 3; x++) for (int y = 60; y <= 63; y++) {
                if (x != -1 && x != 0) sparse = sparse.with(com.nobodiiiii.nexus.zone.ZoneCells.pack(x, y, 4), true);
            }
            var singles = ZoneBounds.emptyBox(0, 60, -1).withCells(sparse);
            for (var shape : java.util.List.of(split, singles, ZoneTranslucentPassTest.dispersed(singles))) {
                var view = camera(4, new Vec3(0, 62, -1), 0, 0, w, h, shape);
                beginWorld(program, vao, source, view);
                quad(program, SURFACE, -4, 60, 4, 4, 64, 4);
                peer.capture(view, null, ZoneRenderCapture.source(source), null);
                beginWorld(program, vao, target, view);
                quad(program, CAVE, -10, 50, 9, 10, 74, 9);
                local.capture(view, null, ZoneRenderCapture.source(target), null);
                composite.compose(view, area, new Local(local.colorTexture(), local.depthTexture()),
                    new Peer(peer.colorTexture(), peer.depthTexture(), empty), target.frameBufferId, area, true);
                read(target, rendered);
                check(rgb(rendered, w, w / 2, h / 2) == CAVE && rgb(rendered, w, w / 2 - 22, h / 2) == SURFACE
                    && rgb(rendered, w, w / 2 + 22, h / 2) == SURFACE, "两个时区同时可见，间隙保留主世界像素 parts=" + shape.parts().size());
                check(glGetError() == GL_NO_ERROR, "方块盒合成无 OpenGL 错误");
            }
            verifyFlushFaces(program, vao, target, source, local, peer, composite, empty, rendered, area);
            composite.prepareBox();
            check(Arrays.equals(prepared,1,3,(int[]) links.get(composite),1,3), "A sparse edit relinked the paired compositor");
        } finally {
            glUseProgram(0);
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        for (int id : prepared) if (id != 0) check(!glIsProgram(id), "Leaked a prepared box shader");
        System.out.println("PASS region and cell programs prepared once, native GL state and cleanup");
        System.out.println("PASS 方块盒六面、4 格薄盒、盒顶/底、12° 旋转加平移及云遮挡");
    }

    private static void verifyOffsetModel() {
        int w = 224, h = 160;
        var area = new Area(0,0,w,h);
        var target = new TextureTarget(w,h,true,false);
        var source = new TextureTarget(w,h,true,false);
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        int vao = glGenVertexArrays(), program = worldProgram();
        int empty = ZoneOpaquePass.texture(GL_RGBA8,GL_RGBA,GL_UNSIGNED_BYTE,w,h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        var cell = ZoneBounds.emptyBox(0,62,3).withCells(ZoneCells.EMPTY.with(ZoneCells.pack(0,62,3),true));
        var fixture = new NativeMeshFixture();
        var out = fixture.out;
        // These are the original chunk builder positions after a horizontal and vertical offset.
        float[] v = {-.22f,13.8f,3.25f, .78f,13.8f,3.25f, .78f,14.8f,3.75f, -.22f,14.8f,3.75f};
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass(); var pass = new ZoneModelPass();
             var compositor = new ZoneMainComposite(); var actors = new ZoneActorDepth()) {
            int id = 120;
            for (var bounds : java.util.List.of(cell, ZoneBounds.blockBox(-8,50,0,-1,74,15),
                    new ZoneBounds(0,1,0,1,50,75), new ZoneBounds(-1,0,0,1,50,75))) {
                boolean special = bounds.ownsBlock(0,62,3);
                ZoneModelGeometry.configure(bounds,special,(x,y,z) -> {});
                var layout = ZoneModelGeometry.watch(0,62,3);
                check(layout != null && ZoneModelGeometry.watch(-1,62,3) == null, "Ownership uses the original BlockPos");
                int from = ZoneModelCapture.start(out);
                for (int i = 0; i < v.length; i+=3)
                    fixture.vertex(v[i],v[i+1],v[i+2]);
                ZoneModelCapture.end(layout,0,62,3,null,out,from,net.minecraft.client.renderer.RenderType.cutout(),false);
                var models = ZoneModelGeometry.snapshot(bounds,special,(x,y,z,state) -> true);
                check(from >= 0 && models.length == 1 && models[0].vertices().length == 12,
                    "Only the newly emitted quad may be certified");
                for (int yaw : new int[]{0,11}) {
                    var view = camera(id++, new Vec3(0,62.3,0),yaw,0,w,h,bounds);
                    beginWorld(program,vao,source,view);
                    quad(program,MIRROR,-.9f,61.4f,4.5f,-.005f,63.3f,4.5f);
                    glUniform1i(glGetUniformLocation(program,"cutout"),1);
                    quad(program,SURFACE,-.22f,61.8f,3.25f,.78f,62.8f,3.75f);
                    glUniform1i(glGetUniformLocation(program,"cutout"),0);
                    // No entity writes. Both snapshots must see the same terrain.
                    actors.begin(source.frameBufferId,view,area);
                    actors.end(source.frameBufferId,view);
                    var range = actors.range(source.frameBufferId,view,area);
                    glEnable(GL_SCISSOR_TEST);
                    glScissor(3,4,15,16);
                    glDepthMask(false);
                    int witness = pass.draw(view,area,models,false,range.before(),false);
                    check(witness > 0 && glIsEnabled(GL_SCISSOR_TEST) && !glGetBoolean(GL_DEPTH_WRITEMASK)
                        && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == source.frameBufferId
                        && glGetInteger(GL_CURRENT_PROGRAM) == program && glGetInteger(GL_VERTEX_ARRAY_BINDING) == vao,
                        "Model depth must restore the native state");
                    glDisable(GL_SCISSOR_TEST);
                    glDepthMask(true);
                    for (boolean valid : new boolean[]{false,true}) {
                        peer.capture(view,null,ZoneRenderCapture.source(source),null,range,valid ? witness : 0);
                        beginWorld(program,vao,target,view);
                        quad(program,WALL,-.4f,62.3f,2,-.015f,62.6f,2);
                        local.capture(view,null,ZoneRenderCapture.source(target),null);
                        read(target,pixels);
                        int walls = 0;
                        for (int at=0; at<w*h; at++) if (rgb(pixels,w,at%w,at/w)==WALL) walls++;
                        compositor.compose(view,area,new Local(local.colorTexture(),local.depthTexture()),
                            new Peer(peer.colorTexture(),peer.depthTexture(),empty),target.frameBufferId,area,special);
                        read(target,pixels);
                        int outside = 0, inside = 0, mirror = 0;
                        for (int y=0; y<h; y++) for (int x=0; x<w; x++) {
                            int color = rgb(pixels,w,x,y);
                            if (color==WALL) walls--;
                            if (color==MIRROR) mirror++;
                            if (color!=SURFACE) continue;
                            check((x+y)%5 >= 2,"Alpha hole filled by model evidence");
                            double dx = view.ray(x+.5,h-y-.5).x;
                            if (dx < -.005) outside++;
                            else if (dx > .005) inside++;
                        }
                        check(walls==0 && mirror==0 && inside>70 && (valid ? outside>12 : outside==0),
                            "Offset model yaw="+yaw+" cells="+bounds.isBlockBox()+" special="+special+" valid="+valid
                                +" exterior="+outside+" inside="+inside+" mirror="+mirror+" walls="+walls);
                    }
                    if (bounds==cell) {
                        var removed = camera(id++,view.position,yaw,0,w,h,ZoneBounds.emptyBox(0,62,3));
                        beginWorld(program,vao,source,removed);
                        peer.capture(removed,null,ZoneRenderCapture.source(source),null);
                        beginWorld(program,vao,target,removed);
                        local.capture(removed,null,ZoneRenderCapture.source(target),null);
                        compositor.compose(removed,area,new Local(local.colorTexture(),local.depthTexture()),
                            new Peer(peer.colorTexture(),peer.depthTexture(),empty),target.frameBufferId,area,true);
                        read(target,pixels);
                        for (int at=0; at<w*h; at++) check(rgb(pixels,w,at%w,at/w)==SKY,"Removed model left old pixels");
                    }
                }
            }
            check(glGetError()==GL_NO_ERROR,"Offset model left a GL error");
        } finally {
            ZoneModelGeometry.reset();
            fixture.close();
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteFramebuffers(emptyFbo);
            glDeleteTextures(empty);
            target.destroyBuffers();
            source.destroyBuffers();
        }
        System.out.println("PASS native offset cutout, both owners and layouts, alpha holes, wall and removal");
    }

    private static void verifyOwnedOverhang() {
        int w = 192, h = 128;
        var area = new Area(0, 0, w, h);
        var pixels = org.lwjgl.BufferUtils.createByteBuffer(area.bytes(1));
        var target = new TextureTarget(w, h, true, false);
        var source = new TextureTarget(w, h, true, false);
        int vao = glGenVertexArrays(), program = worldProgram(), empty = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, w,h);
        int emptyFbo = ZoneOpaquePass.framebuffer(empty);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        try (var local = new ZoneOpaquePass(); var peer = new ZoneOpaquePass();
             var compositor = new ZoneMainComposite(); var actors = new ZoneActorDepth()) {
            for (boolean column : new boolean[]{false,true}) for (boolean peerSpecial : new boolean[]{false,true}) {
                var bounds = column ? new ZoneBounds(java.util.List.of(new com.nobodiiiii.nexus.bridge.ChunkKey(peerSpecial ? 0 : -1, 0)), 50, 75)
                    : peerSpecial ? ZoneBounds.blockBox(0,50,0,15,74,15) : ZoneBounds.blockBox(-16,50,0,-1,74,15);
                for (boolean trust : new boolean[]{true,false}) {
                    for (double dx : new double[]{0, .025}) {
                        var view = camera(trust ? 31 : 32, new Vec3(dx,62,0), 0, 0, w, h, bounds);
                        beginWorld(program, vao, source, view);
                        // Next accepted frame at the same pixels: the actor is gone and only a mirror remains.
                        quad(program, MIRROR, -1.40f, 61.25f, trust ? 4 : 3, -.30f, 62.75f, trust ? 4 : 3);
                        actors.begin(source.frameBufferId, view, area);
                        // Direct draw, without a dispatcher or a separate texture. The same
                        // pixels at the same depth must lose ownership on the next frame.
                        if (trust) quad(program, ACTOR, -1.40f, 61.25f, 3, -.30f, 62.75f, 3);
                        actors.end(source.frameBufferId, view);
                        peer.capture(view, null, ZoneRenderCapture.source(source), null,
                            actors.range(source.frameBufferId, view, area));
                        beginWorld(program, vao, target, view);
                        quad(program, WALL, -1.5f, 62, 2.5f, -.10f, 63, 2.5f);
                        local.capture(view, null, ZoneRenderCapture.source(target), null);
                        read(target, pixels);
                        int wallBefore = 0;
                        for (int y=0;y<h;y++) for (int x=0;x<w;x++) if (rgb(pixels,w,x,y)==WALL) wallBefore++;
                        compositor.compose(view, area, new Local(local.colorTexture(),local.depthTexture()),
                            new Peer(peer.colorTexture(),peer.depthTexture(),empty), target.frameBufferId, area,peerSpecial);
                        read(target,pixels);
                        int wallAfter = 0, visible = 0, mirror = 0;
                        for (int y=0;y<h;y++) for (int x=0;x<w;x++) {
                            int pixel = rgb(pixels,w,x,y);
                            if (pixel == WALL) wallAfter++;
                            if (pixel == ACTOR) visible++;
                            if (pixel == MIRROR) mirror++;
                        }
                        String variant = " column=" + column + " special=" + peerSpecial + " dx=" + dx;
                        check(wallBefore > 20 && wallAfter == wallBefore, "Owned geometry cannot bleed through a closer wall" + variant);
                        check(mirror == 0 && (trust ? visible > 20 : visible == 0), "Only certified overhang survives the zone boundary" + variant);
                    }
                }
            }
            // A single override with a narrow vertical part above and below its
            // support. Draw directly into the terrain target using the real crop.
            var cell = ZoneBounds.emptyBox(0, 62, 8).withCells(ZoneCells.EMPTY.with(ZoneCells.pack(0, 62, 8), true));
            var view = camera(34, new Vec3(.5, 62.5, 0), 0, 0, w, h, cell);
            var clip = ZoneCameraMath.peerArea(view, false);
            var crop = ZoneExteriorView.captureArea(view, clip);
            var nativeArea = new Area(crop);
            var output = new Area(clip);
            check(output.width() < w && output.height() < h, "Use a cropped scene for the isolated cell");
            beginWorld(program, vao, source, view);
            quad(program, SURFACE, 0, 62, 8, 1, 63, 8);
            quad(program, MIRROR, -.5f, 61, 9, 1.5f, 64, 9);
            actors.begin(source.frameBufferId, view, nativeArea);
            quad(program, ACTOR, .25f, 61, 8.5f, .75f, 64, 8.5f);
            actors.end(source.frameBufferId, view);
            peer.capture(view, crop, ZoneRenderCapture.source(source), null, actors.range(source.frameBufferId, view, nativeArea));
            beginWorld(program, vao, target, view);
            local.capture(view, crop, ZoneRenderCapture.source(target), null);
            compositor.compose(view, output, new Local(local.colorTexture(), local.depthTexture()),
                new Peer(peer.colorTexture(), peer.depthTexture(), empty), target.frameBufferId, nativeArea, true);
            read(target, pixels);
            for (int y = -10; y <= 10; ++y) {
                check(rgb(pixels, w, w/2, h/2+y) == (y >= -4 && y < 4 ? SURFACE : ACTOR),
                    "A single cell must retain both ends and occlude the middle, y=" + y);
            }
            check(rgb(pixels, w, w/2+5, h/2+7) == SKY, "Mirror next to protruding geometry must stay clipped");
            check(glGetError() == GL_NO_ERROR, "Owned geometry test left a GL error");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER,0);
            glUseProgram(0);
            glDeleteProgram(program);
            glDeleteVertexArrays(vao);
            glDeleteTextures(empty);
            glDeleteFramebuffers(emptyFbo);
            target.destroyBuffers(); source.destroyBuffers();
        }
        System.out.println("PASS owned opaque overhang crosses the seam, but identical mirror geometry and occluded pixels do not");
    }

    private static void verifyFlushFaces(int program, int vao, TextureTarget target, TextureTarget source,
                                         ZoneOpaquePass local, ZoneOpaquePass peer,
                                         ZoneMainComposite composite, int empty, ByteBuffer pixels, Area area) {
        int w = area.width(), h = area.height(), sample = 10;
        for (boolean peerSpecial : new boolean[]{true, false}) {
            var box = peerSpecial ? ZoneBounds.blockBox(0, 50, -16, 15, 74, 15)
                : ZoneBounds.blockBox(-16, 50, -16, -1, 74, 15);
            for (double distance : new double[]{.35, 5, 9, 14}) {
                for (int i = 0; i < 4; ++i) {
                    float yaw = -70 + i * 2;
                    var donor = camera(++sample, new Vec3(-distance, 62, 0), yaw, 0, w, h, box, 3, 256);
                    var current = i == 0 ? donor : camera(++sample,
                        new Vec3(-distance + .04, 62, .025), yaw - 1.25f, 0, w, h, box, 3, 256);
                    beginWorld(program, vao, source, current);
                    quad(program, SURFACE, 0, 50, -16, 0, 75, 16);
                    peer.capture(current, null, ZoneRenderCapture.source(source), null);
                    // Alternate sky and a differently colored coplanar surface behind
                    // the boundary. A nearer local slab covers only the upper half.
                    beginWorld(program, vao, target, current);
                    if (i % 2 == 1) quad(program, MIRROR, 0, 50, -16, 0, 75, 16);
                    quad(program, WALL, -.0625f, 62, -16, -.0625f, 75, 16);
                    local.capture(current, null, ZoneRenderCapture.source(target), null);
                    composite.compose(current, area, new Local(local.colorTexture(), local.depthTexture()),
                        new Peer(peer.colorTexture(), peer.depthTexture(), empty), target.frameBufferId, area, peerSpecial);
                    read(target, pixels);
                    int wrong = 0;
                    for (int y = h / 2 - 12; y < h / 2 + 12; ++y) for (int x = w / 2 - 16; x < w / 2 + 16; ++x)
                        if (rgb(pixels, w, x, y) != (y < h / 2 ? SURFACE : WALL)) wrong++;
                    check(wrong == 0, "Flush box face leaked or covered a nearer slab, peerSpecial=" + peerSpecial
                        + " distance=" + distance + " variant=" + i + " wrong=" + wrong);
                }
            }
        }
        System.out.println("PASS 方块与边界共面的双向斜视、移动、同深度归属和前景遮挡");
    }

    private static void beginWorld(int program, int vao, TextureTarget target, CameraFramePacket camera) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.frameBufferId);
        glViewport(0, 0, camera.width, camera.height);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDepthFunc(GL_LEQUAL);
        var sky = channels(SKY);
        glClearBufferfv(GL_COLOR, 0, new float[]{sky[0], sky[1], sky[2], 1});
        glClearBufferfv(GL_DEPTH, 0, new float[]{1});
        glBindVertexArray(vao);
        glUseProgram(program);
        glUniformMatrix4fv(glGetUniformLocation(program, "projection"), false, camera.transform.projection());
        glUniformMatrix4fv(glGetUniformLocation(program, "view"), false, camera.transform.view());
        glUniform3f(glGetUniformLocation(program, "eye"), (float) camera.position.x, (float) camera.position.y, (float) camera.position.z);
    }

    private static float[] channels(int rgb) {
        return new float[]{(rgb & 255) / 255.0f, ((rgb >> 8) & 255) / 255.0f, (rgb >> 16) / 255.0f};
    }

    private static void quad(int program, int color, float x, float y, float z, float endX, float endY, float endZ) {
        glUniform3fv(glGetUniformLocation(program, "rgb"), channels(color));
        glUniform3f(glGetUniformLocation(program, "low"), x, y, z);
        glUniform3f(glGetUniformLocation(program, "high"), endX, endY, endZ);
        glDrawArrays(GL_TRIANGLES, 0, 6);
    }

    private static void read(TextureTarget target, ByteBuffer pixels) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, target.frameBufferId);
        glReadPixels(0, 0, target.viewWidth, target.viewHeight, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    }

    private static void verifyCloudDepth(TextureTarget target, ByteBuffer before, ByteBuffer after, Area output, boolean fancy) {
        int clouds = ZoneOpaquePass.program("""
            #version 150
            out vec4 color;
            void main() {
                gl_FragDepth = 0.9995;
                color = vec4(1.0, 1.0, 1.0, 0.5);
            }
            """, "color");
        int previous = glGetInteger(GL_CURRENT_PROGRAM);
        try {
            glUseProgram(clouds);
            glEnable(GL_BLEND);
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            if (fancy) {
                glColorMask(false, false, false, false);
                glDrawArrays(GL_TRIANGLES, 0, 3);
                glColorMask(true, true, true, true);
            }
            glDrawArrays(GL_TRIANGLES, 0, 3);
            read(target, after);
            int inside = 0, outside = 0, occluded = 0;
            int w = target.viewWidth, h = target.viewHeight;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int initial = rgb(before, w, x, y), actual = rgb(after, w, x, y);
                if (initial == SKY) {
                    check((actual & 255) >= 139 && (actual & 255) <= 142, "Clouds must cover native sky across the entire framebuffer");
                    if (x >= output.left() && x < output.right() && y >= output.top() && y < output.bottom()) inside++;
                    else outside++;
                } else {
                    check(actual == initial, "Native and donor terrain must obscure clouds behind them");
                    occluded++;
                }
            }
            check(inside > 100 && outside > 100 && occluded > 1000, "Both sky regions and foreground occlusion were exercised");
        } finally {
            glDisable(GL_BLEND);
            glUseProgram(previous);
            glDeleteProgram(clouds);
        }
    }

    private static int rgba(float r, float g, float b) {
        return Math.round(r * 255) | Math.round(g * 255) << 8 | Math.round(b * 255) << 16;
    }

    private static int rgb(ByteBuffer pixels, int width, int x, int y) {
        int offset = (y * width + x) * 4;
        return (pixels.get(offset) & 255) | (pixels.get(offset + 1) & 255) << 8 | (pixels.get(offset + 2) & 255) << 16;
    }

    private static CameraFramePacket view(long key, double move, float yaw, long epoch, int w, int h) {
        return camera(key, new Vec3(1 + move, -40, 8), yaw, 0, w, h, new ZoneBounds(-1, 0, 0, 1, -64, 320), epoch, 32);
    }

    private static CameraFramePacket camera(long key, Vec3 position, float yaw, float pitch, int w, int h, ZoneBounds bounds) {
        return camera(key, position, yaw, pitch, w, h, bounds, 3, 64);
    }

    private static CameraFramePacket camera(long key, Vec3 position, float yaw, float pitch, int w, int h, ZoneBounds bounds,
                                             long epoch, float far) {
        return camera(key, position, yaw, pitch, w, h, bounds, epoch, far, 90);
    }

    private static CameraFramePacket camera(long key, Vec3 position, float yaw, float pitch, int w, int h, ZoneBounds bounds,
                                             long epoch, float far, float fov) {
        float near = .05f;
        double angle = Math.toRadians(yaw - 180);
        float s = (float) Math.sin(angle), c = (float) Math.cos(angle);
        float sp = (float) Math.sin(Math.toRadians(pitch)), cp = (float) Math.cos(Math.toRadians(pitch));
        var rotation = new float[]{c,sp*s,-cp*s,0, 0,cp,sp,0, s,-sp*c,cp*c,0, 0,0,0,1};
        float zoom = (float) (1.0 / Math.tan(Math.toRadians(fov) / 2));
        var projection = new float[]{zoom * h / w,0,0,0, 0,zoom,0,0, 0,0,-(far + near) / (far - near),-1, 0,0,-2 * far * near / (far - near),0};
        return new CameraFramePacket(key, position, yaw, pitch, 0, fov, near, far, w, h, 1, epoch, 7, 9, bounds,
            new ZoneViewTransform(projection, rotation, new float[]{c,sp*s,-cp*s, 0,cp,sp, s,-sp*c,cp*c}));
    }

    private static void verifyHandoffView() {
        var box = ZoneBounds.blockBox(-19, 160, 3, -15, 164, 5);
        var layout = new ZoneFrameWire.RenderLayout(7, 9, 2560, 1316);
        int ext = com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT;
        for (boolean special : new boolean[]{true, false}) {
            int owner = special ? 1 : 0;
            var config = new ZoneFrameSync.Config(layout, box, 3, owner, null, 1, ext);
            var eye = new Vec3(-16.5, 161.62, special ? 5.99 : 6.01);
            var crossing = camera(1, eye, 180, 0, 2560, 1316, box);
            var frame = new ZoneFrameWire.RenderFrame(layout, box, 3, special, true, crossing);
            check("waiting_for_handoff_scene".equals(ZoneFramePresenter.handoffIssue(config, frame, true, false)),
                "The sky-only native frame must not replace the old front buffer in either direction");
            check(ZoneFramePresenter.handoffIssue(config, frame, true, true) == null,
                "The first completed composite is immediately eligible, without a frame delay");
            var stale = new ZoneFrameSync.Config(layout, box, 4, owner, null, 1, ext);
            check(ZoneFramePresenter.handoffIssue(stale, frame, true, true) != null, "Reject a previous player generation");
            var nativeOnly = new ZoneFrameSync.Config(layout, box, 3, owner, null, 1, 0);
            check(ZoneFramePresenter.handoffIssue(nativeOnly, frame, true, false) == null, "Native-only mode still works");
            if (special) {
                check(ZoneFramePresenter.handoffIssue(config, frame, false, true) != null, "Visible landing meshes must be ready");
            } else {
                var outward = camera(2, eye, 0, 0, 2560, 1316, box);
                var edge = new ZoneFrameWire.RenderFrame(layout, box, 3, false, true, outward);
                check(ZoneCameraMath.scissor(outward) == null
                    && "waiting_for_handoff_scene".equals(ZoneFramePresenter.handoffIssue(config, edge, true, false))
                    && ZoneFramePresenter.handoffIssue(config, edge, true, true) == null,
                    "Looking out just beyond the zone can still expose an overhanging model");
                var clear = camera(3, new Vec3(eye.x, eye.y, 8.01), 0, 0, 2560, 1316, box);
                var away = new ZoneFrameWire.RenderFrame(layout, box, 3, false, true, clear);
                check(ZoneFramePresenter.handoffIssue(config, away, true, false) == null, "Looking away needs no donor or delay");
            }
        }
        System.out.println("PASS 双向越界首帧完整性与无重叠视角直通");
    }

    private static void verifyFrameSync() throws Exception {
        int port;
        try (var reserve = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { port = reserve.getLocalPort(); }
        var previous = System.setProperty("nexus.hubPort", Integer.toString(port));
        var connections = new AtomicInteger();
        var bounds = view(1, 0, 180, 3, 3840, 2001).zoneBounds;
        var layout = new ZoneFrameWire.RenderLayout(7, 9, 3840, 2001);
        var dpi = new ZoneFrameWire.UiGeometry(3840, 2001, 3840, 2001, 3840, 2001, 3840, 2001, 2560, 1334,
            1.5f, 1.5f, 8, 480, 251);
        var smallerScale = new ZoneFrameWire.UiGeometry(3840, 2001, 3840, 2001, 3840, 2001, 3840, 2001, 2560, 1334,
            1.5f, 1.5f, 4, 960, 501);
        try (var host = new ZoneFrameSync(null);
             var hostState = new ZoneSessionState(null);
             var hub = new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, data, id) -> {
                 throw new AssertionError("FrameSync must never use one-shot RPC");
             })) {
            check(ZoneFramePresenter.worldFrames(false, host) == null
                    && ZoneFramePresenter.worldFrames(true, host) == host,
                "A lobby lease must not capture presentation or input after world unload");
            hub.sessionControl((lease, link) -> hostState.connect(link, () -> hub.active(lease)));
            hub.frameControl((lease, link) -> {
                connections.incrementAndGet();
                host.connect(link, () -> hub.active(lease));
            });
            var instance = new LoopbackHub.Instance("frame-fixture", "1.21.1", "Frame fixture", LoopbackHub.Status.MENU);
            byte[] proof = LoopbackHub.secret();
            LoopbackHub.discover(instance, proof);
            check(host.connectedLease() == null && hostState.connectedLease() == null, "Discovery cannot authorize the native bridge");
            hub.approve(instance.id(), new com.google.gson.JsonObject());
            check(host.connectedLease() == null, "Wait for the paired frame connection before loading the native bridge");
            hostState.configure(bounds, 3, false, 9, 9);
            host.configure(layout, bounds, 3, false, dpi, 1, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
            check(!ZoneFramePresenter.canPresentDuringEdit(host.config(), null), "区块列换帧保护");
            var peerLease = LoopbackHub.discover(instance, proof);
            try (var hidden = new ZoneFrameSync(peerLease);
                 var hiddenState = new ZoneSessionState(peerLease)) {
                await(() -> host.peerConnected() && hidden.config() != null
                    && hostState.interactionPeer() && hiddenState.current() != null);
                check(host.connectedLease() != null && hidden.connectedLease() != null
                    && hostState.connectedLease() != null && hiddenState.connectedLease() != null,
                    "Both endpoints have verified session and frame leases");
                check(hidden.camera(hidden.config()) == null, "A fresh session starts with no donor camera");
                check(hidden.readyFor(hiddenState.current()) && host.readyFor(hostState.current()),
                    "A matched presentation does not wait for a camera sample");
                hostState.localPaused(true);
                await(hiddenState::pausedByPeer);
                hostState.localPaused(false);
                await(() -> !hiddenState.pausedByPeer());
                host.configure(layout, bounds, 3, false, dpi, 2, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                var camera = host.publish(view(0, 0, 180, 3, 3840, 2001), 0, 64, 0, 0);
                await(() -> hidden.config().uiEpoch() == 2 && hidden.camera(hidden.config()) != null);
                check(ZoneFrameSync.drawsHiddenWorld(hidden.decision(), hidden.config().gpuBackend()),
                    "The first visible camera starts the peer renderer on the existing event stream");
                int sceneLane = 1 << ZoneGpuFrames.Lane.SCENE.ordinal();
                int depthLane = 1 << ZoneGpuFrames.Lane.DEPTH.ordinal();
                check(hidden.plan(hidden.config(),0,false,false).lanes() == sceneLane
                    && host.plan(host.config(),0,true,true).lanes() == sceneLane, "Skip unconsumed depth transfers");
                hidden.plan(hidden.config(),0,false,true);
                await(() -> host.plan(host.config(),0,true,true).lanes() == (sceneLane | depthLane));
                hidden.plan(hidden.config(),0,false,false);
                await(() -> host.plan(host.config(),0,true,true).lanes() == sceneLane);
                check(hidden.config().geometry().equals(dpi) && hidden.config().layout().width == 3840,
                    "The negotiated world and UI have the same native dimensions");
                int peerPid = Math.toIntExact(ProcessHandle.current().pid());
                var foreground = new com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo(1, peerPid, 5, 0, 0, 3840, 2001);
                var background = new com.nobodiiiii.nexus.gpu.NativeGpuBridge.WindowInfo(1, peerPid, 1, 0, 0, 3840, 2001);
                var confirmed = new ZoneWindowHandoff.Status(foreground, dpi, true, 3, 3, 7, null, null,
                    new ZoneWindowHandoff.Restore(-1430, 120, 1280, 720, false), new ZoneWindowHandoff.ViewOptions(96, true, .4));
                var pending = new ZoneWindowHandoff.Status(background, dpi, false, -1, 3, 7, null, null, null, null);
                var waiting = new ZoneWindowHandoff.Status(background, dpi, false, -1, -1, -1, null, null, null, null);
                check(!ZoneWindowHandoff.mayOffer(waiting, host.config(), false)
                        && ZoneWindowHandoff.mayOffer(waiting, host.config(), true) && !waiting.ready(host.config()),
                    "Focus permission can travel with the first donor without marking the target ready");
                check(ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, false, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), true, false, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, true, background)
                    && !ZoneWindowHandoff.mayPark(confirmed, hidden.config(), false, false, foreground)
                    && !ZoneWindowHandoff.mayPark(pending, hidden.config(), false, false, background),
                    "Only the rear window with a confirmed replacement may be hidden");
                host.window(confirmed);
                await(() -> confirmed.equals(hidden.peerWindow()));
                host.window(pending);
                await(() -> pending.equals(hidden.peerWindow()));
                check(ZoneWindowHandoff.Status.focused(confirmed, hidden.config())
                    && !ZoneWindowHandoff.Status.focused(pending, hidden.config()),
                    "A native frame and aligned rectangle without Win32 foreground do not settle a window handoff");
                host.configure(layout, bounds, 3, false, smallerScale, 3, com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                await(() -> hidden.config().uiEpoch() == 3);
                check(hidden.config().geometry().equals(smallerScale) && hidden.camera(hidden.config()).cameraSampleId == camera.cameraSampleId,
                    "A scale-only change keeps a matching camera");
                check(host.ownsAuthority(host.config()) && !hidden.ownsAuthority(hidden.config()), "Exterior owns the first camera");
                check(hidden.publish(view(0, 0, 180, 3, 3840, 2001), 0, 64, 0, 0) == null, "A peer cannot publish the camera");
                host.displayedFov(3, 1.075f);
                await(() -> hidden.incomingFov(4) == 1.075f);
                hostState.configure(bounds, 4, true, 9, 9);
                await(() -> hiddenState.ownsAuthority(hiddenState.current()));
                check(!host.readyFor(hostState.current()) && !hidden.readyFor(hiddenState.current()),
                    "Session ownership may advance before frame control without granting input on the old view");
                host.configure(layout, bounds, 4, true, smallerScale, 3, 0);
                await(() -> hidden.ownsAuthority(hidden.config()) && hiddenState.ownsAuthority(hiddenState.current()));
                check(hidden.incomingFov(4) == 1.075f && Float.isNaN(hidden.incomingFov(5)),
                    "Only the immediately preceding visible view crosses the generation fence");
                hidden.displayedFov(4, 1f);
                await(() -> host.incomingFov(5) == 1f);
                check(!host.ownsAuthority(host.config()) && host.camera(host.config()) == null, "Old view is fenced on both sides");
                for (int i = 0; i < 64; i++) hidden.publish(view(0, -.002 * i, 180 + .1f * i, 4, 3840, 2001), 0, 64, 0, 0);
                await(() -> {
                    var newest = host.camera(host.config());
                    return newest != null && newest.cameraSampleId == 64;
                });
                check(host.camera(host.config()).activeOwnerEpoch == 4 && connections.get() == 1,
                    "A writer on either endpoint can immediately publish the latest camera on the existing connection");

                hiddenState.localPaused(true);
                await(hostState::pausedByPeer);
                var box = ZoneBounds.blockBox(-4, 63, 1, 1, 65, 4);
                hostState.configure(box, 5, false, 10, 10);
                host.configure(new ZoneFrameWire.RenderLayout(8, 10, 3840, 2001), box, 5, false, dpi, 4,
                    com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                var oldComposite = new ZoneFrameWire.RenderFrame(host.config().layout(), box, 5, false, true, null);
                check(ZoneFramePresenter.canPresentDuringEdit(host.config(), null)
                    && !ZoneFramePresenter.canPresentDuringEdit(host.config(), oldComposite), "迁移中主端持续显示原生画面，丢弃旧合成帧");
                check(!hostState.pausedByPeer(), "上一任玩家的暂停不得影响新一代主端玩家");
                await(() -> hidden.config().epoch() == 5 && hiddenState.current().epoch() == 5);
                hiddenState.localPaused(false);
                hostState.localPaused(true);
                await(hiddenState::pausedByPeer);
                hostState.localPaused(false);
                await(() -> !hiddenState.pausedByPeer());
                check(hidden.config().bounds().writeGeometry().equals(box.writeGeometry())
                    && hidden.config().bounds().ownsBlock(-4, 63, 1) && !hidden.config().bounds().ownsBlock(-4, 66, 1)
                    && connections.get() == 1, "方块盒控制消息必须完整传递半开三轴坐标");
                var high = new CameraFramePacket(0, new Vec3(0, 65, 2), 180, 0, 0, 90, .05f, 64,
                    3840, 2001, 1, 5, 8, 10, box);
                host.publish(high, 0, 96, 2, 0);
                await(() -> hidden.camera(hidden.config()) != null);
                Thread.sleep(520);
                host.publish(high, 0, 96, 2, 0);
                await(() -> hidden.parkWindow(hidden.config()));
                host.publish(high, 0, 70, 2, 0);
                await(() -> !hidden.parkWindow(hidden.config()));
                host.prewarmLanding(new com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point(0, 65, 2));
                await(() -> hidden.warmLanding() != null && hidden.warmLanding().x == 0);
                verifyEnvironment(hostState, hiddenState, 75000);
                var base = host.config();
                var sample = host.publish(high, 0, 70, 2, 0);
                var placement = ZoneCells.pack(-18, 66, 100);
                var updated = box.withCells(ZoneCells.EMPTY.with(placement, true));
                host.configure(base.layout(), updated, 5, false, dpi, 4, base.gpuBackend(), 11);
                var changed = host.config();
                check(!host.readyFor(hostState.current())
                    && !host.readyFor(new ZoneSessionState.State(updated, 5, 0, 11, 11))
                    && host.readyFor(new ZoneSessionState.State(updated, 5, 0, 11, 10)),
                    "An input needs both the cell revision and the region revision of the presented view");
                var continuity = new ZoneRenderCells.Continuity();
                check(!continuity.missing(changed, 100, 75), "cold startup");
                continuity.complete(base, 100);
                check(!continuity.missing(base, 101, 75) && continuity.missing(changed, 102, 75)
                    && continuity.missing(changed, 174, 75) && !continuity.missing(changed, 175, 75),
                    "sparse frame gap bounded by last complete mesh");
                continuity.complete(base, 200);
                var moved = new ZoneFrameSync.Config(changed.layout(), updated, 6, changed.owner(), dpi, 4,
                    changed.gpuBackend(), changed.layoutRevision());
                check(!continuity.missing(moved, 201, 75) && !continuity.missing(changed, 202, 75),
                    "no stale held view across player epochs");
                continuity.complete(base, 300);
                continuity.complete(changed, 301);
                check(!continuity.missing(changed, 302, 75), "recovery immediately presents");
                check(ZoneFramePresenter.supersededCells(changed, oldComposite)
                    && !ZoneFramePresenter.supersededCells(base, oldComposite),
                    "布局在相机发布期间变化时保留已显示的合成帧");
                var patch = new com.google.gson.JsonObject();
                ZoneFrameSync.writeBox(patch, base, changed);
                check(!patch.has("boxGeometry") && patch.getAsJsonArray("cellChanges").size() == 1
                    && patch.getAsJsonArray("cellChanges").get(0).getAsLong() == placement
                    && ZoneFrameSync.readBounds(patch, base, 10, 11).cells().equals(updated.cells()), "仅传变化坐标");
                try {
                    ZoneFrameSync.readBounds(patch, changed, 10, 12);
                    throw new AssertionError("重复修改不能再次翻转格子");
                } catch (IllegalArgumentException expected) {}
                var originBits = updated.cells().with(ZoneCells.pack(-17,66,100),true);
                var retainedConfig = new ZoneFrameSync.Config(base.layout(),box.withCells(originBits,originBits),
                    5,base.owner(),dpi,4,base.gpuBackend(),11);
                var activation = new com.google.gson.JsonObject();
                ZoneFrameSync.writeBox(activation,base,retainedConfig);
                check(activation.has("boxGeometry") && ZoneFrameSync.readBounds(activation,base,10,11).retained().equals(originBits),
                    "多个原生保留格可随同一次激活修订发布");
                var mine = new com.google.gson.JsonObject();
                var smaller = new ZoneFrameSync.Config(base.layout(),box.withCells(updated.cells(),updated.cells()),
                    5,base.owner(),dpi,4,base.gpuBackend(),12);
                ZoneFrameSync.writeBox(mine,retainedConfig,smaller);
                check(mine.has("cellChanges") && ZoneFrameSync.readBounds(mine,retainedConfig,10,12).retained().equals(updated.cells()),
                    "挖掉一个保留格无需重发全部归属");
                await(() -> hidden.config().layoutRevision() == 11);
                check(changed.sameTransport(base) && changed.uiStamp(7).equals(base.uiStamp(7))
                    && hidden.config().bounds().cells().equals(updated.cells()) && hidden.camera(hidden.config()) == null
                    && host.publish(high, 0, 70, 2, 0) == null && host.sample(sample.cameraSampleId) != null,
                    "旧样本仅供合成重投影，不能驱动新布局");
                var fresh = host.publish(new CameraFramePacket(0, high.position, 180, 0, 0, 90, .05f, 64,
                    3840, 2001, 1, 5, 8, 10, updated), 0, 70, 2, 0);
                await(() -> hidden.camera(hidden.config()) != null && hidden.camera(hidden.config()).cameraSampleId == fresh.cameraSampleId);
                host.configure(base.layout(), box, 5, false, dpi, 4, base.gpuBackend(), 12);
                var origin = new Vec3(-17.5, 66.5, 96);
                var projection = camera(0, origin, 0, 0, 3840, 2001, box).transform;
                var debris = host.publish(new CameraFramePacket(0, origin, 0, 0, 0, 90, .05f, 64,
                    3840, 2001, 1, 5, 8, 10, box, projection), -17.5, 66, 96, 0);
                await(() -> hidden.config().layoutRevision() == 12);
                check(connections.get() == 1 && hidden.config().bounds().cells().isEmpty()
                    && host.sample(fresh.cameraSampleId) != null, "回收单格无需重建相机通道");
                await(() -> hidden.camera(hidden.config()) != null && hidden.camera(hidden.config()).cameraSampleId == debris.cameraSampleId);
                var peerDebris = hidden.camera(hidden.config());
                check(ZoneCameraMath.scissor(debris) != null && ZoneCameraMath.peerArea(debris, false) != null
                    && hidden.decision().hybrid() && peerDebris.zoneBounds.cells().contains(placement)
                    && peerDebris.zoneBounds.cells().equals(debris.zoneBounds.cells()) && peerDebris.liveBounds.cells().isEmpty()
                    && host.config().matches(debris) && hidden.config().matches(peerDebris),
                    "双方按相机保留整格渲染，逻辑归属即时释放");
                var replaced = host.publish(high, 0, 70, 2, 0, p -> p == placement);
                await(() -> hidden.camera(hidden.config()) != null && hidden.camera(hidden.config()).cameraSampleId == replaced.cameraSampleId);
                check(replaced.zoneBounds == box && hidden.camera(hidden.config()).zoneBounds.cells().isEmpty(),
                    "原位放置本地方块，即使清单不变也立即取消两端的渲染保留");
                hostState.configure(box, 6, true, 12, 10);
                host.configure(new ZoneFrameWire.RenderLayout(8, 10, 3840, 2001), box, 6, true, dpi, 4,
                    com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT, 12);
                check(host.sample(fresh.cameraSampleId) == null, "玩家写权切换仍清理旧样本");
                await(() -> hidden.config().epoch() == 6 && hiddenState.current().epoch() == 6);
                check(!ZoneFramePresenter.canPresentDuringEdit(hidden.config(), null), "迁移中不提前放行客端画面");
                check(!host.parkWindow(host.config()) && !hidden.parkWindow(hidden.config()),
                    "Changing owners restores both windows before the first native frame");
                hidden.prewarmLanding(new com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point(-2, 64, 2));
                await(() -> host.warmLanding() != null && host.warmLanding().x == -1);
                verifyEnvironment(hostState, hiddenState, 1000);
                System.out.println("PASS 方块盒环境始终来自主端");
                var eye = new Vec3(0, 64, 2);
                for (float yaw : new float[]{179, -176}) {
                    var pose = camera(0, eye, yaw, 0, 3840, 2001, box).transform;
                    var nativeView = hidden.publish(new CameraFramePacket(0, eye, yaw, 0, 0, 90, .05f, 64,
                        3840, 2001, 1, 6, 8, 10, box, pose), 0, 64, 2, 0);
                    check(nativeView.transform == pose, "Box authority retains its native projection");
                    if (yaw == 179) continue;
                    var scene = hidden.sample(nativeView.cameraSampleId).frame();
                    await(() -> host.camera(host.config()) != null
                        && host.camera(host.config()).cameraSampleId == nativeView.cameraSampleId);
                    var received = host.camera(host.config());
                    check(scene == nativeView
                        && received.transform.sameProjection(pose) && received.position.x == scene.position.x
                        && received.position.y == scene.position.y && received.position.z == scene.position.z,
                        "Across the yaw seam both renderers must use the same unscaled grid");
                }
                var edge = ZoneBounds.blockBox(-38,63,20,-37,65,21);
                host.configure(new ZoneFrameWire.RenderLayout(9,11,3840,2001),edge,7,false,dpi,5,
                    com.nobodiiiii.nexus.gpu.NativeGpuBridge.EXT);
                var position = new Vec3(0,64,0);
                for (float yaw : new float[]{-8,0}) {
                    var transform = camera(0,position,yaw,0,3840,2001,edge,7,128,70).transform;
                    var current = host.publish(new CameraFramePacket(0,position,yaw,0,0,70,.05f,128,
                        3840,2001,1,7,9,11,edge,transform),0,64,0,0);
                    if (yaw != 0) continue;
                    await(() -> hidden.config().epoch() == 7 && hidden.camera(hidden.config()) != null
                        && hidden.camera(hidden.config()).cameraSampleId == current.cameraSampleId);
                    var donor = hidden.camera(hidden.config());
                    var crop = ZoneExteriorView.coverage(donor,false);
                    check(!host.config().needsScene(current) && crop == null
                        && donor.transform.sameProjection(current.transform),
                        "Offscreen prewarm must never replace the native world projection");
                }
                System.out.println("PASS 暂停与继续经双向控制连接传播，交接后旧暂停失效");
            }
        } finally {
            if (previous == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", previous);
        }
        System.out.println("PASS ZoneFrameSync 事件推送、同一连接双向写权反转、4K 几何与 guiScale 代次");
    }

    private static void verifyEnvironment(ZoneSessionState host, ZoneSessionState hidden, long dayTime) throws Exception {
        var value = new ZoneBoxEnvironment(new ZoneEnvironmentWire.Environment(1234, dayTime, .75f, .25f, true, false),
            123, 456, 0, 2, true, 10, 42);
        hidden.publishEnvironment(hidden.current(), value);
        host.publishEnvironment(host.current(), value);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        ZoneBoxEnvironment received;
        while ((received = hidden.takeEnvironment(hidden.current())) == null && System.nanoTime() < deadline) Thread.sleep(5);
        check(received != null && received.json().equals(value.json()) && hidden.takeEnvironment(hidden.current()) == null
            && host.takeEnvironment(host.current()) == null, "主世界环境应单向送达，每份样本只应用一次");
    }

    private static void await(java.util.function.BooleanSupplier ready) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!ready.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
        check(ready.getAsBoolean(), "FrameSync did not relay the expected sample or layout");
    }

    private static void verifyNativePixels(int width, int height) {
        var area = new Area(0, 0, width, height);
        int source = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, width, height);
        var output = new TextureTarget(width, height, false, false);
        var original = MemoryUtil.memAlloc(area.bytes(1));
        var actual = MemoryUtil.memAlloc(area.bytes(1));
        try (var overlay = new ZoneOverlayPass()) {
            nativePattern(original, width, height);
            glBindTexture(GL_TEXTURE_2D, source);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, original);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, output.frameBufferId);
            glClearBufferfv(GL_COLOR, 0, new float[]{0, 0, 0, 0});
            check(!overlay.paintScreenTexture(source, width - 1, height, output)
                && overlay.paintScreenTexture(source, width, height, output), "Screen uses only matching physical pixels");
            glBindFramebuffer(GL_READ_FRAMEBUFFER, output.frameBufferId);
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, actual);
            int mismatch = original.mismatch(actual);
            check(mismatch == -1, width + "x" + height + " differs at byte " + mismatch);
            check(glGetError() == GL_NO_ERROR, "Native pixel tests leave no GL errors");
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            output.destroyBuffers();
            glDeleteTextures(source);
            MemoryUtil.memFree(original);
            MemoryUtil.memFree(actual);
        }
        System.out.println("PASS " + width + "x" + height + " 跨界 Screen 预乘色和 Alpha 逐字节一致");
    }

    private static void nativePattern(ByteBuffer pixels, int width, int height) {
        pixels.clear();
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int glyph = (x + 3 * y) & 31;
            int alpha = glyph == 0 || x == width - 1 ? 255 : glyph == 1 ? 128 : 0;
            pixels.put((byte) (alpha * (x & 255) / 255)).put((byte) (alpha * (y & 255) / 255))
                .put((byte) (alpha * ((x ^ y) & 255) / 255)).put((byte) alpha);
        }
        pixels.flip();
    }

    private static void budgets() {
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 0) == 1, "EXT preferred on matching adapters");
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 1) == 2, "WGL follows an EXT fault");
        var hybrid = new ZoneRenderSchedule.Decision(ZoneRenderSchedule.Mode.ACTIVE_HYBRID, 1);
        check(ZoneGpuFrames.negotiate(3, 3, 9, 9, 3) == 0 && ZoneGpuFrames.negotiate(3, 3, 9, 10, 0) == 0
            && ZoneGpuFrames.negotiate(0, 3, 9, 9, 0) == 0
            && !ZoneFrameSync.drawsHiddenWorld(hybrid, 0), "Unavailable extensions and different adapters use the local native scene");
        check(ZoneGpuFrames.supportsSize(3840, 2001) && ZoneGpuFrames.supportsSize(3840, 2160)
            && !ZoneGpuFrames.supportsSize(7680, 4320), "Viewport budget is for four native planes");
        var crop = new Area(2, 4, 61, 45);
        check(ZoneGpuFrames.Lane.SCENE.payloadBytes(crop) == 59 * 41 * 16,
            "Five source FBOs must count as four packed SCENE planes");
        check(ZoneGpuFrames.Lane.DEPTH.payloadBytes(crop) == 59 * 41 * 4
            && ZoneGpuFrames.Lane.FINAL.payloadBytes(crop) == 59 * 41 * 4, "Depth and UI each carry one plane");
        var clock = new AtomicLong();
        var budget = new ZonePrewarm.Step(clock::get, 2);
        var queue = new ArrayDeque<Runnable>();
        for (int i = 0; i < 4; i++) queue.offer(() -> clock.addAndGet(300_000));
        budget.upload(queue);
        check(budget.uploads() == 2 && queue.size() == 2, "Upload consumes at most two runnables");
        check(budget.submit(() -> clock.addAndGet(500_000)) && !budget.submit(() -> { }), "One over-budget operation stops the turn");
        var next = new ZonePrewarm.Step(clock::get, 1);
        check(next.submit(() -> {}) && !next.submit(() -> {}), "A reduced turn caps even cheap submissions");
    }

    private static void check(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
