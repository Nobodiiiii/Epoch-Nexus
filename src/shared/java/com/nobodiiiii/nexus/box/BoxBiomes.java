package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.BiomeCompatibility;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Only box worlds have an empty generator. Ordinary native generation never enters this path. */
public final class BoxBiomes {
    private BoxBiomes() {}
    private static final String UNCHANGED = "-";

    private static Path baseline(BoxProjection.Host host, ChunkKey key) {
        return host.manifest().directory(host.mainWorld()).resolve("biomes").resolve(key.x + "." + key.z + ".bin");
    }

    private static BiomeGrid previous(BoxProjection.Host host, BiomeGrid current) throws IOException {
        Path path = baseline(host, current.key());
        var mount=LiveMount.find(host.mainWorld(),host.manifest().zoneId());
        byte[] bytes=mount==null ? Files.exists(path) ? Files.readAllBytes(path) : null : mount.local(path);
        if (bytes==null) return null;
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            BiomeGrid grid = BiomeGrid.read(in);
            if (!grid.key().equals(current.key()) || grid.names().length != current.names().length || in.read() != -1)
                throw new IOException("Invalid inherited biome baseline");
            return grid;
        }
    }

    /** Preserve native edits across reconnects. The surrounding projection chunks supply native tint samples. */
    static void inherit(BoxProjection.Host host, BiomeGrid source, ZoneBounds fresh) throws IOException {
        if (!host.special()) throw new IOException("Only a box guest inherits biomes");
        var access = host.biomes();
        var local = access.read(source.key());
        var bounds = host.manifest().bounds();
        var projected = source.project(access, local, bounds);
        var next = projected.names().clone();
        if (bounds.columns().contains(source.key())) {
            var old = previous(host, local);
            if (old != null) {
                for (int i = 0; i < next.length; i++) {
                    if (!old.names()[i].equals(local.names()[i]) && (fresh == null || !covers(fresh, local, i))
                            && covers(bounds, local, i)) next[i] = local.names()[i];
                }
            }
            if (old == null || !Arrays.equals(old.names(), projected.names())) {
                var bytes = new ByteArrayOutputStream();
                projected.write(new DataOutputStream(bytes));
                var mount=LiveMount.find(host.mainWorld(),host.manifest().zoneId());
                var file=baseline(host,source.key());
                if (mount==null) AtomicFiles.atomicBytes(file,bytes.toByteArray());
                else mount.stage(file,bytes.toByteArray());
            }
        }
        if (!Arrays.equals(next, local.names())) access.write(new BiomeGrid(source.key(), next));
    }

    // A coarse native edit may travel only when the entire cell belongs to the released area.
    static boolean covers(ZoneBounds area, BiomeGrid grid, int i) {
        int x = grid.x(i), z = grid.z(i);
        if (area.wholeAt(x,z)) return true;
        if (grid.names().length == BiomeGrid.FLAT) return false;
        int y = grid.y(i);
        for (int dy = 0; dy < 4; dy++) for (int dz = 0; dz < 4; dz++) for (int dx = 0; dx < 4; dx++)
            if (!area.ownsBlock(x + dx, y + dy, z + dz)) return false;
        return true;
    }

    /** Part of the same sealed NBT and receipt as the block batch. Never send a lossy fallback back as an edit. */
    public static byte[] capture(BoxProjection.Host host) throws IOException {
        var area = host.manifest().transferBounds();
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            for (var key : area.columns()) {
                var grid = host.biomes().read(key);
                if (!host.special() || area.isGeneratedPart()) {
                    grid.write(out);
                    continue;
                }
                var old = previous(host, grid);
                if (old == null) continue;
                boolean edited = false;
                for (int i = 0; i < grid.names().length; i++) {
                    if (grid.names()[i].equals(old.names()[i]) || !covers(area, grid, i)) grid.names()[i] = UNCHANGED;
                    else edited = true;
                }
                if (edited) grid.write(out);
            }
        }
        return bytes.toByteArray();
    }

    public static List<BiomeGrid> decode(ZoneBounds area, boolean returning, byte[] data) throws IOException {
        var seen = new HashSet<ChunkKey>();
        var grids = new ArrayList<BiomeGrid>();
        try (var in = new DataInputStream(new ByteArrayInputStream(data))) {
            while (in.available() != 0) {
                var grid = BiomeGrid.read(in);
                if (!area.columns().contains(grid.key()) || !seen.add(grid.key()))
                    throw new IOException("Invalid biome column in terrain batch");
                grids.add(grid);
            }
        } catch (IllegalArgumentException bad) { throw new IOException("Invalid biome grid", bad); }
        if (!returning && !seen.equals(area.columns())) throw new IOException("Missing biome columns");
        return grids;
    }

    public static void install(BoxProjection.Host host, List<BiomeGrid> grids) throws IOException {
        var area = host.manifest().transferBounds();
        for (var grid : grids) {
            if (host.special()) inherit(host, grid, area);
            else {
                var access = host.biomes();
                var local = access.read(grid.key());
                if (mergeEdits(area, grid, local, access.registry())) access.write(local);
            }
        }
    }

    static boolean mergeEdits(ZoneBounds area, BiomeGrid edits, BiomeGrid local, Set<String> registry) {
        boolean changed = false;
        for (int i = 0; i < local.names().length; i++) {
            int src = edits.at(local.x(i), local.y(i), local.z(i));
            if (src < 0 || UNCHANGED.equals(edits.names()[src]) || !covers(area, local, i) || !covers(area, edits, src)) continue;
            if (edits.names().length == BiomeGrid.FLAT && (local.y(i) < 0 || local.y(i) >= 256)) continue;
            var mapped = BiomeCompatibility.match(edits.names()[src], registry);
            if (mapped.isPresent() && !mapped.get().equals(local.names()[i])) {
                local.names()[i] = mapped.get();
                changed = true;
            }
        }
        return changed;
    }
}
