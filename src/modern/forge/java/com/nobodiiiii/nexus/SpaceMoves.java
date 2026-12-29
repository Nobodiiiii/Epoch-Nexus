package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.SpaceMotion;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/** Local input is predicted once. Independently simulated replicas use their
 * own position, velocity and bounds, never the input player's movement key. */
public final class SpaceMoves {
    private SpaceMoves() {}

    /** Same transform for Forge's eye-to-center reach test and vanilla's
     * continuing entity-to-point distance (e.g. a container's stillValid). */
    private static Vec3 physical(Entity entity,double x,double y,double z) {
        var level=entity.getCommandSenderWorld();
        var box=ModernTerrain.session(level);
        if (box==null) return null;
        var cell=new BlockPos(net.minecraft.util.Mth.floor(x),net.minecraft.util.Mth.floor(y),net.minecraft.util.Mth.floor(z));
        var id=box.manifest().boundSpace(cell.asLong());
        if (id==null || !box.owns(cell) || ZoneCrossInteraction.inSpace(entity,id)) return null;
        var point=ZoneWorld.physical(level,level.isClientSide,id,cell.asLong(),new SpaceMotion.Vector(x,y,z));
        return point==null ? null : new Vec3(point.x(),point.y(),point.z());
    }

    public static double reachDistance(Vec3 eye,double x,double y,double z,Object player) {
        var point=player instanceof Entity actor ? physical(actor,x,y,z) : null;
        return point==null ? eye.distanceToSqr(x,y,z) : eye.distanceToSqr(point);
    }

    public static Vec3 reachPoint(Vec3 original,Object player) {
        if (!(player instanceof Entity actor)) return original;
        var point=physical(actor,original.x,original.y,original.z);
        return point==null ? original : point;
    }

    public static double distance(double original,Entity entity,double x,double y,double z) {
        var point=physical(entity,x,y,z);
        return point==null ? original : entity.position().distanceToSqr(point);
    }

    public static double distance(double original,Entity entity,Vec3 pos) {
        return distance(original,entity,pos.x,pos.y,pos.z);
    }

    public static Vec3 motion(Vec3 wanted,Entity actor) {
        var level=actor.getCommandSenderWorld();
        boolean client=level.isClientSide;
        if (ZoneWorld.contacts(level,client)==null || actor instanceof ActorReference) return wanted;
        boolean player=actor instanceof Player;
        if (client) {
            var mc=Minecraft.getInstance();
            if (mc.level!=level || level.dimension()!=net.minecraft.world.level.Level.OVERWORLD
                    || !mc.isSameThread() || (player ? actor!=mc.player : level.getEntity(actor.getId())!=actor))
                return wanted;
        } else if (player) return wanted;
        var b=actor.getBoundingBox();
        var step=ZoneWorld.motion(actor,level,client,actor.getId(),client && !player ? actor.getUUID() : null,
            actor.tickCount,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ,
            wanted.x,wanted.y,wanted.z,client && player && ((Player)actor).getAbilities().flying,
            key -> NativeBodies.motionSample(key,actor));
        if (step==null) return wanted;
        var result=step.result();
        if (result==null) return Vec3.ZERO;
        var speed=result.velocity();
        actor.setDeltaMovement(speed.x(),speed.y(),speed.z());
        if (result.has(SpaceMotion.STOP_SPRINT)) actor.setSprinting(false);
        var v=result.motion();
        return new Vec3(v.x(),v.y(),v.z());
    }

    public static void supportTick(Entity actor) {
        var level=actor.getCommandSenderWorld();
        if (actor instanceof Player || actor instanceof ActorReference || !ForgeWorldAdapter.grounded(actor)
                || actor.noPhysics || actor.isPassenger() || !actor.isAlive()
                || !ZoneWorld.needsSupport(actor,level,level.isClientSide,actor.getId(),actor.getUUID(),actor.tickCount)) return;
        if (level.isClientSide && (level!=Minecraft.getInstance().level || level.getEntity(actor.getId())!=actor)) return;
        // Use only the current downward load. Horizontal motion and jumps
        // belong to the native tick, including any impulse queued for later.
        var speed=actor.getDeltaMovement();
        if (speed.y>0) return;
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_MOTION_SUPPORT_TICK.hit();
        actor.move(net.minecraft.world.entity.MoverType.SELF,new Vec3(0,speed.y,0));
    }

    public static boolean contact(boolean ground,Entity actor) {
        var level=actor.getCommandSenderWorld();
        var contacts=ZoneWorld.contacts(level,level.isClientSide);
        if (contacts==null) return ground;
        int hit=contacts.finish(actor,actor.verticalCollision);
        if ((hit & SpaceMotion.VERTICAL)!=0 && !actor.verticalCollision) {
            actor.verticalCollision=true;
            actor.setDeltaMovement(actor.getDeltaMovement().multiply(1,0,1));
        }
        if ((hit & SpaceMotion.HORIZONTAL)!=0) actor.horizontalCollision=true;
        if ((hit & SpaceMotion.BELOW)!=0) actor.verticalCollisionBelow=true;
        return ground || actor.verticalCollisionBelow;
    }
}
