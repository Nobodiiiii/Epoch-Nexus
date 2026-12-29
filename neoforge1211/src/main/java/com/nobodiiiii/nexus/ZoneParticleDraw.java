package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.GlStateManager;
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

    /** A negative result excludes a foreign particle. Otherwise the caller restores the prior nesting depth. */
    public static int begin(Particle particle) {
        if (ZoneRenderCapture.tracksParticleOrigins()) {
            Origin birth = origins.computeIfAbsent(particle, value -> Origin.at(value.getBoundingBox()));
            if (!ZoneRenderCapture.drawsParticle(birth.x(), birth.y(), birth.z())) return -1;
        }
        int prior = captureDepth;
        if (ZoneRenderCapture.particlePassReady() && particle.getRenderType() == ParticleRenderType.CUSTOM) captureDepth++;
        return prior;
    }

    public static int beginBatch() {
        int prior = captureDepth;
        if (ZoneRenderCapture.particlePassReady()) captureDepth++;
        return prior;
    }

    public static void end(int prior) { captureDepth = prior; }

    public static void captureElements(int mode, int count, int type) {
        if (captureDepth == 0) return;
        // This hook runs inside RenderSystem.drawElements. Issue only the extra
        // capture directly, then let the caller perform its native draw once.
        ZoneRenderCapture.captureParticleBatch(() -> GlStateManager._drawElements(mode, count, type, 0L));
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
