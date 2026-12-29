package com.nobodiiiii.nexus;

import com.mojang.serialization.Dynamic;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraftforge.common.ForgeHooks;

public final class ActorBrain {
    private ActorBrain() {}
    public static Brain<?> create(LivingEntity entity,Brain<?> brain,Dynamic<?> data) {
        return entity instanceof ActorReference ? brain : ForgeHooks.onLivingMakeBrain(entity,brain,data);
    }
}
