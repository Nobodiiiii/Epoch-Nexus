package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorDamage;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import static com.nobodiiiii.nexus.actor.ActorDamage.*;

/** Registered types retain the receiving level's native damage tags and event sequence. */
final class NativeDamage {
    private NativeDamage() {}

    static boolean forward(ActorLink link,DamageSource source,float amount) {
        var key=source.typeHolder().unwrapKey();
        if (key.isEmpty()) return false;
        Vec3 pos=source.sourcePositionRaw();
        return link.hurt(source.getDirectEntity(),source.getEntity(),amount,key.get().location().toString(),
            source.getMsgId(),flags(source),pos==null ? null : new Point(pos.x,pos.y,pos.z));
    }

    static int flags(DamageSource source) {
        return (source.is(DamageTypeTags.IS_PROJECTILE)?PROJECTILE:0)
            | (source.is(DamageTypeTags.IS_EXPLOSION)?EXPLOSION:0)
            | (source.is(DamageTypeTags.IS_FIRE)?FIRE:0)
            | (source.is(DamageTypeTags.BYPASSES_ARMOR)?BYPASS_ARMOR:0)
            | (source.is(DamageTypeTags.BYPASSES_EFFECTS)?BYPASS_MAGIC:0)
            | (source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)?BYPASS_INVUL:0)
            | (source.is(DamageTypes.MAGIC) || source.is(DamageTypes.INDIRECT_MAGIC) || source.is(DamageTypes.THORNS)?MAGIC:0)
            | (source.scalesWithDifficulty()?SCALES:0)
            | (source.is(DamageTypes.THORNS)?THORNS:0)
            | (source.is(DamageTypeTags.NO_ANGER)?NO_AGGRO:0)
            | (source.is(DamageTypeTags.IS_FALL)?FALL:0)
            | (source.is(DamageTypeTags.DAMAGES_HELMET)?HELMET:0)
            | (source.is(DamageTypeTags.BYPASSES_COOLDOWN) || source.is(DamageTypeTags.NO_IMPACT)
                || source.is(DamageTypeTags.BYPASSES_SHIELD)!=source.is(DamageTypeTags.BYPASSES_ARMOR)?REGISTRY_ONLY:0);
    }

    static DamageSource restore(Entity target,ActorDamage hit,Entity direct,Entity cause) {
        var id=ResourceLocation.tryParse(hit.registryName());
        if (id==null) return null;
        var types=target.level().registryAccess().registryOrThrow(Registries.DAMAGE_TYPE);
        var holder=types.getHolder(ResourceKey.create(Registries.DAMAGE_TYPE,id));
        if (holder.isEmpty()) return null;
        var p=hit.position();
        var source=new DamageSource(holder.get(),direct,cause,p==null ? null : new Vec3(p.x(),p.y(),p.z()));
        if (hit.type().isEmpty()) {
            int required=PROJECTILE|EXPLOSION|FIRE|BYPASS_ARMOR|BYPASS_INVUL|NO_AGGRO;
            if (((flags(source)^hit.flags())&required)!=0) return null;
        }
        return source;
    }

    static boolean killed(Entity attacker,LivingEntity victim) {
        return attacker.killedEntity((ServerLevel)attacker.level(),victim);
    }
}
