package com.nobodiiiii.nexus;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldGenSettings;

final class BoxBiomePlatform {
    private final NoiseBasedChunkGenerator generator;

    BoxBiomePlatform(ServerLevel level) {
        generator = WorldGenSettings.makeDefaultOverworld(level.registryAccess(), level.getSeed());
    }

    String sample(int x, int y, int z) {
        return generator.getBiomeSource().getNoiseBiome(x,y,z,generator.climateSampler()).unwrapKey().orElseThrow().location().toString();
    }

    static void notifyPlayers(ServerLevel level, LevelChunk chunk) {
        for (var player : level.getChunkSource().chunkMap.getPlayers(chunk.getPos(), false))
            ForgeWorldAdapter.sendColumn(level, chunk, player);
    }
}
