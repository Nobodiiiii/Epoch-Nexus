package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.Tesselator;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.gpu.GpuBridgeLoader;
import com.nobodiiiii.nexus.gpu.GpuFrameTransport.OffscreenContext;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.protocol.TransportHello.Backend;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderFrame;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.zone.ZoneRenderPacer;
import com.nobodiiiii.nexus.zone.ZoneRenderSchedule;
import com.nobodiiiii.nexus.zone.ZoneRenderSchedule.Mode;
import com.nobodiiiii.nexus.zone.ZoneScreenWire;
import com.nobodiiiii.nexus.zone.ZoneTelemetry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.lwjgl.glfw.GLFW.*;

/** The window that holds player authority draws its own world and swaps its own back buffer. */
public final class ZoneFramePresenter {
    private static final ZoneRenderPacer PACER = new ZoneRenderPacer(System::nanoTime, () -> glfwPostEmptyEvent());
    private static ZoneFrameSync attached;
    private static long peerRevision;
    private static ZoneWindowHandoff windowHandoff;
    private static ZonePrewarm prewarm;
    private static CompletableFuture<GpuBridgeLoader.Result> library;
    private static OffscreenContext worker;
    private record RetiringWorker(OffscreenContext context, CompletableFuture<Void> released) {}
    private static final ArrayList<RetiringWorker> retiringWorkers = new ArrayList<>();
    private static ZoneGpuFrames gpu;
    private static boolean nativeLoaded, gpuDisabled, peerVsync, activeFrame;
    private static UiGeometry geometry;
    private static Mode previousMode;
    private static long bytes, composited, hiddenDraws, idleBytes, idleComposited, idleDraws, nextGpuDiagnostic;
    private static ZoneCameraMath.CameraFramePacket renderedPeerView;
    private static RenderFrame renderedWorld;
    private static ScreenFrames screenFrames;
    private static ZoneOverlayPass writingScreen;
    private static int renderedScreen;
    private record Presentation(long epoch, long resource, long sample, String lane, String backend, String source) {}
    private static Presentation pending, displayed;
    private static boolean swap, readyToRaise, incompleteScene;
    private static String missingReason;
    private static long displayedEpoch = -1;
    static Consumer<RenderTarget> presentDiagnostics;
    static Consumer<Boolean> swapDiagnostics;

    static void wake() { PACER.wake(); }
    public static void lightChanged() { ZoneSectionVisibility.lightChanged(); }

    static boolean drawsHiddenWorld(ZoneRenderSchedule.Decision mode, int backend) { return backend != 0 && mode.hybrid(); }

    // ZoneCameraClient disables shared rendering while the boundary is closed. Keep the
    // main window's native world and HUD live, without presenting the previous layout.
    static boolean canPresentDuringEdit(ZoneFrameSync.Config config, RenderFrame world) {
        return !config.specialOwns() && config.bounds().isBlockBox() && world == null;
    }

    static com.nobodiiiii.nexus.bridge.ChunkKey prewarmFocus() {
        var sync = ZoneLocalSession.frames();
        var config = sync == null ? null : sync.config();
        if (config == null || !sync.decision().prepares()) return null;
        var landing = sync.warmLanding();
        if (landing != null) return landing;
        var view = sync.camera(config);
        if (view == null) return null;
        return new com.nobodiiiii.nexus.bridge.ChunkKey(com.nobodiiiii.nexus.zone.ZoneBounds.chunk(view.position.x), com.nobodiiiii.nexus.zone.ZoneBounds.chunk(view.position.z));
    }

