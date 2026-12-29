package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraft.util.RandomSource;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;

/** Draws each native terrain layer once, with an extra transparent plane only when compositing. */
public final class ZoneTerrainDraw {
    public static void emitBlock(BlockRenderDispatcher renderer, BlockState state, BlockPos pos,
                                    BlockAndTintGetter region, PoseStack pose, VertexConsumer out, boolean cull,
                                    RandomSource random, ModelData model, RenderType type) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : ZoneModelCapture.start(out);
        renderer.renderBatched(state, pos, region, pose, out, cull, random, model, type);
        if (start >= 0) ZoneModelCapture.end(layout, x,y,z, state, out, start, type, false);
    }

    public static void emitFluid(BlockRenderDispatcher renderer, BlockPos pos, BlockAndTintGetter region,
                                    VertexConsumer out, BlockState state, FluidState fluid) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        var layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : ZoneModelCapture.start(out);
        renderer.renderLiquid(pos, region, out, state, fluid);
        if (start >= 0) ZoneModelCapture.end(layout, x,y,z, state, out, start,
            net.minecraft.client.renderer.ItemBlockRenderTypes.getRenderLayer(fluid), true);
    }

    public static boolean skipChunk(ChunkRenderDispatcher.RenderChunk chunk, RenderType layer) {
        return chunk.compiled.get().isEmpty(layer) || !ZoneRenderCapture.draws(chunk.getOrigin());
    }

    static void replay(VertexBuffer buffer) {
        buffer.bind();
        buffer.draw();
    }

    public static void draw(VertexBuffer buffer, BlockPos origin, RenderType layer) {
        if (ZoneRenderCapture.capturesTerrain(layer, origin)) {
            ZoneRenderCapture.queueSection(origin, buffer);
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
        ForgeBindings.rebuild(dispatcher, chunk, regions);
        chunk.setNotDirty();
    }

    private ZoneTerrainDraw() {}
}
