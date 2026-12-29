package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.gpu.NativeGpuBridge;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderFrame;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.RenderLayout;
import com.nobodiiiii.nexus.zone.ZoneViewTransform;
import net.minecraft.client.Camera;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector4f;

/** Exercise the native 1.21 camera setters and the first accepted frame without a client window. */
final class NeoCameraAudit {
    private static final class Eye extends Camera {
        void pose(double x, double y, double z, float yaw, float pitch, float roll) {
            setRotation(yaw, pitch, roll);
            setPosition(x, y, z);
        }
        @Override public float getPartialTickTime() { return .625f; }
    }

    private static Matrix4f view(Camera eye) {
        return new Matrix4f().rotation(eye.rotation().conjugate(new Quaternionf()));
    }

    private static float pixel(Camera eye, Matrix4f projection) {
        var pos = eye.getPosition();
        var point = new Vector4f((float)(31.5 - pos.x), (float)(87.9 - pos.y), (float)(.5 - pos.z), 1);
        projection.transform(view(eye).transform(point));
        assert point.w > 0;
        return (1 + point.x / point.w) * 1920;
    }

    static void verify() throws Exception {
        var retry = new ZoneSectionVisibility.LandingRetry();
        var feet = new net.minecraft.core.BlockPos(-144,64,176);
        assert !retry.request(10, feet, 0);
        assert !retry.request(10, feet, 74_000_000L);
        assert retry.request(10, feet, 75_000_000L);
        assert !retry.request(10, feet, 76_000_000L);
        assert !retry.request(10, feet.below(16), 76_000_000L);
        assert retry.request(10, feet.below(16), 160_000_000L);
        assert retry.request(10, feet, 500_000_000L);
        assert !retry.request(12, feet, 1_000_000_000L);
        var session = ZoneCameraClient.class.getDeclaredField("session");
        var drawing = ZoneCameraClient.class.getDeclaredField("drawing");
        var constructor = ZoneCameraClient.class.getDeclaredConstructor(ZoneFrameSync.class, boolean.class);
        session.setAccessible(true);
        drawing.setAccessible(true);
        constructor.setAccessible(true);
        var previous = session.get(null);
        var previousFrame = drawing.get(null);
        var layout = new RenderLayout(7, 9, 3840, 2160);
        var bounds = ZoneBounds.blockBox(26, 82, -1, 37, 95, 10);
        long epoch = 2;
        try (var sync = new ZoneFrameSync(null)) {
            session.set(null, constructor.newInstance(sync, true));
            var eye = new Eye();
            var observer = new Eye();
            var waiting = new RenderFrame(layout, bounds, epoch, true, true, null);
            var config = new ZoneFrameSync.Config(layout, bounds, epoch, 1, null, 1, NativeGpuBridge.EXT);
            assert "waiting_for_arrival_view".equals(ZoneFramePresenter.handoffIssue(config, waiting, true, true));
            ZoneNativeInput.arm("peer", epoch, 4);
            ZoneNativeInput.expectArrival(epoch);
            drawing.set(null, waiting);
            ZoneNativeCamera.afterFov(70, eye, 768);
            assert !ZoneCameraClient.shouldPublishView() : "Received a camera before native arrival";
            ZoneNativeInput.cancelArrival();

            // The sender's local channel stamps frames. The destination tests both roles against the same packet.
            sync.configure(layout, bounds, epoch, false, null, 1, 0);
            float firstPixel = 0, lastPixel = 0;
            for (int step = 0; step < 17; step++) {
                drawing.set(null, waiting);
                ZoneCameraClient.fieldOfView(58); // An earlier pass cannot supply the world FOV.
                double x = 27.5 + .5 * step;
                eye.pose(x, 87.9, 10.5, 180, 3, -7);
                ZoneNativeCamera.afterSetup(eye);
                assert eye.getPosition().x == x : "Owner camera was overridden";
                double fov = 77.125 + step * .25;
                double retained = ZoneNativeCamera.afterFov(fov, eye, 768);
                assert retained == fov;
                assert ZoneCameraClient.shouldPublishView() : "No first world camera on arrival";
                var v = view(eye);
                var projection = new Matrix4f().perspective((float)Math.toRadians(fov), 16f/9, .05f, 768);
                var pose = new ZoneViewTransform(projection.get(new float[16]), v.get(new float[16]),
                    new Matrix3f(v).get(new float[9]));
                var packet = ZoneCameraClient.takeView(pose);
                assert packet != null && packet.fov == (float)fov && packet.partialTick == .625f && packet.roll == 7;
                assert !ZoneCameraClient.shouldPublishView() : "Stale camera survived publication";
                var published = sync.publish(packet, x, 86.28, 10.5, 5);
                assert published != null && published.cameraSampleId > 0 && config.matches(published);
                var ready = new RenderFrame(layout, bounds, epoch, true, true, published);
                drawing.set(null, ready);
                var culling = new Matrix4f().perspective((float)Math.toRadians(90), 16f/9, .05f, 768);
                assert ZoneNativeCamera.projection(new Matrix4f(culling)).equals(culling) : "Overrode owner culling FOV";
                assert ZoneFramePresenter.handoffIssue(config, ready, true, true) == null : "First view was refused";
                assert "waiting_for_landing_mesh".equals(ZoneFramePresenter.handoffIssue(config, ready, false, true));
                var stale = new ZoneFrameSync.Config(layout, bounds, epoch + 1, 1, null, 1, NativeGpuBridge.EXT);
                assert "waiting_for_arrival_view".equals(ZoneFramePresenter.handoffIssue(stale, ready, true, true));

                // Native setup finishes with the local spectator location, even after ComputeCameraAngles.
                drawing.set(null, new RenderFrame(layout, bounds, epoch, false, false, published));
                observer.pose(-46 + step, 65, 99, 13, 27, 0);
                ZoneNativeCamera.afterSetup(observer);
                ZoneNativeCamera.afterFov(90, observer, 512);
                assert !ZoneCameraClient.shouldPublishView() : "An observer published a second owner sample";
                assert observer.getPosition().equals(eye.getPosition()) && observer.getBlockPosition().equals(eye.getBlockPosition());
                assert observer.getLookVector().equals(eye.getLookVector()) && observer.getUpVector().equals(eye.getUpVector());
                assert observer.getRoll() == eye.getRoll() && observer.rotation().equals(eye.rotation());
                lastPixel = pixel(observer, ZoneNativeCamera.projection(new Matrix4f()));
                if (step == 0) firstPixel = lastPixel;
                assert Math.abs(lastPixel - pixel(eye, projection)) < .01 : "World marker moved relative to the terrain";
            }
            assert Math.abs(lastPixel - firstPixel) > 500 : "The projected marker stuck to the screen";
            drawing.set(null, null);
            observer.pose(3, 4, 5, 0, 0, 0);
            ZoneNativeCamera.afterSetup(observer);
            ZoneNativeCamera.afterFov(75, observer, 768);
            assert observer.getPosition().x == 3 && !ZoneCameraClient.shouldPublishView();
            System.out.println("PASS NeoForge observer world anchor across 17 poses and first arrival frame, roll, FOV and epoch guards");
        } finally {
            ZoneNativeInput.reset();
            session.set(null, previous);
            drawing.set(null, previousFrame);
        }
    }
}
