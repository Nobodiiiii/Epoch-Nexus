package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.BridgeFiles;
import com.nobodiiiii.nexus.gpu.*;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

import java.lang.reflect.Proxy;
import java.nio.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

/** Two genuine GL/JVM processes. No Minecraft, native event input or visible windows. */
public final class LegacyGpuAudit {
    private static final int W = 384, H = 216, SCREEN = 17;
    private static final long LIMIT = TimeUnit.SECONDS.toNanos(32);
    private static final ZoneBounds REGION = ZoneBounds.blockBox(-16, 0, 0, 15, 255, 15);
    private final boolean guest;
    private final BridgeFiles diagnostics;
    private final OffscreenContext context;
    private final LegacySurface surface = new LegacySurface();
    private LegacyRenderAudit terrain;
    private final FloatBuffer pixels = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private int target, rgba, depth;
    private ZoneSessionState session;
    private ZoneFrameSync sync;
    private LoopbackHub hub;
    private ZoneGpuFrames gpu;

    public static void main(String[] args) throws Exception {
        String api = args[0];
        Path root = Files.createDirectories(Paths.get(args[1])).toRealPath();
        boolean guest = "guest".equals(args[2]);
        GpuBridgeLoader.Result load = GpuBridgeLoader.load(root, true);
        if (!load.available()) throw new AssertionError(load.detail());
        LegacyGpuAudit audit = new LegacyGpuAudit(api, root, guest);
        boolean busy = Boolean.getBoolean("nexus.audit.busyImport");
        java.util.List<Long> reserved = new java.util.ArrayList<>();
        try {
            if (guest && busy) {
                while (true) {
                    long handle = NativeGpuBridge.syncOpen();
                    if (handle == NativeGpuBridge.BUSY) break;
                    check(handle > NativeGpuBridge.BUSY, "Failed to reserve a sync slot: " + handle);
                    reserved.add(handle);
                }
            }
            audit.run(args[3]);
            if (!guest) {
                Object transport = audit.diagnostics.diagnostics.get("zoneFastSync");
                check((busy ? "tcp" : "shm").equals(transport), "Unexpected camera transport: " + transport);
                System.out.println("PASS camera transport " + transport + (busy ? " after rejected SHM import" : ""));
            }
        } finally {
            for (long handle : reserved) NativeGpuBridge.syncClose(handle);
            audit.close();
        }
    }

