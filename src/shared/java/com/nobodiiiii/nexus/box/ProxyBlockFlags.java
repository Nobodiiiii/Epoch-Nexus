package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import java.util.Objects;

/**
 * Twelve bits per cell in both migration palettes and live deltas. Keep the original
 * dry tags (1,3,5,7,9), opacity, emission and capability bits intact. Tags 10..14
 * carry the same shapes containing water. Tag 15 uses the five non-capability bits
 * for a liquid sample (water 1..9, lava 10..18). Native levels 8..15 share one falling state.
 */
public record ProxyBlockFlags(Presence presence, CollisionShape collisionShape, boolean opaque,
                              int lightLevel, int capabilityMask, Fluid fluid, int level) {
    public enum Presence { AIR, PROXY }
    public enum CollisionShape { EMPTY, FULL, SLAB_BOTTOM, SLAB_TOP, PASSABLE }
    public enum Fluid { NONE, WATERLOGGED, WATER, LAVA }
    public static final int CAP_ITEM = 1, CAP_FLUID = 2, CAP_ENERGY = 4;
    public static final ProxyBlockFlags AIR = new ProxyBlockFlags(Presence.AIR, CollisionShape.EMPTY, false, 0, 0);

    private static final CollisionShape[] SHAPES = CollisionShape.values();
    private static final int CAPABILITIES = CAP_ITEM | CAP_FLUID | CAP_ENERGY;
    private static final BoundaryTransferLedger.Kind[] KINDS = BoundaryTransferLedger.Kind.values();
    static final int ENABLED_PORTS = ports((kind, face) -> true, true);

    @FunctionalInterface
    public interface PortProbe {
        boolean present(BoundaryTransferLedger.Kind kind, int face);
    }

    /** A failed capability query says nothing about a different resource on the same face. */
    public static int ports(PortProbe probe, boolean perFace) {
        int mask = 0;
        for (var kind : KINDS) {
            if (!Features.port(kind)) continue;
            for (int face = -1; face <= 5; face++) {
                try {
                    if (!probe.present(kind, face)) continue;
                    mask |= 1 << (kind.ordinal() + (perFace ? 3 * (face+1) : 0));
                    if (!perFace) break;
                } catch (RuntimeException | LinkageError unavailable) {
                    com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.PORT_ERROR.hit();
                }
            }
        }
        return mask;
    }
    private static final int WET = 10, LIQUID = 15, LEVELS = 9;
    private static final ProxyBlockFlags[] LIQUIDS = new ProxyBlockFlags[2 * LEVELS];

    static {
        for (int i = 0; i < LIQUIDS.length; i++) {
            boolean lava = i >= LEVELS;
            LIQUIDS[i] = new ProxyBlockFlags(Presence.PROXY, CollisionShape.EMPTY, false, lava ? 15 : 0,
                0, lava ? Fluid.LAVA : Fluid.WATER, i % LEVELS);
        }
    }

    public ProxyBlockFlags(Presence presence, CollisionShape shape, boolean opaque, int light, int caps) {
        this(presence, shape, opaque, light, caps, Fluid.NONE, 0);
    }

    public static ProxyBlockFlags liquid(boolean lava, int level) {
        if (level < 0 || level > 15) throw new IllegalArgumentException("无效液位");
        return LIQUIDS[(lava ? LEVELS : 0) + Math.min(level, LEVELS - 1)];
    }

    public ProxyBlockFlags {
        Objects.requireNonNull(presence);
        Objects.requireNonNull(collisionShape);
        Objects.requireNonNull(fluid);
        boolean liquid = fluid == Fluid.WATER || fluid == Fluid.LAVA;
        if (level < 0 || level >= LEVELS || !liquid && level != 0
            || liquid && (collisionShape != CollisionShape.EMPTY || opaque
                || capabilityMask != 0 || lightLevel != (fluid == Fluid.LAVA ? 15 : 0)))
            throw new IllegalArgumentException("无效占位流体状态");
        if (lightLevel < 0 || lightLevel > 15 || (capabilityMask & ~CAPABILITIES) != 0
            || presence == Presence.AIR && (collisionShape != CollisionShape.EMPTY || opaque || lightLevel != 0
                || capabilityMask != 0 || fluid != Fluid.NONE))
            throw new IllegalArgumentException("无效占位方块状态");
    }

    /** Same five-bit liquid sample on the face projection and the immutable mesh page. */
    public int liquidSample() {
        return fluid == Fluid.WATER || fluid == Fluid.LAVA ? 1 + level + (fluid == Fluid.LAVA ? LEVELS : 0) : 0;
    }

    public static ProxyBlockFlags fromLiquidSample(int sample) {
        if (sample < 0 || sample > LIQUIDS.length) throw new IllegalArgumentException("Invalid liquid sample");
        return sample == 0 ? null : LIQUIDS[sample - 1];
    }

    public int pack() {
        int sample = liquidSample();
        if (sample != 0) return LIQUID | (sample << 4);
        int tag = fluid == Fluid.WATERLOGGED ? WET + collisionShape.ordinal()
            : presence.ordinal() | (collisionShape.ordinal() << 1);
        return tag | (opaque ? 1 << 4 : 0) | (lightLevel << 5) | (capabilityMask << 9);
    }

    public static ProxyBlockFlags unpack(int packed) {
        validatePacked(packed);
        if (packed == 0) return AIR;
        int tag = packed & 15;
        if (tag == LIQUID) return LIQUIDS[(packed >>> 4) - 1];
        return new ProxyBlockFlags(Presence.PROXY, SHAPES[tag >= WET ? tag - WET : tag >>> 1],
            (packed & (1 << 4)) != 0, (packed >>> 5) & 15, packed >>> 9,
            tag >= WET ? Fluid.WATERLOGGED : Fluid.NONE, 0);
    }

    static void validatePacked(int packed) {
        int tag = packed & 15;
        if ((packed >>> 12) != 0 || tag < WET && (tag & 1) == 0 && packed != 0
            || tag == LIQUID && ((packed >>> 4) == 0 || (packed >>> 4) > LIQUIDS.length))
            throw new IllegalArgumentException("无效占位方块位图");
    }

    public boolean needsBlockEntity(boolean boundaryCell) { return boundaryCell && capabilityMask != 0; }
}
