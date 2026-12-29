package com.nobodiiiii.nexus;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.level.lighting.LightEngine;

/** Native propagation queue and per-chunk sky source cache (1.20+). */
final class NativeLighting {
    private NativeLighting() {}
    static final boolean CACHED_SKY = true;

    static long emission(int value, boolean emptyShape) {
        return LightEngine.QueueEntry.increaseLightFromEmission(value, emptyShape);
    }

    static boolean active(LevelLightEngine engine, SectionPos pos) {
        return engine.lightOnInSection(pos);
    }

    static VoxelShape nativeShape(BlockGetter level, BlockPos pos, BlockState state, Direction side) {
        return LightEngine.getOcclusionShape(level, pos, state, side);
    }

    static void fillSources(LevelChunk chunk) { chunk.getSkyLightSources().fillFrom(chunk); }

    static void updateSkySources(LevelChunk chunk, int sy, int[] skyColumns) {
        var sources = chunk.getSkyLightSources();
        int baseY = sy << 4;
        for (int entry : skyColumns) {
            int col = entry >>> 16;
            int lx = col & 15, lz = (col >>> 4) & 15;
            int mask = entry & 0xFFFF;
            for (int ly = 15; ly >= 0; ly--) {
                if ((mask & (1 << ly)) != 0) sources.update(chunk, lx, baseY + ly, lz);
            }
        }
    }
}
