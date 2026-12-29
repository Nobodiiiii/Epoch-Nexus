package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.world.phys.AABB;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Retains native particle providers, meshes and textures while tagging the emission side. */
public final class ZoneParticleDraw {
    private record Origin(double x, double y, double z) {
        static Origin at(AABB box) {
            return new Origin((box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2);
        }
    }

    private static final Map<Particle, Origin> origins = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Origin SPACE=new Origin(0,0,0);
    static java.util.function.Predicate<Particle> transform;
    // Only entered while Minecraft is issuing the native particle draw on the render thread.
    private static int captureDepth;

    public static void born(Particle particle) {
        if (transform!=null && transform.test(particle)) {
            // The emitting world owns this particle even if it starts above
            // a single cell, or its physical position lies in a foreign zone.
            origins.put(particle,SPACE);
            return;
        }
        if (ZoneRenderCapture.tracksParticleOrigins()) origins.put(particle, Origin.at(particle.getBoundingBox()));
    }

    public static void render(Particle particle, VertexConsumer vertices, Camera camera, float partial) {
        if (ZoneRenderCapture.tracksParticleOrigins()) {
            Origin birth = origins.computeIfAbsent(particle, value -> Origin.at(value.getBoundingBox()));
            if (birth!=SPACE && !ZoneRenderCapture.drawsParticle(birth.x(), birth.y(), birth.z())) return;
        }
        if (ZoneRenderCapture.particlePassReady() && particle.getRenderType() == ParticleRenderType.CUSTOM) {
            captureDepth++;
            try { particle.render(vertices, camera, partial); }
            finally { captureDepth--; }
        } else particle.render(vertices, camera, partial);
    }

    public static void finish(ParticleRenderType type, Tesselator builder) {
        if (!ZoneRenderCapture.particlePassReady()) { type.end(builder); return; }
        captureDepth++;
        try { type.end(builder); }
        finally { captureDepth--; }
    }

    public static void indexed(int mode, int count, int type, long indices) {
        if (captureDepth != 0) ZoneRenderCapture.captureParticleBatch(() -> GlStateManager._drawElements(mode, count, type, indices));
        GlStateManager._drawElements(mode, count, type, indices);
    }

    public static void elements(int mode, int count, int type) {
        if (captureDepth != 0) ZoneRenderCapture.captureParticleBatch(() -> RenderSystem.drawElements(mode, count, type));
        RenderSystem.drawElements(mode, count, type);
    }

    // Deferred, known translucent entity buffers also reach the indexed draw
    // hook. This only submits already batched vertices, never another entity render.
    static void captureBatches(Runnable flush) {
        captureDepth++;
        try { flush.run(); }
        finally { captureDepth--; }
    }

    static void reset() { origins.clear(); }

    private ZoneParticleDraw() {}
}
