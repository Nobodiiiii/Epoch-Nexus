package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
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
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import com.mojang.blaze3d.vertex.PoseStack;


/** Tracks the native terrain draw and its pre-transparency output for one server-approved camera. */
public final class ZoneRenderCapture {
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.METHOD)
    public @interface NativeWorldPass {}

    private enum Stage { SETUP, SOLID, CUTOUTS, ACTORS, END_ACTORS, TRANSLUCENT, TRIPWIRE, COMPLETE }
    private static Stage expected;
    private static boolean cutout, mipped;
    private static RenderType drawingLayer;
    private static ZoneFrameWire.RenderFrame frame;
    private static ZoneFrameSync.Config config;
    private static boolean captureWorld, deferredCapture;
    private static ZoneCameraMath.ScissorRect overlap, peerView;
    private static Area region, visiblePeer;
    private static Stamp stamp;
    private static final ZoneFramePairs pairs = new ZoneFramePairs();
    private static ZoneCameraMath.CameraFramePacket presented;
    private static ZoneOpaquePass opaque, singleCapture;
    private static ZoneTranslucentPass transparent;
    private static ZoneBatchCapture batches;
    private static final ZoneActorDepth actorDepth = new ZoneActorDepth();
    private static final ZoneModelPass modelPass = new ZoneModelPass();
    private static ZoneOwnedActors ownedActors;
    private static int collectedDraws;
    private static boolean failedDraw;
    private static boolean renderingWorld, sectionBuffers;
    private static RenderType batchLayer;
    private static final ZoneRenderTimer timer = new ZoneRenderTimer();
    private static ZoneFramePublisher publisher;
    private static ZoneMainComposite compositor;
    private record Outline(BlockPos pos, VoxelShape shape, java.util.List<SpaceMotion.Vector> edges) {}
    private static Outline proxyOutline;
    private static boolean opaqueCaptured, capturingTransparency, sceneFinished;
    private static boolean exteriorView;
    private static long failedResource = -1, retryAt;
    private static long missingSections;
    private static final ZoneWorldClip worldClip = new ZoneWorldClip();

    static boolean prepare(boolean box) {
        if (!Hook.RENDER.bound(ZoneTicketManager.hasFence(LevelRenderer.class, NativeWorldPass.class)))
            throw new IllegalStateException("Missing native LevelRenderer.renderLevel capture stages");
        if (compositor == null) compositor = new ZoneMainComposite();
        return compositor.prepare(box);
    }

    static void configure(ZoneFrameSync.Config next) {
        if (config != next && (config == null || !config.sameTransport(next))) {
            release();
            failedResource = -1;
        } else if (config.epoch() != next.epoch() || config.owner() != next.owner()) {
            releaseRetained();
            pairs.close();
            publisher = null;
        }
        config = next;
        if (!next.gpu()) releaseRetained();
    }

    static void begin(ZoneFrameWire.RenderFrame next) {
        restoreWorldState();
        actorDepth.reset();
        if (ownedActors != null) ownedActors.discard();
        if (next != null && failedResource == next.layout.resourceEpoch && System.nanoTime() >= retryAt) {
            release();
            failedResource = -1;
        }
        frame = next;
        proxyOutline = null;
        exteriorView = next != null && next.camera != null && config != null && config.specialOwns()
            && ZoneExteriorView.insideBox(next.camera);
        captureWorld = deferredCapture = capturingTransparency = opaqueCaptured = sceneFinished = false;
        presented = null;
        var camera = next == null || config == null || !config.gpu() ? null : next.camera;
        var sync = camera == null ? null : ZoneRenderSession.frames();
        var coverage = sync == null ? null : sync.coverage(camera, config.specialOwns());
        peerView = coverage == null ? null : coverage.visible();
        visiblePeer = peerView == null ? null : new Area(peerView);
        overlap = coverage == null ? null : coverage.capture();
        region = overlap == null ? null : new Area(overlap);
        stamp = overlap == null ? null : new Stamp(next.camera);
        expected = Stage.SETUP;
        cutout = mipped = false;
        drawingLayer = null;
    }

    static ZoneOpaquePass.Source source(com.mojang.blaze3d.pipeline.RenderTarget target) {
        return target == null ? null : new ZoneOpaquePass.Source(target.getColorTextureId(), target.getDepthTextureId(),
            target.viewWidth, target.viewHeight);
    }

    public static boolean beginNativeWorld() {
        if (frame == null) return true;
        sectionBuffers = false;
        var target = Minecraft.getInstance().getMainRenderTarget();
        boolean capture = region != null && failedResource != frame.layout.resourceEpoch
            && target.viewWidth == stamp.width() && target.viewHeight == stamp.height();
        if (!capture) {
            // Keep the failure deadline alive across retries when the scene is still required.
            if (region == null && (frame.camera != null || !frame.bounds.isBlockBox())) releaseRetained();
            renderingWorld = frame.presents();
            return renderingWorld;
        }
        var sync = ZoneRenderSession.frames();
        if (frame.presents()) {
            // Capture even before the first peer image arrives. No render-thread rendezvous.
            deferredCapture = sync != null && sync.deferred(frame.camera);
            captureWorld = !deferredCapture;
            renderingWorld = true;
            return true;
        }
        if (publisher != null && publisher.submitted(stamp)) return false;
        if (sync == null || !sync.markRendering(frame.camera.cameraSampleId, frame.camera.activeOwnerEpoch)) return false;
        renderingWorld = captureWorld = true;
        timer.begin(config);
        worldClip.begin(overlap, stamp.height());
        return true;
    }

    // Forge fires the vanilla highlight before translucency. That draw would enter
    // the local opaque capture and be overwritten by the donor surface.
    static boolean deferProxyOutline(BlockHitResult hit, Camera camera) {
        if (frame == null || !captureWorld
            || hit.getType() != HitResult.Type.BLOCK || camera.getEntity() == null) return false;
        // The observer contributes the scene only. Its independent cursor
        // must not be baked into the displayed player's world image.
        if (!frame.presents()) return true;
        if (!frame.bounds.isBlockBox()) return false;
        var level = Minecraft.getInstance().level;
        var pos = hit.getBlockPos();
        if (level == null || !level.getWorldBorder().isWithinBounds(pos)) return false;
        if (hit instanceof ModernTerrain.ProjectedHit) return true;
        if (hit instanceof ModernTerrain.RemoteHit remote) {
            proxyOutline=remote.outline.isEmpty() ? null : new Outline(pos.immutable(),null,remote.outline);
            return true;
        }
        var shape = proxyOutlineShape(level, pos, CollisionContext.of(camera.getEntity()));
        proxyOutline = shape == null ? null : new Outline(pos.immutable(), shape,null);
        return proxyOutline != null;
    }

    private static VoxelShape proxyOutlineShape(BlockGetter level, BlockPos pos, CollisionContext context) {
        var state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof ZoneProxyBlock) || state.getValue(ZoneProxyBlock.DORMANT)) return null;
        var shape = state.getShape(level, pos, context);
        return shape.isEmpty() ? null : shape;
    }

    static AABB proxyOutline(BlockGetter level, BlockPos pos, CollisionContext context) {
        var shape = proxyOutlineShape(level, pos, context);
        return shape == null ? null : shape.bounds().move(pos);
    }

    private static final class OutlineLines extends RenderType {
        static final RenderType TYPE = new OutlineLines(RenderType.lines());

        private OutlineLines(RenderType lines) {
            super("epoch_nexus_proxy_outline", lines.format(), lines.mode(), lines.bufferSize(), false, false,
                () -> {
                    lines.setupRenderState();
                    // Fabulous has already resolved the normal item/line target at this point.
                    if (Minecraft.useShaderTransparency()) Minecraft.getInstance().getMainRenderTarget().bindWrite(false);
                }, lines::clearRenderState);
        }
    }

    private static void drawProxyOutline(PoseStack pose, net.minecraft.world.phys.Vec3 eye) {
        var buffers = Minecraft.getInstance().renderBuffers().bufferSource();
        var line = OutlineLines.TYPE;
        var edges=proxyOutline.edges;
        var space = edges!=null ? null : MovingPlots.pose(Minecraft.getInstance().level,
            proxyOutline.pos.getX(), proxyOutline.pos.getZ());
        pose.pushPose();
        try {
            if (space != null) {
                eye = space.local(eye);
                space.rotate(pose);
            }
            var out = buffers.getBuffer(line);
            var last = pose.last();
            double ox = (edges==null ? proxyOutline.pos.getX() : 0) - eye.x;
            double oy = (edges==null ? proxyOutline.pos.getY() : 0) - eye.y;
            double oz = (edges==null ? proxyOutline.pos.getZ() : 0) - eye.z;
            net.minecraft.world.phys.shapes.Shapes.DoubleLineConsumer emit=(x0, y0, z0, x1, y1, z1) -> {
                float dx = (float) (x1 - x0), dy = (float) (y1 - y0), dz = (float) (z1 - z0);
                float length = Mth.sqrt(dx * dx + dy * dy + dz * dz);
                if (length <= 0) return;
                dx /= length; dy /= length; dz /= length;
                ModernVertices.line(out, last, (float) (x0 + ox), (float) (y0 + oy), (float) (z0 + oz), 0, 0, 0, .4f, dx, dy, dz);
                ModernVertices.line(out, last, (float) (x1 + ox), (float) (y1 + oy), (float) (z1 + oz), 0, 0, 0, .4f, dx, dy, dz);
            };
            if (edges==null) proxyOutline.shape.forAllEdges(emit);
            else {
                for (int i=0;i<edges.size();i+=2) {
                    var a=edges.get(i);
                    var b=edges.get(i+1);
                    emit.consume(a.x(),a.y(),a.z(),b.x(),b.y(),b.z());
                }
                com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_OUTLINE_DRAW.hit();
            }
        } finally { pose.popPose(); }
        buffers.endBatch(line);
        proxyOutline = null;
    }

    public static void endNativeWorld(PoseStack worldPose, float partial, Camera camera) {
        Hook.RENDER.entered();
        restoreWorldState();
        try {
            finishFrame();
            var shown = frame;
            if (presented != null && frame != null && presented != frame.camera) {
                shown = new ZoneFrameWire.RenderFrame(frame.layout, frame.bounds, frame.playerEpoch,
                    frame.special, true, presented);
            }
            if (frame == null || frame.presents()) {
                if (presented != null && presented != frame.camera && presented.transform != null) {
                    ZoneNativeCamera.withView(presented, worldPose, () -> drawOverlay(worldPose, presented.partialTick, camera));
                } else drawOverlay(worldPose, partial, camera);
            }
            if (frame != null && (frame.presents() || publisher != null && stamp != null && publisher.submitted(stamp)))
                ZoneFramePresenter.worldRendered(shown);
        } finally { timer.finish(); }
    }

    private static void drawOverlay(PoseStack worldPose, float partial, Camera camera) {
        var eye = presented == null ? camera.getPosition() : new net.minecraft.world.phys.Vec3(
            presented.position.x, presented.position.y, presented.position.z);
        if (proxyOutline != null && pairs.outlineMatches()) drawProxyOutline(worldPose, eye);
        ZoneBorder.renderBoxes(worldPose, partial, eye);
    }

    static void releaseRetained() {
        pairs.idle();
    }

    static void swapped(ZoneCameraMath.CameraFramePacket view) {
        long age = pairs.swapped(view);
        if (age >= 0) ZoneRenderSession.diagnostic("zonePairSwapAgeMs", age / 1e6);
    }
    static boolean showWait(ZoneFrameWire.UiGeometry geometry) { return pairs.showWait(geometry); }
    static boolean warpCurrent(ZoneFrameSync sync, ZoneFrameSync.Config config) { return pairs.warpCurrent(sync, config); }

    static boolean permits(ZoneFramePairs.Pick current) {
        if (pairs.permits(current)) return true;
        ZoneRenderSession.diagnostic("zonePairRejectedClicks", ++rejectedClicks);
        ZoneFramePresenter.wake();
        return false;
    }

    private static long rejectedClicks;

    static boolean hiddenCapture() { return particlePassReady() && !frame.presents(); }

    private static void restoreWorldState() {
        renderingWorld = false;
        if (transparent != null) transparent.discardSections();
        if (batches != null) batches.restore();
        batchLayer = null;
        worldClip.close();
    }

    public static double viewAreaCoordinate(double localPlayerCoordinate, int axis) {
        if (frame == null || frame.camera == null) return localPlayerCoordinate;
        var eye = frame.camera.position;
        return axis == 0 ? eye.x : axis == 1 ? eye.y : eye.z;
    }

    public static void retainSpecialSections(LevelRenderer renderer) {
        try {
            if (frame == null || frame.camera == null || !frame.special && !frame.camera.zoneBounds.isBlockBox())
                ZoneSectionVisibility.clearDraw();
            else ZoneSectionVisibility.retain(renderer, frame.camera, !exteriorView, !frame.special);
            if (capturesScene()) expected = Stage.SOLID;
        } catch (RuntimeException | LinkageError failure) {
            Nexus.bridge().diagnostics.put("zoneMeshCheck", "unverified");
            fail(failure);
        }
    }

    public static boolean drawEnvironment() {
        // The world pass outlives the capture. Publishing the scene must not re-enable
        // later effects, and sky is drawn before the first terrain layer.
        return !renderingWorld || frame == null || frame.presents();
    }

    public static void beforeBackgroundEffects() {
        // Store the native background with the view that produced it. An active frame
        // must not mix the current clouds or precipitation with an older world.
        if (frame != null && !frame.presents() && opaqueCaptured) finishFrame();
    }

    static boolean draws(BlockPos origin) {
        return drawsColumn(frame, origin.getX(), origin.getY(), origin.getZ());
    }

    static boolean drawsColumn(ZoneFrameWire.RenderFrame frame, double x, double y, double z) {
        return frame == null || frame.presents() || (!frame.bounds.isBlockBox() ? frame.ownsScene(x, y, z)
            : drawsBoxSection(frame.sceneBounds(), frame.special, (int) x, (int) y, (int) z))
            || localPlot(frame, x, z);
    }

    private static boolean localPlot(ZoneFrameWire.RenderFrame view, double x, double z) {
        return view.special && MovingPlots.enabled()
            && MovingPlots.localColumn(Minecraft.getInstance().level, view.bounds, ZoneBounds.chunk(x), ZoneBounds.chunk(z));
    }

    private static boolean capturesScene() {
        return captureWorld && failedResource != frame.layout.resourceEpoch;
    }

    private static boolean reached(Stage stage) {
        if (expected == stage) return true;
        String missing = expected == Stage.CUTOUTS ? (cutout ? "CUTOUT_MIPPED" : mipped ? "CUTOUT" : "CUTOUT and CUTOUT_MIPPED")
            : expected.name();
        fail(new IllegalStateException("Missing native render stage " + missing + " before " + stage));
        return false;
    }

    private static boolean ownsScene(BlockPos position) {
        return frame.ownsScene(position.getX(), position.getY(), position.getZ())
            || localPlot(frame, position.getX(), position.getZ());
    }

    public static boolean actorSectionVisible(boolean compiled, BlockPos pos) {
        if (compiled || frame == null) return compiled;
        // This is the passenger's position, not its vehicle's. Only check mesh/residency
        // here; drawActor below decides ownership once for the whole mounted group.
        var client = Minecraft.getInstance();
        boolean playerHere = frame.bounds.isBlockBox() && client.player != null && client.player.blockPosition().equals(pos);
        return (frame.special || !frame.presents() || playerHere || ZoneWorld.hasRoaming())
            && ZoneSectionVisibility.residentActor(client.level, pos);
    }

    public static boolean drawActor(Entity entity) {
        if (frame == null) return true;
        // Vanilla has already handled the camera and perspective. The resident
        // player travels with the input owner, independently of the terrain mask.
        if (frame.bounds.isBlockBox() && entity == Minecraft.getInstance().player) return frame.presents();
        var root = entity.getRootVehicle();
        if (ModernTerrain.creature(root) && ZoneWorld.roaming(root.getId())) return true;
        return frame.bounds.isBlockBox() ? frame.ownsScene(root.getX(), root.getY(), root.getZ())
            || localPlot(frame, root.getX(), root.getZ()) : ownsScene(root.blockPosition());
    }

    public static boolean drawBlockActor(BlockEntity tile) {
        return !renderingWorld || tile.getLevel() != Minecraft.getInstance().level || ownsScene(tile.getBlockPos());
    }

    public static void beginActors() {
        if (!renderingWorld || !capturesScene() || !reached(Stage.ACTORS)) return;
        expected = Stage.END_ACTORS;
        if (frame.presents() || frame.bounds.isBlockBox()) return;
        try {
            actorDepth.begin(Minecraft.getInstance().getMainRenderTarget().frameBufferId, frame.camera, region);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    public static void endActors() {
        if (!renderingWorld || !capturesScene() || !reached(Stage.END_ACTORS)) return;
        expected = Stage.TRANSLUCENT;
        if (frame.presents() || frame.bounds.isBlockBox()) return;
        try {
            var client = Minecraft.getInstance();
            // Flush custom render types while their writes are still attributable to actors.
            client.renderBuffers().bufferSource().endBatch();
            actorDepth.end(client.getMainRenderTarget().frameBufferId, frame.camera);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    public static MultiBufferSource ownedActorBuffers(MultiBufferSource original, Entity actor) {
        return actor.getCommandSenderWorld() == Minecraft.getInstance().level ? ownedActorBuffers(original) : original;
    }

    public static MultiBufferSource ownedBlockActorBuffers(MultiBufferSource original, BlockEntity actor) {
        return actor.getLevel() != null && actor.getLevel() == Minecraft.getInstance().level ? ownedActorBuffers(original) : original;
    }

    private static MultiBufferSource ownedActorBuffers(MultiBufferSource original) {
        if (!renderingWorld || frame == null || !capturesScene() || opaqueCaptured) return original;
        if (ownedActors == null) ownedActors = new ZoneOwnedActors();
        return ownedActors.source(original);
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
        return frame == null || frame.ownsScene(x, y, z) || localPlot(frame, x, z);
    }

    static boolean particlePassReady() { return capturesScene() && capturingTransparency; }

    static void captureParticleBatch(Runnable draw) {
        if (!particlePassReady()) return;
        try {
            transparent.drawParticle(draw);
            collectedDraws++;
        } catch (RuntimeException | LinkageError failure) {
            failedDraw = true;
            Nexus.bridge().diagnostics.put("zoneParticleCaptureError", failure.toString());
        }
    }

    // The marker survives only if the backend actually executes the vanilla
    // section loop. Solid and cutout precede the first transparent layer.
    public static void sectionLayer() {
        if (renderingWorld && captureWorld) sectionBuffers = true;
    }

    public static void beforeLayer(RenderType layer) {
        if (!renderingWorld || !capturesScene()) return;
        drawingLayer = layer;
        if (layer == RenderType.solid() && expected == Stage.SOLID && (frame.special || frame.bounds.isBlockBox())) {
            try {
                boolean meshIncomplete = !ZoneSectionVisibility.ready();
                Nexus.bridge().diagnostics.put("zoneMeshCheck", meshIncomplete ? "partial" : "ready");
                if (meshIncomplete) Nexus.bridge().diagnostics.put("zoneScenePartialMeshes", ++missingSections);
            } catch (RuntimeException | LinkageError failure) {
                Nexus.bridge().diagnostics.put("zoneMeshCheck", "unverified");
                fail(failure);
                return;
            }
        }
        if (!translucent(layer)) return;
        if (opaqueCaptured) {
            if (capturingTransparency) {
                transparent.beginLayer();
                beginBatch(layer);
            }
            return;
        }
        if (layer != RenderType.translucent() || !reached(Stage.TRANSLUCENT)) return;
        try {
            var client = Minecraft.getInstance();
            var target = client.getMainRenderTarget();
            boolean active = frame.presents();
            if (!active && singleCapture == null) singleCapture = new ZoneOpaquePass();
            var frameSync = ZoneRenderSession.frames();
            long pinned = active && frameSync != null ? frameSync.peerInFlightSample(frame.camera.activeOwnerEpoch) : 0;
            if (active) {
                var sample = frameSync == null ? null : frameSync.sample(stamp.cameraSampleId());
                if (sample == null || sample.frame() != frame.camera) {
                    captureWorld = false;
                    ZoneFramePresenter.holdForPair(false);
                    return;
                }
                opaque = pairs.begin(sample, config.layoutRevision(), visiblePeer, region, pinned);
                pairs.pick(ZoneCrossInteraction.pick(client));
            } else opaque = singleCapture;
            client.renderBuffers().bufferSource().endBatch();
            boolean fabulous = Minecraft.useShaderTransparency();
            var items = !active && fabulous ? client.levelRenderer.getItemEntityTarget() : null;
            var models = ZoneModelGeometry.snapshot(frame.camera.liveBounds, frame.special, ZoneModelCapture::matches);
            // Block-box mounts already isolate native storage and suppress proxies at
            // the source. A projected world position cannot identify a moving draw.
            boolean independent = frame.bounds.isBlockBox();
            var range = active || independent ? null : actorDepth.range(target.frameBufferId, frame.camera, region);
            int modelDepth = range == null ? 0 : modelPass.draw(frame.camera, region, models, false, range.before(), false);
            opaque.capture(frame.camera, overlap, source(target), source(items), range, modelDepth, independent && !active);
            // Both endpoints collect against their own opaque depth. The common depth
            // only exists after both native captures with the same sample have completed.
            if (transparent == null) transparent = new ZoneTranslucentPass();
            int sheetsDepth = independent ? 0 : modelPass.draw(frame.camera, active ? visiblePeer : region, models, true, 0, sectionBuffers);
            beginTransparency(active, sheetsDepth);
            if (ownedActors != null && ownedActors.pending() > 0 && !flushActors(target, active, sheetsDepth)) {
                rejectBatch();
                return;
            }
            opaqueCaptured = true;
            Nexus.bridge().diagnostics.put("zoneOpaqueCameraSampleId", stamp.cameraSampleId());
            if (capturingTransparency) beginBatch(layer);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    private static void beginTransparency(boolean active, int sheetsDepth) {
        transparent.begin(frame.camera, active ? peerView : overlap, frame.special, opaque, true, frame.bounds.isBlockBox(), active);
        transparent.collectFragments(region, opaque.colorFramebuffer());
        transparent.modelDepth(sheetsDepth, modelPass);
        capturingTransparency = true;
    }

    private static boolean flushActors(com.mojang.blaze3d.pipeline.RenderTarget target, boolean active, int sheetsDepth) {
        if (batches == null) batches = new ZoneBatchCapture();
        boolean redirected = batches.redirect(target.frameBufferId, target.getDepthTextureId(), target.viewWidth, target.viewHeight);
        int pending = ownedActors.pending();
        collectedDraws = 0;
        failedDraw = false;
        try {
            ownedActors.flush();
            boolean direct = !failedDraw && collectedDraws == pending;
            // Actors are the first transparent contribution. If only part of a batch
            // could be observed, reset both collectors and use the whole native image.
            if (!direct && redirected && (collectedDraws != 0 || failedDraw)) beginTransparency(active, sheetsDepth);
            Nexus.bridge().diagnostics.put("zoneTranslucentActors", direct ? "draw" : "batch");
            return redirected ? batches.finish(transparent, active, true, direct) : direct;
        } finally {
            if (redirected) batches.restore();
        }
    }

    private static void beginBatch(RenderType layer) {
        if (sectionBuffers) return;
        try {
            if (batches == null) batches = new ZoneBatchCapture();
            var target = Minecraft.getInstance().getMainRenderTarget();
            if (!Minecraft.useShaderTransparency() && !batches.redirect(target.frameBufferId,
                    target.getDepthTextureId(), target.viewWidth, target.viewHeight)) {
                rejectBatch();
                return;
            }
            batchLayer = layer;
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    /** A moving space can issue its own native draws alongside the section loop.
     * The backend-wide batch already includes them when there is no section loop. */
    public static ZoneCameraMath.CameraFramePacket spaceCamera(RenderType layer) {
        if (!sectionBuffers || batchLayer != null || !particlePassReady() || !translucent(layer)) return null;
        flushSections();
        return particlePassReady() ? frame.camera : null;
    }

    public static void drawSpaceLayer(RenderType layer, ZoneCameraMath.ScissorRect area, Runnable draw) {
        if (area == null) { draw.run(); return; }
        var client = Minecraft.getInstance();
        var target = client.getMainRenderTarget();
        if (Minecraft.useShaderTransparency()) {
            var renderer = client.levelRenderer;
            target = layer == RenderType.tripwire() ? renderer.getWeatherTarget() : renderer.getTranslucentTarget();
        }
        if (batches == null) batches = new ZoneBatchCapture();
        boolean redirected = false;
        try {
            redirected = target != null && target.viewWidth == stamp.width() && target.viewHeight == stamp.height()
                && batches.redirect(target.frameBufferId, target.getDepthTextureId(), target.viewWidth, target.viewHeight, area);
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
        if (!redirected) {
            Nexus.bridge().diagnostics.put("zoneSpaceLayerError", "No matching native translucent target");
            rejectBatch();
            draw.run();
            return;
        }
        try {
            draw.run();
            try {
                if (batches.finish(transparent,frame.presents(),true,false)) {
                    Nexus.bridge().diagnostics.remove("zoneSpaceLayerError");
                    com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_LAYER_CAPTURE.hit();
                } else rejectBatch();
            } catch (RuntimeException | LinkageError failure) { fail(failure); }
        } finally { batches.restore(); }
    }

    private static void rejectBatch() {
        // Never publish an opaque-only frame as if it included the transparent
        // layer. The native image remains live and finishFrame rejects the pair.
        captureWorld = capturingTransparency = false;
        Nexus.bridge().diagnostics.put("zoneTerrainBackend", "external_framebuffer");
        if (frame != null && failedResource != frame.layout.resourceEpoch)
            Nexus.bridge().diagnostics.put("zoneSceneError", "Incomplete native translucent capture");
    }

    public static void afterLayer() {
        // A stage only counts after the original draw returned on this branch.
        var drawn = drawingLayer;
        drawingLayer = null;
        if (drawn != null && capturesScene()) {
            if (expected == Stage.SOLID && drawn == RenderType.solid()) expected = Stage.CUTOUTS;
            if (expected == Stage.CUTOUTS) {
                if (drawn == RenderType.cutout()) cutout = true;
                if (drawn == RenderType.cutoutMipped()) mipped = true;
                if (cutout && mipped) expected = Stage.ACTORS;
            }
            if (expected == Stage.TRANSLUCENT && drawn == RenderType.translucent()) expected = Stage.TRIPWIRE;
            if (expected == Stage.TRIPWIRE && drawn == RenderType.tripwire()) expected = Stage.COMPLETE;
        }
        if (transparent != null && transparent.discardSections())
            fail(new IllegalStateException("Native terrain shader cleanup did not flush transparent sections"));
        var layer = batchLayer;
        if (layer == null) return;
        batchLayer = null;
        try {
            if (Minecraft.useShaderTransparency()) {
                var renderer = Minecraft.getInstance().levelRenderer;
                var target = layer == RenderType.tripwire() ? renderer.getWeatherTarget() : renderer.getTranslucentTarget();
                if (target == null || target.getColorTextureId() <= 0 || target.getDepthTextureId() <= 0
                        || target.viewWidth != stamp.width() || target.viewHeight != stamp.height()) {
                    rejectBatch();
                    return;
                }
                batches.resolve(transparent, target.getColorTextureId(), target.getDepthTextureId(), false);
            } else if (!batches.finish(transparent, frame.presents())) {
                rejectBatch();
                return;
            }
            Nexus.bridge().diagnostics.put("zoneTerrainBackend", "native_batch");
        } catch (RuntimeException | LinkageError failure) { fail(failure); }
        finally { batches.restore(); }
    }

    static boolean capturesTerrain(RenderType layer, BlockPos section) {
        return particlePassReady() && translucent(layer) && (frame.bounds.isBlockBox()
            ? draws(frame.sceneBounds(), frame.special, section) || localPlot(frame, section.getX(), section.getZ()) : ownsScene(section));
    }

    static void queueSection(BlockPos section, com.mojang.blaze3d.vertex.VertexBuffer mesh) {
        transparent.queueSection(section, mesh);
    }

    public static void flushSections() {
        if (transparent == null) return;
        try { transparent.flushSections(); }
        catch (RuntimeException | LinkageError failure) { fail(failure); }
    }

    private static boolean translucent(RenderType layer) {
        return layer == RenderType.translucent() || layer == RenderType.tripwire();
    }

    private static void finishFrame() {
        if (sceneFinished) return;
        sceneFinished = true;
        try {
            if (!deferredCapture && (!capturesScene() || !reached(Stage.COMPLETE) || !opaqueCaptured)) {
                if (frame != null && frame.presents() && region != null) ZoneFramePresenter.rejectIncompleteScene();
                return;
            }
            if (!deferredCapture) Nexus.bridge().diagnostics.remove("zoneSceneError");
            if (!frame.presents()) {
                if (publisher == null) publisher = new ZoneFramePublisher();
                if (publisher.publish(stamp, region, opaque,
                        transparent, transparent.fragmentFramebuffer()))
                    Nexus.bridge().diagnostics.put("zoneFramePublished", stamp.cameraSampleId());
                return;
            }
            var target = Minecraft.getInstance().getMainRenderTarget();
            if (compositor == null) compositor = new ZoneMainComposite();
            var sync = ZoneRenderSession.frames();
            if (!deferredCapture) {
                pairs.capture(transparent.ownedEncoding(), transparent.fragmentFramebuffer(), transparent.drawnLayers());
            }
            presented = pairs.present(compositor, ZoneFramePresenter.transport(), sync, config,
                frame.camera, target.frameBufferId, !frame.special);
            if (presented == null) {
                presented = pairs.cover();
                if (presented != null) ZoneFramePresenter.coverLayout();
                else ZoneFramePresenter.holdForPair(pairs.stalled());
                return;
            }
            Stamp donor = new Stamp(presented);
            ZoneFramePresenter.countComposite(donor, config.backendName(),
                pairs.warped() ? "warped" : pairs.fresh() ? "new" : "reused", null);
            measureFrame();
            if (!pairs.warped()) Nexus.bridge().diagnostics.put("zoneOpaquePairSample", donor.cameraSampleId());
            Nexus.bridge().diagnostics.put("zoneCompositeMode", pairs.warped() ? "warped" : pairs.fresh() ? "paired" : "held_pair");
            Nexus.bridge().diagnostics.put("zoneComposedCameraSample", donor.cameraSampleId());
            Nexus.bridge().diagnostics.put("zoneComposedPlayerEpoch", donor.playerEpoch());
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            if (frame != null && frame.presents()) ZoneFramePresenter.rejectIncompleteScene();
        } finally {
            capturingTransparency = false;
            var transport = ZoneFramePresenter.transport();
            if (transport != null) transport.finishScene();
        }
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
        ZoneModelGeometry.reset();
        releaseBatches();
        releaseRetained();
        pairs.close();
        if (transparent != null) transparent.reload();
        failedResource = -1;
    }

    static void detach() {
        ZoneModelGeometry.reset();
        ZoneSectionVisibility.clear();
        missingSections = 0;
        ZoneParticleDraw.reset();
        release();
        config = null;
        failedResource = -1;
        begin(null);
    }

    private static void releaseBatches() {
        batchLayer = null;
        if (batches != null) batches.close();
        batches = null;
        actorDepth.close();
        modelPass.close();
        if (ownedActors != null) ownedActors.close();
        ownedActors = null;
    }

    private static void release() {
        releaseBatches();
        timer.close();
        pairs.close();
        if (singleCapture != null) singleCapture.close();
        singleCapture = opaque = null;
        if (transparent != null) {
            transparent.close();
            transparent = null;
        }
        publisher = null;
        presented = null;
        if (compositor != null) compositor.resetTargets();
    }

    static void closeCompositor() {
        // A deferred repeat can still hold a loan from the retiring peer.
        pairs.close();
        if (compositor != null) { compositor.close(); compositor = null; }
    }

    private ZoneRenderCapture() {}
}
