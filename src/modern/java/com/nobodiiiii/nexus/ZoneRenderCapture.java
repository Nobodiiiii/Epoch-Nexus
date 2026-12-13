package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import com.mojang.blaze3d.vertex.PoseStack;


import static org.lwjgl.opengl.GL32C.*;

/** Tracks the native terrain draw and its pre-transparency output for one server-approved camera. */
public final class ZoneRenderCapture {
    private static ZoneFrameWire.RenderFrame frame;
    private static ZoneFrameSync.Config config;
    private static boolean captureWorld;
    private static ZoneCameraMath.ScissorRect overlap, peerView;
    private static Area region, visiblePeer;
    private static Stamp stamp;
    private static final ZoneOpaqueHistory history = new ZoneOpaqueHistory();
    private static ZoneOpaquePass opaque, singleCapture;
    private static ZoneTranslucentPass transparent;
    private static ZoneDepthExchange depthExchange;
    private static ZoneFramePublisher publisher;
    private static ZoneMainComposite compositor;
    private static ZoneMainComposite.Scene donorScene;
    private static Stamp lastComposed;
    private static boolean opaqueCaptured, capturingTransparency, sceneFinished;
    private static boolean exteriorView;
    private static long failedResource = -1, retryAt;
    private static boolean worldClipped, scissorWasEnabled, sectionsReady;
    private static long missingSections, missingPeerDepth;
    private static final int[] oldScissor = new int[4];

    static void configure(ZoneFrameSync.Config next) {
        if (config != next && (config == null || !config.sameTransport(next))) {
            release();
            failedResource = -1;
        } else if (config.epoch() != next.epoch() || config.owner() != next.owner()) {
            releaseRetained();
            history.close();
        }
        config = next;
        if (!next.gpu()) releaseRetained();
    }

    static void begin(ZoneFrameWire.RenderFrame next) {
        restoreWorldState();
        if (depthExchange != null) depthExchange.close();
        if (next != null && failedResource == next.layout.resourceEpoch && System.nanoTime() >= retryAt) {
            release();
            failedResource = -1;
        }
        frame = next;
        exteriorView = next != null && next.camera != null && config != null && config.specialOwns()
            && ZoneExteriorView.insideBox(next.camera);
        captureWorld = capturingTransparency = opaqueCaptured = sceneFinished = false;
        donorScene = null;
        peerView = next == null || next.camera == null || config == null || !config.gpu()
            ? null : ZoneCameraMath.peerArea(next.camera, config.specialOwns());
        visiblePeer = peerView == null ? null : new Area(peerView);
        overlap = peerView == null ? null : captureArea(next.camera, peerView);
        region = overlap == null ? null : new Area(overlap);
        stamp = overlap == null ? null : new Stamp(next.camera);
        sectionsReady = true;
    }

    static ZoneCameraMath.ScissorRect captureArea(ZoneCameraMath.CameraFramePacket camera, ZoneCameraMath.ScissorRect view) {
        // Rotation is handled by the screen transform. The extra area covers parallax near the zone edge.
        int pad = Math.max(8, Math.min(128, camera.height / 16));
        return new ZoneCameraMath.ScissorRect(Math.max(0, view.left - pad), Math.max(0, view.top - pad),
            Math.min(camera.width, view.right + pad), Math.min(camera.height, view.bottom + pad));
    }

    public static boolean beginNativeWorld() {
        if (frame == null) return true;
        var target = Minecraft.getInstance().getMainRenderTarget();
        boolean capture = region != null && failedResource != frame.layout.resourceEpoch
            && target.viewWidth == stamp.width() && target.viewHeight == stamp.height();
        if (!capture) {
            releaseRetained();
            return frame.presents();
        }
        if (frame.presents()) {
            // Capture the local half even before the first peer image arrives.
            captureWorld = frame.bounds.isBlockBox() || selectScene();
            return true;
        }
        if (publisher != null && publisher.submitted(stamp)) return false;
        captureWorld = true;
        glGetIntegerv(GL_SCISSOR_BOX, oldScissor);
        scissorWasEnabled = glIsEnabled(GL_SCISSOR_TEST);
        worldClipped = true;
        glEnable(GL_SCISSOR_TEST);
        glScissor(region.left(), stamp.height() - region.bottom(), region.width(), region.height());
        return true;
    }

