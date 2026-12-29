package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorDamage;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity.RemovalReason;
import net.minecraft.world.entity.LivingEntity;

/** The matching 1.20.1 owner-side sites for the peer's native effect callbacks. */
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
        var key=source.typeHolder().unwrapKey();
        if (key.isEmpty()) {
            Count.ACTOR_UNAVAILABLE.hit();
            return;
        }
        var pos=source.sourcePositionRaw();
        ActorDamage.Point point;
        try { point=pos==null ? null : new ActorDamage.Point(pos.x,pos.y,pos.z); }
        catch (IllegalArgumentException invalid) {
            Count.ACTOR_UNAVAILABLE.hit();
            return;
        }
        state.effectHurt(entity,source.getDirectEntity(),source.getEntity(),amount,key.get().location().toString(),
            source.getMsgId(),NativeDamage.flags(source),point);
    }

    public static void remove(LivingEntity entity,RemovalReason reason) {
        if (reason!=RemovalReason.KILLED && reason!=RemovalReason.DISCARDED) return;
        var state=attached(entity);
        if (state!=null) state.effectEnd(entity,reason==RemovalReason.KILLED);
    }
}
