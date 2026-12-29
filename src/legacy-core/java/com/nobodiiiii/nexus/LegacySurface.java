package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.ZoneGpuFrames;
import com.nobodiiiii.nexus.gpu.ZoneGpuFrames.Lane;
import com.nobodiiiii.nexus.protocol.FrameLayout.ColorSpace;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Area;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.Stamp;

/** Render-thread handoff around the game's one native translucent terrain pass. */
final class LegacySurface implements AutoCloseable {
    private final ZoneFramePairs pairs = new ZoneFramePairs();
    private final ZoneOpaquePass opaque = new ZoneOpaquePass();
    private final ZoneActorDepth actorDepth = new ZoneActorDepth();
    private final ZoneModelPass modelPass = new ZoneModelPass();
    private final ZoneNativeTarget particles = new ZoneNativeTarget();
    private ZoneOpaquePass.Source particleLayer;
    private int particleTarget = -1;
    private final ZoneMainComposite compositor = new ZoneMainComposite();
    private final LegacyTranslucentPass terrain = new LegacyTranslucentPass();
    private final LegacySheets sheets = new LegacySheets();
    final ScreenOverlay screen = new ScreenOverlay();
    private Stamp submitted;
    private boolean restored;
    private boolean visited, covering;
    private Frame pending;
    private CameraFramePacket composedFrom;

    // A turn has to be covered by an entire matched view, including both edges.
    boolean holdDisplay(CameraFramePacket current) {
        return current != null && composedFrom == null && !covering;
    }

    CameraFramePacket presented() { return composedFrom; }
    // A layout transition can show the previous world without accepting it as a new pair.
    CameraFramePacket overlayCamera(CameraFramePacket live) {
        if (covering) return pairs.cover();
        return composedFrom != null ? composedFrom : live;
    }
    boolean covering() { return covering; }
    boolean warped() { return composedFrom != null && pairs.warped(); }
    boolean warpCurrent(ZoneFrameSync sync, ZoneFrameSync.Config config) { return pairs.warpCurrent(sync, config); }
    void pick(ZoneFramePairs.Pick pick) { pairs.pick(pick); }
    void swapped() {
        long age = pairs.swapped(composedFrom);
        if (age >= 0) ZoneRenderSession.diagnostic("zonePairSwapAgeMs", age / 1e6);
    }
    boolean permits(ZoneFramePairs.Pick pick) { return pairs.permits(pick); }
    boolean outlineMatches() { return pairs.outlineMatches(); }
    boolean showWait(com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry geometry) { return pairs.showWait(geometry); }

    private record Frame(ZoneGpuFrames gpu, ZoneFrameSync sync, ZoneFrameSync.Config layout,
                         CameraFramePacket camera, Stamp stamp, Area area, Area output, int target,
                         boolean special, ZoneOpaquePass base, boolean active) {}

    static int target() { return ZoneNativeTarget.target(); }
    boolean submitted(CameraFramePacket camera) { return submitted != null && submitted.equals(new Stamp(camera)); }

    void start() {
        abort();
        covering = false;
        restored = false;
        composedFrom = null;
        particleLayer = null;
        actorDepth.reset();
        visited = false;
    }

    void solidTerrain(CameraFramePacket camera, int nativeFbo, boolean active, boolean specialOwns) {
        // v3 never reprojects a SOLID backing. The legacy hook is kept for existing
        // loader transformations and can release the old view when the ROI disappears.
        if (active && !visited && ZoneExteriorView.coverage(camera, specialOwns) == null) releaseScene();
    }

    // The fixed-function renderer can still contain an old mesh during the
    // particle lifetime of a retired cell. Keep its depth provenance until it expires.
    private static boolean independent(CameraFramePacket camera) {
        return camera.zoneBounds.isBlockBox() && camera.zoneBounds == camera.liveBounds;
    }

    void beginActors(CameraFramePacket camera, boolean activeSpecial) {
        if (visited || submitted(camera) || independent(camera)) return;
        var plan = ZoneExteriorView.coverage(camera, activeSpecial);
        if (plan != null) actorDepth.begin(target(), camera, new Area(plan.capture()));
    }

    void endActors(CameraFramePacket camera) {
        if (!visited) actorDepth.end(target(), camera);
    }

    // Legacy draws debris before translucent terrain. Separate it from the opaque world so
    // only native particle writes can cross a retired boundary, never the old block mesh.
    void beginParticles(CameraFramePacket camera, boolean activeSpecial) {
        if (visited || camera.zoneBounds == camera.liveBounds || submitted(camera)) return;
        var plan = ZoneExteriorView.coverage(camera, activeSpecial);
        if (plan == null) return;
        Area area = new Area(plan.capture());
        int fbo = target();
        if (actorDepth.range(fbo, camera, area) == null) return;
        var layer = particles.snapshot(fbo, camera.width, camera.height, area, false);
        particleTarget = fbo;
        try {
            particles.clearColor();
            particleLayer = layer;
        } catch (RuntimeException | Error failure) {
            endParticles();
            throw failure;
        }
    }

    boolean capturingParticles() { return particleTarget >= 0; }

