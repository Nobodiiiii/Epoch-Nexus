package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.client.entity.player.ClientPlayerEntity;
import net.minecraft.client.Minecraft;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraft.client.MainWindow;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.vector.Vector3d;

/** Override only the interpolated view during the observer render tick. */
final class LegacyView {
    private static ClientPlayerEntity projectedEye;
    private static float nativeHeight,projectedHeight;

    static void restoreEye() {
        if (projectedEye==null) return;
        if (projectedEye.getEyeHeight()==projectedHeight) LegacyHeldUse.Eye.set(projectedEye,nativeHeight);
        projectedEye=null;
    }

    static void observe(boolean start) {
        if (!WorldAccess.zoneObserver() || WorldAccess.zoneRenderBlocked()) return;
        ZoneFrameSync sync=ZoneRenderSession.frames();
        ZoneFrameSync.Config config=sync==null ? null : sync.config();
        if (config!=null && !sync.ownsAuthority(config)) follow(sync.viewSample(config),start);
    }

    private static void follow(ZoneFrameSync.Sample sample,boolean height) {
        LegacyWorld server=LegacyHooks.integrated();
        if (sample==null || sample.player()==null || server==null || !WorldAccess.zoneObserver()
                || !ZoneLocalSession.live() || server.interactions.busy() || LegacyHeldUse.dispatching()) return;
        Minecraft mc=server.runtime.mc;
        if (!LegacyBindings.inOverworld(mc) || mc.player==null) return;
        ZoneSessionState session=ZoneLocalSession.state();
        ZoneSessionState.State state=session==null ? null : session.current();
        if (state==null || session.ownsAuthority(state) || session.pausedByPeer()
                || state.epoch()!=sample.frame().activeOwnerEpoch) return;
        ClientPlayerEntity player=mc.player;
        if (player.getX()!=sample.playerX() || player.getY()!=sample.playerY() || player.getZ()!=sample.playerZ())
            player.setPos(sample.playerX(),sample.playerY(),sample.playerZ());
        LegacyBindings.projectBody(player,sample);
        if (height && player.getEyeHeight()!=sample.player().eyeHeight()) {
            projectedEye=player;
            nativeHeight=player.getEyeHeight();
            projectedHeight=sample.player().eyeHeight();
            LegacyHeldUse.Eye.set(player,projectedHeight);
        }
    }

    static ZoneWindowHandoff.ViewOptions viewOptions(Minecraft mc) {
        return new ZoneWindowHandoff.ViewOptions(mc.options.fov, mc.options.bobView, mc.options.fovEffectScale);
    }
    static void applyViewOptions(Minecraft mc, ZoneWindowHandoff.ViewOptions view) {
        mc.options.fov = view.fov();
        mc.options.bobView = view.bobView();
        mc.options.fovEffectScale = (float) view.fovEffectScale();
    }

    static void vsync(Minecraft mc, boolean hidden) {
        mc.getWindow().updateVsync(!hidden && mc.options.enableVsync);
    }
    static void limit(int fps) { com.mojang.blaze3d.systems.RenderSystem.limitDisplayFPS(fps); }

    private final Entity view;
    private final Vector3d position, previous, last;
    private final float yaw, pitch, oldYaw, oldPitch;

    LegacyView(Entity view) {
        this.view = view;
        position = view.position();
        previous = new Vector3d(view.xo,view.yo,view.zo);
        last = new Vector3d(view.xOld,view.yOld,view.zOld);
        yaw = view.yRot; pitch = view.xRot; oldYaw = view.yRotO; oldPitch = view.xRotO;
    }
    void apply(CameraFramePacket packet) {
        apply(packet.position.x,packet.position.y-view.getEyeHeight(),packet.position.z,packet.yaw,packet.pitch);
    }
    static LegacyView observer(Entity view,ZoneFrameSync.Sample sample) {
        follow(sample,true);
        return new LegacyView(view);
    }
    void apply(double x,double y,double z,float yaw,float pitch) {
        view.setPosRaw(x,y,z);
        view.xo = view.xOld = x;
        view.yo = view.yOld = y;
        view.zo = view.zOld = z;
        view.yRot = view.yRotO = yaw;
        view.xRot = view.xRotO = pitch;
    }
    void restore() {
        view.setPosRaw(position.x,position.y,position.z);
        view.xo = previous.x; view.yo = previous.y; view.zo = previous.z;
        view.xOld = last.x; view.yOld = last.y; view.zOld = last.z;
        view.yRot = yaw; view.xRot = pitch; view.yRotO = oldYaw; view.xRotO = oldPitch;
    }
    void listen(Minecraft mc, float partial) {
        mc.gameRenderer.getMainCamera().setup(mc.level,view,false,false,partial);
        mc.getSoundManager().updateSource(mc.gameRenderer.getMainCamera());
    }
    private static RenderWorldLastEvent rendering;
    static void world(RenderWorldLastEvent event) {
        rendering = event;
        try { LegacyRuntime.current.frames.world(event.getPartialTicks(),true); }
        finally { rendering = null; }
    }

    static void outlines(LegacyRuntime runtime, LegacyOutlines lines, BlockBoxManifest box,
                         ZoneTunerSelection.Preview preview, Entity view, float partial) {
        if (rendering == null) return;
        CameraFramePacket shown=runtime.frames.borderCamera();
        Vector3d camera=runtime.mc.gameRenderer.getMainCamera().getPosition();
        Vec3 origin=new Vec3(camera.x,camera.y,camera.z);
        float[] lens=LegacyNative.Camera.values(rendering.getProjectionMatrix());
        float[] model=LegacyNative.Camera.values(rendering.getMatrixStack().last().pose());
        Vec3 eye=origin.scaledAdd(LegacyFrames.transform(lens,model).eye(),1);
        if (shown!=null && shown.transform!=null) {
            origin=shown.position;
            eye=shown.eye();
            lens=shown.transform.projection();
            model=shown.transform.view();
        }
        lines.draw(box==null ? null : box.bounds(),box==null ? null : box.state(),preview,origin,eye,lens,model);
    }

    static UiGeometry geometry(Minecraft mc) {
        MainWindow window = mc.getWindow();
        int w = window.getWidth(), h = window.getHeight(), sw = window.getScreenWidth(), sh = window.getScreenHeight();
        if (w < 1 || h < 1 || sw < 1 || sh < 1) return null;
        return new UiGeometry(w,h,sw,sh,w,h,w,h,w,h,(float)w/sw,(float)h/sh,window.getGuiScale(),
            window.getGuiScaledWidth(),window.getGuiScaledHeight());
    }
}
