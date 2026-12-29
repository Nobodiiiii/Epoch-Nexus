package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorDamage;
import net.minecraft.entity.Entity;
import net.minecraft.util.DamageSource;
import net.minecraft.util.EntityDamageSource;
import net.minecraft.util.IndirectEntityDamageSource;

import static com.nobodiiiii.nexus.actor.ActorDamage.*;

/** Native sources for engines predating the damage registry. Never mutate the shared constants. */
final class NativeDamage {
    private NativeDamage() {}
    private static final DamageSource[] CONSTANTS={
        DamageSource.IN_FIRE,DamageSource.ON_FIRE,DamageSource.LAVA,
        DamageSource.IN_WALL,DamageSource.DROWN,DamageSource.STARVE,
        DamageSource.CACTUS,DamageSource.FALL,DamageSource.OUT_OF_WORLD,
        DamageSource.GENERIC,DamageSource.MAGIC,DamageSource.WITHER,
        DamageSource.ANVIL,DamageSource.FALLING_BLOCK,DamageSource.LIGHTNING_BOLT,
        DamageSource.HOT_FLOOR,DamageSource.CRAMMING,DamageSource.FLY_INTO_WALL,
        DamageSource.DRAGON_BREATH,DamageSource.DRY_OUT,DamageSource.SWEET_BERRY_BUSH
    };

    static boolean forward(ActorLink link,DamageSource source,float amount) {
        return link.hurt(source.getDirectEntity(),source.getEntity(),amount,"",source.getMsgId(),flags(source),null);
    }

    static int flags(DamageSource source) {
        return (source.isProjectile()?PROJECTILE:0)
            | (source.isExplosion()?EXPLOSION:0)
            | (source.isFire()?FIRE:0)
            | (source.isBypassArmor()?BYPASS_ARMOR:0)
            | (source.isBypassInvul()?BYPASS_INVUL:0)
            | (source.isBypassMagic()?BYPASS_MAGIC:0)
            | (source.isMagic()?MAGIC:0)
            | (source.scalesWithDifficulty()?SCALES:0)
            | (source instanceof EntityDamageSource && ((EntityDamageSource)source).isThorns()?THORNS:0);
    }

    static DamageSource restore(Entity target,ActorDamage hit,Entity direct,Entity cause) {
        if (!hit.classic() || direct==null && cause!=null || hit.has(NO_AGGRO)) return null;
        if (direct==null) for (DamageSource known:CONSTANTS) {
            if (hit.message().equals(known.getMsgId()) && flags(known)==hit.flags()) return known;
        }
        DamageSource result=direct==null ? new DamageSource(hit.message())
            : direct==cause ? new EntityDamageSource(hit.message(),direct)
            : new IndirectEntityDamageSource(hit.message(),direct,cause);
        if (hit.has(PROJECTILE)) result.setProjectile();
        if (hit.has(EXPLOSION)) result.setExplosion();
        if (hit.has(FIRE)) result.setIsFire();
        if (hit.has(BYPASS_ARMOR)) result.bypassArmor();
        if (hit.has(BYPASS_INVUL)) result.bypassInvul();
        if (hit.has(BYPASS_MAGIC)) result.bypassMagic();
        if (hit.has(MAGIC)) result.setMagic();
        if (hit.has(SCALES)) result.setScalesWithDifficulty();
        if (hit.has(THORNS) && result instanceof EntityDamageSource) ((EntityDamageSource)result).setThorns();
        return result;
    }
}
