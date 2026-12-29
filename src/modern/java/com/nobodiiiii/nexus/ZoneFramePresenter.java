package com.nobodiiiii.nexus;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.nobodiiiii.nexus.bridge.NexusLog;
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
    private static ZoneCameraMath.CameraFramePacket renderingPeerView, renderedPeerView;
    private static ZoneFrameSync.Config renderConfig;
    private static RenderFrame renderedWorld;
    private static ScreenFrames screenFrames;
    private static ZoneOverlayPass writingScreen;
    private static final ModernHotbar HOTBAR = new ModernHotbar();
    private static int renderedScreen;
    private static boolean hudOnly;
    private record Presentation(long epoch, long resource, long sample, String lane, String backend, String source) {}
    private static Presentation pending, displayed;
    private static boolean swap, readyToRaise, incompleteScene, missingPair, skipNextSwap, layoutCover;
    private static ZoneLandingFrame landing;
    private static String missingReason;
    private static long displayedEpoch = -1;
    static Consumer<RenderTarget> presentDiagnostics;
    static Consumer<Boolean> swapDiagnostics;

    static void wake() { PACER.wake(); }
    public static void lightChanged() { ZoneSectionVisibility.lightChanged(); }

    // ZoneCameraClient disables shared rendering while the boundary is closed. Keep the
    // main window's native world and HUD live, without presenting the previous layout.
    static boolean canPresentDuringEdit(ZoneFrameSync.Config config, RenderFrame world) {
        return !config.specialOwns() && config.bounds().isBlockBox() && world == null;
    }

    static com.nobodiiiii.nexus.bridge.ChunkKey prewarmFocus() {
        var sync = ZoneRenderSession.frames();
        var config = sync == null ? null : sync.config();
        if (config == null || !sync.decision().prepares()) return null;
        var landing = sync.warmLanding();
        if (landing != null) return landing;
        var view = sync.camera(config);
        if (view == null) return null;
        return new com.nobodiiiii.nexus.bridge.ChunkKey(com.nobodiiiii.nexus.zone.ZoneBounds.chunk(view.position.x), com.nobodiiiii.nexus.zone.ZoneBounds.chunk(view.position.z));
    }

    public static void bindFrameTarget(RenderTarget target, boolean viewport) {
        prepareFrame();
        target.bindWrite(viewport);
    }

    public static void prepareFrame() {
        destroyReleasedWorkers(false);
        var client = Minecraft.getInstance();
        // A lobby lease may outlive the integrated server or be renewed at the title
        // screen. Only a mounted world may suppress swaps or take over the window.
        var sync = worldFrames(client.level != null, ZoneRenderSession.frames());
        if (attached != sync || sync != null && peerRevision != sync.peerRevision()) {
            detach(client);
            attached = sync;
            if (sync != null) {
                peerRevision = sync.peerRevision();
                prewarm = new ZonePrewarm();
                windowHandoff = new ZoneWindowHandoff(sync, !AutoRuntime.managed());
            }
        }
        geometry = sync == null ? null : ModernRenderPlatform.sampleGeometry(client);
        ZoneRenderSession.viewport(geometry);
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
            if (nativeLoaded) windowHandoff.update(config, geometry, false, null);
            boolean disableVsync = !windowHandoff.front() || config != null && !sync.ownsAuthority(config);
            if (peerVsync != disableVsync) {
                peerVsync = disableVsync;
                client.getWindow().updateVsync(!peerVsync && ZoneNativeCamera.vsync(client));
            }
            if (config != null) prepareGpu(client, sync, config);
            else HOTBAR.prepare(sync, null, false, 0);
        }
    }

    static ZoneFrameSync worldFrames(boolean hasLevel, ZoneFrameSync sync) {
        return hasLevel ? sync : null;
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

    private static int layer(boolean active) {
        if (!Features.MENU) return 0;
        int screen=active ? ZoneRemoteUi.reading() : ZoneRemoteUi.writing();
        var client=Minecraft.getInstance();
        if (screen!=0 || client.screen!=null || client.getOverlay()!=null || client.options.hideGui) return screen;
        return ZoneRenderSession.useHud(active);
    }

    private static boolean matchesLayer(ZoneFrameSync.Config config,int revision) {
        return ZoneScreenWire.isUseHud(revision) ? currentUiGeometry(config) : ZoneRemoteUi.matchesGeometry(config);
    }

    static boolean capturingUseHud() { return ZoneScreenWire.isUseHud(renderedScreen) && ScreenOverlay.capturingScreen(); }

    private static void prepareGpu(Minecraft client, ZoneFrameSync sync, ZoneFrameSync.Config config) {
        boolean active = sync.ownsAuthority(config);
        int screen=layer(active);
        // Keep the controller's already presented hotbar during the loan.
        int bar=HOTBAR.prepare(sync,config,client.player!=null && client.screen==null
            && !client.options.hideGui && ZoneInventorySwitch.remoteSelected(),active && ZoneScreenWire.isUseHud(screen) ? 0 : screen);
        if (screen==0) screen=bar;
        // An empty or distant zone can request a native inventory before it contributes any scene pixels.
        // Finish negotiating the transport without scheduling a hidden world draw.
        var plan = sync.plan(config, screen, windowHandoff.front(), false);
        if (nativeLoaded && gpu == null && !gpuDisabled && plan.prepare()) {
            try {
                if (!ZoneRenderCapture.prepare(config.bounds().isBlockBox())) return;
                if (worker == null) {
                    worker = new OffscreenContext(new com.nobodiiiii.nexus.gpu.GlfwWorker(client.getWindow().getWindow()));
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
        if (gpu != null) plan.apply(gpu, config);
        long now = System.nanoTime();
        if (now >= nextGpuDiagnostic) {
            nextGpuDiagnostic = now + 1_000_000_000L;
            var diagnostics = Nexus.bridge().diagnostics;
            if (Features.DETAILS && gpu != null) diagnostics.put("zoneGpuTransport", gpu.diagnostics());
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

    static boolean receivingHandoff() {
        return windowHandoff != null && !windowHandoff.front() && attached != null && attached.ownsAuthority(attached.config());
    }

    static boolean blocksInput() {
        return windowHandoff != null && windowHandoff.blocksInput() && Minecraft.getInstance().level != null;
    }

    // Check the actual camera, not the asynchronous schedule. The first camera of a new
    // owner can require the peer before ACTIVE_HYBRID has made it around the control link.
    static String handoffIssue(ZoneFrameSync.Config config, RenderFrame world, boolean landingReady, boolean composited) {
        if (world == null || !world.presents() || world.special != config.specialOwns()
                || world.camera == null || !config.matches(world.camera)) return "waiting_for_arrival_view";
        if (!landingReady) return "waiting_for_landing_mesh";
        if (!composited && config.needsScene(world.camera))
            return "waiting_for_handoff_scene";
        return null;
    }

    static boolean supersededCells(ZoneFrameSync.Config config, RenderFrame world) {
        return world != null && !config.bounds().cells().equals(world.bounds.cells());
    }

    static void coverLayout() {
        layoutCover = true;
        if (pending != null && pending.lane.equals("hybrid")) pending = null;
        compositeStatus("held", "waiting_for_cell_scene");
    }

    static void holdForPair(boolean stalled) {
        // Keep polling and publishing the next camera. Native menus must still open
        // while the world lanes are starting, recovering or waiting for a complete pair.
        missingPair = incompleteScene = Minecraft.getInstance().screen == null && ZoneRemoteUi.reading() == 0;
        compositeStatus("held", stalled ? "paired_scene_stalled" : "waiting_for_paired_scene");
    }

    static void rejectIncompleteScene() {
        missingPair = incompleteScene = Minecraft.getInstance().screen == null && ZoneRemoteUi.reading() == 0;
        compositeStatus("held", "composition_error");
    }

    public static void renderWorld(GameRenderer renderer, float partial, long time, boolean level) {
        int mode = beginRender(level);
        try {
            if (mode >= 0) ModernPlatform.render(renderer, partial, time, mode != 0);
        } finally {
            endRender();
        }
    }

    /** NeoForge calls the native renderer in runTick. -1 skips it, 0/1 are its level flag. */
    public static int beginRender(boolean level) {
        hudOnly = false;
        renderingPeerView = null;
        renderedWorld = null;
        renderedScreen = 0;
        pending = null;
        missingReason = null;
        incompleteScene = missingPair = layoutCover = false;
        var client = Minecraft.getInstance();
        if (Features.MENU) ZoneRemoteUi.tick(client);
        var sync = attached;
        var config = sync == null ? null : sync.config();
        renderConfig = config;
        activeFrame = config == null || sync.ownsAuthority(config);
        if (activeFrame && config != null && ZoneNativeInput.preparePresentation(client, config.epoch())) {
            float modifier = sync.incomingFov(config.epoch());
            if (!Float.isFinite(modifier)) modifier = client.player.getFieldOfViewModifier();
            ZoneCameraClient.restoreModifier(client.gameRenderer, modifier);
            // Gui slowly adapts to the local spectator's last location, which may be
            // underground. Seed it once from the actual arrival eye before drawing the HUD.
            var eye = client.player.getEyePosition();
            var at = new net.minecraft.core.BlockPos(net.minecraft.util.Mth.floor(eye.x),
                net.minecraft.util.Mth.floor(eye.y), net.minecraft.util.Mth.floor(eye.z));
            float brightness = client.level != null && client.level.hasChunkAt(at)
                ? ForgeWorldAdapter.eyeBrightness(client.level, client.level.getMaxLocalRawBrightness(at)) : Float.NaN;
            client.gui.vignetteBrightness = arrivalVignette(brightness);
            Nexus.bridge().diagnostics.put("zoneArrivalVignette", client.gui.vignetteBrightness);
            Nexus.bridge().diagnostics.put("zoneArrivalFovModifier", modifier);
        }
        ZoneCameraClient.begin(client);
        if (activeFrame) return level ? 1 : 0;
        var frame = ZoneCameraClient.renderFrame();
        var view = frame == null ? null : frame.camera;
        int revision=layer(false);
        boolean menu = revision != 0 && !ZoneScreenWire.isUseHud(revision);
        boolean draw = (level || menu) && view != null && view != renderedPeerView
            && (ZoneFrameSync.drawsHiddenWorld(sync.decision(), config.gpuBackend()) || menu && config.gpu())
            && geometry != null && geometry.viewWidth() == view.width && geometry.viewHeight() == view.height;
        boolean hotbar = level && HOTBAR.due() && client.screen == null && client.player != null;
        if (draw) renderingPeerView = view;
        hudOnly = level && !draw && config.gpu() && ZoneScreenWire.isUseHud(revision);
        if (draw || hotbar || hudOnly) return 1;
        return menu ? 0 : -1;
    }

    /** Keep native HUD callbacks live even when there is no new scene for the observer. */
    public static boolean drawLevel(boolean nativeLevel) {
        if (nativeLevel && hudOnly) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_HUD_ONLY.hit();
            return false;
        }
        return nativeLevel;
    }

    public static void endRender() {
        hudOnly = false;
        if (renderingPeerView != null && renderedWorld != null && renderedWorld.camera == renderingPeerView) {
            renderedPeerView = renderingPeerView;
            hiddenDraws++;
        }
        renderingPeerView = null;
        ZoneCameraClient.end();
    }

    static float arrivalVignette(float brightness) {
        return Float.isFinite(brightness) ? Math.max(0, Math.min(1, 1 - brightness)) : 0;
    }

    static boolean paintHotbar() {
        var client = Minecraft.getInstance();
        return activeFrame && client.screen == null && !client.options.hideGui
            && ZoneInventorySwitch.remoteSelected() && HOTBAR.paint(client.getMainRenderTarget().frameBufferId);
    }

    static void captureHotbar(Runnable draw) {
        if (!Features.LEGACY_INVENTORY) return;
        var client = Minecraft.getInstance();
        if (!HOTBAR.due() || client.player == null || client.screen != null || !WorldAccess.zoneObserver()) return;
        var target = client.getMainRenderTarget();
        if (!HOTBAR.begin(target.viewWidth, target.viewHeight, target.isStencilEnabled(),
                () -> target.frameBufferId, id -> target.frameBufferId = id)) return;
        boolean complete = false;
        try {
            draw.run();
            complete = true;
            Nexus.bridge().diagnostics.remove("zoneHotbarError");
        } finally {
            HOTBAR.end(complete);
        }
    }

    public static void beginScreen() {
        int revision = layer(false);
        var config = attached == null ? null : attached.config();
        if (activeFrame || revision == 0 || config == null || !config.gpu() || !matchesLayer(config,revision)) return;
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
        if (shouldLimit()) RenderSystem.limitDisplayFPS(fps);
    }

    public static boolean shouldLimit() {
        var sync = attached;
        // A skipped landing frame did not consume a display interval.
        if (!swap && receivingHandoff() && renderedWorld != null && renderedWorld.camera != null) return false;
        return sync == null || sync.ownsAuthority(sync.config()) || sync.config() == null && !AutoRuntime.managed();
    }

    public static void present(RenderTarget target, int width, int height) {
        if (prepareBlit(target, width, height)) target.blitToScreen(width, height);
    }

    public static boolean prepareBlit(int width, int height) {
        return prepareBlit(Minecraft.getInstance().getMainRenderTarget(), width, height);
    }

    private static boolean prepareBlit(RenderTarget target, int width, int height) {
        swap = readyToRaise = false;
        landing = null;
        var sync = attached;
        var config = sync == null ? null : sync.config();
        // Screen overlays have a separate lane and cannot certify the underlying world.
        boolean composited = pending != null && pending.lane.equals("hybrid");
        boolean warped = composited && pending.source.equals("warped");
        if (warped && !ZoneRenderCapture.warpCurrent(sync, config)) return false;
        int revision=layer(activeFrame);
        if (revision != 0 && config != null && config.gpu()) {
            try {
                if (screenFrames == null || !screenFrames.matches(config, revision)) {
                    if (screenFrames != null) screenFrames.close();
                    screenFrames = new ScreenFrames(config, revision);
                }
                if (matchesLayer(config,revision)) {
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
        if (!activeFrame || incompleteScene) return false;
        if (config != null) {
            var world = renderedWorld;
            if (!sync.ownsAuthority(config) || WorldAccess.zoneObserver()) return false;
            if (layoutCover && !sync.peerConnected()) return false;
            if (world != null && (world.playerEpoch != config.epoch() || !config.sameTransport(renderConfig))) return false;
            // A cell commit can land between begin(), camera publication and the final blit.
            // Never flash the local-only frame if publication rejected its outdated layout.
            if (supersededCells(config, world) || world != null && config.layoutRevision() != renderConfig.layoutRevision()) {
                if (!layoutCover && (!composited || warped || !sync.peerConnected())) return false;
                coverLayout();
            }
            boolean receiving = receivingHandoff();
            boolean landingReady = !receiving || world != null && ZoneSectionVisibility.landingReady(Minecraft.getInstance(), world);
            var issue = warped || layoutCover ? "waiting_for_handoff_scene" : handoffIssue(config, world, landingReady, composited);
            readyToRaise = issue == null && Minecraft.getInstance().getOverlay() == null && ZoneNativeInput.readyToPresent(config.epoch());
            if ((receiving || ZoneNativeInput.waitingForArrival(config.epoch())) && !readyToRaise) {
                if (issue != null) compositeStatus("held", issue);
                return false;
            }
            if (WorldAccess.zoneRenderBlocked() && !canPresentDuringEdit(config, world)) return false;
            if (revision != 0 && !ZoneScreenWire.isUseHud(revision) && config.gpu()) {
                boolean drawn = pending != null && pending.lane.equals("screen");
                if (!drawn) {
                    if (windowHandoff != null && windowHandoff.front() && sync.peerConnected() && matchesLayer(config,revision))
                        ZoneRemoteUi.painted(config,revision,false);
                    missingReason = "screen_waiting_for_current_geometry";
                    return false;
                }
            }
            if (pending == null && readyToRaise)
                pending = new Presentation(config.epoch(), config.layout().resourceEpoch, world.camera.cameraSampleId,
                    "native", "native", "native");
        } else if (sync != null && AutoRuntime.managed()) return false;
        if (presentDiagnostics != null) presentDiagnostics.accept(target);
        if (readyToRaise && receivingHandoff() && Minecraft.getInstance().getWindow().isFullscreen())
            landing = new ZoneLandingFrame(target.frameBufferId, target.getColorTextureId(), width, height);
        swap = true;
        return true;
    }

    public static void swap(Window window) {
        scheduleSwap();
        if (allowWindowUpdate()) window.updateDisplay();
        afterSwap(window);
    }

    // Only the scheduled update may be held. Native fullscreen changes can call
    // Window.updateDisplay again and must not inherit a previous frame's decision.
    public static void scheduleSwap() {
        // A cover swap cannot count as a presented game frame or authorize a focus transfer.
        boolean cover = !swap && blocksInput() && !receivingHandoff() && windowHandoff.cover(geometry, true);
        if (!swap && missingPair && activeFrame
                && windowHandoff != null && windowHandoff.front() && attached != null && attached.ownsAuthority(attached.config()))
            cover = ZoneRenderCapture.showWait(geometry);
        skipNextSwap = !swap && !cover;
        if (swap && windowHandoff != null) windowHandoff.beforeSwap(renderConfig, geometry, landing);
    }

    public static boolean allowWindowUpdate() {
        if (!skipNextSwap) return true;
        skipNextSwap = false;
        glfwPollEvents();
        RenderSystem.replayQueue();
        ModernPlatform.resetMesh();
        return false;
    }

    public static void afterSwap(Window window) {
        var frame = pending;
        pending = null;
        var client = Minecraft.getInstance();
        ZoneInputRouter.polled();
        var arriving = landing;
        landing = null;
        if (nativeLoaded && attached != null) {
            var current = attached.config();
            boolean complete = swap && readyToRaise && current != null
                && current.sameTransport(renderConfig) && current.layoutRevision() == renderConfig.layoutRevision()
                && current.matches(renderedWorld.camera);
            windowHandoff.update(current, geometry, complete, arriving);
        }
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
        if (frame != null && frame.lane.equals("screen") && attached != null && renderConfig != null
                && attached.ownsAuthority(renderConfig) && attached.peerConnected()) {
            int revision = ZoneRemoteUi.reading();
            if (revision != 0 && ZoneScreenWire.matches(frame.sample,revision))
                ZoneRemoteUi.painted(renderConfig,revision,true);
        }
        displayed = frame;
        if (frame == null) return;
        if (frame.lane.equals("hybrid") && renderedWorld != null) ZoneRenderCapture.swapped(renderedWorld.camera);
        if (attached != null && renderedWorld != null && renderedWorld.camera != null && !frame.lane.equals("screen"))
            attached.displayedFov(frame.epoch, ZoneCameraClient.viewModifier(client.gameRenderer, renderedWorld.camera.partialTick));
        Nexus.bridge().diagnostics.put("zonePresentedBackend", frame.backend);
        Nexus.bridge().diagnostics.put("zonePresentedEpoch", frame.epoch);
        Nexus.bridge().diagnostics.put("zonePresentedSample", frame.sample);
        Nexus.bridge().diagnostics.put("zonePresentedSource", frame.source);
        if (missingReason == null) Nexus.bridge().diagnostics.remove("zonePresentationMiss");
        else Nexus.bridge().diagnostics.put("zonePresentationMiss", missingReason);
        if (frame.lane.equals("screen") || frame.source.equals("warped")
                || displayedEpoch == frame.epoch || attached == null || attached.timeline() == null) return;
        displayedEpoch = frame.epoch;
        Backend backend = "EXT".equals(frame.backend) ? Backend.EXT : "WGL".equals(frame.backend) ? Backend.WGL : null;
        attached.timeline().recordFrame(ZoneTelemetry.Event.DISPLAYED, ZoneTelemetry.Clock.local(),
            frame.epoch, frame.resource, frame.sample, frame.sample, frame.lane, backend, null);
    }

    static boolean submit(Lane lane, Stamp stamp, Area area, ColorSpace color, int... fbos) {
        if (gpu == null) return false;
        // Only the isolated, restored screen target can relinquish its color texture.
        var exchange = lane == Lane.FINAL && writingScreen != null && fbos.length == 1
            && fbos[0] != 0 && fbos[0] == writingScreen.nativeFramebuffer(stamp.width(), stamp.height())
            ? writingScreen : null;
        if (!gpu.submit(lane, stamp, area, color, fbos, stamp.width(), stamp.height(), exchange)) return false;
        bytes += lane.payloadBytes(area);
        return true;
    }

    static boolean submitScene(Stamp stamp, Area area, ColorSpace color, ZoneOpaquePass source, int... fbos) {
        if (gpu == null || !gpu.submit(Lane.SCENE, stamp, area, color, fbos, stamp.width(), stamp.height(), source)) return false;
        bytes += Lane.SCENE.payloadBytes(area);
        return true;
    }

    static ZoneGpuFrames transport() { return gpu; }

    public static void shutdown(Minecraft client) {
        PACER.stop();
        var sync = ZoneRenderSession.frames();
        if (sync != null) sync.close();
        ZoneLocalSession.shutdown();
        ZoneCameraClient.detach();
        // The whole process is closing. Do not flash a parked client on the desktop.
        if (windowHandoff != null) windowHandoff.releaseCover();
        windowHandoff = null;
        detach(client);
        destroyReleasedWorkers(true);
    }

    static void restoreWindow(Minecraft client) {
        if (windowHandoff != null) windowHandoff.restore();
    }

    private static void detach(Minecraft client) {
        restoreWindow(client);
        if (windowHandoff != null) windowHandoff.releaseCover();
        HOTBAR.close();
        ZoneRenderCapture.closeCompositor();
        if (attached != null) attached.attachGpu(null);
        attached = null;
        windowHandoff = null;
        renderConfig = null;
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
                    NexusLog.ERROR.log("退出时等待离屏 GPU 上下文释放超时");
                    continue;
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | java.util.concurrent.CancellationException failed) {
                NexusLog.ERROR.log("离屏 GPU 上下文释放失败 " + failed);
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
            boolean submitted = submit(Lane.FINAL, stamp, area, ColorSpace.LINEAR, fbo);
            if (ZoneScreenWire.isUseHud(revision)) ZoneRenderSession.hudCapture(submitted,stamp.cameraSampleId());
            else if (submitted) Nexus.bridge().diagnostics.put("zoneUiCaptured", stamp.cameraSampleId());
        }

        void draw(RenderTarget target) {
            var bridge = transport();
            if (bridge == null) return;
            var current = config.uiStamp(ZoneScreenWire.sample(revision, 1));
            try (var image = bridge.acquireOverlay(current, revision)) {
                if (image == null || !display.paintScreenTexture(image.texture(0), area.width(), area.height(), target)) return;
                Stamp stamp = image.stamp();
                if (ZoneScreenWire.isUseHud(revision)) {
                    // A transparent interaction hint is not a Screen or a complete world frame.
                    Nexus.bridge().diagnostics.put("zoneUseHudPresented",stamp.cameraSampleId());
                    return;
                }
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
