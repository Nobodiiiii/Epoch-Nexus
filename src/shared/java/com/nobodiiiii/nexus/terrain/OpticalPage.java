package com.nobodiiiii.nexus.terrain;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

import static com.nobodiiiii.nexus.zone.ZoneSpatialIndex.CELLS;

/**
 * Closed immutable 16^3 optical section. Distinguishes verified-empty, populated,
 * and explicitly unavailable sections with deduplicated partial occlusion geometry.
 */
public final class OpticalPage {
    @FunctionalInterface public interface Reader {
        Reader EMPTY = index -> OpticalCell.AIR;
        OpticalCell get(int index);
    }

    private static final int MAX_PALETTE_BYTES = 128 * 1024;
    public static final OpticalPage EMPTY = new OpticalPage(new OpticalCell[]{OpticalCell.AIR}, new byte[0], 0, 0, 0, 0);
    public static final OpticalPage MISSING = new OpticalPage(new OpticalCell[]{OpticalCell.UNAVAILABLE}, new byte[0], 0, 0, 0, CELLS);

    private final OpticalCell[] palette;
    private final byte[] indices;
    private final int bits;
    private final int nonAir, lightActive, emitters, unknown;
    private final long bytes;

    private OpticalPage(OpticalCell[] palette, byte[] indices, int nonAir, int lightActive, int emitters, int unknown) {
        this.palette = palette;
        this.indices = indices;
        this.nonAir = nonAir;
        this.lightActive = lightActive;
        this.emitters = emitters;
        this.unknown = unknown;
        this.bits = width(palette.length);
        long estimate = 96L + indices.length;
        for (var cell : palette) estimate += cell == OpticalCell.AIR || cell == OpticalCell.OPAQUE_SOLID || cell == OpticalCell.UNAVAILABLE
            ? 8L : 48L + 40L * cell.occlusion().size();
        this.bytes = estimate;
    }

    private static int width(int size) { return 32 - Integer.numberOfLeadingZeros(size - 1); }

    public int nonAir() { return nonAir; }
    public int lightActive() { return lightActive; }
    public int emitters() { return emitters; }
    public int unknown() { return unknown; }
    public boolean isEmpty() { return nonAir == 0 && unknown == 0; }
    public boolean isUnavailable() { return this == MISSING; }
    public boolean hasLight() { return lightActive > 0; }
    public boolean hasEmitters() { return emitters > 0; }
    public long bytes() { return bytes; }
    public int paletteSize() { return palette.length; }

    public OpticalCell get(int i) {
        if (i < 0 || i >= CELLS) throw new IndexOutOfBoundsException();
        return palette[id(i)];
    }

    private int id(int i) {
        if (bits == 0) return 0;
        int bit = i * bits, at = bit >>> 3, shift = bit & 7;
        int word = indices[at] & 255;
        if (shift + bits > 8) word |= (indices[at + 1] & 255) << 8;
        if (shift + bits > 16) word |= (indices[at + 2] & 255) << 16;
        return (word >>> shift) & ((1 << bits) - 1);
    }

    private static void put(byte[] packed, int bits, int i, int index) {
        int bit = i * bits, at = bit >>> 3, shift = bit & 7;
        int mask = ((1 << bits) - 1) << shift, value = index << shift;
        for (int off = 0; off < shift + bits; off += 8, at++)
            packed[at] = (byte)((packed[at] & ~(mask >>> off)) | (value >>> off));
    }