    LegacyGpuAudit(String api, Path root, boolean guest) throws Exception {
        this.guest = guest;
        diagnostics = new BridgeFiles(root.resolve("audit"), guest ? "1.20.1" : "1.12.2");
        ZoneLocalSession.install((SessionPlatform)Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SessionPlatform.class},
            (proxy, method, args) -> {
                if (method.getName().equals("bridge")) return diagnostics;
                throw new AssertionError("Unexpected game dependency " + method);
            }));
        FrameWorker worker = (FrameWorker)Class.forName("com.nobodiiiii.nexus.AuditDisplay").getMethod("open", String.class).invoke(null, api);
        context = new OffscreenContext(worker);
        context.started().get(10, TimeUnit.SECONDS);
        System.out.println("Context " + api + " / Java " + System.getProperty("java.version") + " / " + glGetString(GL_RENDERER));
    }

    private static void check(boolean result, String description) {
        if (!result) throw new AssertionError(description);
    }

    private void buffer(boolean stencil) {
        deleteBuffers();
        rgba = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, W,H);
        target = ZoneOpaquePass.framebuffer(rgba);
        glBindFramebuffer(GL_FRAMEBUFFER, target);
        depth = glGenRenderbuffers();
        glBindRenderbuffer(GL_RENDERBUFFER, depth);
        glRenderbufferStorage(GL_RENDERBUFFER, stencil ? GL_DEPTH24_STENCIL8 : 0x81a6, W,H);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, stencil ? GL_DEPTH_STENCIL_ATTACHMENT : GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, depth);
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "test target incomplete");
        glViewport(0,0,W,H);
        glClearColor(.2f,.4f,.8f,1);
        glClearDepth(.75);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        try (ZoneOpaquePass pass = new ZoneOpaquePass(); ZoneNativeTarget copy = new ZoneNativeTarget()) {
            pass.capture(view(1), null, copy.snapshot(target, W,H,new ZoneFrameWire.Area(0,0,W,H),true), null);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, pass.depthFramebuffer());
            glReadPixels(0,0,1,1,GL_RED,GL_FLOAT,pixels);
            float expected = .05f * 128 / (.05f + .25f * (128 - .05f));
            check(Math.abs(pixels.get(0) - expected) < .00001f, "incorrect native depth " + pixels.get(0));
            glBindFramebuffer(GL_FRAMEBUFFER, target);
            check(glGetError() == GL_NO_ERROR, "legacy snapshot GL error");
        }
        try (LegacyOutlines lines = new LegacyOutlines()) {
            float[] identity = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
            lines.draw(REGION,null,0,64,0,identity,identity);
            check(glGetError() == GL_NO_ERROR, "outline GL error");
        }
        System.out.println("PASS " + (stencil ? "D24S8" : "D24") + " renderbuffer -> R32F");
    }

    private CameraFramePacket view(long sample) {
        return new CameraFramePacket(sample, new ZoneCameraMath.Vec3(0, 65, -3), 0,0,0,70,.05f,128,W,H,.5f,1,1,1,REGION);
    }

    private void relay() throws Exception {
        long until = System.nanoTime() + LIMIT;
        if (!guest) {
            session = new ZoneSessionState(null);
            sync = new ZoneFrameSync(null);
            String id = UUID.randomUUID().toString();
            session.bindTimeline(id, "host");
            sync.attachTimeline(session.timeline());
            hub = new LoopbackHub("1.12.2", id, (lease, op, fields, req) -> new JsonObject());
            hub.sessionControl((lease, link) -> session.connect(link, () -> hub.active(lease)));
            hub.frameControl((lease, link) -> sync.connect(link, () -> hub.active(lease)));
            while (hub.instances().isEmpty() && System.nanoTime() < until) Thread.sleep(10);
            check(!hub.instances().isEmpty(), "Offscreen guest never registered with the frame relay");
            hub.approve("guest", new JsonObject());
        } else {
            LoopbackHub.Instance me = new LoopbackHub.Instance("guest", "1.20.1", "Offscreen", LoopbackHub.Status.MENU);
            byte[] proof = LoopbackHub.secret();
            LoopbackHub.Lease grant = null;
            while (grant == null && System.nanoTime() < until) {
                try { grant = LoopbackHub.discover(me, proof); }
                catch (java.net.ConnectException | java.net.SocketTimeoutException | NoSuchFileException waiting) {
                    // The two JVMs initialize their GL contexts independently. Windows can
                    // time out instead of refusing a connect before the host starts listening.
                }
                if (grant == null) Thread.sleep(30);
            }
            check(grant != null, "No grant");
            session = new ZoneSessionState(grant);
            sync = new ZoneFrameSync(grant);
            sync.attachTimeline(session.timeline());
        }
        while ((sync.connectedLease() == null || session.connectedLease() == null) && System.nanoTime() < until) Thread.sleep(10);
        check(sync.connectedLease() != null && session.connectedLease() != null, "Unauthenticated session/frame control");
        gpu = new ZoneGpuFrames(guest ? 1 : 0, context, () -> {}, sync::signal);
        sync.attachGpu(gpu);
    }

    private void run(String backend) throws Exception {
        terrain = new LegacyRenderAudit(W,H);
        buffer(false);
        ItemIconGpuAudit.verify(target);
        terrain.checkLayers(target, view(1));
        buffer(true);
        terrain.checkLayers(target, view(2));
        terrain.checkProjection();
        long linkDeadline = System.nanoTime() + LIMIT;
        while (!surface.prepare(true)) {
            check(System.nanoTime() < linkDeadline, "Timed out preparing box programs");
            Thread.sleep(1);
        }
        relay();
        try (HotbarAudit bar = new HotbarAudit()) {
            bar.exchange(guest, session, sync, gpu, target, pixels, REGION, W, H);
        }
        long until = System.nanoTime() + LIMIT;
        int displayed = 0, menus = 0, published = 0;
        long frames = 0;
        boolean done = false;
        ZoneFrameWire.UiGeometry geometry = new ZoneFrameWire.UiGeometry(W,H,W,H,W,H,W,H,W,H,1,1,1,W,H);
        while (System.nanoTime() < until) {
            if (!guest) sync.configure(new ZoneFrameWire.RenderLayout(1,1,W,H),REGION,1,false,geometry,1,gpu.backend(W,H));
            ZoneFrameSync.Config config = sync.config();
            if (config == null) { Thread.sleep(4); continue; }
            gpu.configure(W,H,1,1,1,1,7,true,SCREEN,!guest);
            if (config.gpu()) {
                glBindFramebuffer(GL_FRAMEBUFFER, target);
                terrain.background(guest);
                CameraFramePacket camera = guest ? sync.camera(config) : sync.publish(view(0),0,64,-3,0);
                if (camera != null) {
                    surface.start();
                    if (guest) camera = terrain.actors(surface, camera, config.specialOwns());
                    surface.begin(gpu, sync, config, camera, !guest, guest, terrain.models(guest));
                    terrain.draw(surface, guest);
                    boolean accepted = surface.finish();
                    if (!guest && accepted) terrain.checkComposite();
                    terrain.checkState(target);
                    if (guest) {
                        if (accepted) published++;
                        int[] holder = {target};
                        surface.screen.startScreen(W,H,((frames / 10) & 1)==0,() -> holder[0],id -> holder[0]=id);
                        check(holder[0]!=target && ScreenOverlay.capturingScreen(),"Missing isolated native screen");
                        ScreenOverlay.blendFuncSeparate(GL_SRC_ALPHA,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ZERO);
                        glClearColor(0,.5f,0,.5f);
                        glClear(GL_COLOR_BUFFER_BIT);
                        surface.screen.restore();
                        check(holder[0]==target && !ScreenOverlay.capturingScreen(),"Screen did not restore native target");
                        surface.publishScreen(gpu, config.uiStamp(ZoneScreenWire.sample(SCREEN, ++frames)));
                        ZoneSessionState.PlayerPose marker = session.peerPose(session.current());
                        if (marker != null && marker.x() == 125) {
                            done = true;
                            break;
                        }
                    } else {
                        if (accepted) {
                            displayed++;
                            // LegacyFrames keeps the same surface across saves. Detach once on
                            // leaving a world and again on attaching the next peer, at the same size.
                            if (displayed == 8 || displayed == 16) {
                                surface.close();
                                if (displayed == 16) surface.close();
                                check(glGetError() == GL_NO_ERROR, "GL error detaching the previous world");
                            }
                        }
                        Stamp ui = config.uiStamp(ZoneScreenWire.sample(SCREEN,1));
                        try (ZoneGpuFrames.Image image = gpu.acquireLatest(Lane.FINAL, ui, token -> ZoneScreenWire.matches(token,SCREEN))) {
                            if (image != null) {
                                glClearColor(0,0,1,1);
                                glClear(GL_COLOR_BUFFER_BIT);
                                surface.presentScreen(image, target);
                                glReadPixels(W/2,H/2,1,1,GL_RGBA,GL_FLOAT,pixels);
                                check(Math.abs(pixels.get(1)-.5f)<.01f && Math.abs(pixels.get(2)-.5f)<.01f, "Wrong transparent remote UI");
                                menus++;
                            }
                        }
                        if (displayed >= 24 && menus >= 12) {
                            session.publishPose(session.current(), 125, 0, 0, 0, 0, 0);
                            Thread.sleep(200);
                            done = true;
                            break;
                        }
                    }
                    check(glGetError() == GL_NO_ERROR, "GL error during transport");
                }
            }
            Thread.sleep(6);
        }
        check(done, "Timed out " + gpu.diagnostics() + " " + diagnostics.diagnostics + " tx=" + published + " rx=" + displayed + " ui=" + menus);
        turn(geometry);
        verifyFragmentTransport(geometry);
        System.out.println("PASS cross-JVM " + backend + " " + (guest ? "scenes=" + published : "composites=" + displayed + " screens=" + menus));
    }

    // Submit known bytes independently of the legacy capture hooks and composite shader.
    private void verifyFragmentTransport(ZoneFrameWire.UiGeometry geometry) throws Exception {
        int texture = 0, backing = 0, depthTexture = 0, linearDepth = 0;
        ByteBuffer bytes = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.BIG_ENDIAN);
        try {
            if (guest) {
                texture = ZoneOpaquePass.texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, W, H);
                backing = ZoneOpaquePass.framebuffer(texture);
                // Share the synthetic source with both transparency layer inputs; only plane 3 is checked here.
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, texture, 0);
                for (int i = 0; i < W * H; i++) bytes.putInt(i * 4, i * 0x9e3779b9);
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, bytes);
                depthTexture = ZoneOpaquePass.texture(GL_R32F, GL_RED, GL_FLOAT, W, H);
                linearDepth = ZoneOpaquePass.framebuffer(depthTexture);
            }
            ZoneFrameWire.RenderLayout layout = new ZoneFrameWire.RenderLayout(3, 1, W, H);
            Stamp stamp = new Stamp(1, 3, 3, 1, W, H);
            ZoneFrameWire.Area crop = new ZoneFrameWire.Area(2, 3, W - 2, H - 3);
            if (!guest) session.configure(REGION, 3, false, 3, 1);
            long deadline = System.nanoTime() + LIMIT;
            boolean sent = false;
            while (System.nanoTime() < deadline) {
                if (!guest) sync.configure(layout, REGION, 3, false, geometry, 3, gpu.backend(W,H));
                ZoneFrameSync.Config config = sync.config();
                if (config != null && config.epoch() == 3) {
                    gpu.configure(W,H,3,3,3,1,1 << Lane.SCENE.ordinal(),true,0,!guest);
                    if (guest) {
                        ZoneSessionState.PlayerPose marker = session.peerPose(session.current());
                        if (marker != null && marker.x() == 500) return;
                        if (!sent) sent = gpu.submit(Lane.SCENE, stamp, crop, ColorSpace.LINEAR_FRAGMENTS,
                            new int[]{backing, linearDepth, backing, backing, backing}, W,H);
                    } else try (ZoneGpuFrames.Image image = gpu.acquire(Lane.SCENE, stamp, crop)) {
                        if (image != null) {
                            glBindTexture(GL_TEXTURE_2D, image.texture(3));
                            glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, bytes);
                            check(glGetError() == GL_NO_ERROR && image.colorSpace() == ColorSpace.LINEAR_FRAGMENTS,
                                "SCENE lost the sparse format");
                            for (int y = H - crop.bottom(); y < H - crop.top(); y++)
                                for (int x = crop.left(); x < crop.right(); x++) {
                                    int i = y * W + x;
                                    check(bytes.getInt(i * 4) == i * 0x9e3779b9, "SCENE corrupted a sparse word");
                                }
                            session.publishPose(session.current(), 500, 0, 0, 0, 0, 0);
                            Thread.sleep(150);
                            System.out.println("PASS cross-JVM SCENE raw RGBA8 fragment words=" + crop.width() * crop.height());
                            return;
                        }
                    }
                }
                Thread.sleep(2);
            }
            throw new AssertionError("Sparse SCENE transfer timed out " + gpu.diagnostics());
        } finally {
            glBindTexture(GL_TEXTURE_2D, 0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
            if (backing != 0) glDeleteFramebuffers(backing);
            if (linearDepth != 0) glDeleteFramebuffers(linearDepth);
            if (texture != 0) glDeleteTextures(texture);
            if (depthTexture != 0) glDeleteTextures(depthTexture);
        }
    }

    private CameraFramePacket turnCamera(float yaw) {
        float c = (float)-Math.cos(Math.toRadians(yaw)), s = (float)-Math.sin(Math.toRadians(yaw));
        float zoom = (float)(1 / Math.tan(Math.toRadians(35)));
        ZoneViewTransform transform = new ZoneViewTransform(
            new float[]{zoom*H/W,0,0,0, 0,zoom,0,0, 0,0,-128.05f/127.95f,-1, 0,0,-12.8f/127.95f,0},
            new float[]{c,0,-s,0, 0,1,0,0, s,0,c,0, 0,0,0,1},
            new float[]{c,0,-s,0,1,0,s,0,c});
        return new CameraFramePacket(0,new ZoneCameraMath.Vec3(0,65,-3),yaw,0,0,70,.05f,128,W,H,.5f,2,1,1,REGION,transform);
    }

    // The rear process supplies only the middle pose. The foreground must fill both
    // leading corners from that exact older sample, with no image at the final pose.
    private void turn(ZoneFrameWire.UiGeometry geometry) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        if (!guest) {
            session.configure(REGION, 2, false, 1, 1);
            sync.configure(new ZoneFrameWire.RenderLayout(1,1,W,H),REGION,2,false,geometry,1,gpu.backend(W,H));
        }
        Stamp expected = null;
        while (System.nanoTime() < deadline) {
            ZoneFrameSync.Config config = sync.config();
            if (config == null || config.epoch()!=2) { Thread.sleep(1); continue; }
            sync.plan(config,0,!guest,false).apply(gpu,config);
            if (!guest && expected == null) {
                sync.publish(turnCamera(-8),0,64,-3,0);
                Thread.sleep(12);
                CameraFramePacket center = sync.publish(turnCamera(0),0,64,-3,0);
                expected = new Stamp(center);
                glBindFramebuffer(GL_FRAMEBUFFER, target);
                glDisable(GL_SCISSOR_TEST);
                glDepthMask(true);
                glClearDepth(1);
                glClearColor(0,1,0,1);
                glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
                surface.start();
                surface.begin(gpu,sync,config,center,true,false);
                surface.finish();
            }
            CameraFramePacket camera;
            if (guest) {
                ZoneSessionState.PlayerPose marker = session.peerPose(session.current());
                if (marker != null && marker.x() == 375) return;
                camera = sync.camera(config);
                if (camera == null || camera.yaw != 0 || surface.submitted(camera)) { Thread.sleep(1); continue; }
                check(camera.transform.sameProjection(turnCamera(0).transform),
                    "The hidden renderer must rasterize the exact native projection");
                if (!sync.markRendering(camera.cameraSampleId, camera.activeOwnerEpoch)) { Thread.sleep(1); continue; }
            } else {
                if (sync.peerInFlightSample(2) != expected.cameraSampleId()) { Thread.sleep(1); continue; }
                check(sync.peerInFlightSample(1) == 0, "An old owner retained a scene pin");
                if (surface.presented() == null && !gpu.contains(Lane.SCENE,expected,expected.viewport())) { Thread.sleep(1); continue; }
                camera = sync.publish(turnCamera(8),0,64,-3,0);
            }
            glBindFramebuffer(GL_FRAMEBUFFER,target);
            glDisable(GL_SCISSOR_TEST);
            glDepthMask(true);
            glClearColor(guest ? 1 : 0,0,guest ? 0 : 1,1);
            glClearDepth(guest ? 128 * (1 - .05/8) / (128 - .05) : 1);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
            surface.start();
            surface.begin(gpu,sync,config,camera,!guest,guest);
            if (!surface.finish()) {
                check(guest,"Could not compose the older turn sample");
                continue;
            }
            if (!guest) {
                ByteBuffer rgba = ByteBuffer.allocateDirect(W*H*4);
                glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE,rgba);
                int remote = 0, live = 0;
                for (int i=0;i<W*H;i++) {
                    int red = rgba.get(i*4)&255, blue = rgba.get(i*4+2)&255;
                    if (red == 255) ++remote;
                    else if (blue == 255) ++live;
                    else throw new AssertionError("Missing turn pixel at " + i%W + "," + i/W);
                }
                check(remote == W*H && live == 0, "The entire old pair must be shown without live sky at the edges");
                check(expected.cameraSampleId()==((Number)diagnostics.diagnostics.get("zoneCompositeDonorSample")).longValue(),
                    "Wrong donor sample");
                session.publishPose(session.current(), 375, 0, 0, 0, 0, 0);
                Thread.sleep(150);
                System.out.println("PASS cross-JVM 8 degree turn, all " + W*H + " pixels");
                return;
            }
        }
        throw new AssertionError("Turn timed out " + gpu.diagnostics());
    }

    private void deleteBuffers() {
        if (target != 0) glDeleteFramebuffers(target);
        if (rgba != 0) glDeleteTextures(rgba);
        if (depth != 0) glDeleteRenderbuffers(depth);
    }

    private void close() throws Exception {
        surface.close();
        if (terrain != null) terrain.close();
        deleteBuffers();
        if (sync != null) sync.close();
        if (session != null) session.close();
        if (hub != null) hub.close();
        if (gpu != null) {
            gpu.releaseRenderObjects();
            gpu.close();
            gpu.closed().get(12, TimeUnit.SECONDS);
        }
        context.release().get(5, TimeUnit.SECONDS);
        context.destroyWindow();
        Class.forName("com.nobodiiiii.nexus.AuditDisplay").getMethod("close").invoke(null);
    }
}
