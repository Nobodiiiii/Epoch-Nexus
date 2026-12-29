package com.nobodiiiii.nexus;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.shapes.Shapes;

/** 1.18 tracks sky light with the same incremental graph as block light. No chunk sky cache exists. */
final class NativeLighting {
    private NativeLighting() {}
    static final boolean CACHED_SKY = false;

    static long emission(int value, boolean emptyShape) { return value; }

    static boolean active(LevelLightEngine engine, SectionPos pos) {
        return engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos) != null
            || engine.getLayerListener(LightLayer.SKY).getDataLayerData(pos) != null;
    }

    static VoxelShape nativeShape(BlockGetter level, BlockPos pos, BlockState state, Direction side) {
        return state.canOcclude() && state.useShapeForLightOcclusion()
            ? state.getFaceOcclusionShape(level, pos, side) : Shapes.empty();
    }

    // Sky changes travel through LayerLightEngine.checkBlock on this version.
    static void fillSources(LevelChunk chunk) {}
    static void updateSkySources(LevelChunk chunk, int section, int[] columns) {}
}
