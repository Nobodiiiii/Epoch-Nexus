package com.nobodiiiii.nexus;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ThrownEgg;

final class NativeEgg {
    static final String ID = "minecraft:egg";

    private NativeEgg() {}

    static boolean stock(Entity entity) { return entity != null && entity.getClass() == ThrownEgg.class; }
}
