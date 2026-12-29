package com.nobodiiiii.nexus.zone;

import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;

/**
 * One immutable, local 16^3 palette. Slot numbers belong to the world, not to a
 * connection. A section using slots 1 and 3 costs just as much as one using 0 and 1.
 * Unknown/unloaded is the absence of a page, never one of the four slot values.
 */
public final class SectionOwners {
    public static final int SLOTS = 4;
    private static final int CELLS = ZoneSpatialIndex.CELLS, WORDS = CELLS / Long.SIZE;
    private static final SectionOwners[] CONSTANT = new SectionOwners[SLOTS];
    static {
        for (int id = 0; id < SLOTS; id++) CONSTANT[id] = new SectionOwners(1 << id, new long[0]);
    }

    private final int owners;
    // Sorted two-bit slots packed into one byte. With two slots only the low bit plane exists.
    private final int palette;
    private final long[] planes;
    private final int hash;

    private SectionOwners(int owners, long[] planes) {
        this.owners = owners;
        this.planes = planes;
        int order = 0, shift = 0;
        for (int id = 0; id < SLOTS; id++) if ((owners & (1 << id)) != 0) {
            order |= id << shift;
            shift += 2;
        }
        palette = order;
        hash = 31 * owners + Arrays.hashCode(planes);
    }

    public static SectionOwners uniform(int owner) {
        return CONSTANT[java.util.Objects.checkIndex(owner, SLOTS)];
    }

    public static SectionOwners binary(BitSet guest) {
        if (guest.length() > CELLS) throw new IllegalArgumentException("Section overflow");
        if (guest.isEmpty()) return CONSTANT[0];
        if (guest.cardinality() == CELLS) return CONSTANT[1];
        long[] words = guest.toLongArray();
        return new SectionOwners(3, words.length == WORDS ? words : Arrays.copyOf(words, WORDS));
    }

    /** Build one or two bit planes without expanding an intermediate 4096-byte
     * owner array. Unclaimed cells belong to slot zero. */
    public static SectionOwners compose(BitSet[] masks) {
        if (masks.length != SLOTS) throw new IllegalArgumentException("Invalid owner count");
        BitSet occupied = new BitSet();
        int present = 0;
        for (int slot=0; slot<SLOTS; slot++) {
            var bits = masks[slot];
            if (bits == null || bits.isEmpty()) continue;
            if (bits.length() > CELLS || occupied.intersects(bits)) throw new IllegalArgumentException("Conflicting owner masks");
            occupied.or(bits);
            present |= 1 << slot;
        }
        if (occupied.cardinality() < CELLS) present |= 1;
        int count = Integer.bitCount(present);
        if (count == 1) return CONSTANT[Integer.numberOfTrailingZeros(present)];
        var low = new BitSet();
        var high = new BitSet();
        int index = 0;
        for (int slot=0; slot<SLOTS; slot++) if ((present & (1 << slot)) != 0) {
            if ((index & 1) != 0) low.or(masks[slot]);
            if ((index & 2) != 0) high.or(masks[slot]);
            index++;
        }
        long[] words = Arrays.copyOf(low.toLongArray(),count == 2 ? WORDS : WORDS * 2);
        if (count > 2) {
            long[] upper = high.toLongArray();
            System.arraycopy(upper,0,words,WORDS,upper.length);
        }
        return new SectionOwners(present,words);
    }

    public static SectionOwners of(byte[] cells) {
        if (cells.length != CELLS) throw new IllegalArgumentException("Incomplete section");
        int present = 0;
        for (byte id : cells) {
            if (id < 0 || id >= SLOTS) throw new IllegalArgumentException("Invalid world owner");
            present |= 1 << id;
        }
        int count = Integer.bitCount(present);
        if (count == 1) return CONSTANT[cells[0]];
        long[] words = new long[count == 2 ? WORDS : WORDS * 2];
        for (int i = 0; i < CELLS; i++) {
            int slot = Integer.bitCount(present & ((1 << cells[i]) - 1));
            if ((slot & 1) != 0) words[i >>> 6] |= 1L << i;
            if ((slot & 2) != 0) words[WORDS + (i >>> 6)] |= 1L << i;
        }
        return new SectionOwners(present, words);
    }

    public int ownerMask() { return owners; }
    public int payloadBytes() { return planes.length * Long.BYTES; }

    public int count(int owner) {
        if ((owners & (1 << java.util.Objects.checkIndex(owner, SLOTS))) == 0) return 0;
        if (planes.length == 0) return CELLS;
        if (planes.length != WORDS) return mask(owner).cardinality();
        int ones = 0;
        for (long word : planes) ones += Long.bitCount(word);
        return owner == (palette & 3) ? CELLS - ones : ones;
    }

    public int get(int index) {
        java.util.Objects.checkIndex(index, CELLS);
        if (planes.length == 0) return palette;
        int slot = (int) (planes[index >>> 6] >>> index) & 1;
        if (planes.length > WORDS) slot |= (int) ((planes[WORDS + (index >>> 6)] >>> index) & 1) << 1;
        return (palette >>> (slot * 2)) & 3;
    }

    public BitSet mask(int owner) {
        if ((owners & (1 << java.util.Objects.checkIndex(owner, SLOTS))) == 0) return new BitSet();
        if (planes.length == 0) {
            var all = new BitSet(CELLS);
            all.set(0, CELLS);
            return all;
        }
        int slot = Integer.bitCount(owners & ((1 << owner) - 1));
        if (planes.length == WORDS) {
            BitSet result = BitSet.valueOf(planes);
            if (slot == 0) result.flip(0, CELLS);
            return result;
        }
        long[] words = new long[WORDS];
        for (int i = 0; i < WORDS; i++) {
            long a = planes[i], b = planes[WORDS + i];
            words[i] = ((slot & 1) == 0 ? ~a : a) & ((slot & 2) == 0 ? ~b : b);
        }
        return BitSet.valueOf(words);
    }

    public void write(DataOutput out) throws IOException {
        out.writeByte(owners);
        for (long word : planes) out.writeLong(word);
    }

    public static SectionOwners read(DataInput in) throws IOException {
        int present = in.readUnsignedByte();
        if (present == 0 || present >= (1 << SLOTS)) throw new IOException("Invalid section palette");
        int count = Integer.bitCount(present);
        if (count == 1) return CONSTANT[Integer.numberOfTrailingZeros(present)];
        long[] words = new long[count == 2 ? WORDS : WORDS * 2];
        for (int i = 0; i < words.length; i++) words[i] = in.readLong();
        int used = 0;
        for (int i = 0; i < WORDS; i++) {
            long a = words[i], b = count == 2 ? 0 : words[WORDS + i];
            if ((~a & ~b) != 0) used |= 1;
            if ((a & ~b) != 0) used |= 2;
            if ((~a & b) != 0) used |= 4;
            if ((a & b) != 0) used |= 8;
        }
        if (used != (1 << count) - 1) throw new IOException("Invalid section ownership index");
        return new SectionOwners(present, words);
    }

    @Override public boolean equals(Object other) {
        return other == this || other instanceof SectionOwners page && owners == page.owners && Arrays.equals(planes, page.planes);
    }

    @Override public int hashCode() { return hash; }
}
