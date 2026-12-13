package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;

/** Draws each native terrain layer once, with an extra transparent plane only when compositing. */
public final class ZoneTerrainDraw {
    public static boolean skipChunk(ChunkRenderDispatcher.RenderChunk chunk, RenderType layer) {
        return chunk.getCompiledChunk().isEmpty(layer) || !ZoneRenderCapture.draws(chunk.getOrigin());
    }

    public static void draw(VertexBuffer buffer, BlockPos origin, RenderType layer) {
        if (ZoneRenderCapture.capturesTerrain(layer, origin)) {
            ZoneRenderCapture.drawTransparent(origin, buffer::draw);
            if (ZoneRenderCapture.hiddenCapture()) return;
        }
        buffer.draw();
    }

    static ZoneSectionVisibility.WarmMeshes prewarm(LevelRenderer renderer, com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket camera,
                                                     ZonePrewarm.Step step, boolean special) {
        return ZoneSectionVisibility.prewarm(renderer, camera, step, special);
    }

    static boolean lightReady(net.minecraft.client.multiplayer.ClientLevel level,
                              net.minecraft.world.level.chunk.LevelChunk column, BlockPos origin) {
        return level.getLightEngine().lightOnInSection(net.minecraft.core.SectionPos.of(origin));
    }

    static void submitPrewarm(ChunkRenderDispatcher dispatcher, ChunkRenderDispatcher.RenderChunk chunk,
                              net.minecraft.client.renderer.chunk.RenderRegionCache regions) {
        chunk.rebuildChunkAsync(dispatcher, regions);
        chunk.setNotDirty();
    }

    private ZoneTerrainDraw() {}
}
