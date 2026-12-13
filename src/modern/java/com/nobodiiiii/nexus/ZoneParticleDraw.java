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
    // Only entered while Minecraft is issuing the native particle draw on the render thread.
    private static int captureDepth;

    public static void born(Particle particle) {
        if (ZoneRenderCapture.tracksParticleOrigins()) origins.put(particle, Origin.at(particle.getBoundingBox()));
    }

    public static void render(Particle particle, VertexConsumer vertices, Camera camera, float partial) {
        if (ZoneRenderCapture.tracksParticleOrigins()) {
            Origin birth = origins.computeIfAbsent(particle, value -> Origin.at(value.getBoundingBox()));
            if (!ZoneRenderCapture.drawsParticle(birth.x(), birth.y(), birth.z())) return;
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

    static void reset() { origins.clear(); }

    private ZoneParticleDraw() {}
}
