package com.nobodiiiii.nexus;

import com.mojang.math.Matrix4f;
import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import java.nio.FloatBuffer;
import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.EventPriority;

/** Adapts the 1.18.2 Forge camera events and the native world projection. */
public final class ZoneNativeCamera {
    static boolean vsync(net.minecraft.client.Minecraft client) { return client.options.enableVsync; }

    static double relaySensitivity(net.minecraft.client.Minecraft client) {
        double value = client.options.sensitivity * 0.6 + 0.2;
        return value * value * value * 8.0;
    }

    static int relayY(net.minecraft.client.Minecraft client) { return client.options.invertYMouse ? -1 : 1; }

    static double relayScroll(net.minecraft.client.Minecraft client, double delta) {
        return (client.options.discreteMouseScroll ? Math.signum(delta) : delta) * client.options.mouseWheelSensitivity;
    }

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, (EntityViewRenderEvent.FieldOfView event) -> {
            ZoneCameraClient.fieldOfView(event.getFOV());
        });
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, (EntityViewRenderEvent.CameraSetup event) -> {
            var frame = ZoneCameraClient.camera(event.getCamera(), event.getYaw(), event.getPitch(), event.getRoll(),
                (float) event.getPartialTicks(), event.getRenderer().getDepthFar());
            if (frame == null) return;
            event.setYaw(frame.yaw);
            event.setPitch(frame.pitch);
            // Minecraft rotates the view matrix; the wire angle rotates the camera basis.
            event.setRoll(-frame.roll);
        });
    }

    public static Matrix4f projection(Matrix4f nativeProjection) {
        var camera = ZoneCameraClient.sharedCamera();
        if (camera != null && camera.transform != null) nativeProjection.load(FloatBuffer.wrap(camera.transform.projection()));
        return nativeProjection;
    }

    // Border and selection geometry are part of the paired world. Scope their
    // matrices to the overlay draw; never mutate the input camera or the player.
    static void withView(com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket view, PoseStack pose, Runnable draw) {
        pose.pushPose();
        com.mojang.blaze3d.systems.RenderSystem.backupProjectionMatrix();
        try {
            var projection = new Matrix4f();
            projection.load(FloatBuffer.wrap(view.transform.projection()));
            com.mojang.blaze3d.systems.RenderSystem.setProjectionMatrix(projection);
            pose.last().pose().load(FloatBuffer.wrap(view.transform.view()));
            pose.last().normal().load(FloatBuffer.wrap(view.transform.normal()));
            draw.run();
        } finally {
            com.mojang.blaze3d.systems.RenderSystem.restoreProjectionMatrix();
            pose.popPose();
        }
    }

    public static void align(PoseStack pose, Matrix4f projection) {
        if (ZoneCameraClient.shouldPublishView()) {
            var projectionValues = new float[16];
            var view = new float[16];
            var normal = new float[9];
            projection.store(FloatBuffer.wrap(projectionValues));
            pose.last().pose().store(FloatBuffer.wrap(view));
            pose.last().normal().store(FloatBuffer.wrap(normal));
            ZoneCameraClient.publishView(new ZoneViewTransform(projectionValues, view, normal));
            return;
        }
        alignObserver(pose);
    }

    private static void alignObserver(PoseStack pose) {
        var camera = ZoneCameraClient.sharedCamera();
        if (camera != null && camera.transform != null) {
            pose.last().pose().load(FloatBuffer.wrap(camera.transform.view()));
            pose.last().normal().load(FloatBuffer.wrap(camera.transform.normal()));
            var inverse = pose.last().normal().copy();
            if (inverse.invert()) com.mojang.blaze3d.systems.RenderSystem.setInverseViewRotationMatrix(inverse);
        }
    }
}
