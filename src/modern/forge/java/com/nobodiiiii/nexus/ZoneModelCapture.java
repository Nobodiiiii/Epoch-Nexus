package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;

final class ZoneModelCapture {
    private static final ZoneModelBuffer BUFFER = new ZoneModelBuffer(BufferBuilder.class, "f_85648_", "f_85652_", "f_85658_");

    static int start(VertexConsumer out) { return BUFFER.start(out, DefaultVertexFormat.BLOCK); }

    static void end(ZoneModelGeometry layout, int x, int y, int z, BlockState state, VertexConsumer out, int start,
                    RenderType type, boolean fluid) {
        int layer = type == RenderType.translucent() ? 4 : type == RenderType.tripwire() ? 5
            : type == RenderType.cutout() ? 1 : type == RenderType.cutoutMipped() ? 2 : 0;
        if (fluid) layer = layer >= ZoneModelGeometry.TRANSLUCENT ? 6 : 3;
        BUFFER.finish(layout, x,y,z, state, layer, out,
            DefaultVertexFormat.BLOCK, DefaultVertexFormat.BLOCK.getVertexSize(), start);
    }

    static boolean matches(int x, int y, int z, Object state) {
        var level = Minecraft.getInstance().level;
        if (level == null) return false;
        var chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
        return chunk != null && chunk.getBlockState(new BlockPos(x,y,z)) == state;
    }

    private ZoneModelCapture() {}
}
