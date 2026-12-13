package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection.Action;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection.BlockPoint;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection.RayHit;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection.State;

public final class ZoneTunerSelectionTest {
    private static final Vec3 ZERO = new Vec3(0, 0, 0);
    private static final Vec3 FORWARD = new Vec3(0, 0, 1);

    public static void main(String[] args) {
        var selection = new ZoneTunerSelection();
        check(selection.state() == State.IDLE && selection.rightClick(false).action() == Action.REJECTED, "空白选区无点击目标");
        selection.aim(new Vec3(2, 2, 2), new Vec3(0, 0, 10), false, (start, end) -> {
            check(end.z - start.z == 75, "普通射线长度不受输入向量模长影响");
            return new RayHit(new BlockPoint(-3, 4, -2), Face.UP, false);
        });
        check(selection.rightClick(false).action() == Action.FIRST_SET && selection.firstPos().equals(new BlockPoint(-3, 5, -2)),
            "第一点选中不可替换方块垂直面外的格");
        point(selection, new BlockPoint(1, 319, 1200));
        check(!selection.preview().valid() && selection.preview().outline().maxZ() == 1201, "红色预览保留未裁缩的超限实际范围");
        var rejected = selection.rightClick(false);
        check(rejected.action() == Action.REJECTED && rejected.reason().contains("区块列") && selection.state() == State.FIRST_SET,
            "过大的第二角有中文原因且保留第一角");
        point(selection, new BlockPoint(-1, 320, -1));
        check(selection.rightClick(false).reason().contains("选区 Y"), "世界顶面之外的块不可选");
        point(selection, new BlockPoint(-1, 7, 1));
        check(selection.rightClick(false).action() == Action.LOCKED && selection.state() == State.LOCKED, "第二次锁定");
        var confirm = selection.rightClick(false);
        check(confirm.action() == Action.OPEN_CONFIRM_UI && confirm.draft().minX == -3 && confirm.draft().maxY == 8
            && confirm.draft().maxZ == 2 && selection.state() == State.LOCKED, "第三次返回不可变草稿");
        check(selection.rightClick(true).action() == Action.CLEARED && selection.firstPos() == null && selection.secondPos() == null
            && selection.draft() == null && selection.selectedFace() == null, "Shift 右键清空");

        selection.aim(new Vec3(-0.1, 8, 1), new Vec3(-2, 0, 0), true, null);
        check(selection.freeRange() == 10 && selection.selectedPos().equals(new BlockPoint(-11, 8, 1)), "自由点默认距离和负坐标 floor");
        check(selection.scroll(true, .6) && selection.freeRange() == 10, "小数滚轮累计");
        selection.scroll(true, .6);
        check(selection.freeRange() == 11, "累计满一个刻度才生效");
        selection.scroll(true, 150);
        check(selection.freeRange() == 100, "自由选点上限");
        selection.scroll(true, -150);
        check(selection.freeRange() == 1 && !selection.scroll(false, 1), "自由选点下限和 Ctrl 判定");
        selection.reset();
        check(selection.freeRange() == 10 && selection.state() == State.IDLE && selection.selectedPos() == null, "切换世界恢复默认值");

        var box = locked(new BlockPoint(0, 10, 0), new BlockPoint(2, 12, 2));
        face(box, Face.WEST, -4, 11, 1, 1, 0, 0);
        face(box, Face.EAST, 5, 11, 1, -1, 0, 0);
        face(box, Face.NORTH, 1, 11, -3, 0, 0, 1);
        face(box, Face.SOUTH, 1, 11, 4, 0, 0, -1);
        face(box, Face.DOWN, 1, 7, 1, 0, 1, 0);
        face(box, Face.UP, 1, 15, 1, 0, -1, 0);
        var preview = box.preview();
        var edges = new java.util.HashSet<java.util.List<ZoneBoxOutline.Point>>();
        preview.outline().edges((a, b) -> edges.add(java.util.List.of(a, b)));
        check(preview.face() == Face.UP && edges.size() == 12 && edges.stream().flatMap(java.util.List::stream).distinct().count() == 8,
            "预览只有十二条独立棱和八个角");
        for (int i = 0; i < 4; i++)
            check(preview.outline().corner(preview.outline().faceCorner(Face.UP, i)).y() == 13, "只高亮真实盒顶平面");
        check(box.scroll(true, .7) && box.draft().maxY == 13, "锁定后保留小数滚动");
        box.scroll(true, .7);
        check(box.draft().maxY == 12, "盒外正滚缩小上面");
        box.scroll(true, 10);
        check(box.draft().maxY == 11, "收缩至少保留一格");
        face(box, Face.UP, 1, 10.5, 1, 0, 1, 0);
        box.scroll(true, 1);
        check(box.draft().maxY == 12, "盒内选离开面且正滚外扩");
        face(box, Face.WEST, -4, 11, -.3, 1, 0, 0);
        box.aim(new Vec3(-30, 15, -30), new Vec3(-1, 0, 0), true, null);
        check(box.selectedFace() == null && box.scroll(true, 1) && !box.reason().isEmpty(), "空瞄不移动边");
        face(box, Face.WEST, -1, 11, -1, 1, 0, 1);
        face(box, Face.WEST, -1, 11, -1, 1.001, 0, 1);
        face(box, Face.NORTH, -1, 11, -1, 1.3, 0, 1);

        var limited = new ZoneTunerSelection(0, 12);
        point(limited, new BlockPoint(0, 10, 0));
        limited.rightClick(false);
        point(limited, new BlockPoint(0, 10, 0));
        check(limited.rightClick(false).action() == Action.LOCKED, "两角相同有效");
        face(limited, Face.UP, .5, 16, .5, 0, -1, 0);
        limited.scroll(true, -5);
        check(limited.draft().maxY == 12 && limited.reason().contains("选区 Y"), "扩张只移动到最后一个合法层");
        System.out.println("PASS 蓝图式调谐器三态、射线、六面拾取及限幅");
    }

    private static ZoneTunerSelection locked(BlockPoint first, BlockPoint second) {
        var selection = new ZoneTunerSelection();
        point(selection, first);
        selection.rightClick(false);
        point(selection, second);
        selection.rightClick(false);
        return selection;
    }

    private static void point(ZoneTunerSelection selection, BlockPoint point) {
        selection.aim(ZERO, FORWARD, false, (start, end) -> new RayHit(point, Face.WEST, false));
    }

    private static void face(ZoneTunerSelection selection, Face face, double x, double y, double z, double dx, double dy, double dz) {
        selection.aim(new Vec3(x, y, z), new Vec3(dx, dy, dz), true, null);
        check(selection.selectedFace() == face, "选择面 " + face + " 实际 " + selection.selectedFace());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