    public static void bindFrameTarget(RenderTarget target, boolean viewport) {
        destroyReleasedWorkers(false);
        var client = Minecraft.getInstance();
        var sync = ZoneLocalSession.frames();
        if (attached != sync || sync != null && peerRevision != sync.peerRevision()) {
            detach(client);
            attached = sync;
            if (sync != null) {
                peerRevision = sync.peerRevision();
                prewarm = new ZonePrewarm();
                windowHandoff = new ZoneWindowHandoff(sync, !AutoRuntime.managed());
            }
        }
        geometry = sync == null ? null : ZoneLocalSession.sampleGeometry(client);
        var host = ZoneLocalSession.main();
        if (host != null) host.viewport(geometry);
        var config = sync == null ? null : sync.config();
        if (sync != null) {
            var lease = sync.connectedLease();
            if (library == null && lease != null) {
                var directory = client.gameDirectory.toPath();
                library = CompletableFuture.supplyAsync(() -> {
                    if (sync.connectedLease() != lease) return null;
                    return GpuBridgeLoader.load(directory, true);
                });
                library.whenComplete((result, failure) -> wake());
            }
            loadNative(client);
            if (nativeLoaded) windowHandoff.update(client, config, geometry, false);
            boolean disableVsync = !windowHandoff.front() || config != null && !sync.ownsAuthority(config);
            if (peerVsync != disableVsync) {
                peerVsync = disableVsync;
                client.getWindow().updateVsync(!peerVsync && ZoneNativeCamera.vsync(client));
            }
            if (config != null) prepareGpu(client, sync, config);
        }
        target.bindWrite(viewport);
    }

    private static void loadNative(Minecraft client) {
        if (library == null || nativeLoaded || gpuDisabled || !library.isDone()) return;
        try {
            var result = library.getNow(null);
            if (result == null) { library = null; return; }
            nativeLoaded = result.available();
            if (!nativeLoaded) {
                gpuDisabled = true;
                Nexus.bridge().diagnostics.put("zoneGpuBridge", result.detail());
            }
        } catch (RuntimeException | LinkageError failure) {
            gpuDisabled = true;
            Nexus.bridge().diagnostics.put("zoneGpuBridge", failure.toString());
        }
        if (gpuDisabled) {
            var detail = Nexus.bridge().diagnostics.get("zoneGpuBridge");
            client.gui.getChat().addMessage(NexusScreen.text("epoch_nexus.gui.native_failed", detail));
        }
    }

    private static void prepareGpu(Minecraft client, ZoneFrameSync sync, ZoneFrameSync.Config config) {
        var mode = sync.decision();
        boolean active = sync.ownsAuthority(config);
        int screen = active ? ZoneRemoteUi.reading() : ZoneRemoteUi.writing();
        if (nativeLoaded && gpu == null && !gpuDisabled && (mode.prepares() || screen != 0)) {
            try {
                if (worker == null) {
                    worker = new OffscreenContext(client.getWindow().getWindow());
                    worker.started().whenComplete((result, failure) -> wake());
                } else if (worker.started().isDone()) {
                    worker.started().getNow(null);
                    gpu = new ZoneGpuFrames(AutoRuntime.managed() ? 1 : 0, worker, ZoneFramePresenter::wake, sync::signal);
                    sync.attachGpu(gpu);
                }
            } catch (RuntimeException | LinkageError failure) {
                gpuDisabled = true;
                Nexus.bridge().diagnostics.put("zoneGpuBridge", failure.toString());
            }
        }
        if (gpu != null) {
            int lanes = 0;
            if (config.gpu()) {
                if (mode.hybrid() || active) lanes = (1 << Lane.DEPTH.ordinal()) | (1 << Lane.SCENE.ordinal());
                if (screen != 0) lanes |= 1 << Lane.FINAL.ordinal();
            }
            gpu.configure(config.nativeWidth(), config.nativeHeight(), config.layout().resourceEpoch, config.uiEpoch(), config.epoch(),
                config.layout().borderRevision, lanes, mode.prepares() || screen != 0, screen, active);
        }
        long now = System.nanoTime();
        if (now >= nextGpuDiagnostic) {
            nextGpuDiagnostic = now + 1_000_000_000L;
            var diagnostics = Nexus.bridge().diagnostics;
            if (gpu != null) diagnostics.put("zoneGpuTransport", gpu.diagnostics());
            if (config.gpu()) diagnostics.remove("zoneGpuUnavailable");
            else diagnostics.put("zoneGpuUnavailable", gpu == null
                ? gpuDisabled ? diagnostics.getOrDefault("zoneGpuBridge", "gpu_initialization_failed") : "waiting_for_gpu_worker"
                : gpu.unavailable(config.nativeWidth(), config.nativeHeight()));
        }
    }

