package com.nobodiiiii.nexus;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Snowball;

final class NativeSnowball {
    static final String ID = "minecraft:snowball";

    private NativeSnowball() {}

    static boolean stock(Entity entity) { return entity != null && entity.getClass() == Snowball.class; }
}
