package com.nobodiiiii.nexus;

import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

final class BoxBiomePlatform {
    private final BiomeSource source;
    private final Climate.Sampler sampler;

    BoxBiomePlatform(ServerLevel level) {
        source = WorldPresets.getNormalOverworld(level.registryAccess()).generator().getBiomeSource();
        sampler = RandomState.create(level.registryAccess().asGetterLookup(), NoiseGeneratorSettings.OVERWORLD, level.getSeed()).sampler();
    }

    String sample(int x, int y, int z) {
        return source.getNoiseBiome(x,y,z,sampler).unwrapKey().orElseThrow().location().toString();
    }

    static void notifyPlayers(ServerLevel level, LevelChunk chunk) {
        level.getChunkSource().chunkMap.resendBiomesForChunks(List.of(chunk));
    }
}
