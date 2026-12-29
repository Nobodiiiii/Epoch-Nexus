package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;

/** Canonical terrain only. Player, clock and rules are never applied on chunk load. */
public final class ChunkSnapshot {
    static final int MAX_PALETTE_CHARS = 8 * 1024 * 1024;
    static final int MAX_PAYLOAD_CHARS = 16 * 1024 * 1024;
    public transient BlockPreservation preservation;
    transient SectionEvidence nativeEvidence;
    public List<ChunkSnapshot> parts;
    void preserveBlocks() {
        if (preservation == null) preservation = new BlockPreservation(palette, runs, blockEntities);
    }
    public String originalState(int index) { preserveBlocks(); return preservation.state(index); }
    public String originalPayload(int index) { preserveBlocks(); return preservation.payload(index); }
    public static final int VOLUME = 16 * 16 * 256;
    public int schema = 3;
    public int chunkX, chunkZ;
    public String dimension = "minecraft:overworld";
    public int y0, sizeY = 256;
    public int minBlockX() { return chunkX * 16; }
    public int minBlockZ() { return chunkZ * 16; }
    public int blockX(int index) { return minBlockX() + (index & 15); }
    public int blockY(int index) { return y0 + (index >>> 8); }
    public int blockZ(int index) { return minBlockZ() + ((index >>> 4) & 15); }
    public int volume() { return 256 * sizeY; }
    public boolean containsY(int y) { return y >= y0 && y < y0 + sizeY; }
    public String version = "";
    public String sourceInstance = "";
    public List<String> sectionVersions, sectionInstances;
    public String versionAt(int index) {
        return sectionVersions == null ? version : sectionVersions.get(index >>> 12);
    }
    public Map<String, String> appearanceSources = new TreeMap<String, String>();
    public String appearanceSource(int index) {
        String value = appearanceSources.get(Integer.toString(index));
        if (value != null) return value;
        return sectionInstances == null ? sourceInstance : sectionInstances.get(index >>> 12);
    }
    public List<String> palette = new ArrayList<String>();
    public int[] runs = new int[0];
    public Map<String, String> blockEntities = new TreeMap<String, String>();
    public WorldExtras.Biomes biomes;
    /** Section-relative indices. A byte stores sky in the high nibble and block light in the low nibble. */
    public Map<String,String> portalLight;

    /** Independent mutable view of immutable authority content; never share arrays/maps with callers. */
    public ChunkSnapshot copy() {
        ChunkSnapshot out = withBlocks(new ArrayList<>(palette), runs.clone(), new TreeMap<>(blockEntities));
        out.preservation = null;
        out.appearanceSources = new TreeMap<>(appearanceSources);
        out.biomes = new WorldExtras.Biomes();
        out.biomes.palette = new ArrayList<String>(biomes.palette); out.biomes.runs = biomes.runs.clone();
        if (portalLight != null) out.portalLight = new TreeMap<>(portalLight);
        return out;
    }

    ChunkSnapshot withBlocks(List<String> palette, int[] runs, Map<String, String> blockEntities) {
        ChunkSnapshot out = new ChunkSnapshot();
        out.schema = schema; out.chunkX = chunkX; out.chunkZ = chunkZ;
        out.dimension = dimension; out.y0 = y0; out.sizeY = sizeY;
        out.version = version; out.sourceInstance = sourceInstance;
        out.sectionVersions = sectionVersions; out.sectionInstances = sectionInstances;
        out.palette = palette; out.runs = runs; out.blockEntities = blockEntities;
        out.appearanceSources = appearanceSources; out.biomes = biomes; out.preservation = preservation;
        out.portalLight = portalLight;
        return out;
    }

    /** Conservative retained-memory estimate, including per-entry objects and UTF-16 storage. */
    public long retainedBytes() {
        long evidence=nativeEvidence==null?0:nativeEvidence.bytes;
        if(parts!=null) { long size=256+evidence; for(ChunkSnapshot part:parts)size+=part.retainedBytes(); return size; }
        long bytes = evidence + 512L + 4L * (runs.length + biomes.runs.length);
        if (portalLight != null) bytes += 11200L * portalLight.size();
        for (String value : palette) bytes += 64L + 2L * value.length();
        for (String value : biomes.palette) bytes += 64L + 2L * value.length();
        for (Map<String,String> map : Arrays.asList(blockEntities, appearanceSources))
            for (Map.Entry<String,String> entry : map.entrySet())
                bytes += 160L + 2L * (entry.getKey().length() + entry.getValue().length());
        return bytes;
    }

