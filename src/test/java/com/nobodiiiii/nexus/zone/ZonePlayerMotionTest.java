package com.nobodiiiii.nexus.zone;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.ChunkKey;

import java.util.List;
import java.util.UUID;

import static com.nobodiiiii.nexus.zone.ZonePlayerMotion.*;

public final class ZonePlayerMotionTest {
    public static void main(String[] args) {
        var bounds = new ZoneBounds(List.of(new ChunkKey(1, 0)), -64, 320);
        String special = "zone:" + UUID.randomUUID();
        var mainPoint = new ZoneMotionSignal.Point(15.89, 70.0, 3.4);
        var specialPoint = new ZoneMotionSignal.Point(16.12, 70.21, 3.6);
        for (boolean entering : new boolean[]{true, false}) {
            var cut = ZoneMotionSignal.sweep(UUID.randomUUID(), UUID.randomUUID(), entering ? "main" : special,
                entering ? 1 : 2, 12, bounds, entering ? mainPoint : specialPoint, entering ? specialPoint : mainPoint);
            check(cut != null && bounds.owns(cut.landing.x, cut.landing.z) == entering, "双向边界落点");
            var speed = new ZonePlayerMotion(entering ? 0.229123497 : -0.229123497, entering ? 0.3338467 : -0.12783,
                0.19819363, entering ? 0 : 2.25f, entering ? "STANDING" : "FALL_FLYING",
                entering ? SPRINTING : FALL_FLYING | SHIFT);
            var snapshot = cut.landing.json();
            speed.write(snapshot);
            var restored = ZonePlayerMotion.read(snapshot, false);
            check(restored.vx == speed.vx && restored.vy == speed.vy && restored.vz == speed.vz && restored.fall == speed.fall
                && restored.flags == speed.flags && restored.pose.equals(speed.pose), "双向传递完整速度、下落距离和姿态");
        }
        var partial = new JsonObject();
        new ZonePlayerMotion(0, -0.02, 0, 1, "CROUCHING", 0).write(partial);
        partial.remove("movementFlags");
        var inferred = ZonePlayerMotion.read(partial, true);
        check(inferred.has(SHIFT) && inferred.has(FLYING) && !inferred.has(SPRINTING), "缺少移动标志时从当前姿态和飞行能力恢复");
        try {
            new ZonePlayerMotion(0, Double.NaN, 0, 0, "STANDING", 0);
            throw new AssertionError("非有限速度必须被拒绝");
        } catch (IllegalArgumentException expected) { }
        verticalCrossing(special);
    }

    private static void verticalCrossing(String special) {
        var box = ZoneBounds.blockBox(-1, 4, 7, -1, 4, 7);
        var falling = ZoneCrossingSweep.crossings(box, -.5, 6, 7.5, -.5, 3, 7.5);
        check(falling.size() == 2 && falling.get(0).entering && falling.get(0).face == ZoneCrossingSweep.Face.UP
            && falling.get(0).y == 5 && falling.get(1).face == ZoneCrossingSweep.Face.DOWN && falling.get(1).y == 4,
            "一次下落穿过单格盒的顶和底");
        check(ZoneCrossingSweep.crossings(box, -.5, 5, 7.25, -.5, 5, 7.75).isEmpty(), "站在 maxY 顶板横移不切换");
        check(ZoneCrossingSweep.crossings(box, -.5, 5, 7.5, -.5, 4.5, 7.5).get(0).time == 0,
            "从排除的顶面下落立刻进入");
        check(ZoneCrossingSweep.crossings(box, -.5, 6, 7.5, -.5, 5, 7.5).isEmpty(), "仅落到排除的顶面不进入");
        UUID id = UUID.randomUUID(), player = UUID.randomUUID();
        var top = new ZoneMotionSignal.Point(-.5, 9, 7.5);
        var inside = new ZoneMotionSignal.Point(-.5, 4.5, 7.5);
        var below = new ZoneMotionSignal.Point(-.5, 3, 7.5);
        var down = ZoneMotionSignal.sweep(id, player, "main", 1, 0, box, top, below);
        check(down != null && box.contains(down.landing.x, down.landing.y, down.landing.z)
            && down.remainder == below, "高速下落在盒内落地并保留余量");
        check(ZoneMotionSignal.sweep(id, player, special, 2, 1, box, down.landing, below).landing == below, "余量从底面退出");
        check(ZoneMotionSignal.sweep(id, player, special, 2, 1, box, inside, top).landing == top, "从顶面向上退出");
        check(ZoneCrossingSweep.crossings(box, -.5, 3, 7.5, -.5, 4.5, 7.5).get(0).face == ZoneCrossingSweep.Face.DOWN,
            "从底部进入");
        var corner = ZoneCrossingSweep.crossings(box, -2, 3, 6, 1, 6, 9);
        check(corner.size() == 2 && corner.get(0).face == ZoneCrossingSweep.Face.WEST
            && corner.get(0).time == 1.0 / 3 && corner.get(1).face == ZoneCrossingSweep.Face.EAST, "三个面同时命中时仅生成一个切换");
        check(ZoneCrossingSweep.crossings(box, -2, 4.5, 8, 0, 4.5, 6).isEmpty(), "只触碰棱角不切换");
        check(ZoneCrossingSweep.crossings(box, -2, 4.5, 7.5, -.5, 4.5, 7.5).get(0).face == ZoneCrossingSweep.Face.WEST
            && ZoneCrossingSweep.crossings(box, 1, 4.5, 7.5, -.5, 4.5, 7.5).get(0).face == ZoneCrossingSweep.Face.EAST
            && ZoneCrossingSweep.crossings(box, -.5, 4.5, 6, -.5, 4.5, 7.5).get(0).face == ZoneCrossingSweep.Face.NORTH
            && ZoneCrossingSweep.crossings(box, -.5, 4.5, 9, -.5, 4.5, 7.5).get(0).face == ZoneCrossingSweep.Face.SOUTH,
            "盒四侧均可越界");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
