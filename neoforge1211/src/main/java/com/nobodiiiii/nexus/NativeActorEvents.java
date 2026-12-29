package com.nobodiiiii.nexus;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.Pose;
import net.neoforged.neoforge.event.entity.EntityEvent;
import net.neoforged.neoforge.event.EventHooks;

/** The ordinary entity path still uses the loader's size event. A view already has authoritative bounds. */
public final class NativeActorEvents {
    private NativeActorEvents() {}
    public static EntityEvent.Size size(Entity entity,Pose pose,EntityDimensions size) {
        return entity instanceof ActorReference ? new EntityEvent.Size(entity,pose,size)
            : EventHooks.getEntitySizeForge(entity,pose,size);
    }
}
