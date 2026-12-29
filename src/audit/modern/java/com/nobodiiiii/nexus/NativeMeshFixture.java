package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.RenderChunk;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher.CompiledChunk;

final class NativeMeshFixture implements AutoCloseable {
    static final CompiledChunk UNCOMPILED = CompiledChunk.UNCOMPILED;
    static final CompiledChunk AIR = null; // No distinct air sentinel on Forge.
    static CompiledChunk compiled() { return new CompiledChunk(); }
    static RenderChunk mesh(int surfaceY) throws ReflectiveOperationException {
        return RenderChunk.class.getConstructor(ChunkRenderDispatcher.class, int.class, int.class, int.class, int.class)
            .newInstance(null, 0, 0, surfaceY, 0);
    }

    final BufferBuilder out = new BufferBuilder(64);
    NativeMeshFixture() { out.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK); }
    void vertex(float x, float y, float z) {
        out.vertex(x,y,z,1,1,1,1,0,0,0,0,0,1,0);
    }
    @Override public void close() { out.end(); }
}
