package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;
import com.nobodiiiii.nexus.zone.ZoneTunerSelection.BlockPoint;

/** Half-open coordinates shared by the persistent box border and the selection preview. */
public record ZoneBoxOutline(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
                             boolean wholeColumn) {
    public record Point(double x, double y, double z) {}

    public ZoneBoxOutline(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        this(minX, minY, minZ, maxX, maxY, maxZ, false);
    }

    public static ZoneBoxOutline of(ZoneBounds bounds) {
        if (!bounds.isBlockBox()) throw new IllegalArgumentException("立体边框需要方块盒坐标");
        return new ZoneBoxOutline(bounds.minX, bounds.minY, bounds.minZ, bounds.maxX, bounds.maxY, bounds.maxZ, bounds.isChunkPart());
    }

    /** Keep the four sides within float precision around the camera, with no floor or ceiling. */
    public ZoneBoxOutline around(double cameraY) {
        return wholeColumn ? new ZoneBoxOutline(minX, cameraY - 4096, minZ, maxX, cameraY + 4096, maxZ, true) : this;
    }

    public boolean hasFace(Face face) {
        return !wholeColumn || face != Face.UP && face != Face.DOWN;
    }

    static ZoneBoxOutline between(BlockPoint a, BlockPoint b) {
        return new ZoneBoxOutline(Math.min(a.x(), b.x()), Math.min(a.y(), b.y()), Math.min(a.z(), b.z()),
            Math.max(a.x(), b.x()) + 1.0, Math.max(a.y(), b.y()) + 1.0, Math.max(a.z(), b.z()) + 1.0);
    }

    public Point corner(int index) {
        return new Point((index & 1) == 0 ? minX : maxX, (index & 2) == 0 ? minY : maxY, (index & 4) == 0 ? minZ : maxZ);
    }

    public void edges(java.util.function.BiConsumer<Point, Point> draw) {
        for (int i = 0; i < 8; i++) for (int axis = 1; axis <= 4; axis <<= 1)
            if ((!wholeColumn || axis == 2) && (i & axis) == 0) draw.accept(corner(i), corner(i | axis));
    }

    public ZoneBoxOutline inflate(double padding) {
        return new ZoneBoxOutline(minX - padding, minY - padding, minZ - padding,
            maxX + padding, maxY + padding, maxZ + padding, wholeColumn);
    }

    /** World-space strokes have the same width on both Forge versions and at every screen resolution. */
    public void edgePrisms(double width, java.util.function.Consumer<ZoneBoxOutline> draw) {
        edges((a, b) -> draw.accept(new ZoneBoxOutline(a.x - width / 2, a.y - width / 2, a.z - width / 2,
            b.x + width / 2, b.y + width / 2, b.z + width / 2)));
    }

    public int faceCorner(Face face, int index) {
        int first = index == 1 || index == 2 ? 1 : 0;
        int second = index >= 2 ? 1 : 0;
        return switch (face) {
            case WEST, EAST -> (face == Face.EAST ? 1 : 0) | first << 1 | second << 2;
            case DOWN, UP -> (face == Face.UP ? 2 : 0) | first | second << 2;
            case NORTH, SOUTH -> (face == Face.SOUTH ? 4 : 0) | first | second << 1;
        };
    }
}
