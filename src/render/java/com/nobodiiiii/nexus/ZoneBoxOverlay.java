package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.zone.ZoneBoxOutline;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep.Face;

/** Visible faces of the world-space border, in the order they blend over the completed world. */
final class ZoneBoxOverlay {
    static final double PADDING = 1 / 16.0, EDGE_WIDTH = 1 / 16.0;
    static final float FILL = .045f, PREVIEW_FILL = .11f;
    private static final Face[] FACES = Face.values();

    private ZoneBoxOverlay() {}

    interface Quads {
        void face(ZoneBoxOutline box, Face face, float red, float green, float blue, float alpha);
    }

    static int color(BlockBoxManifest.State state) {
        return switch (state) {
            case CREATING -> 0x59caff;
            case DEGRADED -> 0xff693f;
            case UNLOCKING -> 0xffc261;
            default -> 0x1fff40;
        };
    }

    static int previewColor(boolean valid) { return valid ? 0x6886c5 : 0xff5147; }

    static void draw(ZoneBoxOutline bounds, double x, double y, double z, int color, Face selected, float fill,
                     Quads out) {
        var wrap = bounds.around(y).inflate(PADDING);
        faces(wrap, x, y, z, color, selected, fill, 1, out);
        wrap.edgePrisms(EDGE_WIDTH * 1.5, edge -> faces(edge, x, y, z, color, null, .98f, .37f, out));
        wrap.edgePrisms(EDGE_WIDTH, edge -> faces(edge, x, y, z, color, null, 1, 1, out));
    }

    private static void faces(ZoneBoxOutline box, double x, double y, double z, int color, Face selected,
                              float alpha, float light, Quads out) {
        boolean inside = x >= box.minX() && x <= box.maxX() && y >= box.minY() && y <= box.maxY()
            && z >= box.minZ() && z <= box.maxZ();
        float r = (color >> 16 & 255) / 255f * light, g = (color >> 8 & 255) / 255f * light, b = (color & 255) / 255f * light;
        for (Face face : FACES)
            if (box.hasFace(face) && (face == selected || inside || outsideFace(box, x, y, z, face)))
                out.face(box, face, r, g, b, face == selected ? .25f : alpha);
    }

    private static boolean outsideFace(ZoneBoxOutline box, double x, double y, double z, Face face) {
        return switch (face) {
            case WEST -> x < box.minX();
            case EAST -> x > box.maxX();
            case DOWN -> y < box.minY();
            case UP -> y > box.maxY();
            case NORTH -> z < box.minZ();
            case SOUTH -> z > box.maxZ();
        };
    }
}
