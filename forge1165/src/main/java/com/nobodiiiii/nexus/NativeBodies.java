package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.actor.ActorBody.Box;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.entity.projectile.AbstractArrowEntity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.util.math.AxisAlignedBB;
import static com.nobodiiiii.nexus.actor.ActorBody.*;

/** Never registers, ticks or saves a remote actor. Called on the level's server thread only. */
final class NativeBodies {
    private static Box bounds(AxisAlignedBB b) {
        return new Box(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }

    static long epoch(Entity actor) {
        if (!(actor instanceof ServerPlayerEntity)) return actor instanceof PlayerEntity ? -1 : 0;
        LegacyWorld scope=LegacyHooks.integrated();
        if (scope==null || scope.resident()!=actor) return 0;
        return scope.player.frozen() || scope.interactions.lending() ? -1 : scope.player.epoch();
    }

    private static ActorBody.Key identity(ZoneWorld state,Entity actor) {
        long epoch=epoch(actor);
        if (epoch<0 || actor.removed) return null;
        return state.actors.identify(actor,actor.getId(),actor.getUUID(),epoch);
    }
    static ActorBody describe(ZoneWorld state,Entity actor) {
        ActorBody.Key key=identity(state,actor);
        return key==null ? null : motionSample(key,actor);
    }
    static ActorBody motionSample(ActorBody.Key key,Entity actor) {
        return motionSample(key,actor,0);
    }
    private static ActorBody motionSample(ActorBody.Key key,Entity actor,int flags) {
        PlayerEntity player=actor instanceof PlayerEntity ? (PlayerEntity)actor : null;
        LivingEntity living=actor instanceof LivingEntity ? (LivingEntity)actor : null;
        AbstractArrowEntity arrow=actor instanceof AbstractArrowEntity ? (AbstractArrowEntity)actor : null;
        int bits=(living!=null?LIVING:0) | (actor.isPickable()?PICK:0)
            | (actor.blocksBuilding?BLOCKS_BUILDING:0) | (actor.isInvulnerable()?INVULNERABLE:0)
            | (actor.isPushable()?PUSH:0) | (actor.noPhysics?GHOST:0) | (actor.isSpectator()?SPECTATOR:0)
            | (actor.isOnGround()?GROUND:0) | (actor.isPassenger()?RIDER:0) | (actor.isVehicle()?MOUNT:0)
            | (actor.isCrouching()?CROUCH:0) | (actor.isSprinting()?SPRINT:0) | (actor.isInvisible()?INVISIBLE:0)
            | (arrow!=null?ARROW:0)
            | (actor instanceof ProjectileEntity?PROJECTILE:0) | (living!=null && living.isBlocking()?BLOCKING:0)
            | (!actor.isAlive()?DEAD:0) | (actor.isInWater()?WATER:0)
            | (living!=null && living.isFallFlying()?FALL_FLYING:0);
        if (player!=null) bits|=playerFlags(player.isCreative(),player.abilities.invulnerable,player.abilities.instabuild);
        Box b=bounds(actor.getBoundingBox());
        return new ActorBody(key,bits|flags,
            actor.getRootVehicle().getId(),arrow==null?0:arrow.getPierceLevel()&255,
            player==null?"":player.getGameProfile().getName(), actor.getTeam()==null?"":actor.getTeam().getName(),
            actor.getX(),actor.getY(),actor.getZ(),b,actor.canBeCollidedWith()?b:null,
            actor.getDeltaMovement().x,actor.getDeltaMovement().y,actor.getDeltaMovement().z,
            actor.yRot,actor.xRot,actor.getPickRadius(),
            living==null?0:living.getHealth(),living==null?0:living.getMaxHealth(),
            living==null || !Features.ENTITY_QUERY ? 0 : actor.getPersistentData().getLong(ZoneWorld.COMPANION),actor.getRemainingFireTicks(),
            living==null ? 0 : living.getAbsorptionAmount(),actor.invulnerableTime,living==null ? 0 : living.hurtTime);
    }

    static void sample(ZoneWorld state,Entity actor) {
        try {
            ActorBody.Key key=identity(state,actor);
            if (key!=null) {
                if (Features.ENTITY_QUERY) state.sampled(motionSample(key,actor));
                else state.sampledIdentity(key);
            } else if (actor instanceof ServerPlayerEntity && !actor.removed) {
                LegacyWorld scope=LegacyHooks.integrated();
                if (scope!=null && scope.resident()==actor && LegacyHooks.moves(scope))
                    state.sampleMovement(actor,actor.getId(),actor.getUUID(),scope.player.epoch(),
                        id -> motionSample(id,actor,INVENTORY_LENT));
            }
        } catch (IllegalArgumentException invalid) { /* Invalid native bounds cannot become targets. */ }
    }
}
