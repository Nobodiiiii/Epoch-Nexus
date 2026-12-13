package com.nobodiiiii.nexus;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;

/** Records the result of vanilla LevelRenderer.renderEntity before submitting a model. */
final class ZoneEntityDispatchProbe extends EntityRenderDispatcher {
    double x;
    PoseStack pose;

    private ZoneEntityDispatchProbe() { super(null, null, null, null, null, null, null); }

    @Override public <E extends Entity> int getPackedLightCoords(E entity, float partial) { return 0; }

    @Override public <E extends Entity> void render(E entity, double x, double y, double z, float yaw, float partial,
                                                   PoseStack pose, MultiBufferSource buffers, int light) {
        this.x = x;
        this.pose = pose;
    }
}
