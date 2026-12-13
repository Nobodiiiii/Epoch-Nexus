package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ActorLifePayloads;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Husk;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.monster.ZombieVillager;
import net.minecraft.world.entity.monster.ZombifiedPiglin;

final class NativeZombieSpeed {
    private NativeZombieSpeed() {}

    static String read(Entity entity) {
        Class<?> type=entity.getClass();
        if (type!=Zombie.class && type!=Husk.class && type!=ZombieVillager.class && type!=ZombifiedPiglin.class) return null;
        Zombie zombie=(Zombie)entity;
        if (!zombie.isBaby()) return null;
        AttributeInstance speed=zombie.getAttribute(Attributes.MOVEMENT_SPEED);
        AttributeModifier modifier=speed==null?null:speed.getModifier(ActorLifePayloads.BABY_ZOMBIE_SPEED_UUID);
        return modifier==null?null:modifier.save().toString();
    }
}
