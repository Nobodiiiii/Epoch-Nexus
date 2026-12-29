package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.entity.Entity;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

/** Render-thread integration at camera setup, the translucent boundary, world end and the native menu. */
final class LegacyFrames {
    private final LegacyRuntime runtime;
    private final Minecraft mc;
    private final LegacySurface surface = new LegacySurface();
    private final ZoneRenderCells.Continuity cellView = new ZoneRenderCells.Continuity();
    private long heldEdits;
    private final Map<Object, ZoneCameraMath.Vec3> origins = Collections.synchronizedMap(new WeakHashMap<>());
    private final java.util.Set<Object> spaceParticles = Collections.newSetFromMap(
        Collections.synchronizedMap(new WeakHashMap<Object,Boolean>()));
    private final LegacyHotbar hotbar;
    private final FloatBuffer matrices = BufferUtils.createFloatBuffer(16);
    private final ArrayDeque<Retired> retired = new ArrayDeque<>();
    private volatile Thread renderThread;
    private final ZoneRenderPacer pacer = new ZoneRenderPacer(System::nanoTime, () -> LockSupport.unpark(renderThread));
    private final ZoneRenderTimer timer = new ZoneRenderTimer();
    private final ZoneWorldClip worldClip = new ZoneWorldClip();
    private ZoneFrameSync sync;
    private ZoneFrameSync.Config config;
    private UiGeometry geometry;
    private OffscreenContext worker;
    private ZoneGpuFrames transport;
    private ZoneWindowHandoff window;
    private ZoneLandingFrame landing;
    private final ZoneNativeTarget directLanding = new ZoneNativeTarget();
    private long peerRevision, uiSequence, nextReport;
    private int screen, layer, collected;
    private boolean menuDrawn;
    private boolean active, special, disabled, rendered, drawingActors, composed, paced, painted, supplyingScene;
    private enum Stage { SETUP, SOLID, CUTOUTS, ACTORS, END_ACTORS, TRANSLUCENT, END_TRANSLUCENT, COMPLETE }
    private Stage expected;
    private boolean cutout, mipped, incomplete;
    private int expectedMeshes, inspectedMeshes;
    private String partialSection;
    private long partialMeshFrames;
    private String sceneFailure;
    private volatile boolean foreground = true;
    private CameraFramePacket camera;
    private LegacyView observer;
    private ZoneFrameSync.Sample observerSample;
    private float partial;

    LegacyFrames(LegacyRuntime runtime) { this.runtime = runtime; mc = runtime.mc; hotbar = new LegacyHotbar(mc); }
    void wake() { pacer.wake(); }
    boolean paced() { return paced; }

    private boolean vsyncSuspended;
    private void pacing(boolean observer, boolean arriving) {
        paced = observer;
        boolean suspend = observer || arriving;
        if (vsyncSuspended == suspend) return;
        LegacyView.vsync(mc, suspend);
        vsyncSuspended = suspend;
    }

    boolean drawWorld() {
        supplyingScene = false;
        if (!paced || active || foreground) {
            supplyingScene = !active && capturing() && config.needsScene(camera);
            return true;
        }
        if (camera == null || !sized() || !ZoneFrameSync.drawsHiddenWorld(sync.decision(), config.gpuBackend())
                || surface.submitted(camera)) return false;
        ZoneExteriorView.Coverage plan = sync.coverage(camera, config.specialOwns());
        if (plan == null) return false;
        if (!sync.markRendering(camera.cameraSampleId, camera.activeOwnerEpoch)) return false;
        supplyingScene = true;
        timer.begin(config);
        worldClip.begin(plan.capture(), camera.height);
        return true;
    }
    boolean front() { return foreground; }
    boolean blocksInput() {
        return window != null && window.blocksInput() && LegacyBindings.inOverworld(mc) && sync == ZoneRenderSession.frames();
    }
    float scaleFov(float modifier) {
        return window != null && sync.ownsAuthority(config) ? window.scaleFov(modifier) : modifier;
    }

    private boolean currentFrame(ZoneFrameSync.Config current) {
        return painted && !surface.covering() && current != null && current.sameTransport(config) && current.matches(camera)
            && current.layoutRevision() == config.layoutRevision() && sync.ownsAuthority(current)
            && !WorldAccess.zoneObserver();
    }

