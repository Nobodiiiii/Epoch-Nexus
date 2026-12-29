package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.client.model.data.IModelData;
import java.util.Random;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;

/** Draws each native terrain layer once, with an extra transparent plane only when compositing. */
public final class ZoneTerrainDraw {
    public static boolean emitBlock(BlockRenderDispatcher renderer, BlockState state, BlockPos pos,
                                    BlockAndTintGetter region, PoseStack pose, VertexConsumer out, boolean cull,
                                    Random random, IModelData model) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : ZoneModelCapture.start(out);
        boolean rendered = renderer.renderBatched(state, pos, region, pose, out, cull, random, model);
        if (start >= 0) ZoneModelCapture.end(layout, x,y,z, state, out, start, net.minecraftforge.client.MinecraftForgeClient.getRenderType(), false);
        return rendered;
    }

    public static boolean emitFluid(BlockRenderDispatcher renderer, BlockPos pos, BlockAndTintGetter region,
                                    VertexConsumer out, BlockState state, FluidState fluid) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : ZoneModelCapture.start(out);
        boolean rendered = renderer.renderLiquid(pos, region, out, state, fluid);
        if (start >= 0) ZoneModelCapture.end(layout, x,y,z, state, out, start,
            net.minecraftforge.client.MinecraftForgeClient.getRenderType(), true);
        return rendered;
    }

    public static boolean skipChunk(ChunkRenderDispatcher.RenderChunk chunk, RenderType layer) {
        return chunk.getCompiledChunk().isEmpty(layer) || !ZoneRenderCapture.draws(chunk.getOrigin());
    }

    // 1.18 bind() selects only VBO/EBO. drawChunkLayer also binds the section VAO and vertex format.
    static void replay(VertexBuffer buffer) { buffer.drawChunkLayer(); }

    public static void draw(VertexBuffer buffer, BlockPos origin, RenderType layer) {
        if (ZoneRenderCapture.capturesTerrain(layer, origin)) {
            ZoneRenderCapture.queueSection(origin, buffer);
            if (ZoneRenderCapture.hiddenCapture()) return;
        }
        buffer.drawChunkLayer();
    }

    static ZoneSectionVisibility.WarmMeshes prewarm(LevelRenderer renderer, com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket camera,
                                                     ZonePrewarm.Step step, boolean special) {
        return ZoneSectionVisibility.prewarm(renderer, camera, step, special);
    }

    static boolean lightReady(net.minecraft.client.multiplayer.ClientLevel level,
                              net.minecraft.world.level.chunk.LevelChunk column, BlockPos origin) {
        return column.isClientLightReady();
    }

    static void submitPrewarm(ChunkRenderDispatcher dispatcher, ChunkRenderDispatcher.RenderChunk chunk,
                              net.minecraft.client.renderer.chunk.RenderRegionCache regions) {
        chunk.rebuildChunkAsync(dispatcher, regions);
        chunk.setNotDirty();
    }

    private ZoneTerrainDraw() {}
}
