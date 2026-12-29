package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.lang.reflect.Field;
import org.lwjgl.system.MemoryUtil;

final class ZoneModelCapture {
    private static Field field(Class<?> owner, String name) {
        try {
            var field = owner.getDeclaredField(name);
            return field.trySetAccessible() ? field : null;
        } catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
    }
    private static final Field BUFFER = field(BufferBuilder.class, "buffer");
    private static final Field FORMAT = field(BufferBuilder.class, "format");
    private static final Field CURSOR = field(ByteBufferBuilder.class, "writeOffset");

    static int start(VertexConsumer out) {
        if (!(out instanceof BufferBuilder) || BUFFER == null || FORMAT == null || CURSOR == null) return -1;
        try {
            return FORMAT.get(out) == DefaultVertexFormat.BLOCK ? CURSOR.getInt(BUFFER.get(out)) : -1;
        } catch (IllegalAccessException | IllegalArgumentException ignored) { return -1; }
    }

    static void end(ZoneModelGeometry layout, int x, int y, int z, BlockState state, VertexConsumer out, int start,
                    RenderType type, boolean fluid) {
        int layer = type == RenderType.translucent() ? 4 : type == RenderType.tripwire() ? 5
            : type == RenderType.cutout() ? 1 : type == RenderType.cutoutMipped() ? 2 : 0;
        if (fluid) layer = layer >= ZoneModelGeometry.TRANSLUCENT ? 6 : 3;
        int to = start(out);
        if (start < 0 || to < start) return;
        try {
            // Builders can reallocate during tessellation. Borrow the appended range only
            // after the final vertex and consume it synchronously on the compiling thread.
            var bytes = (ByteBufferBuilder) BUFFER.get(out);
            int length = to - start;
            var data = MemoryUtil.memByteBuffer(bytes.reserve(0) - length, length);
            layout.emitted(x, y, z, state, layer, data, 0, length, DefaultVertexFormat.BLOCK.getVertexSize());
        } catch (IllegalAccessException ignored) {}
    }

    static boolean matches(int x, int y, int z, Object state) {
        var level = Minecraft.getInstance().level;
        if (level == null) return false;
        var chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
        return chunk != null && chunk.getBlockState(new BlockPos(x,y,z)) == state;
    }

    private ZoneModelCapture() {}
}
