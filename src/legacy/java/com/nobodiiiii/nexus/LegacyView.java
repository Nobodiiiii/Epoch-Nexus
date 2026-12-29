package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.entity.Entity;
import org.lwjgl.opengl.GL11;

/** The observer tracks the view only while drawing. Native ticking and saved entity state use its original pose. */
final class LegacyView {
    static ZoneWindowHandoff.ViewOptions viewOptions(Minecraft mc) {
        // Before the slider existed, vanilla used the full movement effect. Inherited scaling runs in FOVUpdateEvent.
        return new ZoneWindowHandoff.ViewOptions(mc.gameSettings.fovSetting, mc.gameSettings.viewBobbing, 1);
    }
    static void applyViewOptions(Minecraft mc, ZoneWindowHandoff.ViewOptions view) {
        mc.gameSettings.fovSetting = (float) view.fov();
        mc.gameSettings.viewBobbing = view.bobView();
    }

    static void vsync(Minecraft mc, boolean hidden) {
        org.lwjgl.opengl.Display.setVSyncEnabled(!hidden && mc.gameSettings.enableVsync);
    }
    static void limit(int fps) { org.lwjgl.opengl.Display.sync(fps); }

    final Entity view;
    final double x,y,z,px,py,pz,lx,ly,lz;
    final float yaw,pitch,pyaw,ppitch;
    LegacyView(Entity v) {
        view = v;
        x=v.posX; y=v.posY; z=v.posZ;
        px=v.prevPosX; py=v.prevPosY; pz=v.prevPosZ;
        lx=v.lastTickPosX; ly=v.lastTickPosY; lz=v.lastTickPosZ;
        yaw=v.rotationYaw; pitch=v.rotationPitch; pyaw=v.prevRotationYaw; ppitch=v.prevRotationPitch;
    }
    void apply(CameraFramePacket packet) {
        apply(packet.position.x, packet.position.y, packet.position.z, packet.yaw, packet.pitch);
    }
    void apply(double x, double y, double z, float yaw, float pitch) {
        view.posX = view.prevPosX = view.lastTickPosX = x;
        view.posY = view.prevPosY = view.lastTickPosY = y - LegacyBindings.eyeOffset(view);
        view.posZ = view.prevPosZ = view.lastTickPosZ = z;
        view.rotationYaw = view.prevRotationYaw = yaw;
        view.rotationPitch = view.prevRotationPitch = pitch;
    }
    void restore() {
        view.posX=x; view.posY=y; view.posZ=z;
        view.prevPosX=px; view.prevPosY=py; view.prevPosZ=pz;
        view.lastTickPosX=lx; view.lastTickPosY=ly; view.lastTickPosZ=lz;
        view.rotationYaw=yaw; view.rotationPitch=pitch; view.prevRotationYaw=pyaw; view.prevRotationPitch=ppitch;
    }

    static void outlines(LegacyRuntime runtime, LegacyOutlines lines, BlockBoxManifest box,
                         ZoneTunerSelection.Preview preview, Entity view, float partial) {
        CameraFramePacket shown = runtime.frames.borderCamera();
        Vec3 origin, eye;
        float[] lens, model;
        if (shown != null && shown.transform != null) {
            origin = shown.position;
            eye = shown.eye();
            lens = shown.transform.projection();
            model = shown.transform.view();
        } else {
            // In a standalone world the native model-view still contains eye height and third-person offset.
            origin = new Vec3(view.lastTickPosX+(view.posX-view.lastTickPosX)*partial,
                view.lastTickPosY+(view.posY-view.lastTickPosY)*partial, view.lastTickPosZ+(view.posZ-view.lastTickPosZ)*partial);
            lens = runtime.frames.get(GL11.GL_PROJECTION_MATRIX);
            model = runtime.frames.get(GL11.GL_MODELVIEW_MATRIX);
            eye = origin.scaledAdd(LegacyFrames.transform(lens,model).eye(),1);
        }
        lines.draw(box == null ? null : box.bounds(), box == null ? null : box.state(), preview, origin, eye, lens, model,
            runtime.mc.gameSettings.renderDistanceChunks);
    }

    static UiGeometry geometry(Minecraft mc) {
        int w = mc.displayWidth, h = mc.displayHeight;
        if (w < 1 || h < 1) return null;
        ScaledResolution scaled = LegacyBindings.scale(mc);
        try {
            return new UiGeometry(w, h, w, h, w, h, w, h, w, h, 1, 1, scaled.getScaleFactor(),
                scaled.getScaledWidth(), scaled.getScaledHeight());
        } catch (IllegalArgumentException invalid) { return null; }
    }
}
