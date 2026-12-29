package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.level.Level;

import java.lang.reflect.Field;

/** The camera and the observed player are distinct, including in third person. */
final class ZoneCameraClient {
    private static volatile ZoneCameraClient session;
    private static ZoneFrameWire.RenderFrame drawing;
    private static net.minecraft.client.player.LocalPlayer projectedEye;
    private static float nativeHeight,projectedHeight;
    private static float configuredFov;
    private record NativeCamera(ZoneCameraMath.Vec3 position, float yaw, float pitch, float roll, float partial, float far, float fov) {}
    private static NativeCamera nativeCamera;

    private final ZoneFrameSync sync;
    private final boolean special;

    private ZoneCameraClient(ZoneFrameSync sync, boolean special) {
        this.sync = sync;
        this.special = special;
    }

    static void begin(Minecraft client) {
        ZoneInputRouter.pump(client);
        drawing = null;
        nativeCamera = null;
        configuredFov = Float.NaN;
        if (!ZoneLocalSession.live() || client.level == null || !client.level.dimension().equals(Level.OVERWORLD)
            || !WorldAccess.zonePlayerAttached() && WorldAccess.zoneProjection() == null) {
            detach();
            return;
        }
        var sync = ZoneRenderSession.frames();
        var config = sync == null ? null : sync.config();
        if (config == null) {
            detach();
            return;
        }
        boolean special = WorldAccess.zoneProjection() != null;
        if (session != null && (session.special != special || session.sync != sync)) detach();
        if (WorldAccess.zoneRenderBlocked()) {
            ZoneRenderCapture.begin(null);
            return;
        }
        if (session == null) session = new ZoneCameraClient(sync, special);
        boolean owns = sync.ownsAuthority(config);
        var latest = sync.camera(config);
        ZoneModelGeometry.configure(config.gpu() && !config.bounds().isBlockBox() ? config.bounds() : null,
            special, ZoneSectionVisibility::refreshModelSection);
        ZoneFramePresenter.prepare(client, sync, config, special, latest);
        ZoneRenderCapture.configure(config);
        var sample = owns ? null : sync.viewSample(config);
        var shared = sample==null ? null : sample.frame();
        if (sample!=null) follow(client,sample,true);
        drawing = new ZoneFrameWire.RenderFrame(config.layout(), config.bounds(), config.epoch(), special, owns, shared);
        ZoneRenderCapture.begin(drawing);
        Nexus.bridge().diagnostics.remove("zoneCameraRelayError");
    }

    static void end() {
        restoreEye();
        if (drawing != null) ZoneRenderCapture.begin(null);
        drawing = null;
    }

    static void restoreEye() {
        if (projectedEye==null) return;
        // A native pose change during the tick takes precedence.
        if (projectedEye.getEyeHeight()==projectedHeight) ZoneNativeUse.Eye.set(projectedEye,nativeHeight);
        projectedEye=null;
    }

    /** Some native effects retain their target when created and sample it
     * again on the client tick. Keep only the non-controlling client replica
     * at the published feet. The server's tracking centre is independent. */
    static void observe(Minecraft mc,boolean start) {
        if (!WorldAccess.zoneObserver() || WorldAccess.zoneRenderBlocked()) return;
        var sync=ZoneRenderSession.frames();
        var config=sync==null ? null : sync.config();
        if (config!=null && !sync.ownsAuthority(config)) follow(mc,sync.viewSample(config),start);
    }

    private static void follow(Minecraft mc,ZoneFrameSync.Sample sample,boolean projectEye) {
        if (sample==null || sample.player()==null || !WorldAccess.zoneObserver() || !ZoneLocalSession.live()
                || ZoneNativeInput.pending() || ZoneCrossInteraction.proxyScreen() || ZoneNativeUse.dispatching()
                || mc.level==null || mc.level.dimension()!=Level.OVERWORLD || mc.player==null || Nexus.audioHeld()) return;
        var session=ZoneLocalSession.state();
        var state=session==null ? null : session.current();
        if (state==null || session.ownsAuthority(state) || state.epoch()!=sample.frame().activeOwnerEpoch) return;
        var player=mc.player;
        var view=sample.player();
        if (player.getX()!=sample.playerX() || player.getY()!=sample.playerY() || player.getZ()!=sample.playerZ())
            player.setPos(sample.playerX(),sample.playerY(),sample.playerZ());
        player.xOld=player.xo=view.oldX();
        player.yOld=player.yo=view.oldY();
        player.zOld=player.zo=view.oldZ();
        if (projectEye && player.getEyeHeight()!=view.eyeHeight()) {
            projectedEye=player;
            nativeHeight=player.getEyeHeight();
            projectedHeight=view.eyeHeight();
            ZoneNativeUse.Eye.set(player,projectedHeight);
        }
    }

