package com.nobodiiiii.nexus;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ThrownExperienceBottle;

final class NativeExperienceBottle {
    static final String ID = "minecraft:experience_bottle";

    private NativeExperienceBottle() {}

    static boolean stock(Entity entity) { return entity != null && entity.getClass() == ThrownExperienceBottle.class; }
}