    static void prepare(Minecraft client, ZoneFrameSync sync, ZoneFrameSync.Config config, boolean special,
                        ZoneCameraMath.CameraFramePacket view) {
        var mode = sync.decision();
        boolean active = sync.ownsAuthority(config);
        if (!active && mode.prepares() && (mode.mode() == Mode.PREWARM_NEAR || view != renderedPeerView)) {
            try { sync.warm(prewarm.prepare(client, config, view == null ? bootstrap(client, config) : view, special)); }
            catch (RuntimeException | LinkageError failure) {
                Nexus.bridge().diagnostics.put("zonePrewarmError", failure.toString());
            }
        }
        if (mode.mode() != previousMode) {
            if (mode.mode() == Mode.IDLE_FAR) {
                idleBytes = bytes;
                idleComposited = composited;
                idleDraws = hiddenDraws;
            }
            previousMode = mode.mode();
        }
        Nexus.bridge().diagnostics.put("zoneEndpointRole", active ? "ACTIVE" : "PEER");
        Nexus.bridge().diagnostics.put("zoneFrameTransport", config.backendName());
        Nexus.bridge().diagnostics.put("zoneRenderMode", mode.mode().name());
        Nexus.bridge().diagnostics.put("zoneRenderWakeSeq", mode.sequence());
        if (mode.mode() == Mode.IDLE_FAR) {
            Nexus.bridge().diagnostics.put("zoneIdleSharedBytes", bytes - idleBytes);
            Nexus.bridge().diagnostics.put("zoneIdleComposites", composited - idleComposited);
            Nexus.bridge().diagnostics.put("zoneIdleHiddenWorldDraws", hiddenDraws - idleDraws);
        }
    }

    private static ZoneCameraMath.CameraFramePacket bootstrap(Minecraft client, ZoneFrameSync.Config config) {
        if (client.player == null) return null;
        var eye = client.player.getEyePosition();
        return new ZoneCameraMath.CameraFramePacket(0, new ZoneCameraMath.Vec3(eye.x, eye.y, eye.z), client.player.getYRot(),
            client.player.getXRot(), 0, 90, .05f, Math.max(32, client.gameRenderer.getDepthFar()), config.layout().width,
            config.layout().height, 1, config.epoch(), config.layout().resourceEpoch, config.layout().borderRevision, config.bounds());
    }

    static boolean currentUiGeometry(ZoneFrameSync.Config config) {
        return geometry != null && geometry.pixelAligned() && geometry.viewWidth() == config.nativeWidth()
            && geometry.viewHeight() == config.nativeHeight()
            && (!ZoneLocalSession.ownsAuthority() || geometry.equals(config.geometry()));
    }

    static void countComposite(Stamp stamp, String backend, String source, String reason) {
        if (source.equals("new")) composited++;
        pending = new Presentation(stamp.playerEpoch(), stamp.resourceEpoch(), stamp.cameraSampleId(), "hybrid", backend, source);
        compositeStatus(source, reason);
    }

    static void compositeStatus(String source, String reason) {
        missingReason = reason;
        Nexus.bridge().diagnostics.put("zoneCompositeSource", source);
        if (reason == null) Nexus.bridge().diagnostics.remove("zoneCompositeMiss");
        else Nexus.bridge().diagnostics.put("zoneCompositeMiss", reason);
    }

    static void worldRendered(RenderFrame frame) { renderedWorld = frame; }

    static void rejectIncompleteScene() {
        incompleteScene = true;
        compositeStatus("held", "composition_error");
    }