    OpticalPage patch(int[] positions, OpticalCell[] values) {
        var dictionary = palette;
        int size = palette.length;
        int[] ids = null;
        int occupied = nonAir, active = lightActive, glowing = emitters, missing = unknown;
        for (int n = 0; n < positions.length; n++) {
            int i = positions[n];
            var old = get(i);
            var nextCell = Objects.requireNonNull(values[n]);
            if (old.equals(nextCell)) continue;
            int index = 0;
            while (index < size && !dictionary[index].equals(nextCell)) index++;
            if (index == size) {
                if (dictionary == palette) dictionary = Arrays.copyOf(palette, size + positions.length);
                dictionary[size++] = nextCell;
            }
            if (ids == null) ids = new int[positions.length];
            ids[n] = index + 1;
            if (old.isUnavailable()) missing--;
            else if (!old.isAir()) {
                occupied--;
                if (old.hasLight()) active--;
                if (old.emission() > 0) glowing--;
            }
            if (nextCell.isUnavailable()) missing++;
            else if (!nextCell.isAir()) {
                occupied++;
                if (nextCell.hasLight()) active++;
                if (nextCell.emission() > 0) glowing++;
            }
        }
        if (ids == null) return this;
        if (missing == CELLS) return MISSING;
        if (missing == 0 && occupied == 0) return EMPTY;
        if (size != palette.length) {
            int cost = 0;
            for (int i = 0; i < size; i++) cost += dictionary[i].weight();
            if (size > CELLS || cost > MAX_PALETTE_BYTES) {
                int[] cursor = {0};
                return capture(at -> cursor[0] < positions.length && positions[cursor[0]] == at
                    ? values[cursor[0]++] : get(at), null);
            }
            if (dictionary.length != size) dictionary = Arrays.copyOf(dictionary, size);
        }
        int nextWidth = width(size);
        byte[] next = nextWidth == bits ? indices.clone() : new byte[CELLS * nextWidth / 8];
        if (nextWidth != bits && bits != 0) for (int i = 0; i < CELLS; i++) put(next, nextWidth, i, id(i));
        for (int n = 0; n < positions.length; n++) if (ids[n] != 0) put(next, nextWidth, positions[n], ids[n] - 1);
        return new OpticalPage(dictionary, next, occupied, active, glowing, missing);
    }

    /** Zero out cells that are no longer foreign (e.g. after ownership transfer). */
    OpticalPage mask(IntPredicate keepForeign) {
        if (this == EMPTY) return EMPTY;
        int changed = 0;
        for (int i = 0; i < CELLS; i++) {
            if (!keepForeign.test(i) && !get(i).isAir()) changed++;
        }
        if (changed == 0) return this;
        return capture(i -> keepForeign.test(i) ? get(i) : OpticalCell.AIR, null);
    }

    static OpticalPage capture(Reader raw, IntPredicate owns) {
        if (raw == Reader.EMPTY) return EMPTY;
        var dictionary = new LinkedHashMap<OpticalCell, Integer>();
        var ids = new short[CELLS];
        int occupied = 0, active = 0, glowing = 0, missing = 0, cost = 0;
        OpticalCell last = null;
        int lastId = -1;
        for (int i = 0; i < CELLS; i++) {
            OpticalCell cell = owns == null || owns.test(i) ? Objects.requireNonNull(raw.get(i)) : OpticalCell.AIR;
            if (cell != last) {
                Integer id = dictionary.get(cell);
                if (id == null) {
                    cost += cell.weight();
                    if (cost > MAX_PALETTE_BYTES) return MISSING;
                    id = dictionary.size();
                    dictionary.put(cell, id);
                }
                last = cell;
                lastId = id;
            }
            ids[i] = (short) lastId;
            if (cell.isUnavailable()) missing++;
            else if (!cell.isAir()) {
                occupied++;
                if (cell.hasLight()) active++;
                if (cell.emission() > 0) glowing++;
            }
        }
        if (missing == CELLS) return MISSING;
        if (missing == 0 && occupied == 0) return EMPTY;
        var palette = new OpticalCell[dictionary.size()];
        dictionary.forEach((key, id) -> palette[id] = key);
        int bits = width(palette.length);
        var packed = new byte[CELLS * bits / 8];
        if (bits > 0) for (int i = 0; i < CELLS; i++) put(packed, bits, i, ids[i]);
        return new OpticalPage(palette, packed, occupied, active, glowing, missing);
    }