    boolean holdDisplay(boolean overlay) {
        landing = null;
        if (sync == null || sync != ZoneRenderSession.frames() || !LegacyBindings.inOverworld(mc)) return false;
        ZoneFrameSync.Config current = sync.config();
        if (painted && surface.warped() && !surface.warpCurrent(sync, current)) {
            painted = false;
            return true;
        }
        if (window.blocksInput() && (!sync.ownsAuthority(current) || !sized())) {
            painted = false;
            cellView.clear();
            surface.holdDisplay(null);
            window.cover(geometry, false);
            return false;
        }
        if (current == null) return false;
        if (incomplete && !overlay && foreground && active && sized() && mc.currentScreen == null && screen == 0
                && !WorldAccess.zoneObserver() && config.sameTransport(current) && config.epoch() == current.epoch()) {
            painted = false;
            return !surface.showWait(geometry);
        }
        if (ZoneWindowHandoff.holdSwap(foreground, sync.ownsAuthority(current), active && !WorldAccess.zoneObserver(),
                sized(), !overlay && currentFrame(current))) {
            painted = false;
            return true;
        }
        boolean playing = !overlay && mc.currentScreen == null && screen == 0 && foreground && active
            && sized() && config.gpu() && rendered && !WorldAccess.zoneObserver();
        if (!playing) cellView.clear();
        else {
            long now = System.nanoTime();
            // The coordinator can advance the cell mask between begin, camera
            // publication and swap. Never swap a local-only frame in that gap.
            boolean raced = current.sameTransport(config) && current.epoch() == config.epoch()
                && current.owner() == config.owner() && current.layoutRevision() != config.layoutRevision();
            if (surface.covering() || raced && composed && !surface.warped()) {
                // Already a whole world, but this swap must certify neither
                // a click nor a landing on the new layout.
                painted = false;
                return !sync.peerConnected() || WorldAccess.zoneRenderBlocked();
            }
            if (!raced && (camera == null || !config.needsScene(camera))) cellView.clear();
            else if (!raced && composed && !surface.warped()) cellView.complete(current, now);
            else if (raced || cellView.missing(current, now, ZoneCameraMath.HYBRID_PAIR_AGE)) {
                painted = false;
                runtime.bridge().diagnostics.put("zoneHeldCellEdits", ++heldEdits);
                return !surface.showWait(geometry);
            }
        }
        boolean held = surface.holdDisplay(playing && painted && camera != null && current.needsScene(camera) ? camera : null);
        if (held) {
            painted = false;
            runtime.bridge().diagnostics.put("zoneHeldCameraSample", camera.cameraSampleId);
            if (surface.showWait(geometry)) return false;
        }
        if (painted && !foreground && ZoneRenderSession.platform().fullscreen()) {
            // Borderless Display stays in windowed mode. Retain the actual source of
            // framebufferRender before Display.update can process a resize.
            int w = mc.displayWidth, h = mc.displayHeight;
            if (OpenGlHelper.isFramebufferEnabled()) {
                Framebuffer game = mc.getFramebuffer();
                landing = new ZoneLandingFrame(game.framebufferObject, game.framebufferTexture, w, h);
            } else {
                // With native FBOs disabled the only complete color is in GL_BACK.
                directLanding.snapshot(0, w, h, new ZoneFrameWire.Area(0, 0, w, h), true);
                landing = new ZoneLandingFrame(directLanding.framebuffer(), directLanding.color(), w, h);
            }
        }
        if (painted && !held) window.beforeSwap(current, geometry, landing);
        return held;
    }

    boolean matchesLanding(ZoneLandingFrame frame) {
        if (!Display.isVisible()) return false;
        if (!OpenGlHelper.isFramebufferEnabled())
            return frame.matches(directLanding.framebuffer(), directLanding.color(), mc.displayWidth, mc.displayHeight,
                Display.getWidth(), Display.getHeight());
        Framebuffer game = mc.getFramebuffer();
        return frame.matches(game.framebufferObject, game.framebufferTexture, game.framebufferWidth, game.framebufferHeight,
            Display.getWidth(), Display.getHeight());
    }