    public static void renderWorld(GameRenderer renderer, float partial, long time, boolean level) {
        renderedWorld = null;
        renderedScreen = 0;
        pending = null;
        missingReason = null;
        incompleteScene = false;
        var client = Minecraft.getInstance();
        ZoneRemoteUi.tick(client);
        var sync = attached;
        var config = sync == null ? null : sync.config();
        activeFrame = config == null || sync.ownsAuthority(config);
        if (activeFrame && config != null) ZoneNativeInput.preparePresentation(client, config.epoch());
        ZoneCameraClient.begin(client);
        try {
            if (activeFrame) {
                renderer.render(partial, time, level);
                return;
            }
            var frame = ZoneCameraClient.renderFrame();
            var view = frame == null ? null : frame.camera;
            boolean draw = level && view != null && view != renderedPeerView && drawsHiddenWorld(sync.decision(), config.gpuBackend())
                && geometry != null && geometry.viewWidth() == view.width && geometry.viewHeight() == view.height;
            if (draw || ZoneRemoteUi.writing() != 0) {
                renderer.render(draw ? view.partialTick : partial, time, draw);
                if (draw && renderedWorld != null && renderedWorld.camera == view) {
                    renderedPeerView = view;
                    hiddenDraws++;
                }
            }
        } finally {
            ZoneCameraClient.end();
        }
    }

    public static void beginScreen() {
        int revision = ZoneRemoteUi.writing();
        var config = attached == null ? null : attached.config();
        if (revision == 0 || config == null || !config.gpu() || !ZoneRemoteUi.matchesGeometry(config)) return;
        try {
            if (writingScreen == null) writingScreen = new ZoneOverlayPass();
            writingScreen.startScreen(Minecraft.getInstance().getMainRenderTarget());
            renderedScreen = revision;
        } catch (RuntimeException | LinkageError failure) {
            endScreen();
            Nexus.bridge().diagnostics.put("zoneUiFrameError", failure.toString());
        }
    }

    public static void endScreen() { if (writingScreen != null) writingScreen.restore(); }

    public static void limit(int fps) {
        var sync = attached;
        if (sync == null || sync.ownsAuthority(sync.config()) || sync.config() == null && !AutoRuntime.managed())
            RenderSystem.limitDisplayFPS(fps);
    }

    public static void present(RenderTarget target, int width, int height) {
        swap = readyToRaise = false;
        var sync = attached;
        var config = sync == null ? null : sync.config();
        int revision = activeFrame ? ZoneRemoteUi.reading() : ZoneRemoteUi.writing();
        if (revision != 0 && config != null && config.gpu()) {
            try {
                if (screenFrames == null || !screenFrames.matches(config, revision)) {
                    if (screenFrames != null) screenFrames.close();
                    screenFrames = new ScreenFrames(config, revision);
                }
                if (ZoneRemoteUi.matchesGeometry(config)) {
                    if (activeFrame) screenFrames.draw(target);
                    else if (renderedScreen == revision && writingScreen != null) screenFrames.capture(writingScreen);
                }
            } catch (RuntimeException | LinkageError failure) {
                Nexus.bridge().diagnostics.put("zoneUiFrameError", failure.toString());
            }
        } else if (screenFrames != null) {
            screenFrames.close();
            screenFrames = null;
        }
        if (!activeFrame || incompleteScene) return;
        if (config != null) {
            var world = renderedWorld;
            readyToRaise = world != null && world.presents() && world.camera != null && config.matches(world.camera)
                && Minecraft.getInstance().getOverlay() == null && ZoneNativeInput.readyToPresent(config.epoch());
            if (windowHandoff != null && !windowHandoff.front() && !readyToRaise) return;
            if (WorldAccess.zoneObserver()) return;
            if (WorldAccess.zoneBoundaryBlocked() && !canPresentDuringEdit(config, world)) return;
            if (revision != 0 && config.gpu() && (pending == null || !pending.lane.equals("screen"))) {
                missingReason = "screen_waiting_for_current_geometry";
                return;
            }
            if (pending == null && readyToRaise)
                pending = new Presentation(config.epoch(), config.layout().resourceEpoch, world.camera.cameraSampleId,
                    "native", "native", "native");
        } else if (sync != null && AutoRuntime.managed()) return;
        if (presentDiagnostics != null) presentDiagnostics.accept(target);
        target.blitToScreen(width, height);
        swap = true;
    }