    /** Null delegates real optical changes to native lighting. A liquid-only patch
     * dirties each local section sharing a corner at most once, without a relight. */
    public static List<Section> meshUpdates(Section key, BitSet changes, OpticalPage before, OpticalPage after,
                                            ZoneBounds bounds, boolean special) {
        if (changes == null || before == null || after == null) return null;
        int mask = 0;
        for (int i = changes.nextSetBit(0); i >= 0; i = changes.nextSetBit(i + 1)) {
            if (!before.get(i).sameOptics(after.get(i))) return null;
            int x = key.blockX(i), y = key.blockY(i), z = key.blockZ(i);
            if (!bounds.crossesMeshBoundary(x,y,z)) continue;
            for (int by=y-1; by<=y+1; by++) for (int bz=z-1; bz<=z+1; bz++) for (int bx=x-1; bx<=x+1; bx++) {
                int bit = 1 << (13 + ((by >> 4) - key.y()) * 9 + ((bz >> 4) - key.z()) * 3 + (bx >> 4) - key.x());
                if ((mask & bit) == 0 && bounds.ownsBlock(bx,by,bz) == special) mask |= bit;
            }
        }
        if (mask == 0) return List.of();
        var result = new java.util.ArrayList<Section>(Integer.bitCount(mask));
        for (; mask != 0; mask &= mask - 1) {
            int i = Integer.numberOfTrailingZeros(mask);
            result.add(key.offset(i % 3 - 1, i / 9 - 1, i / 3 % 3 - 1));
        }
        return result;
    }

    public static BitSet diff(OpticalPage before, OpticalPage after) {
        OpticalPage a = before == null ? EMPTY : before;
        OpticalPage b = after == null ? EMPTY : after;
        if (a == b) return new BitSet(0);
        if (a.isEmpty() && b.isEmpty()) return new BitSet(0);
        var changed = new BitSet();
        if (a == EMPTY) {
            for (int i = 0; i < CELLS; i++) if (!b.get(i).isAir()) changed.set(i);
            return changed;
        }
        if (b == EMPTY) {
            for (int i = 0; i < CELLS; i++) if (!a.get(i).isAir()) changed.set(i);
            return changed;
        }
        for (int i = 0; i < CELLS; i++) if (!a.get(i).equals(b.get(i))) changed.set(i);
        return changed;
    }

    public boolean sameContent(OpticalPage other) {
        if (this == other) return true;
        if (other == null || nonAir != other.nonAir || lightActive != other.lightActive
                || emitters != other.emitters || unknown != other.unknown) return false;
        if (isEmpty() && other.isEmpty()) return true;
        if (isUnavailable() && other.isUnavailable()) return true;
        for (int i = 0; i < CELLS; i++) if (!get(i).equals(other.get(i))) return false;
        return true;
    }

    void write(DataOutputStream out) throws IOException {
        out.writeShort(palette.length);
        for (var cell : palette) cell.write(out);
        out.write(indices);
    }

    static OpticalPage read(DataInputStream in) throws IOException {
        int size = in.readUnsignedShort();
        if (size == 0 || size > CELLS) throw new IOException("Invalid optical palette size");
        var palette = new OpticalCell[size];
        int cost = 0;
        for (int i = 0; i < size; i++) {
            palette[i] = OpticalCell.read(in);
            cost += palette[i].weight();
            if (cost > MAX_PALETTE_BYTES) throw new IOException("Optical palette exceeds budget");
        }
        if (size == 1) {
            var only = palette[0];
            if (only == OpticalCell.AIR) return EMPTY;
            if (only == OpticalCell.UNAVAILABLE) return MISSING;
            return new OpticalPage(palette, new byte[0], CELLS, only.hasLight() ? CELLS : 0,
                only.emission() > 0 ? CELLS : 0, 0);
        }
        var indices = new byte[CELLS * width(size) / 8];
        in.readFully(indices);
        var page = new OpticalPage(palette, indices, 0, 0, 0, 0);
        int occupied = 0, active = 0, glowing = 0, missing = 0;
        for (int i = 0; i < CELLS; i++) {
            int id = page.id(i);
            if (id >= size) throw new IOException("Optical palette index outside dictionary");
            var cell = palette[id];
            if (cell.isUnavailable()) missing++;
            else if (!cell.isAir()) {
                occupied++;
                if (cell.hasLight()) active++;
                if (cell.emission() > 0) glowing++;
            }
        }
        if (missing == CELLS) return MISSING;
        if (missing == 0 && occupied == 0) return EMPTY;
        return new OpticalPage(palette, indices, occupied, active, glowing, missing);
    }
}
