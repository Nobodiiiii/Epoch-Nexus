package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BiomeGrid;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import java.util.*;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;

/** Server-thread access to the real quart palette. No biome generation is invoked for registered names. */
public final class NativeBoxBiomes implements BiomeGrid.Access {
    private final ServerLevel level;
    private final Map<String, Holder<Biome>> biomes;
    private BoxBiomePlatform generator;

    public NativeBoxBiomes(ServerLevel level) {
        this.level = level;
        this.biomes = EnvironmentTransfer.registry(level);
    }

    @Override public Set<String> registry() { return biomes.keySet(); }

    private LevelChunk loaded(ChunkKey key) {
        return Objects.requireNonNull(level.getChunkSource().getChunkNow(key.x, key.z), "Missing box column");
    }

    @Override public BiomeGrid read(ChunkKey key) {
        var chunk = loaded(key);
        String[] cells = new String[BiomeGrid.QUART_384];
        for (int i = 0; i < cells.length; i++) {
            var biome = chunk.getNoiseBiome(key.x * 4 + (i & 3), (i >> 4) - 16, key.z * 4 + (i >> 2 & 3));
            cells[i] = biome.unwrapKey().orElseThrow().location().toString();
        }
        return new BiomeGrid(key, cells);
    }

    @Override public String natural(int x, int y, int z) {
        if (generator == null) generator = new BoxBiomePlatform(level);
        return generator.sample(x >> 2, y >> 2, z >> 2);
    }

    @Override public void write(BiomeGrid grid) {
        var chunk = loaded(grid.key());
        chunk.fillBiomesFromNoise((x,y,z,sampler) ->
            biomes.get(grid.names()[(y + 16) * 16 + (z & 3) * 4 + (x & 3)]), null);
        chunk.setUnsaved(true);
        BoxBiomePlatform.notifyPlayers(level, chunk);
    }
}
