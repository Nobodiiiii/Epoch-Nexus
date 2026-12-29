package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.BiomeCompatibility;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneBounds;

import java.io.*;
import java.util.*;

/** One native column. Stored in X, Z, Y order (X varies fastest), never as numeric registry IDs. */
public record BiomeGrid(ChunkKey key, String[] names) implements BoxWire.Message {
    public static final int FLAT = 256, QUART_256 = 1024, QUART_384 = 1536;
    public BiomeGrid {
        if (names.length != FLAT && names.length != QUART_256 && names.length != QUART_384)
            throw new IllegalArgumentException("Invalid biome grid");
    }

    public interface Access {
        Set<String> registry();
        BiomeGrid read(ChunkKey key);
        String natural(int x, int y, int z);
        void write(BiomeGrid column);
    }

    int x(int i) { return key.x * 16 + (names.length == FLAT ? i & 15 : (i & 3) * 4); }
    int z(int i) { return key.z * 16 + (names.length == FLAT ? i >> 4 : (i >> 2 & 3) * 4); }
    int y(int i) { return names.length == FLAT ? 64 : (i >> 4) * 4 - (names.length == QUART_384 ? 64 : 0); }
    int at(int x, int y, int z) {
        if (names.length == FLAT) return (z & 15) * 16 + (x & 15);
        int row = (y >> 2) + (names.length == QUART_384 ? 16 : 0);
        if (row < 0 || row >= names.length / 16) return -1;
        return row * 16 + (z >> 2 & 3) * 4 + (x >> 2 & 3);
    }

    /** A 2D target has only one sample per X/Z. Prefer the selected layer nearest sea level. */
    private static int[] flatHeights(ZoneBounds bounds, ChunkKey key) {
        if (!bounds.cells().isEmpty()) return bounds.spatial().nearestHeights(key,64);
        int[] heights = new int[FLAT];
        Arrays.fill(heights, Integer.MAX_VALUE);
        int x0 = key.x * 16, z0 = key.z * 16;
        for (var part : bounds.parts()) {
            int y = Math.max(part.minY, Math.min(64, part.maxY - 1));
            for (int z = Math.max(z0, part.minZ); z < Math.min(z0 + 16, part.maxZ); z++)
                for (int x = Math.max(x0, part.minX); x < Math.min(x0 + 16, part.maxX); x++) {
                    int i = (z - z0) * 16 + x - x0;
                    if (Math.abs(y - 64) < Math.abs(heights[i] - 64)) heights[i] = y;
                }
        }
        for (int i = 0; i < FLAT; i++) if (heights[i] == Integer.MAX_VALUE) heights[i] = 64;
        return heights;
    }

    /** The box generator is intentionally empty. Only ask the native normal generator for missing names. */
    BiomeGrid project(Access local, BiomeGrid current, ZoneBounds bounds) {
        int[] heights = current.names.length == FLAT && names.length != FLAT ? flatHeights(bounds, key) : null;
        String[] next = current.names.clone();
        Map<String,String> resolved = new HashMap<>();
        for (int i = 0; i < next.length; i++) {
            int x = current.x(i), y = heights == null ? current.y(i) : heights[i], z = current.z(i);
            int src = at(x, y, z);
            if (src < 0 || names.length == FLAT && (y < 0 || y >= 256)) continue;
            String mapped = resolved.computeIfAbsent(names[src], id -> BiomeCompatibility.match(id, local.registry()).orElse(""));
            next[i] = mapped.isEmpty() ? local.natural(x, y, z) : mapped;
        }
        return new BiomeGrid(key, next);
    }

    void write(DataOutputStream out) throws IOException {
        out.writeInt(key.x);
        out.writeInt(key.z);
        out.writeShort(names.length);
        Map<String,Integer> palette = new LinkedHashMap<>();
        for (String name : names) palette.putIfAbsent(name, palette.size());
        out.writeShort(palette.size());
        for (String name : palette.keySet()) {
            if (!valid(name)) throw new IOException("Invalid biome key");
            out.writeUTF(name);
        }
        for (int i = 0; i < names.length;) {
            int start = i++;
            while (i < names.length && names[i].equals(names[start])) i++;
            out.writeShort(palette.get(names[start]));
            out.writeShort(i - start);
        }
    }

    private static boolean valid(String name) {
        if (name.isEmpty() || name.length() > 256) return false;
        for (int i = 0; i < name.length(); i++) if (name.charAt(i) > 127 || name.charAt(i) <= 32) return false;
        return true;
    }

    static BiomeGrid read(DataInputStream in) throws IOException {
        var key = new ChunkKey(in.readInt(), in.readInt());
        int length = in.readUnsignedShort(), count = in.readUnsignedShort();
        if ((length != FLAT && length != QUART_256 && length != QUART_384) || count < 1 || count > length)
            throw new IOException("Invalid biome palette");
        String[] palette = new String[count], cells = new String[length];
        for (int i = 0; i < count; i++) {
            String id = in.readUTF();
            if (!valid(id)) throw new IOException("Invalid biome key");
            palette[i] = id;
        }
        for (int i = 0; i < length;) {
            int id = in.readUnsignedShort(), n = in.readUnsignedShort();
            if (id >= count || n == 0 || n > length - i) throw new IOException("Invalid biome run");
            Arrays.fill(cells, i, i + n, palette[id]);
            i += n;
        }
        return new BiomeGrid(key, cells);
    }
}
