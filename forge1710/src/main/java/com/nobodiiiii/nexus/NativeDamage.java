package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorDamage;
import net.minecraft.entity.Entity;
import net.minecraft.util.DamageSource;
import net.minecraft.util.EntityDamageSource;
import net.minecraft.util.EntityDamageSourceIndirect;

import static com.nobodiiiii.nexus.actor.ActorDamage.*;

/** Native sources for engines predating the damage registry. Never mutate the shared constants. */
final class NativeDamage {
    private NativeDamage() {}
    private static final DamageSource[] CONSTANTS={
        DamageSource.inFire,DamageSource.onFire,DamageSource.lava,
        DamageSource.inWall,DamageSource.drown,DamageSource.starve,
        DamageSource.cactus,DamageSource.fall,DamageSource.outOfWorld,
        DamageSource.generic,DamageSource.magic,DamageSource.wither,
        DamageSource.anvil,DamageSource.fallingBlock
    };

    static boolean forward(ActorLink link,DamageSource source,float amount) {
        return link.hurt(source.getSourceOfDamage(),source.getEntity(),amount,"",source.getDamageType(),flags(source),null);
    }

    static int flags(DamageSource source) {
        return (source.isProjectile()?PROJECTILE:0)
            | (source.isExplosion()?EXPLOSION:0)
            | (source.isFireDamage()?FIRE:0)
            | (source.isUnblockable()?BYPASS_ARMOR:0)
            | (source.canHarmInCreative()?BYPASS_INVUL:0)
            | (source.isDamageAbsolute()?BYPASS_MAGIC:0)
            | (source.isMagicDamage()?MAGIC:0)
            | (source.isDifficultyScaled()?SCALES:0);
    }

    static DamageSource restore(Entity target,ActorDamage hit,Entity direct,Entity cause) {
        if (!hit.classic() || direct==null && cause!=null || hit.has(NO_AGGRO)) return null;
        if (direct==null) for (DamageSource known:CONSTANTS) {
            if (hit.message().equals(known.getDamageType()) && flags(known)==hit.flags()) return known;
        }
        DamageSource result=direct==null ? new DamageSource(hit.message())
            : direct==cause ? new EntityDamageSource(hit.message(),direct)
            : new EntityDamageSourceIndirect(hit.message(),direct,cause);
        if (hit.has(PROJECTILE)) result.setProjectile();
        if (hit.has(EXPLOSION)) result.setExplosion();
        if (hit.has(FIRE)) result.setFireDamage();
        if (hit.has(BYPASS_ARMOR)) result.setDamageBypassesArmor();
        if (hit.has(BYPASS_INVUL)) result.setDamageAllowedInCreativeMode();
        if (hit.has(BYPASS_MAGIC)) result.setDamageIsAbsolute();
        if (hit.has(MAGIC)) result.setMagicDamage();
        if (hit.has(SCALES)) result.setDifficultyScaled();
        return result;
    }
}
