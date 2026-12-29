package com.nobodiiiii.nexus.zone;

import java.util.List;
import java.util.UUID;
import com.nobodiiiii.nexus.bridge.ChunkKey;

import static com.nobodiiiii.nexus.zone.ZoneCameraMath.*;
import static com.nobodiiiii.nexus.zone.ZoneCrossingSweep.*;

public final class ZoneGeometryTest {
    public static void main(String[] args) {
        ZoneBounds zone = new ZoneBounds(-1, 0, -1, 0, -64, 320);
        check(ZoneBounds.chunk(-0.01) == -1 && ZoneBounds.chunk(-16.01) == -2, "负坐标向下取整");
        check(zone.owns(-16, -16) && !zone.owns(0, -16) && !zone.owns(-16, 0), "半开区间");
        check(crossings(zone, -32, -8, 16, -8).get(0).face == Face.WEST, "西侧");
        check(crossings(zone, 16, -8, -32, -8).get(0).face == Face.EAST, "东侧");
        check(crossings(zone, -8, -32, -8, 16).get(0).face == Face.NORTH, "北侧");
        check(crossings(zone, -8, 16, -8, -32).get(0).face == Face.SOUTH, "南侧");
        List<Crossing> diagonal = crossings(zone, -32, -32, 16, 16);
        check(diagonal.size() == 2 && diagonal.get(0).face == Face.WEST && diagonal.get(1).face == Face.EAST
            && diagonal.get(0).time == 1.0 / 3 && diagonal.get(1).time == 2.0 / 3, "角点同刻和高速连穿");
        check(crossings(zone, -20, -12, -12, -20).isEmpty(), "角点擦过");
        check(crossings(zone, 0, -32, 0, 16).isEmpty(), "沿排除边界贴边");
        check(crossings(zone, -16, -14, -16, -2).isEmpty(), "沿包含边界贴边");
        check(crossings(zone, -20, -8, -16, -8).get(0).time == 1, "包含面端点");
        check(crossings(zone, 4, -8, 0, -8).isEmpty(), "排除面端点");
        check(crossings(zone, 0, -8, -4, -8).get(0).time == 0, "从排除面进入");
        check(crossings(zone, -16, -8, -20, -8).get(0).time == 0, "从包含面退出");
        UUID player = UUID.randomUUID();
        UUID crossing = UUID.randomUUID();
        ZoneMotionSignal entry = ZoneMotionSignal.sweep(crossing, player, ZoneProtocol.MAIN, 3, 14, zone,
            new ZoneMotionSignal.Point(2, 70, 2), new ZoneMotionSignal.Point(-21, 65, -21));
        check(entry != null && zone.owns(entry.landing.x, entry.landing.z)
            && ZoneBounds.chunk(entry.landing.x) == -1 && ZoneBounds.chunk(entry.landing.z) == -1 && entry.remainder.x == -21,
            "同一次高速对角移动保留进入后的剩余轨迹");
        ZoneMotionSignal decodedMotion = ZoneMotionSignal.read(entry.json());
        check(decodedMotion.crossing.equals(crossing) && decodedMotion.remainder.json().equals(entry.remainder.json())
            && decodedMotion.newerThan(3, 13) && !decodedMotion.newerThan(3, 14), "越界事件保留代次、序号和剩余轨迹");
        check(ZoneMotionSignal.sweep(crossing, player, ZoneProtocol.MAIN, 3, 15, zone,
            new ZoneMotionSignal.Point(0, 70, -32), new ZoneMotionSignal.Point(0, 70, 16)) == null, "贴边样本不会触发原生越界事务");

        ZoneBounds box = new ZoneBounds(0, 1, 0, 1, 0, 16);
        CameraFramePacket camera = frame(box, 8, 8, -32, 0, 100);
        RayInterval ray = intersect(box, camera.position, camera.ray(400, 300));
        check(ray != null && ray.enter == 32 && ray.exit == 48, "中心射线视空间深度");
        check(classify(ray, 31) == TransparentLayer.A_NEAR && classify(ray, 32) == TransparentLayer.B
            && classify(ray, 48) == TransparentLayer.B && classify(ray, 49) == TransparentLayer.A_FAR, "透明分段顺序");
        CameraFramePacket inside = frame(box, 8, 8, 1, 0, 5);
        check(intersect(box, inside.position, inside.ray(400, 300)).enter == 0, "盒内相机进入深度");
        ScissorRect full = scissor(inside), rect = scissor(camera);
        check(full != null && full.left == 0 && full.right == 800 && full.top == 0 && full.bottom == 600, "视锥被时区包含");
        check(rect != null && rect.left == 325 && rect.right == 475 && rect.top == 225 && rect.bottom == 375, "投影裁剪像素范围");
        var edgeColumn = frame(box, -58, 8, -25, 0, 100);
        check(scissor(edgeColumn) == null && peerArea(edgeColumn, false) != null
            && visibleColumn(edgeColumn, new ChunkKey(0, 0)), "整列锚点离屏，探出的模型仍唤醒对端");
        check(peerArea(frame(box, -62, 8, -25, 0, 100), false) == null, "整列可视外扩有限，不常驻隐藏绘制");
        check(scissor(frame(box, 8, 8, -32, 180, 100)) == null, "背向视锥");
        check(scissor(frame(box, 8, 8, -32, 0, 10)) == null, "远平面外");
        check(scissor(frame(box, -1, 8, -0.001, -10, 100)) != null, "穿近裁面的盒仍可见");
        check(camera.matches(9, 4, 800, 600, 2) && !camera.matches(8, 4, 800, 600, 2), "相机采样 ID 对齐");
        check(linearDepth(0, 0.1, 100) == 0.1 && Double.isInfinite(linearDepth(1, 0.1, 100)), "线性深度背景");
        verifyRayProjection(new CameraFramePacket(9, camera.position, 12, 11, 3, 67, .05f, 512, 3840, 2001,
            0, 1, 4, 2, box));
        float n = .05f, f = 768;
        float[] perspective = {0.72f,0,0,0, 0,1.34f,0,0, -.12f,.2f,-(f+n)/(f-n),-1, 0,0,-2*f*n/(f-n),0};
        float[] shiftedView = {0,0,-1,0, 0,1,0,0, 1,0,0,0, -.2f,.07f,-.24f,1};
        var transform = new ZoneViewTransform(perspective, shiftedView, new float[]{0,0,-1, 0,1,0, 1,0,0});
        verifyRayProjection(new CameraFramePacket(9, camera.position, 90, 0, 0, 67, n, f, 3840, 2001,
            0, 1, 4, 2, box, transform));

        String special = ZoneProtocol.scope(UUID.randomUUID());
        ZoneProtocol.PlayerAuthority owner = ZoneProtocol.PlayerAuthority.ready(ZoneProtocol.MAIN, 1, -1);
        for (int i = 0; i < 20; i++) {
            double x = i % 2 == 0 ? 0.0000002 : -0.0000002;
            check(crossings(box, x, 8, -x, 8).size() == 1, "极短距离立即折返");
            UUID id = UUID.randomUUID();
            String next = owner.scope.equals(ZoneProtocol.MAIN) ? special : ZoneProtocol.MAIN;
            ZoneProtocol.PlayerAuthority fenced = owner.fence(id, next, i * 2);
            check(!fenced.accepts(owner.scope, owner.playerEpoch, i * 2 + 1), "输入围栏封住旧写权");
            ZoneProtocol.PlayerAuthority committed = fenced.prepare(id).commit(id);
            check(!committed.accepts(owner.scope, owner.playerEpoch, i * 2 + 1), "旧 playerEpoch 不可重放");
            check(committed.accepts(next, committed.playerEpoch, i * 2 + 1), "目标首次真实输入");
            owner = committed.resume(id, i * 2 + 1);
        }
        check(owner.playerEpoch == 21 && owner.scope.equals(ZoneProtocol.MAIN), "连续 20 次折返");
        check(ZoneTelemetry.elapsedMillis(200, 400, 10_000) == 20, "QPC 时间换算");
        var group = new ZoneBounds(List.of(new ChunkKey(0, 0), new ChunkKey(1, 0), new ChunkKey(4, 0)), 0, 16);
        check(crossings(group, 8, 8, 24, 8).isEmpty() && crossings(group, 24, 8, 8, 8).isEmpty(), "相邻列内部公共面不切权");
        check(crossings(group, 8, 8, 90, 8).size() == 3 && crossings(group, 90, 8, 8, 8).size() == 3,
            "跨出连续列后可再次进入独立列");
        check(group.rim().size() == 18 && !group.rim().contains(new ChunkKey(1, 0)) && !group.owns(48, 8), "仅加载所有外圈邻列");
        check(group.perimeter().size() == 10 && !group.corner(16, 0)
            && group.perimeter().stream().noneMatch(edge -> edge.x0 == 16 && edge.x1 == 16), "合并外框不含内部公共边");
        var leave = ZoneMotionSignal.sweep(UUID.randomUUID(), player, special, 1, 1, group,
            new ZoneMotionSignal.Point(24, 8, 8), new ZoneMotionSignal.Point(72, 8, 8));
        check(leave != null && !group.owns(leave.landing.x, leave.landing.z) && leave.remainder.x == 72,
            "越过两组的单个样本在主区间隙落地并保留余段");
        blockBoxes(group);
    }

