package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.WorldObjects;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;

final class ProjectileFixturePlatform {
    static void seedEgg(net.minecraft.world.entity.projectile.ThrownEgg egg, long seed) throws ReflectiveOperationException {
        java.lang.reflect.Field random = Entity.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(egg, new java.util.Random(seed));
    }

    static void seedAwards(net.minecraft.world.level.Level level, long seed) throws ReflectiveOperationException {
        java.lang.reflect.Field random = net.minecraft.world.level.Level.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(level, new java.util.Random(seed));
    }

    static void registerEntityDependencies() {
        // The 1.18.2 entity constructor uses vanilla fluid tags.
    }

    static boolean save(Entity entity, CompoundTag tag) {
        return NativeDynamics.saveNativeState(entity, tag);
    }

    static void seedTargetEvent(net.minecraft.world.entity.Mob mob) {
        new net.minecraftforge.event.entity.living.LivingEvent(mob).getListenerList();
        new net.minecraftforge.event.entity.living.LivingSetAttackTargetEvent(mob, null).getListenerList();
    }

    static Entity project(ServerLevel level, WorldObjects.Actor actor) throws Exception {
        return NativeDynamics.project(level, actor, null, null);
    }

    static void initLevel(ServerLevel level) {
        // The 1.18.2 native block-state NBT reader uses the built-in block registry directly.
    }
}
