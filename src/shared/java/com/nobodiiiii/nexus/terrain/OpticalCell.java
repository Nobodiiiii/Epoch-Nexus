package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.box.ProxyBlockFlags;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Immutable public optical and mesh properties of one block cell. The upper bits
 * affect liquid tessellation only, never sky height or light propagation.
 */
public final class OpticalCell {
    public static final int SOLID_RENDER = 1 << 8;
    public static final int VIEW_BLOCKING = 1 << 9;
    public static final int EMISSIVE_RENDERING = 1 << 10;
    public static final int USE_SHAPE_OCCLUSION = 1 << 11;
    public static final int FULL_OCCLUSION = 1 << 12;
    private static final int SHADE_SHIFT = 13;
    private static final int SHADE_MASK = 255 << SHADE_SHIFT;
    private static final int UNAVAILABLE_BIT = 1 << 21;
    private static final int LIGHT_BITS = 255 | USE_SHAPE_OCCLUSION | FULL_OCCLUSION | UNAVAILABLE_BIT;
    private static final int SKY_BITS = 15 | USE_SHAPE_OCCLUSION | FULL_OCCLUSION | UNAVAILABLE_BIT;
    private static final int LIQUID_SHIFT = 22;
    private static final int SOLID_DIFFERS = 1 << 27;
    private static final int OPTICS_MASK = (1 << LIQUID_SHIFT) - 1;
    private static final int VALID_MASK = (1 << 28) - 1;

    /** Transparent, non-emitting, non-occluding, non-solid air (shadeBrightness = 1.0f). */
    public static final OpticalCell AIR = new OpticalCell(0, TerrainCell.EMPTY);
    /** Standard full opaque solid cube (opacity=15, emission=0, solid, viewBlocking, shade=0.2f). */
    public static final OpticalCell OPAQUE_SOLID = new OpticalCell(
        15 | SOLID_RENDER | VIEW_BLOCKING | (204 << SHADE_SHIFT), TerrainCell.EMPTY);
    /** Explicit unavailable marker when an optical property cannot be represented or sampled. */
    public static final OpticalCell UNAVAILABLE = new OpticalCell(UNAVAILABLE_BIT, TerrainCell.EMPTY);

    private final int packed;
    private final List<TerrainCell.Box> occlusion;
    private final int hash;

    private OpticalCell(int packed, List<TerrainCell.Box> occlusion) {
        this.packed = packed;
        this.occlusion = occlusion;
        this.hash = 31 * packed + occlusion.hashCode();
    }

    public static OpticalCell of(int opacity, int emission, boolean solidRender, boolean viewBlocking,
                                 boolean emissiveRendering, float shadeBrightness,
                                 boolean useShapeOcclusion, List<TerrainCell.Box> occlusion) {
        return of(opacity, emission, solidRender, viewBlocking, emissiveRendering, shadeBrightness,
            useShapeOcclusion, occlusion, solidRender, null);
    }

    public static OpticalCell of(int opacity, int emission, boolean solidRender, boolean viewBlocking,
                                 boolean emissiveRendering, float shadeBrightness,
                                 boolean useShapeOcclusion, List<TerrainCell.Box> occlusion,
                                 boolean solid, ProxyBlockFlags liquid) {
        int op = Math.max(0, Math.min(15, opacity));
        int em = Math.max(0, Math.min(15, emission));
        float clampedShade = Float.isFinite(shadeBrightness) ? Math.max(0f, Math.min(1f, shadeBrightness)) : 1f;
        int shadeDark = Math.round((1f - clampedShade) * 255f) & 255;
        int bits = op | (em << 4)
            | (solidRender ? SOLID_RENDER : 0)
            | (viewBlocking ? VIEW_BLOCKING : 0)
            | (emissiveRendering ? EMISSIVE_RENDERING : 0)
            | (shadeDark << SHADE_SHIFT)
            | (solid != solidRender ? SOLID_DIFFERS : 0)
            | (liquid == null ? 0 : liquid.liquidSample() << LIQUID_SHIFT);
        List<TerrainCell.Box> shape = TerrainCell.EMPTY;
        if (useShapeOcclusion && occlusion != null && !occlusion.isEmpty()) {
            if (occlusion.size() > TerrainCell.MAX_BOXES) return UNAVAILABLE;
            bits |= USE_SHAPE_OCCLUSION;
            if (occlusion.equals(TerrainCell.FULL)) {
                bits |= FULL_OCCLUSION;
                shape = TerrainCell.FULL;
            } else {
                shape = List.copyOf(occlusion);
            }
        }
        if (bits == 0) return AIR;
        if (bits == OPAQUE_SOLID.packed && shape.isEmpty()) return OPAQUE_SOLID;
        return new OpticalCell(bits, shape);
    }

