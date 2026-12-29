package com.nobodiiiii.nexus;

import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity.RemovalReason;
import net.minecraft.world.entity.LivingEntity;

/** The matching 1.18.2 owner-side sites for the peer's native effect callbacks. */
public final class NativeEffectCallbacks {
    private NativeEffectCallbacks() {}

    private static ZoneWorld attached(LivingEntity entity) {
        if (entity instanceof ActorReference) return null;
        var state=ZoneWorld.of(entity.getCommandSenderWorld());
        return state!=null && state.hasRemoteAttachment(entity) ? state : null;
    }

    public static void hurt(LivingEntity entity,DamageSource source,float amount) {
        var state=attached(entity);
        if (state==null) return;
        state.effectHurt(entity,source.getDirectEntity(),source.getEntity(),amount,"",source.getMsgId(),NativeDamage.flags(source),null);
    }

    public static void remove(net.minecraft.world.entity.Entity target,RemovalReason reason) {
        if (!(target instanceof LivingEntity entity)) return;
        if (reason!=RemovalReason.KILLED && reason!=RemovalReason.DISCARDED) return;
        var state=attached(entity);
        if (state!=null) state.effectEnd(entity,reason==RemovalReason.KILLED);
    }
}