    private static boolean selectScene() {
        try {
            if (compositor == null) compositor = new ZoneMainComposite();
            donorScene = compositor.select(frame.camera, config, ZoneLocalSession.frames(), ZoneFramePresenter.transport(),
                frame.bounds.isBlockBox() ? history : null);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
        if (donorScene == null) ZoneFramePresenter.compositeStatus("native", "no_ready_scene_slot");
        return donorScene != null;
    }

    public static void endNativeWorld(PoseStack worldPose, float partial, Camera camera) {
        restoreWorldState();
        try {
            finishFrame();
            if (frame == null || frame.presents()) ZoneBorder.renderBoxes(worldPose, partial, camera);
            if (frame != null && (frame.presents() || publisher != null && stamp != null && publisher.submitted(stamp)))
                ZoneFramePresenter.worldRendered(frame);
        } finally { if (depthExchange != null) depthExchange.close(); }
    }

    static void releaseRetained() {
        if (compositor != null) compositor.releaseScene();
    }

    static boolean hiddenCapture() { return particlePassReady() && !frame.presents(); }

    private static void restoreWorldState() {
        if (worldClipped) {
            worldClipped = false;
            glScissor(oldScissor[0], oldScissor[1], oldScissor[2], oldScissor[3]);
            if (scissorWasEnabled) glEnable(GL_SCISSOR_TEST);
            else glDisable(GL_SCISSOR_TEST);
        }
    }

    public static double viewAreaCoordinate(double localPlayerCoordinate, int axis) {
        if (frame == null || frame.camera == null) return localPlayerCoordinate;
        var eye = frame.camera.position;
        return axis == 0 ? eye.x : axis == 1 ? eye.y : eye.z;
    }

    public static void retainSpecialSections(LevelRenderer renderer) {
        if (frame == null || !frame.special || frame.camera == null) {
            ZoneSectionVisibility.clearDraw();
            return;
        }
        try { sectionsReady = ZoneSectionVisibility.retain(renderer, frame.camera, !exteriorView); }
        catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    public static void beforeBackgroundEffects() {
        // Native clouds and precipitation see the combined depth. Fabulous keeps its own effect targets and sort.
        if (donorScene != null) finishFrame();
    }

    static boolean draws(BlockPos origin) {
        return drawsColumn(frame, origin.getX(), origin.getY(), origin.getZ());
    }

    static boolean drawsColumn(ZoneFrameWire.RenderFrame frame, double x, double y, double z) {
        return frame == null || frame.presents() || (!frame.bounds.isBlockBox() ? frame.ownsScene(x, y, z)
            : drawsBoxSection(frame.bounds, frame.special, (int) x, (int) y, (int) z));
    }

    private static boolean capturesScene() {
        return captureWorld && failedResource != frame.layout.resourceEpoch;
    }

    private static boolean ownsScene(BlockPos position) {
        return frame.ownsScene(position.getX(), position.getY(), position.getZ());
    }

    public static boolean actorSectionVisible(LevelRenderer renderer, BlockPos pos) {
        if (frame == null) return renderer.isChunkCompiled(pos);
        return ownsScene(pos) && (renderer.isChunkCompiled(pos)
            || (frame.special || !frame.presents()) && ZoneSectionVisibility.residentActor(Minecraft.getInstance().level, pos));
    }

    public static boolean drawActor(Entity entity) {
        if (frame == null) return true;
        var root = entity.getRootVehicle();
        return frame.bounds.isBlockBox() ? frame.ownsScene(root.getX(), root.getY(), root.getZ()) : ownsScene(root.blockPosition());
    }

    public static void drawBlockActor(BlockEntityRenderDispatcher dispatcher, BlockEntity tile, float partial,
                                      PoseStack pose, MultiBufferSource buffers) {
        if (frame == null || ownsScene(tile.getBlockPos())) dispatcher.render(tile, partial, pose, buffers);
    }

    static boolean draws(ZoneBounds bounds, boolean special, BlockPos origin) {
        if (bounds.isBlockBox()) return drawsBoxSection(bounds, special, origin.getX(), origin.getY(), origin.getZ());
        boolean inside = bounds.ownsColumn(Math.floorDiv(origin.getX(), 16), Math.floorDiv(origin.getZ(), 16))
            && bounds.loadsHeight(origin.getY());
        return special == inside;
    }

    private static boolean drawsBoxSection(ZoneBounds bounds, boolean special, int x, int y, int z) {
        var relation = bounds.classifySection(Math.floorDiv(x, 16), Math.floorDiv(y, 16), Math.floorDiv(z, 16));
        return relation == ZoneBounds.RegionRelation.MIXED || special == (relation == ZoneBounds.RegionRelation.INSIDE);
    }

    static boolean tracksParticleOrigins() {
        return frame != null || WorldAccess.zonePlayerAttached() || WorldAccess.zoneProjection() != null;
    }

    static boolean drawsParticle(double x, double y, double z) {
        return frame == null || frame.ownsScene(x, y, z);
    }

    static boolean particlePassReady() { return capturesScene() && capturingTransparency; }

    static void captureParticleBatch(Runnable draw) {
        if (!particlePassReady()) return;
        try { transparent.drawParticle(draw); }
        catch (RuntimeException | LinkageError failure) {
            Nexus.bridge().diagnostics.put("zoneParticleCaptureError", failure.toString());
        }
    }

    public static void beforeLayer(RenderType layer) {
        if (!capturesScene()) return;
        if (layer == RenderType.solid() && frame.special && (!sectionsReady || !ZoneSectionVisibility.ready()))
            Nexus.bridge().diagnostics.put("zoneScenePartialMeshes", ++missingSections);
        if (!translucent(layer)) return;
        if (opaqueCaptured) {
            if (capturingTransparency) transparent.beginLayer();
            return;
        }
        if (layer != RenderType.translucent()) return;
        try {
            var client = Minecraft.getInstance();
            var target = client.getMainRenderTarget();
            boolean active = frame.presents();
            boolean pairing = active && frame.bounds.isBlockBox();
            if (!pairing && singleCapture == null) singleCapture = new ZoneOpaquePass();
            opaque = pairing ? history.next(stamp) : singleCapture;
            client.renderBuffers().bufferSource().endBatch();
            boolean fabulous = Minecraft.useShaderTransparency();
            var items = !active && fabulous ? client.levelRenderer.getItemEntityTarget() : null;
            opaque.capture(frame.camera, overlap, target, items);
            if (pairing) {
                history.captured(frame.camera, region);
                if (!selectScene()) {
                    captureWorld = false;
                    return;
                }
            }
            // An expanded exterior viewport cannot sample the foreground depth at the same
            // pixel coordinates. The compositor still tests it against the native box depth.
            int peer = 0;
            if (!exteriorView) {
                if (depthExchange == null) depthExchange = new ZoneDepthExchange();
                peer = depthExchange.exchange(stamp, region, opaque.depthFramebuffer(), active);
            }
            if (!active && !exteriorView) {
                if (peer == 0) Nexus.bridge().diagnostics.put("zoneEarlyDepthMisses", ++missingPeerDepth);
                else Nexus.bridge().diagnostics.put("zoneMatchedEarlyDepthSample", stamp.cameraSampleId());
            }
            int depth = active ? compositor.resolve(frame.camera, visiblePeer, opaque.depthTexture(), donorScene, !frame.special)
                : opaque.depthTexture();
            if (!active || !fabulous) {
                if (transparent == null) transparent = new ZoneTranslucentPass();
                transparent.begin(frame.camera, active ? peerView : overlap, frame.special, active, depth, peer, overlap);
                capturingTransparency = true;
            }
            opaqueCaptured = true;
            Nexus.bridge().diagnostics.put("zoneOpaqueCameraSampleId", stamp.cameraSampleId());
            Nexus.bridge().diagnostics.remove("zoneSceneError");
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    static boolean capturesTerrain(RenderType layer, BlockPos section) {
        return particlePassReady() && translucent(layer) && (frame.bounds.isBlockBox()
            ? draws(frame.bounds, frame.special, section) : ownsScene(section));
    }

    static void drawTransparent(BlockPos section, Runnable draw) {
        try { transparent.draw(section, draw); }
        catch (RuntimeException failed) {
            fail(failed);
        }
    }

    private static boolean translucent(RenderType layer) {
        return layer == RenderType.translucent() || layer == RenderType.tripwire();
    }

    private static void finishFrame() {
        if (sceneFinished) return;
        sceneFinished = true;
        if (!capturesScene() || !opaqueCaptured) {
            if (donorScene != null) ZoneFramePresenter.rejectIncompleteScene();
            return;
        }
        try {
            if (!frame.presents()) {
                if (publisher == null) publisher = new ZoneFramePublisher();
                if (publisher.publish(stamp, region, opaque.colorFramebuffer(), opaque.depthFramebuffer(), transparent.farFramebuffer()))
                    Nexus.bridge().diagnostics.put("zoneFramePublished", stamp.cameraSampleId());
                return;
            }
            var target = Minecraft.getInstance().getMainRenderTarget();
            compositor.draw(frame.camera, visiblePeer,
                new int[]{opaque.colorTexture(), opaque.depthTexture(), capturingTransparency ? transparent.farTexture() : 0,
                    capturingTransparency ? transparent.nearTexture() : 0},
                donorScene, target.frameBufferId, !frame.special);
            Stamp donor = donorScene.stamp();
            ZoneFramePresenter.countComposite(donor, config.backendName(), donor.equals(lastComposed) ? "reused" : "new", null);
            lastComposed = donor;
            measureFrame();
            Nexus.bridge().diagnostics.put("zoneCompositeDonorSample", donor.cameraSampleId());
            Nexus.bridge().diagnostics.put("zoneCompositeSampleLag", stamp.cameraSampleId() - donor.cameraSampleId());
            Nexus.bridge().diagnostics.put("zoneOpaquePairSample", compositor.pairedSample());
            Nexus.bridge().diagnostics.put("zoneComposedCameraSample", stamp.cameraSampleId());
            Nexus.bridge().diagnostics.put("zoneComposedPlayerEpoch", stamp.playerEpoch());
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            if (frame.presents()) ZoneFramePresenter.rejectIncompleteScene();
        } finally { capturingTransparency = false; }
    }

    private static volatile long renderedFrames;
    private static volatile double fps;
    private static long lastMeasured = System.nanoTime(), measured;

    static long renderedFrames() { return renderedFrames; }
    static double fps() { return fps; }

    private static void measureFrame() {
        renderedFrames++;
        long now = System.nanoTime();
        if (now - lastMeasured >= 1_000_000_000L) {
            fps = (renderedFrames - measured) * 1_000_000_000.0 / (now - lastMeasured);
            measured = renderedFrames;
            lastMeasured = now;
        }
        Nexus.bridge().diagnostics.put("zoneComposedFrames", renderedFrames);
    }

    private static void fail(Throwable failure) {
        fail(failure, frame == null ? -1 : frame.layout.resourceEpoch);
    }

    private static void fail(Throwable failure, long resource) {
        failedResource = resource;
        retryAt = System.nanoTime() + 500_000_000L;
        Nexus.bridge().diagnostics.put("zoneSceneError", failure.toString());
    }

    static void reload() {
        releaseRetained();
        history.close();
        if (transparent != null) transparent.reload();
        failedResource = -1;
    }

    static void detach() {
        ZoneSectionVisibility.clear();
        missingSections = missingPeerDepth = 0;
        ZoneParticleDraw.reset();
        release();
        config = null;
        failedResource = -1;
        begin(null);
    }

    private static void release() {
        history.close();
        if (singleCapture != null) singleCapture.close();
        singleCapture = opaque = null;
        if (transparent != null) {
            transparent.close();
            transparent = null;
        }
        if (depthExchange != null) {
            depthExchange.close();
            depthExchange = null;
        }

        publisher = null;
        lastComposed = null;
        if (compositor != null) { compositor.close(); compositor = null; }
    }

    private ZoneRenderCapture() {}
}
