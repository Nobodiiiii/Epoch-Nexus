package com.nobodiiiii.nexus.box;

import java.util.Objects;

/** Stable wire format. Bits 0, 1–3, 4, 5–8 and 9–11 store presence, shape, opacity, light and capabilities. */
public record ProxyBlockFlags(Presence presence, CollisionShape collisionShape, boolean opaque,
                              int lightLevel, int capabilityMask) {
    public enum Presence { AIR, PROXY }
    public enum CollisionShape { EMPTY, FULL, SLAB_BOTTOM, SLAB_TOP, PASSABLE }
    public static final int CAP_ITEM = 1, CAP_FLUID = 2, CAP_ENERGY = 4;
    public static final ProxyBlockFlags AIR = new ProxyBlockFlags(Presence.AIR, CollisionShape.EMPTY, false, 0, 0);

    private static final CollisionShape[] SHAPES = CollisionShape.values();
    private static final int CAPABILITIES = CAP_ITEM | CAP_FLUID | CAP_ENERGY;

    public ProxyBlockFlags {
        Objects.requireNonNull(presence);
        Objects.requireNonNull(collisionShape);
        if (lightLevel < 0 || lightLevel > 15 || (capabilityMask & ~CAPABILITIES) != 0
            || presence == Presence.AIR && (collisionShape != CollisionShape.EMPTY || opaque || lightLevel != 0 || capabilityMask != 0))
            throw new IllegalArgumentException("无效占位方块状态");
    }

    public int pack() {
        return presence.ordinal() | (collisionShape.ordinal() << 1) | (opaque ? 1 << 4 : 0)
            | (lightLevel << 5) | (capabilityMask << 9);
    }

    public static ProxyBlockFlags unpack(int packed) {
        validatePacked(packed);
        return packed == 0 ? AIR : new ProxyBlockFlags(Presence.PROXY, SHAPES[(packed >>> 1) & 7],
            (packed & (1 << 4)) != 0, (packed >>> 5) & 15, packed >>> 9);
    }

    static void validatePacked(int packed) {
        if ((packed >>> 12) != 0 || ((packed >>> 1) & 7) >= SHAPES.length || (packed & 1) == 0 && packed != 0)
            throw new IllegalArgumentException("无效占位方块位图");
    }

    public boolean needsBlockEntity(boolean boundaryCell) { return boundaryCell && capabilityMask != 0; }
}
