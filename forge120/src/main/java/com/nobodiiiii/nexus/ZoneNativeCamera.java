package com.nobodiiiii.nexus;

import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.EventPriority;
import org.joml.Matrix4f;
import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;

/** Adapts the 1.20.1 Forge camera events and the native world projection. */
public final class ZoneNativeCamera {
    static boolean vsync(net.minecraft.client.Minecraft client) { return client.options.enableVsync().get(); }

    static double relaySensitivity(net.minecraft.client.Minecraft client) {
        double value = client.options.sensitivity().get() * 0.6 + 0.2;
        return value * value * value * 8.0;
    }

    static int relayY(net.minecraft.client.Minecraft client) { return client.options.invertYMouse().get() ? -1 : 1; }

    static double relayScroll(net.minecraft.client.Minecraft client, double delta) {
        return (client.options.discreteMouseScroll().get() ? Math.signum(delta) : delta) * client.options.mouseWheelSensitivity().get();
    }

    static void register() {
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, (ViewportEvent.ComputeFov event) -> {
            if (event.usedConfiguredFov()) ZoneCameraClient.fieldOfView(event.getFOV());
        });
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, (ViewportEvent.ComputeCameraAngles event) -> {
            var frame = ZoneCameraClient.camera(event.getCamera(), event.getYaw(), event.getPitch(), event.getRoll(),
                (float) event.getPartialTick(), event.getRenderer().getDepthFar());
            if (frame == null) return;
            event.setYaw(frame.yaw);
            event.setPitch(frame.pitch);
            // Minecraft rotates the view matrix; the wire angle rotates the camera basis.
            event.setRoll(-frame.roll);
        });
    }

    public static Matrix4f projection(Matrix4f nativeProjection) {
        var camera = ZoneCameraClient.sharedCamera();
        if (camera != null && camera.transform != null) nativeProjection.set(camera.transform.projection());
        return nativeProjection;
    }

    // Border and selection geometry are part of the paired world. Scope their
    // matrices to the overlay draw; never mutate the input camera or the player.
    static void withView(com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket view, PoseStack pose, Runnable draw) {
        pose.pushPose();
        com.mojang.blaze3d.systems.RenderSystem.backupProjectionMatrix();
        try {
            com.mojang.blaze3d.systems.RenderSystem.setProjectionMatrix(
                new Matrix4f().set(view.transform.projection()), com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN);
            pose.last().pose().set(view.transform.view());
            pose.last().normal().set(view.transform.normal());
            draw.run();
        } finally {
            com.mojang.blaze3d.systems.RenderSystem.restoreProjectionMatrix();
            pose.popPose();
        }
    }

    public static void align(PoseStack pose, Matrix4f projection) {
        if (ZoneCameraClient.shouldPublishView()) {
            ZoneCameraClient.publishView(new ZoneViewTransform(projection.get(new float[16]),
                pose.last().pose().get(new float[16]), pose.last().normal().get(new float[9])));
            return;
        }
        alignObserver(pose);
    }

    private static void alignObserver(PoseStack pose) {
        var camera = ZoneCameraClient.sharedCamera();
        if (camera != null && camera.transform != null) {
            pose.last().pose().set(camera.transform.view());
            pose.last().normal().set(camera.transform.normal());
            com.mojang.blaze3d.systems.RenderSystem.setInverseViewRotationMatrix(
                new org.joml.Matrix3f(pose.last().normal()).invert());
        }
    }
}