    void swapped() {
        if (!painted) return;
        ZoneFrameSync.Config current = sync.config();
        boolean present = sync == ZoneRenderSession.frames() && currentFrame(current);
        ZoneLandingFrame arriving = landing;
        landing = null;
        painted = false;
        if (present) {
            if (layer!=0 && config.gpu() && mc.currentScreen instanceof LegacyRemoteScreen && currentLayer()==layer) {
                LegacyRemoteScreen remote = (LegacyRemoteScreen)mc.currentScreen;
                boolean visible = foreground && sync.peerConnected() && Display.isActive() && Display.isVisible();
                remote.relay.painted(config,layer,visible,menuDrawn);
            }
            if (composed && screen == 0) surface.swapped();
            window.update(current, geometry, !surface.warped(), arriving);
            foreground = window.front();
        }
    }
    CameraFramePacket camera() { return camera; }
    CameraFramePacket borderCamera() { return surface.overlayCamera(camera); }
    CameraFramePacket outlineCamera() {
        return active && composed && surface.outlineMatches() ? surface.presented() : null;
    }

    private long rejectedClicks;
    boolean permits(ZoneFramePairs.Pick current) {
        if (surface.permits(current)) return true;
        runtime.bridge().diagnostics.put("zonePairRejectedClicks", ++rejectedClicks);
        wake();
        return false;
    }

