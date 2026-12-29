package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** A full page with a spill, common natural states, wool metadata and projection flags. */
public final class TerrainSample {
    private TerrainSample() {}

    public static final int COUNT = TerrainPages.SIZE + 5;
    // One negative full section, followed by a five-cell selection across an X seam.
    public static final MigrationGrid GRID = MigrationGrid.of(ZoneBounds.union(java.util.Arrays.asList(
        ZoneBounds.blockBox(14,65,3,18,65,3),ZoneBounds.blockBox(-16,16,-16,-1,31,-1))));
    public static final MigrationGrid SINGLE = MigrationGrid.of(ZoneBounds.blockBox(0,0,0,0,0,0));
    private static final String[] STATES = {"stone", "air", "oak_planks", "red_wool", "glass", "bedrock", "gold_ore",
        "grass_block", "grass", "tall_grass", "fern", "allium", "oak_wood",
        "oak_leaves", "spruce_leaves", "birch_leaves", "jungle_leaves", "acacia_leaves", "dark_oak_leaves",
        "oak_stairs", "oak_slab", "rail", "oak_fence", "glass_pane", "ladder", "torch", "cauldron"};
    public static String name(int i,String version) {
        String id=STATES[i % STATES.length];
        if ("1.21.1".equals(version) && id.equals("grass")) id="short_grass";
        return "minecraft:" + id;
    }
    public static int flags(int i) { return i % STATES.length == 1 ? 0 : i % 2 == 0 ? 19 : 3; }
    public static void check(int i,String version,String name,int flags) {
        if (!name(i,version).equals(name) || flags != flags(i))
            throw new AssertionError("Terrain cell " + i + " expected " + name(i,version) + "/" + flags(i) + " got " + name + "/" + flags);
    }

    private static MigrationRules.Environment environment(String version) {
        return new MigrationRules.Environment(version,GameVersion.loaders(version).get(0),java.util.Collections.emptyMap());
    }

    /** Cross-version reads must use the migration resolver. Direct native decoding
     * alone bypasses metadata handling, pack priority and retain decisions. */
    public static <T> TerrainMapping<T> receiver(String from,String to,MigrationRules.Registry<T> registry) throws Exception {
        if (from.equals(to)) return null;
        Path root=Files.createTempDirectory("terrain-registry-");
        String previous=System.getProperty("nexus.compatibilityDir");
        try {
            System.setProperty("nexus.compatibilityDir",root.toString());
            byte[] header=TerrainMapping.source(root,environment(from),to).header();
            return TerrainMapping.receiver(root,header,from,environment(to),registry);
        } finally {
            if (previous==null) System.clearProperty("nexus.compatibilityDir");
            else System.setProperty("nexus.compatibilityDir",previous);
            Files.delete(root);
        }
    }

    @FunctionalInterface public interface Reader { void verify(String from,byte[] data) throws Exception; }

    public static void exchange(String version, byte[] local, Reader reader) throws Exception {
        reader.verify(version,local);
        String output = System.getProperty("nexus.audit.writeTerrain");
        if (output != null) Files.write(Paths.get(output), local);
        String inputs = System.getProperty("nexus.audit.readTerrain");
        if (inputs == null) return;
        for (String peer : inputs.split(java.io.File.pathSeparator)) {
            Path path = Paths.get(peer);
            reader.verify(path.getFileName().toString().replaceFirst("\\.nbt$",""),Files.readAllBytes(path));
            System.out.println("PASS native terrain " + path.getFileName() + " -> " + version + " (" + COUNT + " cells)");
        }
    }
}
