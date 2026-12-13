package com.nobodiiiii.nexus.zone;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.nobodiiiii.nexus.zone.ZoneRenderSchedule.Mode.*;

public final class ZoneRenderScheduleTest {
    private static final long MS = 1_000_000;

    public static void main(String[] args) {
        var time = new AtomicLong(1000 * MS);
        var schedule = new ZoneRenderSchedule(time::get);
        check(step(schedule, 1, 13, false, false).mode() == PREWARM_NEAR, "Far hold starts at the first quiet sample");
        time.addAndGet(499 * MS);
        check(step(schedule, 2, 13, false, false).mode() == PREWARM_NEAR, "Far hold must last 500 ms");
        time.addAndGet(MS);
        var idle = step(schedule, 3, 13, false, false);
        check(idle.mode() == IDLE_FAR, "Quiet view must reach IDLE_FAR");
        check(!idle.prepares() && !idle.hybrid(), "Idle gates world draws, composition and both pixel paths");
        check(step(schedule, 4, 10, false, false).mode() == IDLE_FAR, "Hysteresis retains idle between 8 and 12 blocks");
        check(step(schedule, 5, 10, true, false).mode() == PREWARM_NEAR, "Predicted projection wakes in the hysteresis band");
        time.addAndGet(600 * MS);
        check(step(schedule, 6, 100, false, true).mode() == PREWARM_NEAR, "Pending handoff inhibits idle");
        check(ZoneRenderSchedule.enterDistance(40, 250 * MS) == 18, "Fast movement increases entry radius");
        check(ZoneRenderSchedule.enterDistance(2, 250 * MS) == 8, "Minimum entry radius");

        var bounds = new ZoneBounds(0, 2, 0, 2, -64, 320);
        check(bounds.distanceToBoundary(16, 16) == 16 && bounds.distanceToBoundary(-2, 8) == 2, "Distances use the nearest actual exit or entry");
        check(bounds.distanceToBoundary(16, 319, 16) == 16, "Chunk columns have no vertical crossings");
        var boxes = ZoneBounds.union(java.util.List.of(ZoneBounds.blockBox(0, 0, 0, 31, 31, 31),
            ZoneBounds.blockBox(48, 64, 0, 63, 79, 15)));
        check(boxes.distanceToBoundary(16, 31, 16) == 1 && boxes.distanceToBoundary(16, -3, 16) == 3
            && boxes.distanceToBoundary(16, 34, 16) == 2 && boxes.distanceToBoundary(45, 60, 8) == 5,
            "Vertical crossings and distances in the gaps between separate boxes use actual faces");
        var parking = new ZoneRenderSchedule.WindowParking();
        parking.update(30, 0, 250 * MS, false, 0);
        parking.update(30, 0, 250 * MS, false, 499 * MS);
        check(!parking.parked(), "The outgoing window stays ready for a quick reversal");
        parking.update(30, 0, 250 * MS, false, 500 * MS);
        parking.update(10, 0, 250 * MS, false, 501 * MS);
        check(parking.parked(), "The hidden window stays parked in the hysteresis band");
        parking.update(10, 40, 250 * MS, false, 502 * MS);
        check(!parking.parked(), "Speed can wake the peer before the minimum radius");
        parking.update(30, 0, 250 * MS, false, 600 * MS);
        parking.update(30, 0, 250 * MS, false, 1100 * MS);
        check(parking.parked(), "A far peer can be hidden even while supplying visible pixels");
        parking.update(30, 0, 250 * MS, true, 1101 * MS);
        check(!parking.parked(), "A crossing prediction cancels parking immediately");
        var wide = view(bounds, 10, 16, 180, 128, 5);
        check(ZoneCameraMath.scissor(wide) != null && !ZoneCameraMath.entirelySpecial(wide), "Looking back from inside 2x2 still exposes the main world");
        var shortView = view(bounds, 11, 16, 180, 4, 5);
        check(ZoneCameraMath.entirelySpecial(shortView), "An actually contained short frustum can prove coverage");
        var away = view(bounds, 12, 16, 180, 20, 5, -12);
        check(ZoneCameraMath.scissor(away) == null && ZoneCameraMath.predictedOverlap(away, 16, 0), "Swept-frustum bound sees predicted entry");

        check(new ZoneFrameWire.Area(ZoneCameraMath.peerArea(wide, true)).width() == 640
            && ZoneCameraMath.peerArea(shortView, true) == null, "Special authority only draws an exterior peer when its frustum can see the exterior");
        check(ZoneCameraMath.peerArea(away, false) == null && ZoneCameraMath.peerArea(wide, false) != null,
            "Exterior authority only draws a special peer when its frustum intersects the zone");
        check(schedule.update(1, 0, 250 * MS, true, false, false).mode() == ACTIVE_HYBRID, "Visible peer starts supply immediately");
        check(step(schedule, 19, 1, false, false).mode() == PREWARM_NEAR, "An invisible peer parks world draws immediately");
        check(schedule.reset().mode() == PREWARM_NEAR, "Authority changes drop the previous frustum");
        var layout = new ZoneFrameWire.RenderLayout(4, 8, 640, 360);
        for (boolean special : new boolean[]{false, true}) {
            check(new ZoneFrameWire.RenderFrame(layout, bounds, 5, special, true, wide).presents()
                && !new ZoneFrameWire.RenderFrame(layout, bounds, 5, special, false, wide).presents(),
                "Presentation follows authority on either side");
        }
        check(new ZoneFrameWire.Area(0, 0, 3840, 2001).bytes(3) == 3840 * 2001 * 12, "One atomic scene uses three native planes");

        var posts = new AtomicInteger();
        var pacer = new ZoneRenderPacer(time::get, posts::incrementAndGet);
        pacer.waitFrame(20, seconds -> { throw new AssertionError("The first frame has no deadline"); });
        time.addAndGet(MS);
        long before = time.get();
        pacer.waitFrame(20, seconds -> {
            check(seconds > 0.04, "Original idle frame deadline must still be pending");
            time.addAndGet(MS);
            pacer.wake();
        });
        check(posts.get() == 1 && time.get() - before == MS, "Wake cuts the long wait short");
        pacer.wake();
        pacer.waitFrame(60, seconds -> { throw new AssertionError("Wake queued before entry cannot be lost"); });
        check(posts.get() == 2, "Each wake posts an event");
        pacer.stop();
        pacer.wake();
        check(posts.get() == 2, "A late camera message cannot wake GLFW after shutdown");
        System.out.println("PASS symmetric frustum supply, idle, prewarm and event wake pacing");
    }

    private static ZoneRenderSchedule.Decision step(ZoneRenderSchedule schedule, long sample, double distance, boolean future, boolean handoff) {
        return schedule.update(distance, 0, 250 * MS, false, future, handoff);
    }

    private static ZoneCameraMath.CameraFramePacket view(ZoneBounds bounds, long id, double x, float yaw, float far, long epoch) {
        return view(bounds, id, x, yaw, far, epoch, 16);
    }

    private static ZoneCameraMath.CameraFramePacket view(ZoneBounds bounds, long id, double x, float yaw, float far, long epoch, double z) {
        return new ZoneCameraMath.CameraFramePacket(id, new ZoneCameraMath.Vec3(x, 64, z), yaw, 0, 0, 70,
            .05f, far, 640, 360, 1, epoch, 4, 8, bounds);
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
