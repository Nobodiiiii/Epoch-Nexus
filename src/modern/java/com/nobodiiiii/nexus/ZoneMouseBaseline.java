package com.nobodiiiii.nexus;

import com.mojang.blaze3d.Blaze3D;
import net.minecraft.client.MouseHandler;
import net.minecraft.util.SmoothDouble;

import java.lang.reflect.Field;

final class ZoneMouseBaseline {
    private static final Field X = field("xpos", "f_91507_"), Y = field("ypos", "f_91508_");
    private static final Field DX = field("accumulatedDX", "f_91516_"), DY = field("accumulatedDY", "f_91517_");
    private static final Field TIME = field(ModernPlatform.MOUSE_TIME, "f_91519_"), IGNORE = field("ignoreFirstMove", "f_91511_");
    private static final Field SX = field("smoothTurnX", "f_91514_"), SY = field("smoothTurnY", "f_91515_");
    private static final Field LEFT = field("isLeftPressed", "f_91504_"), RIGHT = field("isRightPressed", "f_91506_");
    private static final Field MIDDLE = field("isMiddlePressed", "f_91505_"), ACTIVE = field("activeButton", "f_91510_");
    private static final Field FAKE = field("fakeRightMouse", "f_91509_"), DEPTH = field("clickDepth", "f_91512_");
    private static final Field SCROLL = field(ModernPlatform.SCROLL_Y, "f_91518_"), PRESSED = field("mousePressedTime", "f_91513_");

    private static final Field HORIZONTAL = ModernPlatform.HORIZONTAL_SCROLL ? field("accumulatedScrollX", "") : null;

    private static Field field(String name, String srg) { return ZoneNativeMining.field(MouseHandler.class, name, srg); }

    static void align(MouseHandler mouse, double x, double y) {
        try {
            X.setDouble(mouse, x);
            Y.setDouble(mouse, y);
            DX.setDouble(mouse, 0);
            DY.setDouble(mouse, 0);
            TIME.setDouble(mouse, Blaze3D.getTime());
            IGNORE.setBoolean(mouse, false);
            ((SmoothDouble) SX.get(mouse)).reset();
            ((SmoothDouble) SY.get(mouse)).reset();
        } catch (IllegalAccessException failure) { throw new IllegalStateException("无法重置原生光标基准", failure); }
    }

    static void clearButtons(MouseHandler mouse) {
        try {
            LEFT.setBoolean(mouse, false);
            RIGHT.setBoolean(mouse, false);
            MIDDLE.setBoolean(mouse, false);
            ACTIVE.setInt(mouse, -1);
            FAKE.setInt(mouse, 0);
            DEPTH.setInt(mouse, 0);
            SCROLL.setDouble(mouse, 0);
            if (HORIZONTAL != null) HORIZONTAL.setDouble(mouse, 0);
            PRESSED.setDouble(mouse, 0);
        } catch (IllegalAccessException failure) { throw new IllegalStateException("无法清理原生鼠标按键状态", failure); }
    }

    private ZoneMouseBaseline() {}
}