    public ChunkKey key() { return new ChunkKey(chunkX, chunkZ); }

    public void validate() throws IOException {
        try { key(); } catch (IllegalArgumentException bad) { throw new IOException("Invalid chunk coordinates", bad); }
        if (schema != 3 || version == null || version.isEmpty() || version.length() > 128)
            throw new IOException("Invalid chunk schema/version");
        if(parts!=null) {
            Set<Integer> seen=new HashSet<>();
            for(ChunkSnapshot part:parts) {
                if(part.parts!=null || !part.key().equals(key()) || part.sizeY!=16 || part.y0%16!=0 || !seen.add(part.y0))
                    throw new IOException("Invalid sparse terrain capture");
                part.validate();
            }
            return;
        }
        if (y0 % 16 != 0 || sizeY % 16 != 0) throw new IOException("Terrain bounds must align with section boundaries");
        if (sectionVersions != null && sectionVersions.size() != sizeY / 16
                || sectionInstances != null && sectionInstances.size() != sizeY / 16)
            throw new IOException("Section provenance does not match the column height");
        if (sizeY <= 0 || sizeY > 4096 || y0 < -2048 || (long)y0 + sizeY > 4096)
            throw new IOException("Terrain bounds exceed the supported height");
        int total = volume(), count = 0;
        if (palette == null || palette.isEmpty() || palette.size() > total || runs == null
                || (runs.length & 1) != 0 || runs.length > 2 * total || blockEntities == null)
            throw new IOException("Invalid terrain palette, runs or block entities");
        for (int n = 0; n < runs.length; n += 2) {
            if (runs[n] < 0 || runs[n] >= palette.size() || runs[n + 1] <= 0 || runs[n + 1] > total - count)
                throw new IOException("Invalid block run");
            count += runs[n + 1];
        }
        if (count != total) throw new IOException("Incomplete block data");
        if (!validInstance(sourceInstance) || appearanceSources == null || appearanceSources.size() > total)
            throw new IOException("Invalid appearance provenance");
        for (Map.Entry<String, String> entry : appearanceSources.entrySet()) {
            validateIndex(entry.getKey(), total);
            if (!validInstance(entry.getValue())) throw new IOException("Invalid appearance source");
        }
        long stateSize = 0;
        for (String state : palette) {
            if (state == null || state.isEmpty() || state.length() > 65536)
                throw new IOException("Invalid canonical block state");
            stateSize += state.length();
            if (stateSize > MAX_PALETTE_CHARS) throw new IOException("Chunk palette exceeds limit");
        }
        long payloadSize = 0;
        for (Map.Entry<String, String> entry : blockEntities.entrySet()) {
            validateIndex(entry.getKey(), total);
            String payload = entry.getValue();
            if (payload == null) throw new IOException("Missing block entity payload");
            payloadSize += payload.length();
            if (payload.length() > 4 * 1024 * 1024 || payloadSize > MAX_PAYLOAD_CHARS)
                throw new IOException("Chunk block entity payload exceeds limit");
        }
        if (biomes == null) throw new IOException("Missing canonical biomes");
        biomes.validate(volume() / 4);
        if (portalLight != null) for (Map.Entry<String,String> entry : portalLight.entrySet()) {
            validateIndex(entry.getKey(), sizeY / 16);
            decodePortalLight(entry.getValue());
        }
    }

    static byte[] decodePortalLight(String encoded) throws IOException {
        if (encoded == null || encoded.length() != 5464) throw new IOException("Invalid portal light image");
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length == 4096) return bytes;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid portal light image", invalid);
        }
        throw new IOException("Invalid portal light length");
    }

    private static boolean validInstance(String value) {
        return value != null && (value.isEmpty() || value.matches("[A-Za-z0-9_.-]{1,128}"));
    }

    private static void validateIndex(String key, int total) throws IOException {
        try {
            int index = Integer.parseInt(key);
            if (index < 0 || index >= total || !Integer.toString(index).equals(key)) throw new NumberFormatException();
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid terrain cell index", invalid);
        }
    }
}