    void endParticles() {
        if (!capturingParticles()) return;
        org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER, particleTarget);
        particleTarget = -1;
    }

    boolean visited() { return visited; }
    boolean prepare(boolean box) { return compositor.prepare(box); }
    void releaseScene() { pairs.idle(); }
    boolean routingSections() { return terrain.routingSections(); }
    void section(int x, int y, int z) { terrain.section(x, y, z); }

    void begin(ZoneGpuFrames gpu, ZoneFrameSync sync, ZoneFrameSync.Config layout, CameraFramePacket camera,
               boolean active, boolean special) {
        begin(gpu, sync, layout, camera, active, special, new ZoneModelGeometry.Model[0]);
    }

    void begin(ZoneGpuFrames gpu, ZoneFrameSync sync, ZoneFrameSync.Config layout, CameraFramePacket camera,
               boolean active, boolean special, ZoneModelGeometry.Model[] models) {
        if (visited || !layout.matches(camera) || !layout.sameTransport(sync.config())) return;
        visited = true;
        Stamp stamp = new Stamp(camera);
        if (!active && stamp.equals(submitted)) return;
        var plan = sync.coverage(camera, layout.specialOwns());
        if (plan == null) { releaseScene(); return; }
        Area output = new Area(plan.visible());
        Area area = new Area(plan.capture());
        boolean independent = independent(camera);
        int fbo = target();
        if (active && sync.deferred(camera)) {
            pending = new Frame(gpu, sync, layout, camera, stamp, area, output, fbo, special, null, true);
            return;
        }
        long pinned = active ? sync.peerInFlightSample(camera.activeOwnerEpoch) : 0;
        var sample = active ? sync.sample(camera.cameraSampleId) : null;
        if (active && (sample == null || sample.frame() != camera)) return;
        ZoneOpaquePass base = active ? pairs.begin(sample, layout.layoutRevision(), output, area, pinned) : opaque;
        try (var ignored = LegacyGl.Alpha.suspend()) {
            var range = active || independent ? null : actorDepth.range(fbo, camera, area);
            int modelDepth = range == null ? 0 : modelPass.draw(camera, area, models, false, range.before(), false);
            // The legacy foreground replays its own translucent pass across the
            // whole window, including pixels outside the shared scene.
            Area nativeArea = active ? stamp.viewport() : area;
            base.capture(camera, plan.capture(), terrain.snapshot(fbo, camera, nativeArea), active ? null : particleLayer,
                range, modelDepth, independent && !active);
            terrain.modelDepth = independent ? 0 : modelPass.draw(camera, area, models, true, 0, false);
        }

        pending = new Frame(gpu, sync, layout, camera, stamp, area, output, fbo, special, base, active);
        terrain.begin(fbo, camera, active ? stamp.viewport() : area, special);
    }

    // Restore the game's target at the layer boundary. The completed native
    // background, particles and weather belong to that same sample at world end.
    void endLayers() {
        var frame = pending;
        if (frame == null || frame.base == null || restored) return;
        terrain.restore();
        restored = true;
        if (frame.active) try (var ignored = LegacyGl.Alpha.suspend()) {
            terrain.paint(screen, frame.target, frame.camera.width, frame.camera.height);
        }
    }

    boolean finish() {
        Frame frame = pending;
        if (frame == null) return false;
        endLayers();
        pending = null;
        CameraFramePacket camera = frame.camera;
        try (var ignored = LegacyGl.Alpha.suspend()) {
            if (!frame.layout.sameTransport(frame.sync.config())) return false;
            if (frame.base != null) sheets.pack(camera, terrain, frame.area, frame.base.layers);
            if (frame.active) {
                if (frame.base != null)
                    pairs.capture(independent(camera) || terrain.modelDepth != 0, 0);
                composedFrom = pairs.present(compositor, frame.gpu, frame.sync, frame.layout,
                    camera, frame.target, !frame.special);
                covering = pairs.cover() != null;
                return composedFrom != null;
            }
            var encoding = independent(camera) || terrain.modelDepth != 0
                ? ColorSpace.LINEAR_OWNED_DEPTH : ColorSpace.LINEAR;
            if (!frame.gpu.submit(Lane.SCENE, frame.stamp, frame.area, encoding,
                    new int[]{frame.base.colorFramebuffer(), frame.base.depthFramebuffer(), frame.base.layers.framebuffers[0], frame.base.layers.framebuffers[1],
                        0}, camera.width, camera.height)) return false;
            submitted = frame.stamp;
            return true;
        }
    }

    void abort() {
        endParticles();
        pending = null;
        terrain.restore();
    }

    boolean publishScreen(ZoneGpuFrames gpu, Stamp stamp) {
        return screen.publish(gpu, stamp);
    }

    boolean presentScreen(ZoneGpuFrames.Image image, int fbo) {
        try (var ignored = LegacyGl.Alpha.suspend()) {
            return screen.paintScreenTexture(image.texture(0),image.stamp().width(),image.stamp().height(),fbo);
        }
    }

    @Override public void close() {
        abort();
        composedFrom = null;
        compositor.close();
        pairs.close();
        opaque.close();
        actorDepth.close();
        modelPass.close();
        particles.close();
        terrain.close();
        sheets.close();
        screen.close();
        submitted = null;
    }
}
