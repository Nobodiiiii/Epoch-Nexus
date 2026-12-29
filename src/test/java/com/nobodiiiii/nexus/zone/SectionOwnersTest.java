package com.nobodiiiii.nexus.zone;

import java.io.*;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Base64;
import java.util.Random;

public final class SectionOwnersTest {
    public static void main(String[] args) throws Exception {
        var random = new Random(19471);
        for (int palette = 1; palette < 16; palette++) {
            int[] ids = new int[Integer.bitCount(palette)];
            for (int i = 0, j = 0; i < 4; i++) if ((palette & (1 << i)) != 0) ids[j++] = i;
            for (int trial = 0; trial < 32; trial++) {
                byte[] cells = new byte[4096];
                for (int i = 0; i < cells.length; i++)
                    cells[i] = (byte) ids[i < ids.length ? i : random.nextInt(ids.length)];
                var page = SectionOwners.of(cells.clone());
                check(page.ownerMask() == palette);
                check(page.payloadBytes() == (ids.length == 1 ? 0 : ids.length == 2 ? 512 : 1024));
                var bytes = new ByteArrayOutputStream();
                page.write(new DataOutputStream(bytes));
                var copy = read(bytes.toByteArray());
                check(bytes.size() == page.payloadBytes() + 1 && page.equals(copy) && copy.hashCode() == page.hashCode());
                BitSet visited = new BitSet();
                var masks = new BitSet[4];
                for (int i=0; i<4; i++) masks[i] = page.mask(i);
                check(SectionOwners.compose(masks).equals(page));
                masks[0] = null;
                check(SectionOwners.compose(masks).equals(page));
                for (int slot = 0; slot < 4; slot++) {
                    BitSet mask = page.mask(slot);
                    if (palette == 3 && slot == 1) check(page.equals(SectionOwners.binary(mask)));
                    for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1)) {
                        check(!visited.get(i) && copy.get(i) == cells[i] && cells[i] == slot);
                        visited.set(i);
                    }
                    mask.flip(0,4096);
                    check(!mask.equals(page.mask(slot)));
                }
                check(visited.cardinality() == 4096);
            }
        }
        byte[] invalid = new byte[1025];
        invalid[0] = 7;
        Arrays.fill(invalid, 1, invalid.length, (byte) 0xff);
        for (var bad : new byte[][]{invalid, {}, {0}, {16}, {3,1}, new byte[513]}) {
            try { read(bad); throw new AssertionError("accepted invalid owner page"); }
            catch (IOException expected) { /* truncated or invalid palette */ }
        }
        overrides();
        System.out.println("PASS 15 world palettes, 480 sections, four ownership masks and strict page codec");
    }

    private static void overrides() {
        var edit = new ZoneCells.Builder();
        for (int i = 0; i < 4096; i++) {
            edit.set(ZoneCells.pack(-16 + (i & 15), -64 + (i >>> 8), -16 + (i >>> 4 & 15)), true);
            if (i != 0 && i != 254 && i != 255 && i != 4095) continue;
            var page = edit.build();
            String wire = page.encode();
            check(page.equals(ZoneCells.decode(wire)));
            byte[] bytes = Base64.getDecoder().decode(wire);
            if (i == 4095) check(bytes.length == 16);
            reject(Arrays.copyOf(bytes, bytes.length - 1));
            reject(Arrays.copyOf(bytes, bytes.length + 1));
            bytes[13] |= 1;
            reject(bytes);
        }
        var old = edit.build();
        long removed = ZoneCells.pack(-16,-64,-16);
        edit.set(removed,false);
        edit.set(ZoneCells.pack(16,255,17),true);
        var next = edit.build();
        check(old.contains(removed) && !next.contains(removed));
        check(old.intersect(next).size() == 4095 && old.apply(old.changesTo(next)).equals(next));
        check(next.encode().equals(ZoneCells.decode(next.encode()).encode()));
    }

    private static void reject(byte[] bytes) {
        try { ZoneCells.decode(Base64.getEncoder().encodeToString(bytes)); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid ownership accepted");
    }

    private static SectionOwners read(byte[] bytes) throws IOException {
        return SectionOwners.read(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private static void check(boolean valid) {
        if (!valid) throw new AssertionError("owner plane mismatch");
    }
}