    void begin(float interpolation) {
        renderThread = Thread.currentThread();
        menuDrawn = painted = supplyingScene = false;
        worldClip.close();
        if (Features.ITEM_APPEARANCE) LegacyItemIcons.frame(mc);
        drawingActors = false;
        expected = Stage.SETUP;
        cutout = mipped = incomplete = false;
        expectedMeshes = -1;
        inspectedMeshes = 0;
        partialSection = null;
        sceneFailure = null;
        try {
            surface.start();
            restoreCamera();
            collect();
            ZoneFrameSync next = ZoneRenderSession.frames();
            // Standby only needs a handle. Window handoff already samples the live window when attached.
            if (next == null && runtime.bridge().windowHandle == 0) {
                NativeGpuBridge.WindowInfo own = NativeGpuBridge.windowInfo();
                if (own != null) runtime.bridge().windowHandle = own.hwnd();
            }
            if (sync != next || next != null && peerRevision != next.peerRevision()) {
                detach();
                if (next != null) {
                    special = AutoRuntime.managed();
                    runtime.prepareWindow(!special);
                    sync = next;
                    peerRevision = next.peerRevision();
                    window = new ZoneWindowHandoff(sync, !special);
                }
            }
            active = true;
            collected = 0;
            camera = null;
            rendered = composed = false;
            if (sync == null) return;
            partial = Math.max(0, Math.min(1, interpolation));
            geometry = LegacyView.geometry(mc);
            ZoneRenderSession.viewport(geometry);
            ZoneFrameSync.Config nextConfig = sync.config();
            if (nextConfig == null || config == null || !config.sameTransport(nextConfig)
                || nextConfig.epoch() != config.epoch() || nextConfig.owner() != config.owner()
                || !nextConfig.gpu() || !sync.ownsAuthority(nextConfig))
                surface.releaseScene();
            config = nextConfig;
            ZoneModelGeometry.configure(config != null && config.gpu() && LegacyBindings.inOverworld(mc)
                ? config.bounds() : null, special, (sx, sy, sz) -> {
                    if (sy < 0 || sy >= 16 || mc.renderGlobal == null) return;
                    int x = sx << 4, y = sy << 4, z = sz << 4;
                    mc.renderGlobal.markBlockRangeForRenderUpdate(x,y,z,x+15,y+15,z+15);
                });
            window.update(config, geometry, false, null);
            ZoneWindowHandoff.Status local = sync.localWindow();
            if (local != null) runtime.bridge().windowHandle = local.window().hwnd();
            foreground = window.front();
            boolean arriving = !foreground && sync.ownsAuthority(config) && ZoneRenderSession.platform().fullscreen();
            if (!arriving) directLanding.close();
            pacing(sized() && !sync.ownsAuthority(config)
                && WorldAccess.zoneObserver() && LegacyBindings.inOverworld(mc), arriving);
            if (config == null || geometry == null) { hotbar.prepare(sync, null, false, 0); return; }
            active = sync.ownsAuthority(config);
            if (!LegacyBindings.inOverworld(mc)) { screen = 0; hotbar.prepare(sync, null, false, 0); return; }
            prepare();
            if (!active) {
                observerSample=sync.viewSample(config);
                camera = observerSample==null ? null : observerSample.frame();
                Entity entity = LegacyBindings.view(mc);
                if (entity != null && camera != null && WorldAccess.zoneObserver()) {
                    observer = new LegacyView(entity);
                    observer.apply(camera);
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            runtime.error("zoneFrameStart", failure);
            camera = null;
        }
    }

    private int currentLayer() {
        int menu=runtime.input.screen(active);
        return menu!=0 || mc.currentScreen!=null || mc.gameSettings.hideGUI ? menu : ZoneRenderSession.useHud(active);
    }

    private void prepare() {
        screen=runtime.input.screen(active);
        int revision=currentLayer();
        if (layer!=revision) { layer=revision; uiSequence=0; }
        int channel=hotbar.prepare(sync,config,mc.currentScreen==null && runtime.input.remoteSelected(),active ? screen : layer);
        if (layer!=0) channel=layer;
        ZoneFrameSync.GpuPlan plan = sync.plan(config, channel, window.front(), false);
        if (plan.prepare() && !disabled && transport == null && sync.connectedLease() != null) {
            try {
                if (!surface.prepare(config.bounds().isBlockBox())) return;
                if (worker == null) {
                    worker = new OffscreenContext(LegacyBindings.worker(runtime.lwjgl3));
                    worker.started().whenComplete((result, failure) -> wake());
                }
                if (worker.started().isDone()) {
                    worker.started().join();
                    transport = new ZoneGpuFrames(special ? 1 : 0, worker, this::wake, sync::signal);
                    sync.attachGpu(transport);
                }
            } catch (Exception | LinkageError unavailable) {
                disabled = true;
                runtime.error("zoneGpuBridge", unavailable);
            }
        }
        if (transport == null) return;
        plan.apply(transport, config);
        if (System.nanoTime() >= nextReport) {
            nextReport = System.nanoTime() + 1_000_000_000L;
            java.util.Map<String,Object> log = runtime.bridge().diagnostics;
            log.put("zoneGpuTransport", transport.diagnostics());
            log.put("zoneFrameTransport", config.backendName());
            if (!config.gpu()) log.put("zoneGpuUnavailable",transport.unavailable(config.nativeWidth(),config.nativeHeight()));
            else log.remove("zoneGpuUnavailable");
        }
    }

    /** Hook immediately after setupCameraTransform, before the terrain frustum is built. */
    void matrices(float tick) {
        if (config == null || sync == null || geometry == null || !LegacyBindings.inOverworld(mc)) return;
        Entity entity = LegacyBindings.view(mc);
        if (entity == null) return;
        try {
            double eye = LegacyBindings.eyeOffset(entity);
            if (!active) {
                if (camera != null && camera.transform != null) {
                    LegacyGl.load(GL11.GL_PROJECTION, matrices, camera.transform.projection());
                    float[] view = camera.transform.view();
                    translateY(view, -eye);
                    LegacyGl.load(GL11.GL_MODELVIEW, matrices, view);
                }
                return;
            }
            if (camera != null || WorldAccess.zoneObserver()) return;
            float[] projection = get(GL11.GL_PROJECTION_MATRIX);
            float[] view = get(GL11.GL_MODELVIEW_MATRIX);
            translateY(view, eye);
            double x = entity.lastTickPosX + (entity.posX - entity.lastTickPosX) * partial;
            double y = entity.lastTickPosY + (entity.posY - entity.lastTickPosY) * partial;
            double z = entity.lastTickPosZ + (entity.posZ - entity.lastTickPosZ) * partial;
            float yaw = entity.prevRotationYaw + (entity.rotationYaw - entity.prevRotationYaw) * tick;
            float pitch = entity.prevRotationPitch + (entity.rotationPitch - entity.prevRotationPitch) * tick;
            publish(entity, x, y + eye, z, yaw, pitch, projection, view);
        } catch (RuntimeException | LinkageError failure) { runtime.error("zoneLegacyCamera", failure); }
    }

    void publish(Entity entity, double x, double y, double z, float yaw, float pitch, float[] projection, float[] view) {
        if (!active || camera != null || config == null || sync == null || geometry == null || WorldAccess.zoneObserver()
            || entity == null || !LegacyBindings.inOverworld(mc)) return;
        float near = projection[14] / (projection[10] - 1);
        float far = projection[14] / (projection[10] + 1);
        float fov = (float)Math.toDegrees(2 * Math.atan(1.0 / projection[5]));
        if (!(near > 0 && far > near && Float.isFinite(far) && fov > 0 && fov < 180)) return;
        ZoneViewTransform transform = transform(projection, view);
        double speed = 20 * Math.sqrt(entity.motionX * entity.motionX + entity.motionY * entity.motionY + entity.motionZ * entity.motionZ);
        Entity player=LegacyBindings.clientPlayer(mc);
        double feet=LegacyPlayers.feet(LegacyBindings.clientPlayer(mc));
        // Frame positions are feet. Classic players use a raised entity origin.
        double offset=player.posY-feet;
        camera = sync.publish(new CameraFramePacket(0, new ZoneCameraMath.Vec3(x, y, z), yaw, pitch, 0, fov,
            near, far, config.nativeWidth(), config.nativeHeight(), partial, config.epoch(), config.layout().resourceEpoch,
            config.layout().borderRevision, config.bounds(), transform), player.posX, feet,
            player.posZ, speed, new ZoneFrameSync.PlayerView(player.lastTickPosX,player.lastTickPosY-offset,player.lastTickPosZ,
                (float)(LegacyBindings.eyeOffset(player)+offset)), p -> LegacyBindings.replaced(mc, ZoneCells.x(p), ZoneCells.y(p), ZoneCells.z(p)));
    }

    static ZoneViewTransform transform(float[] projection, float[] view) {
        float[] normal = {view[0],view[1],view[2],view[4],view[5],view[6],view[8],view[9],view[10]};
        return new ZoneViewTransform(projection, view, normal);
    }

    float[] get(int name) {
        float[] result = new float[16];
        matrices.clear();
        RenderGl.api.getMatrix(name, matrices);
        matrices.get(result);
        return result;
    }

    void terrainProjection() {
        if (expected == Stage.SETUP) expected = Stage.SOLID;
        // The frustum already used this camera. Only the projection was replaced for sky/clouds.
        if (!active && camera != null && camera.transform != null) {
            try { LegacyGl.terrainProjection(camera, matrices); }
            catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacyProjection", failure); }
        }
    }

    private static void translateY(float[] view, double dy) {
        for (int row = 0; row < 4; row++) view[12 + row] += view[4 + row] * dy;
    }

    boolean sized() {
        return config != null && geometry != null && geometry.viewWidth() == config.nativeWidth()
            && geometry.viewHeight() == config.nativeHeight();
    }

    boolean supplyingScene() { return supplyingScene; }

    private boolean capturing() {
        return camera != null && sized() && config.gpu() && transport != null
            && (active || sync.decision().hybrid() || window.front());
    }

    private void captureFailure(String operation, Throwable failure) {
        if (sceneFailure == null) sceneFailure = operation + " " + failure;
        runtime.error(operation, failure);
    }

    void meshPass(int count) {
        if (expected == Stage.SOLID) expectedMeshes = count;
    }

    boolean meshRead() {
        if (expected != Stage.SOLID) return false;
        inspectedMeshes++;
        return true;
    }

    boolean checkMesh(int cx, int sy, int cz) {
        if (partialSection != null || sceneFailure != null || !capturing()) return false;
        ZoneBounds bounds = camera.zoneBounds;
        if (bounds.isBlockBox()) {
            ZoneSpatialIndex.Slice slice = bounds.spatial().slice(cx,sy,cz);
            // Solid generated columns have no explicit projection pages.
            if (slice == null) {
                if (!special || !bounds.generated().contains(cx,cz)) return false;
            } else if (slice.count(special) == 0) return false;
        }
        return ZoneCameraMath.columnVisible(camera, cx, cz, sy << 4, (sy+1) << 4);
    }

    void missingMesh(int x, int y, int z, boolean loaded) {
        // RenderGlobal skips DUMMY via isLayerEmpty and continues its layer loop.
        // Record the first such section, but still count every native mesh read.
        partialSection = (loaded ? "uncompiled " : "unloaded ") + x + "," + y + "," + z;
    }

    void solidTerrain() {
        if (expected == Stage.SOLID) expected = Stage.CUTOUTS;
        if (!capturing() || surface.visited()) return;
        try {
            int nativeFbo = Math.max(0, mc.getFramebuffer().framebufferObject);
            surface.solidTerrain(camera, nativeFbo, active, config.specialOwns());
        } catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacySolidCapture", failure); }
    }

    void cutoutTerrain(boolean mipmap) {
        if (expected != Stage.CUTOUTS) return;
        if (mipmap) mipped = true;
        else cutout = true;
        if (cutout && mipped) expected = Stage.ACTORS;
    }

    void beginActors() {
        if (expected == Stage.ACTORS) expected = Stage.END_ACTORS;
        drawingActors = camera != null && config != null;
        if (active || !capturing() || surface.visited()) return;
        try { surface.beginActors(camera, config.specialOwns()); }
        catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacyActorStart", failure); }
    }

    void endActors() {
        if (expected == Stage.END_ACTORS) expected = Stage.TRANSLUCENT;
        if (!drawingActors) return;
        drawingActors = false;
        if (active || surface.visited()) return;
        try { surface.endActors(camera); }
        catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacyActorEnd", failure); }
    }

    boolean drawActor(Object actor) {
        if (!drawingActors || actor == null) return true;
        if (actor instanceof Entity) {
            Entity player = LegacyBindings.clientPlayer(mc);
            if (player == null || LegacyBindings.world((Entity)actor) != LegacyBindings.world(player)) return true;
            if (actor == player && camera.zoneBounds.isBlockBox()) return active;
            Entity root = LegacyBindings.rootVehicle((Entity)actor);
            if (LegacyMobTerrain.creature(root) && ZoneWorld.roaming(root.getEntityId())) return true;
            return special == camera.zoneBounds.contains(root.posX, root.posY, root.posZ);
        }
        return LegacyBindings.drawBlockActor(mc, (net.minecraft.tileentity.TileEntity)actor, camera.zoneBounds, special);
    }

    void particleBorn(Object particle) {
        if (particle != null && config != null && config.gpu() && config.bounds().isBlockBox())
            origins.put(particle, LegacyNative.particleOrigin(particle));
    }

    // Particles emitted on a material owner's grid can start above or just
    // outside its last block. Their native owner survives retirement of the grid.
    void spaceParticle(Object particle) {
        spaceParticles.add(particle);
    }

    boolean drawParticle(Object particle) {
        if (camera == null || camera.zoneBounds == camera.liveBounds || spaceParticles.contains(particle)) return true;
        ZoneCameraMath.Vec3 origin = origins.computeIfAbsent(particle, LegacyNative::particleOrigin);
        return special == camera.zoneBounds.contains(origin.x, origin.y, origin.z);
    }

    void beginParticles() {
        if (active || !capturing()) return;
        try { surface.beginParticles(camera, config.specialOwns()); }
        catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacyParticles", failure); }
    }

    boolean capturingParticles() { return surface.capturingParticles(); }
    void endParticles() { surface.endParticles(); }

    void beforeTranslucent() {
        if (expected == Stage.TRANSLUCENT) expected = Stage.END_TRANSLUCENT;
        if (!capturing() || sceneFailure != null) return;
        try {
            surface.begin(transport, sync, config, camera, active, special,
                ZoneModelGeometry.snapshot(camera.liveBounds, special, (x,y,z,state) -> LegacyBindings.modelMatches(mc,x,y,z,state)));
            if (active && surface.visited()) surface.pick(runtime.input.pick());
        } catch (RuntimeException | LinkageError failure) {
            surface.abort();
            captureFailure("zoneLegacyCapture", failure);
        }
    }

    boolean routingSections() { return surface.routingSections(); }
    void section(int x, int y, int z) {
        try { surface.section(x, y, z); }
        catch (RuntimeException | LinkageError failure) { captureFailure("zoneLegacySection", failure); }
    }

    void afterTranslucent() {
        try {
            surface.endLayers();
            if (expected == Stage.END_TRANSLUCENT) expected = Stage.COMPLETE;
        }
        catch (RuntimeException | LinkageError failure) {
            surface.abort();
            captureFailure("zoneLegacyLayers", failure);
        }
    }

    void world(float tick) { world(tick,false); }

    void world(float tick, boolean layered) {
        worldClip.close();
        if (camera == null && active) matrices(tick);
        if (layered && capturing() && config.needsScene(camera)) {
            if (sceneFailure == null) sceneFailure = com.nobodiiiii.nexus.hooks.LegacyTransformer.drawFailure();
            if (sceneFailure == null && expected != Stage.COMPLETE) sceneFailure = "Missing native render stage "
                + (expected == Stage.CUTOUTS ? (cutout ? "CUTOUT_MIPPED" : mipped ? "CUTOUT" : "CUTOUT and CUTOUT_MIPPED") : expected.name());
            if (sceneFailure == null && expectedMeshes != inspectedMeshes)
                sceneFailure = "Native sections inspected " + inspectedMeshes + "/" + expectedMeshes;
            if (sceneFailure == null && !surface.visited()) sceneFailure = "No matching native translucent capture";
            Map<String,Object> diagnostics = runtime.bridge().diagnostics;
            diagnostics.put("zoneMeshCheck", sceneFailure != null ? "unverified" : partialSection == null ? "ready" : "partial");
            if (partialSection == null) diagnostics.remove("zonePartialSection");
            else {
                diagnostics.put("zonePartialSection", partialSection);
                diagnostics.put("zoneScenePartialMeshes", ++partialMeshFrames);
            }
            if (sceneFailure != null) {
                surface.abort();
                diagnostics.put("zoneSceneError", sceneFailure);
                timer.finish();
                incomplete = true;
                rendered = composed = false;
                return;
            }
            diagnostics.remove("zoneSceneError");
        }
        if (!layered) {
            if (!surface.visited()) beforeTranslucent();
            afterTranslucent();
        }
        try {
            if (surface.finish()) {
                composed = active;
                runtime.bridge().diagnostics.put(active ? "zoneCompositeSample" : "zoneSceneSample",
                    active ? surface.presented().cameraSampleId : camera.cameraSampleId);
            }
        } catch (RuntimeException | LinkageError failure) { runtime.error("zoneLegacyDraw", failure); }
        // A retained pair replaces both the native color and depth. Tint the displayed world only.
        if (active && LegacyBindings.inOverworld(mc)) runtime.input.drawBorders(tick);
        timer.finish();
        rendered = true;
    }

    boolean beginHotbar() {
        if (sync == null || config == null || screen != 0 || !sized() || mc.currentScreen != null
                || LegacyBindings.clientPlayer(mc) == null) return false;
        if (active) {
            if (!runtime.input.remoteSelected()) return false;
            try (LegacyGl.Alpha ignored = LegacyGl.Alpha.suspend()) {
                return hotbar.paint(LegacySurface.target());
            }
        }
        if (WorldAccess.zoneObserver() && hotbar.due()) {
            net.minecraft.client.shader.Framebuffer game = mc.getFramebuffer();
            hotbar.begin(geometry.viewWidth(),geometry.viewHeight(),GL11.glGetInteger(GL11.GL_STENCIL_BITS)>0,
                () -> game.framebufferObject, id -> game.framebufferObject=id);
        }
        return false;
    }

    void endHotbar() { hotbar.end(true); }

    void startMenu() { if (screen!=0) startLayer(); }
    void startUseHud() { if (ZoneScreenWire.isUseHud(layer)) startLayer(); }

    private void startLayer() {
        hotbar.end(false);
        if (active || layer<=0 || transport==null || !sized() || !config.gpu() || currentLayer()!=layer) return;
        net.minecraft.client.shader.Framebuffer game = mc.getFramebuffer();
        try {
            surface.screen.startScreen(config.nativeWidth(),config.nativeHeight(),GL11.glGetInteger(GL11.GL_STENCIL_BITS)>0,
                () -> game.framebufferObject, id -> game.framebufferObject=id);
            collected=layer;
        } catch (RuntimeException | LinkageError failed) {
            surface.screen.restore();
            runtime.error("zoneScreenTarget",failed);
        }
    }

    void endMenu() { surface.screen.restore(); }

    void end() {
        // RenderWorldLast is per eye. Keep the same role until both passes have returned.
        supplyingScene = false;
        worldClip.close();
        timer.finish();
        hotbar.end(false);
        endMenu();
        surface.abort();
        restoreCamera();
        if (sync == null || config == null || !sized()) return;
        try {
            if (transport!=null && config.gpu() && layer!=0 && currentLayer()==layer) {
                int draw = LegacySurface.target();
                if (active) {
                    ZoneFrameWire.Stamp generation = config.uiStamp(ZoneScreenWire.sample(layer, 1));
                    try (ZoneGpuFrames.Image image = transport.acquireOverlay(generation,layer)) {
                        if (image != null && surface.presentScreen(image, draw)) {
                            menuDrawn = true;
                            runtime.bridge().diagnostics.put(ZoneScreenWire.isUseHud(layer) ? "zoneUseHudPresented" : "zoneUiPresented",
                                image.stamp().cameraSampleId());
                        }
                    }
                } else if (collected==layer) {
                    long sample=ZoneScreenWire.sample(layer,++uiSequence);
                    boolean submitted=surface.publishScreen(transport,config.uiStamp(sample));
                    if (ZoneScreenWire.isUseHud(layer)) ZoneRenderSession.hudCapture(submitted,sample);
                }
            }
            boolean present = rendered && active && !WorldAccess.zoneObserver() && config.sameTransport(sync.config())
                && camera != null && config.matches(camera)
                && (foreground || !surface.warped() && (composed || !config.needsScene(camera)));
            painted = present;
            runtime.bridge().presented(present);
        } catch (RuntimeException | LinkageError failure) { runtime.error("zoneLegacyScreen", failure); }
        if (paced) pacer.waitFrame(20, seconds -> LockSupport.parkNanos((long)(seconds * 1_000_000_000L)));
    }

    private void restoreCamera() {
        observerSample=null;
        if (observer != null) { observer.restore(); observer = null; }
    }

    LegacyView particleView() {
        ZoneFrameSync.Sample sample=observerSample;
        if (active || observer==null || sample==null || sample.player()==null || sample.frame()!=camera
                || !WorldAccess.zoneObserver() || !LegacyBindings.inOverworld(mc)) return null;
        Entity player=LegacyBindings.clientPlayer(mc);
        LegacyView saved=new LegacyView(player);
        LegacyBindings.projectBody(player,sample);
        return saved;
    }

    void detach() {
        cellView.clear();
        ZoneModelGeometry.reset();
        pacing(false, false);
        landing = null;
        directLanding.close();
        worldClip.close();
        timer.close();
        drawingActors = false;
        origins.clear();
        hotbar.close();
        restoreCamera();
        if (window != null) {
            window.releaseCover();
            window.restore();
        }
        surface.close();
        if (sync != null && sync.gpu() == transport) sync.attachGpu(null);
        if (transport != null) {
            transport.releaseRenderObjects();
            transport.close();
        }
        if (worker != null) retired.add(new Retired(worker, transport));
        worker = null;
        transport = null;
        window = null;
        sync = null;
        config = null;
        painted = false;
        foreground = true;
        disabled = false;
        screen=layer=0;
        collect();
    }

    private static final class Retired {
        final OffscreenContext worker;
        final CompletableFuture<Void> done;
        Retired(OffscreenContext owner, ZoneGpuFrames frames) {
            worker = owner;
            done = frames == null ? worker.release() : frames.closed().thenCompose(ignored -> worker.release());
        }
    }
    private void collect() {
        while (!retired.isEmpty() && retired.peek().done.isDone()) {
            Retired job = retired.remove();
            if (!job.done.isCompletedExceptionally()) job.worker.destroyWindow();
        }
    }
}