    static void fieldOfView(double fov) {
        if (drawing != null && fov > 0 && fov < 180) configuredFov = (float) fov;
    }

    // Only the vanilla movement multiplier crosses the boundary. Fluid, camera effects and
    // modded projection changes are applied by the new renderer in their normal order.
    private static final class DynamicFov {
        static final Field PREVIOUS = ZoneNativeMining.field(GameRenderer.class, "oldFov", "f_109067_");
        static final Field CURRENT = ZoneNativeMining.field(GameRenderer.class, "fov", "f_109066_");
    }

    static float viewModifier(GameRenderer renderer, float partial) {
        try {
            float previous = DynamicFov.PREVIOUS.getFloat(renderer);
            return previous + partial * (DynamicFov.CURRENT.getFloat(renderer) - previous);
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    static void restoreModifier(GameRenderer renderer, float modifier) {
        if (!Float.isFinite(modifier)) modifier = 1;
        modifier = Math.max(.1f, Math.min(1.5f, modifier));
        try {
            DynamicFov.PREVIOUS.setFloat(renderer, modifier);
            DynamicFov.CURRENT.setFloat(renderer, modifier);
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
    }

    // Forge supplies its configured FOV before the angle event. NeoForge supplies
    // the final camera and the result of getFov together at the renderLevel call site.
    static ZoneCameraMath.CameraFramePacket camera(Camera camera, float yaw, float pitch, float roll, float partial, float far) {
        var frame = drawing;
        if (frame == null || session == null) return null;
        if (frame.camera != null) ModernPlatform.applyCamera(camera, frame.camera);
        else capture(camera, yaw, pitch, roll, partial, far, configuredFov);
        return frame.camera;
    }

    static void capture(Camera camera, float yaw, float pitch, float roll, float partial, float far, double fov) {
        var frame = drawing;
        if (frame == null || session == null || !frame.ownsAuthority || frame.camera != null
            || !ZoneNativeInput.readyToPresent(frame.playerEpoch) || !(fov > 0 && fov < 180)
            || !Float.isFinite(far) || far <= 0.05f) return;
        var position = camera.getPosition();
        nativeCamera = new NativeCamera(new ZoneCameraMath.Vec3(position.x, position.y, position.z),
            yaw, pitch, -roll, Math.max(0, Math.min(1, partial)), far, (float) fov);
    }

    static boolean shouldPublishView() { return nativeCamera != null; }

    static ZoneCameraMath.CameraFramePacket takeView(ZoneViewTransform transform) {
        var local = nativeCamera;
        nativeCamera = null;
        var frame = drawing;
        if (local == null || frame == null) return null;
        var layout = frame.layout;
        return new ZoneCameraMath.CameraFramePacket(0, local.position, local.yaw, local.pitch,
            local.roll, local.fov, 0.05f, local.far, layout.width, layout.height, local.partial,
            frame.playerEpoch, layout.resourceEpoch, layout.borderRevision, frame.bounds, transform);
    }

    static void publishView(ZoneViewTransform transform) {
        var packet = takeView(transform);
        if (packet == null) return;
        var frame = drawing;
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        var motion = player.getDeltaMovement();
        var published = session.sync.publish(packet,
            player.getX(), player.getY(), player.getZ(), (frame.bounds.isBlockBox() ? Math.hypot(Math.hypot(motion.x, motion.z), motion.y)
                : Math.hypot(motion.x, motion.z)) * 20,
            new ZoneFrameSync.PlayerView(player.xOld,player.yOld,player.zOld,player.getEyeHeight()),ZoneCameraClient::replaced);
        if (published == null) return;
        drawing = new ZoneFrameWire.RenderFrame(frame.layout, frame.bounds, frame.playerEpoch, frame.special, true, published);
        ZoneRenderCapture.begin(drawing);
    }

    static ZoneCameraMath.CameraFramePacket sharedCamera() { return drawing == null ? null : drawing.camera; }

    private static boolean replaced(long cell) {
        var level = Minecraft.getInstance().level;
        var pos = net.minecraft.core.BlockPos.of(cell);
        if (level == null || !level.hasChunkAt(pos)) return false;
        var state = level.getBlockState(pos);
        return !state.isAir() && !(state.getBlock() instanceof com.nobodiiiii.nexus.box.ZoneProxyBlock);
    }

    static ZoneFrameWire.RenderFrame renderFrame() { return drawing; }

    static void detach() {
        if (session != null) {
            session = null;
            ZoneRenderCapture.detach();
        }
        drawing = null;
    }
}