    public int packed() { return packed; }
    public int opacity() { return packed & 15; }
    public int emission() { return (packed >>> 4) & 15; }
    public boolean solidRender() { return (packed & SOLID_RENDER) != 0; }
    public boolean solid() { return solidRender() != ((packed & SOLID_DIFFERS) != 0); }
    public ProxyBlockFlags liquid() { return ProxyBlockFlags.fromLiquidSample((packed >>> LIQUID_SHIFT) & 31); }
    boolean sameOptics(OpticalCell other) {
        return ((packed ^ other.packed) & OPTICS_MASK) == 0 && occlusion.equals(other.occlusion);
    }
    public boolean viewBlocking() { return (packed & VIEW_BLOCKING) != 0; }
    public boolean emissiveRendering() { return (packed & EMISSIVE_RENDERING) != 0; }
    public boolean useShapeOcclusion() { return (packed & USE_SHAPE_OCCLUSION) != 0; }
    public boolean fullOcclusion() { return (packed & FULL_OCCLUSION) != 0; }
    public float shadeBrightness() { return 1f - (((packed >>> SHADE_SHIFT) & 255) / 255f); }
    public List<TerrainCell.Box> occlusion() { return occlusion; }

    public boolean isAir() { return this == AIR; }
    public boolean isUnavailable() { return (packed & UNAVAILABLE_BIT) != 0; }
    public boolean hasLight() { return !isUnavailable() && (packed & LIGHT_BITS) != 0; }
    public boolean blocksSky() { return !isUnavailable() && (packed & SKY_BITS) != 0; }

    public boolean lightDiffers(OpticalCell other) {
        if (this == other) return false;
        if (((packed ^ other.packed) & LIGHT_BITS) != 0) return true;
        return useShapeOcclusion() && !occlusion.equals(other.occlusion);
    }

    public boolean skyDiffers(OpticalCell other) {
        if (this == other) return false;
        if (((packed ^ other.packed) & SKY_BITS) != 0) return true;
        return useShapeOcclusion() && !occlusion.equals(other.occlusion);
    }

    int weight() {
        return 8 + (useShapeOcclusion() && !fullOcclusion() ? 24 * occlusion.size() : 0);
    }

    void write(DataOutputStream out) throws IOException {
        out.writeInt(packed);
        if (useShapeOcclusion() && !fullOcclusion() && !isUnavailable()) TerrainWire.shape(out, occlusion);
    }

    static OpticalCell read(DataInputStream in) throws IOException {
        int bits = in.readInt();
        if ((bits & ~VALID_MASK) != 0) throw new IOException("Invalid optical flags");
        ProxyBlockFlags.fromLiquidSample((bits >>> LIQUID_SHIFT) & 31);
        if ((bits & UNAVAILABLE_BIT) != 0) {
            if (bits != UNAVAILABLE_BIT) throw new IOException("Invalid unavailable optical marker");
            return UNAVAILABLE;
        }
        if ((bits & FULL_OCCLUSION) != 0 && (bits & USE_SHAPE_OCCLUSION) == 0)
            throw new IOException("Full occlusion without shape flag");
        if (bits == 0) return AIR;
        if (bits == OPAQUE_SOLID.packed) return OPAQUE_SOLID;
        List<TerrainCell.Box> shape;
        if ((bits & USE_SHAPE_OCCLUSION) == 0) shape = TerrainCell.EMPTY;
        else if ((bits & FULL_OCCLUSION) != 0) shape = TerrainCell.FULL;
        else {
            shape = TerrainWire.shape(in);
            if (shape.isEmpty() || shape.equals(TerrainCell.FULL))
                throw new IOException("Unexpected partial optical shape");
            shape = List.copyOf(shape);
        }
        return new OpticalCell(bits, shape);
    }

    @Override public boolean equals(Object value) {
        if (this == value) return true;
        if (!(value instanceof OpticalCell other)) return false;
        return packed == other.packed && Objects.equals(occlusion, other.occlusion);
    }

    @Override public int hashCode() { return hash; }
}