    private static void blockBoxes(ZoneBounds columnsShape) {
        var box = ZoneBounds.blockBox(-1, 18, 20, -17, 15, 18);
        check(box.isBlockBox() && box.kind() == ZoneBounds.Kind.BLOCK_BOX && !columnsShape.isBlockBox(), "几何类型显式区分");
        check(box.minX == -17 && box.maxX == 0 && box.minY == 15 && box.maxY == 19 && box.minZ == 18 && box.maxZ == 21,
            "反向和负坐标选点包含两角");
        check(box.carrierColumns().equals(java.util.Set.of(new ChunkKey(-2, 1), new ChunkKey(-1, 1)))
            && box.carrierColumns() == box.columns(), "负坐标覆盖列");
        check(box.ownsBlock(-17, 15, 18) && box.contains(-.01, 18.99, 20.99)
            && !box.contains(-1, 19, 18) && !box.contains(0, 15, 18) && !box.contains(-1, 15, 21)
            && !box.contains(-1, Double.NaN, 18), "三个轴使用半开区间");
        check(box.classifyColumn(-2, 1) == ZoneBounds.RegionRelation.MIXED
            && box.classifySection(-1, 0, 1) == ZoneBounds.RegionRelation.MIXED
            && box.classifySection(-1, 1, 1) == ZoneBounds.RegionRelation.MIXED
            && box.classifySection(-1, 2, 1) == ZoneBounds.RegionRelation.OUTSIDE, "列内上下及 Section 边界分类");
        var full = ZoneBounds.blockBox(-16, -64, 0, -1, 319, 15);
        check(full.classifyColumn(-1, 0) == ZoneBounds.RegionRelation.INSIDE
            && full.classifySection(-1, -4, 0) == ZoneBounds.RegionRelation.INSIDE
            && full.classifySection(-1, 19, 0) == ZoneBounds.RegionRelation.INSIDE
            && full.classifySection(-1, 20, 0) == ZoneBounds.RegionRelation.OUTSIDE, "完整区段与最高最矮合法 Y");
        var single = ZoneBounds.blockBox(-17, -64, -1, -17, -64, -1);
        check(single.ownsBlock(-17, -64, -1) && !single.ownsBlock(-17, -63, -1) && single.carrierColumns().size() == 1,
            "负坐标单格薄盒");
        check(box.isBoundaryBlock(-17, 16, 19) && box.isBoundaryBlock(-18, 16, 19) && box.isBoundaryBlock(-5, 19, 19)
            && box.isBoundaryBlock(-5, 14, 19) && box.isBoundaryBlock(-5, 16, 17) && box.isBoundaryBlock(-5, 16, 21)
            && !box.isBoundaryBlock(-18, 14, 19) && !box.isBoundaryBlock(-5, 16, 19), "贴面内外各一格，排除仅角点相邻格");
        check(box.perimeter().stream().anyMatch(edge -> edge.x0 == -17 && edge.x1 == -17)
            && box.distanceToBoundary(-17, 19) == 0, "边框落在方块面而非列边");
        check(ZoneBounds.readGeometry(box.writeGeometry()).writeGeometry().equals(box.writeGeometry()), "方块盒 JSON 往返");
        check(ZoneBounds.readGeometry(columnsShape.writeGeometry()).writeGeometry().equals(columnsShape.writeGeometry())
            && !columnsShape.ownsBlock(48, 8, 8) && !columnsShape.ownsBlock(8, 16, 8), "区块列 JSON、洞与高度行为");
        rejected(() -> ZoneBounds.blockBox(0, -65, 0, 0, 0, 0), "Y 小于下限");
        rejected(() -> ZoneBounds.blockBox(0, 0, 0, 0, 320, 0), "Y 超过上限");
        rejected(() -> ZoneBounds.blockBox(0, 0, 0, Integer.MAX_VALUE, 0, 0), "max + 1 溢出");
        rejected(() -> ZoneBounds.blockBox(0, 0, 0, 1024, 0, 0), "超过 64 个载体列");
        rejected(() -> ZoneBounds.blockBox(0, -64, 0, 127, 319, 127), "未超过列数但体积超限");
        var bad = box.writeGeometry();
        bad.addProperty("maxX", -17);
        rejected(() -> ZoneBounds.readGeometry(bad), "空 JSON 盒");
        bad.addProperty("maxX", 1.5);
        rejected(() -> ZoneBounds.readGeometry(bad), "小数坐标");

        var prism = ZoneBounds.blockBox(6, 6, 6, 9, 7, 6);
        var camera = frame(prism, 8, 7, -26, 0, 100);
        var crop = scissor(camera);
        check(crop != null && crop.left == 381 && crop.right == 419 && crop.top == 290 && crop.bottom == 310,
            "用精确非正方体而非载体列计算裁区");
        var expanded = peerArea(camera, false);
        check(expanded != null && expanded.left < crop.left && expanded.right > crop.right
            && expanded.top < crop.top && expanded.bottom > crop.bottom
            && expanded == peerArea(camera, false) && crop == scissor(camera),
            "模型视域独立缓存，不能覆盖地形投影");
        var edge = frame(prism, -8, 7, -3, 0, 100);
        check(scissor(edge) == null && peerArea(edge, false) != null
            && visibleSection(edge, new ChunkKey(0, 0), 0) && !visibleSection(edge, new ChunkKey(0, 0), 16)
            && !prism.ownsBlock(5, 7, 6), "只扩展已有区段的可见模型，不扩展方块归属");
        check(peerArea(frame(prism, -13, 7, -3, 0, 100), false) == null
            && peerArea(frame(ZoneBounds.emptyBox(0, 0, 0), 0, 0, 0, 0, 100), false) == null,
            "完全离屏或无时区时不唤醒模型供应");
        var lookingIn = frame(prism, 8, 7, 6.25, 0, .5f);
        check(entirelySpecial(lookingIn) && peerArea(lookingIn, true) != null,
            "逻辑视锥在盒内但主端模型仍可伸入时，保持反向供帧");
        float near = .1f, far = 100;
        var nativeView = new ZoneViewTransform(
            new float[]{.75f,0,0,0, 0,1,0,0, 0,0,-(far+near)/(far-near),-1, 0,0,-2*far*near/(far-near),0},
            new float[]{1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1}, new float[]{1,0,0, 0,1,0, 0,0,1});
        var edgeCell = new CameraFramePacket(9, new Vec3(0, .5, 0), 180, 0, 0, 90, near, far, 800, 600, 0, 1, 4, 2,
            ZoneBounds.blockBox(14, 0, -10, 14, 0, -10), nativeView);
        var edgeClip = peerArea(edgeCell, false);
        check(scissor(edgeCell) == null && edgeClip != null && edgeClip.right == 800 && edgeClip.left > 0
            && edgeClip.top > 0 && edgeClip.bottom < 600, "原生投影只传输画面边缘越界区域，不退回整屏");
        var top = intersect(prism, new Vec3(8, 20, 6.5), new Vec3(0, -1, 0));
        var bottom = intersect(prism, new Vec3(8, 0, 6.5), new Vec3(0, 1, 0));
        check(top != null && bottom != null && top.enter == 12 && top.exit == 14 && bottom.enter == 6 && bottom.exit == 8,
            "俯视和仰视使用盒上下边界");
        check(intersect(prism, new Vec3(8, 7, 7.25), new Vec3(0, 1, 0)) == null
            && !visibleSection(camera, new ChunkKey(0, 0), 16), "射线与视锥排除同列盒外部分");
        check(entirelySpecial(frame(prism, 8, 7, 6.25, 0, .5f))
            && !entirelySpecial(frame(prism, 8, 7, 6.25, 0, 2)), "视锥是否完全在盒内");
        var layout = new ZoneFrameWire.RenderLayout(4, 2, 800, 600);
        var peer = new ZoneFrameWire.RenderFrame(layout, prism, 1, true, false, camera);
        check(peer.ownsScene(8, 7, 6.5) && !peer.ownsScene(8, 8, 6.5) && !peer.ownsScene(8, 7, 7.5), "帧独立判定三轴");
    }

