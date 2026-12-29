package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import java.util.*;
import java.io.*;

public final class BoxBiomesTest {
    private static final ChunkKey KEY = new ChunkKey(-2, -1);
    private static final String PLAIN = "minecraft:plains", VOID = "minecraft:the_void", RIVER = "minecraft:river";
    private static final String HILLS = "minecraft:windswept_hills", MOUNTAINS = "minecraft:mountains";
    private static final ZoneBounds COLUMN = ZoneBounds.nativeColumn(KEY, "1.20.1", UUID.randomUUID());

    static BiomeGrid grid(int size, String value) {
        var names = new String[size];
        Arrays.fill(names, value);
        return new BiomeGrid(KEY, names);
    }

    static final class Native implements BiomeGrid.Access {
        int calls;
        public Set<String> registry() { return Set.of(PLAIN, RIVER, HILLS, VOID, "example:grove"); }
        public BiomeGrid read(ChunkKey key) { throw new AssertionError(); }
        public String natural(int x, int y, int z) {
            calls++;
            assert x == -32 && y == 64 && z == -16;
            return RIVER;
        }
        public void write(BiomeGrid value) { throw new AssertionError(); }
    }

    public static void main(String[] args) throws Exception {
        Native level = new Native();
        var source = grid(1024, PLAIN);
        source.names()[source.at(-32, 64, -16)] = "missing:forest";
        source.names()[source.at(-28, 64, -16)] = MOUNTAINS;
        source.names()[source.at(-20, 252, -4)] = "example:grove";
        var modern = source.project(level, grid(1536, VOID), COLUMN);
        assert level.calls == 1 && modern.names()[modern.at(-32,64,-16)].equals(RIVER);
        assert modern.names()[modern.at(-28,64,-16)].equals(HILLS);
        assert modern.names()[modern.at(-17,255,-1)].equals("example:grove");
        assert modern.names()[modern.at(-28,-4,-16)].equals(VOID);
        assert modern.names()[modern.at(-28,256,-16)].equals(VOID);
        var flat = modern.project(level, grid(256, VOID), COLUMN);
        assert flat.names()[0].equals(RIVER) && flat.names()[3].equals(RIVER) && flat.names()[4].equals(HILLS);
        var underground = ZoneBounds.blockBox(-32,12,-16,-32,12,-16);
        modern.names()[modern.at(-32,12,-16)] = HILLS;
        var cave = modern.project(level, grid(256, VOID), underground);
        assert cave.names()[0].equals(HILLS) && cave.names()[1].equals(RIVER);
        var expanded = flat.project(level, grid(1024, VOID), COLUMN);
        assert expanded.names()[expanded.at(-28,0,-16)].equals(HILLS);
        assert expanded.names()[expanded.at(-28,255,-16)].equals(HILLS);
        var edits = grid(1536, "-");
        edits.names()[edits.at(-28,64,-16)] = RIVER;
        var tiny = ZoneBounds.blockBox(-28,64,-16,-28,64,-16);
        var full = ZoneBounds.blockBox(-28,64,-16,-25,67,-13);
        assert !BoxBiomes.mergeEdits(tiny, edits, source, level.registry());
        assert !BoxBiomes.mergeEdits(full, edits, flat, level.registry());
        assert BoxBiomes.mergeEdits(full, edits, source, level.registry());
        assert source.names()[source.at(-28,64,-16)].equals(RIVER);
        assert source.names()[source.at(-32,64,-16)].equals("missing:forest");
        assert BoxBiomes.mergeEdits(COLUMN, edits, flat, level.registry());

        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        modern.write(out);
        var data = bytes.toByteArray();
        assert Arrays.equals(BoxBiomes.decode(COLUMN, false, data).get(0).names(), modern.names());
        assert BoxBiomes.decode(COLUMN, true, new byte[0]).isEmpty();
        modern.write(out);
        for (var invalid : List.of(new byte[0], Arrays.copyOf(data, data.length - 1), bytes.toByteArray())) {
            try { BoxBiomes.decode(COLUMN, false, invalid); throw new AssertionError(); }
            catch (IOException expected) {}
        }
        System.out.println("PASS native column inheritance, aliases, 2D/3D sampling, safe returns and biome batch validation");
    }
}
