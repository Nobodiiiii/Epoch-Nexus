package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.*;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.CompiledSection;

final class NativeMeshFixture implements AutoCloseable {
    static final CompiledSection UNCOMPILED = CompiledSection.UNCOMPILED;
    static final CompiledSection AIR = CompiledSection.EMPTY;
    static CompiledSection compiled() { return new CompiledSection(); }
    static RenderSection mesh(int surfaceY) throws ReflectiveOperationException {
        return RenderSection.class.getConstructor(SectionRenderDispatcher.class, int.class, int.class, int.class, int.class)
            .newInstance(null, 0, 0, surfaceY, 0);
    }

    private final ByteBufferBuilder bytes = new ByteBufferBuilder(64);
    final BufferBuilder out = new BufferBuilder(bytes, VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);
    void vertex(float x, float y, float z) {
        out.addVertex(x,y,z,-1,0,0,0,0,0,1,0);
    }
    @Override public void close() {
        try (var mesh = out.build()) { /* release the result before the allocator */ }
        finally { bytes.close(); }
    }
}
