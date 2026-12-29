package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorBody.Box;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.IProjectile;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.util.math.AxisAlignedBB;
import static com.nobodiiiii.nexus.actor.ActorBody.*;

final class NativeBodies {
    private static Box bounds(AxisAlignedBB b) {
        return new Box(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }

    static long epoch(Entity actor) {
        if (!(actor instanceof EntityPlayerMP)) return actor instanceof EntityPlayer ? -1 : 0;
        LegacyWorld scope=LegacyHooks.integrated();
        if (scope==null || scope.resident()!=actor) return 0;
        return scope.player.frozen() || scope.interactions.lending() ? -1 : scope.player.epoch();
    }

    private static ActorBody.Key identity(ZoneWorld state,Entity actor) {
        long epoch=epoch(actor);
        if (epoch<0 || actor.isDead) return null;
        return state.actors.identify(actor,actor.getEntityId(),actor.getUniqueID(),epoch);
    }

    static ActorBody describe(ZoneWorld state,Entity actor) {
        ActorBody.Key key=identity(state,actor);
        return key==null ? null : motionSample(key,actor);
    }

    static ActorBody motionSample(ActorBody.Key key,Entity actor) {
        return motionSample(key,actor,0);
    }

    private static ActorBody motionSample(ActorBody.Key key,Entity actor,int flags) {
        EntityPlayer player=actor instanceof EntityPlayer ? (EntityPlayer)actor : null;
        EntityLivingBase living=actor instanceof EntityLivingBase ? (EntityLivingBase)actor : null;
        int bits=(living!=null?LIVING:0) | (actor.canBeCollidedWith()?PICK:0)
            | (actor.canBePushed()?PUSH:0) | (actor.noClip?GHOST:0) | (player!=null && player.isSpectator()?SPECTATOR:0)
            | (actor.preventEntitySpawning?BLOCKS_BUILDING:0)
            | (actor.onGround?GROUND:0) | (actor.isRiding()?RIDER:0) | (actor.isBeingRidden()?MOUNT:0)
            | (actor.isSneaking()?CROUCH:0) | (actor.isSprinting()?SPRINT:0) | (actor.isInvisible()?INVISIBLE:0)
            | (actor instanceof EntityArrow?ARROW:0)
            | (actor instanceof IProjectile?PROJECTILE:0) | (living!=null && living.isActiveItemStackBlocking()?BLOCKING:0)
            | (!actor.isEntityAlive()?DEAD:0) | (actor.isInWater()?WATER:0)
            | (living!=null && living.isElytraFlying()?FALL_FLYING:0);
        if (player!=null) bits|=playerFlags(player.isCreative(),player.capabilities.disableDamage,player.capabilities.isCreativeMode);
        AxisAlignedBB hard=actor.getCollisionBoundingBox();
        return new ActorBody(key,bits|flags|(actor.getIsInvulnerable()?INVULNERABLE:0),
            actor.getLowestRidingEntity().getEntityId(),0,player==null?"":player.getGameProfile().getName(),
            living==null || living.getTeam()==null?"":living.getTeam().getName(),
            actor.posX,actor.posY,actor.posZ,bounds(actor.getEntityBoundingBox()),hard==null?null:bounds(hard),
            actor.motionX,actor.motionY,actor.motionZ,actor.rotationYaw,actor.rotationPitch,actor.getCollisionBorderSize(),
            living==null?0:living.getHealth(),living==null?0:living.getMaxHealth(),
            living==null || !Features.ENTITY_QUERY ? 0 : actor.getEntityData().getLong(ZoneWorld.COMPANION),0,
            living==null?0:living.getAbsorptionAmount(),actor.hurtResistantTime,living==null?0:living.hurtTime);
    }

    static void sample(ZoneWorld state,Entity actor) {
        try {
            ActorBody.Key key=identity(state,actor);
            if (key!=null) {
                if (Features.ENTITY_QUERY) state.sampled(motionSample(key,actor));
                else state.sampledIdentity(key);
            } else if (actor instanceof EntityPlayerMP && !actor.isDead) {
                LegacyWorld scope=LegacyHooks.integrated();
                if (scope!=null && scope.resident()==actor && LegacyHooks.moves(scope))
                    state.sampleMovement(actor,actor.getEntityId(),actor.getUniqueID(),scope.player.epoch(),
                        id -> motionSample(id,actor,INVENTORY_LENT));
            }
        } catch (IllegalArgumentException invalid) { /* Invalid native bounds cannot become targets. */ }
    }
}