    public static void swap(Window window) {
        var frame = pending;
        pending = null;
        var client = Minecraft.getInstance();
        if (swap) window.updateDisplay();
        else {
            glfwPollEvents();
            RenderSystem.replayQueue();
            Tesselator.getInstance().getBuilder().clear();
        }
        ZoneInputRouter.polled();
        if (nativeLoaded && attached != null)
            windowHandoff.update(client, attached.config(), geometry, swap && readyToRaise);
        if (!swap || windowHandoff != null && !windowHandoff.front()) {
            if (windowHandoff != null && windowHandoff.front()) {
                Nexus.bridge().diagnostics.put("zonePresentedSource", displayed == null ? "missing" : "held");
                if (missingReason != null) Nexus.bridge().diagnostics.put("zonePresentationMiss", missingReason);
            }
            if (swapDiagnostics != null) swapDiagnostics.accept(false);
            // runTick can bypass its FPS limiter. A parked window waits here, and camera arrival breaks the wait.
            if (attached != null && (!activeFrame || attached.config() == null && AutoRuntime.managed()))
                PACER.waitFrame(20, seconds -> glfwWaitEventsTimeout(seconds));
            return;
        }
        if (swapDiagnostics != null) swapDiagnostics.accept(true);
        displayed = frame;
        if (frame == null) return;
        Nexus.bridge().diagnostics.put("zonePresentedBackend", frame.backend);
        Nexus.bridge().diagnostics.put("zonePresentedEpoch", frame.epoch);
        Nexus.bridge().diagnostics.put("zonePresentedSample", frame.sample);
        Nexus.bridge().diagnostics.put("zonePresentedSource", frame.source);
        if (missingReason == null) Nexus.bridge().diagnostics.remove("zonePresentationMiss");
        else Nexus.bridge().diagnostics.put("zonePresentationMiss", missingReason);
        if (frame.lane.equals("screen") || displayedEpoch == frame.epoch || attached == null || attached.timeline() == null) return;
        displayedEpoch = frame.epoch;
        Backend backend = "EXT".equals(frame.backend) ? Backend.EXT : "WGL".equals(frame.backend) ? Backend.WGL : null;
        attached.timeline().recordFrame(ZoneTelemetry.Event.DISPLAYED, ZoneTelemetry.Clock.local(),
            frame.epoch, frame.resource, frame.sample, frame.sample, frame.lane, backend, null);
    }

    static boolean submit(Lane lane, Stamp stamp, Area area, ColorSpace color, int... fbos) {
        if (gpu == null || !gpu.submit(lane, stamp, area, color, fbos, stamp.width(), stamp.height())) return false;
        bytes += area.bytes(fbos.length);
        return true;
    }

    static ZoneGpuFrames transport() { return gpu; }

    public static void shutdown(Minecraft client) {
        PACER.stop();
        var sync = ZoneLocalSession.frames();
        if (sync != null) sync.close();
        ZoneLocalSession.shutdown();
        ZoneCameraClient.detach();
        // The whole process is closing. Do not flash a parked client on the desktop.
        windowHandoff = null;
        detach(client);
        destroyReleasedWorkers(true);
    }

    static void restoreWindow(Minecraft client) {
        if (windowHandoff != null) windowHandoff.restore(client.getWindow().getWindow());
    }

    private static void detach(Minecraft client) {
        restoreWindow(client);
        ZoneRenderCapture.releaseRetained();
        if (attached != null) {
            attached.attachGpu(null);
            ZoneRemoteUi.detach(client);
        }
        attached = null;
        windowHandoff = null;
        displayedEpoch = -1;
        pending = displayed = null;
        nextGpuDiagnostic = 0;
        Nexus.bridge().diagnostics.remove("zoneGpuTransport");
        prewarm = null;
        var context = worker;
        var bridge = gpu;
        if (bridge != null) {
            bridge.releaseRenderObjects();
            bridge.close();
        }
        if (context != null) {
            var drained = bridge == null ? CompletableFuture.completedFuture(null) : bridge.closed();
            var released = drained.thenCompose(ignored -> context.release());
            retiringWorkers.add(new RetiringWorker(context, released));
            released.thenRun(ZoneFramePresenter::wake);
        }
        worker = null;
        gpu = null;
        library = null;
        nativeLoaded = gpuDisabled = false;
        previousMode = null;
        renderedPeerView = null;
        if (peerVsync) {
            peerVsync = false;
            client.getWindow().updateVsync(ZoneNativeCamera.vsync(client));
        }
        if (screenFrames != null) { screenFrames.close(); screenFrames = null; }
        if (writingScreen != null) { writingScreen.close(); writingScreen = null; }
    }