    private static void rejected(Runnable action, String label) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(label);
    }

    private static CameraFramePacket frame(ZoneBounds zone, double x, double y, double z, float yaw, float far) {
        return new CameraFramePacket(9, new Vec3(x, y, z), yaw, 0, 0, 90, 0.1f, far, 800, 600, 0, 1, 4, 2, zone);
    }

    private static void verifyRayProjection(CameraFramePacket camera) {
        float[] projection = camera.rayProjection();
        for (double u : new double[]{.02, .49, .96}) for (double v : new double[]{.03, .46, .98}) {
            var ray = camera.ray(u * camera.width, (1 - v) * camera.height);
            for (double depth : new double[]{.07, 13, 211}) {
                var point = camera.eye().scaledAdd(ray, depth);
                var delta = point.scaledAdd(camera.eye(), -1);
                double z = projection[2] * delta.x + projection[5] * delta.y + projection[8] * delta.z;
                double x = projection[0] * delta.x + projection[3] * delta.y + projection[6] * delta.z;
                double y = projection[1] * delta.x + projection[4] * delta.y + projection[7] * delta.z;
                check(Math.abs(z / depth - 1) < 0.00001 && Math.abs(x / z - u) < 0.00001 && Math.abs(y / z - v) < 0.00001,
                    "相机射线的解析投影应复原像素和眼空间深度");
            }
        }
    }

    private static void check(boolean pass, String label) {
        if (!pass) throw new AssertionError(label);
    }
}
