package com.nobodiiiii.nexus;

import net.minecraft.client.Camera;
import org.joml.Matrix4f;
import com.mojang.blaze3d.vertex.PoseStack;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;

/** Binds the completed native pose and world projection to the same render pass. */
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

    // After publishing, the owner also has a camera packet. Its native culling projection
    // may deliberately be wider than the world projection (e.g. a changing FOV).
    private static CameraFramePacket observerView() {
        var frame = ZoneCameraClient.renderFrame();
        return frame == null || frame.ownsAuthority ? null : frame.camera;
    }

    // ComputeCameraAngles fires inside Camera.setup, before the native position and
    // third-person offsets are applied. Override only the completed observer pose.
    public static void afterSetup(Camera camera) {
        var shared = observerView();
        if (shared != null) ModernPlatform.applyCamera(camera, shared);
    }

    // Capture the actual world FOV after NeoForge and other listeners have adjusted it.
    // The hand pass has a different FOV and must never replace the world sample.
    public static double afterFov(double fov, Camera camera, float far) {
        ZoneCameraClient.capture(camera, camera.getYRot(), camera.getXRot(), camera.getRoll(),
            camera.getPartialTickTime(), far, fov);
        return fov;
    }

    public static Matrix4f projection(Matrix4f nativeProjection) {
        var camera = observerView();
        if (camera != null && camera.transform != null) nativeProjection.set(camera.transform.projection());
        return nativeProjection;
    }

    public static void align(Matrix4f view, Matrix4f culling, Matrix4f projection) {
        var pose = new PoseStack();
        pose.mulPose(view);
        align(pose, projection);
        view.set(pose.last().pose());
        projection(culling);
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

    static void align(PoseStack pose, Matrix4f projection) {
        if (ZoneCameraClient.shouldPublishView()) {
            ZoneCameraClient.publishView(new ZoneViewTransform(projection.get(new float[16]),
                pose.last().pose().get(new float[16]), pose.last().normal().get(new float[9])));
        } else {
            var camera = observerView();
            if (camera != null && camera.transform != null) {
                pose.last().pose().set(camera.transform.view());
                pose.last().normal().set(camera.transform.normal());
            }
        }
    }

    public static void finish(Matrix4f view, net.minecraft.client.DeltaTracker delta, net.minecraft.client.Camera camera) {
        var pose = new PoseStack();
        pose.mulPose(view);
        ZoneRenderCapture.endNativeWorld(pose, delta.getGameTimeDeltaPartialTick(false), camera);
    }
}