    static boolean released(CompletableFuture<Void> release, long deadline) throws ExecutionException, InterruptedException {
        try {
            release.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            return true;
        } catch (TimeoutException pending) {
            return false;
        }
    }

    private static void destroyReleasedWorkers(boolean wait) {
        long deadline = wait ? System.nanoTime() + TimeUnit.SECONDS.toNanos(3) : 0;
        var workers = retiringWorkers.iterator();
        while (workers.hasNext()) {
            var worker = workers.next();
            if (!wait && !worker.released().isDone()) continue;
            try {
                // A device/driver fault must not block Minecraft.close indefinitely. Never destroy
                // a context still current on a worker. All workers share one shutdown deadline.
                if (!released(worker.released(), deadline)) {
                    System.err.println("[Epoch Nexus] 退出时等待离屏 GPU 上下文释放超时");
                    continue;
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | java.util.concurrent.CancellationException failed) {
                System.err.println("[Epoch Nexus] 离屏 GPU 上下文释放失败 " + failed);
                workers.remove();
                continue;
            }
            // GLFW windows are destroyed by the owner after the worker releases its current context.
            worker.context().destroyWindow();
            workers.remove();
        }
    }

    private static final class ScreenFrames implements AutoCloseable {
        final ZoneFrameSync.Config config;
        final Area area;
        final int revision;
        private long sequence;
        private Stamp lastDrawn;
        private final ZoneOverlayPass display = new ZoneOverlayPass();

        ScreenFrames(ZoneFrameSync.Config config, int revision) {
            this.config = config;
            this.revision = revision;
            area = new Area(0, 0, config.nativeWidth(), config.nativeHeight());
        }

        boolean matches(ZoneFrameSync.Config next, int nextRevision) {
            return revision == nextRevision && config.epoch() == next.epoch() && config.uiEpoch() == next.uiEpoch()
                && config.sameTransport(next);
        }

        void capture(ZoneOverlayPass source) {
            int fbo = source.nativeFramebuffer(area.width(), area.height());
            if (fbo == 0) return;
            Stamp stamp = config.uiStamp(ZoneScreenWire.sample(revision, ++sequence));
            if (submit(Lane.FINAL, stamp, area, ColorSpace.LINEAR, fbo))
                Nexus.bridge().diagnostics.put("zoneUiCaptured", stamp.cameraSampleId());
        }

        void draw(RenderTarget target) {
            var bridge = transport();
            if (bridge == null) return;
            var current = config.uiStamp(ZoneScreenWire.sample(revision, 1));
            try (var image = bridge.acquireLatest(Lane.FINAL, current, id -> ZoneScreenWire.matches(id, revision))) {
                if (image == null || !display.paintScreenTexture(image.texture(0), area.width(), area.height(), target)) return;
                Stamp stamp = image.stamp();
                String source = stamp.equals(lastDrawn) ? "reused" : "new";
                lastDrawn = stamp;
                String backend = config.backendName();
                Nexus.bridge().diagnostics.put("zoneUiBackend", backend);
                Nexus.bridge().diagnostics.put("zoneUiPresented", stamp.cameraSampleId());
                Nexus.bridge().diagnostics.put("zoneUiRevision", revision);
                Nexus.bridge().diagnostics.put("zoneUiPresentedGeometryEpoch", stamp.resourceEpoch());
                pending = new Presentation(stamp.playerEpoch(), config.layout().resourceEpoch, stamp.cameraSampleId(), "screen", backend, source);
            }
        }

        @Override public void close() { display.close(); }
    }

    private ZoneFramePresenter() {}
}
