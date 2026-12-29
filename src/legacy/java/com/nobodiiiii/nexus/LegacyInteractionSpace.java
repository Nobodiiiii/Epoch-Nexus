package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse.*;
import net.minecraft.entity.player.EntityPlayerMP;

import java.util.UUID;

/** The legacy server owns native material, never the moving transform.
 * Outgoing picks ask the spatial host to clip. Incoming grid rays are already local. */
final class LegacyInteractionSpace {
    private final LegacyWorld world;
    private Pose pose;

    LegacyInteractionSpace(LegacyWorld world) { this.world = world; }

    static ZoneInteractionFrame selected(LegacyPick hit) {
        if (hit == null || hit.space == null) return ZoneInteractionFrame.world();
        return new ZoneInteractionFrame(hit.space,true,hit.position);
    }

    private static Point point(SpaceMotion.Vector v) { return new Point(v.x(),v.y(),v.z()); }

    LegacyPick clip(ZoneInteractionFrame frame, EntityPlayerMP player, Ray ray) {
        SpaceMotion.Hit hit = ZoneWorld.clipSpace(player,world.level,false,ray.eye(),ray.end(),false,true,
            key -> NativeBodies.motionSample(key,player));
        if (hit==null || !hit.block() || !frame.id.equals(hit.space()) || hit.cell()!=frame.cell
                || !ZoneInteractionRules.admits(ray.eye().distance(point(hit.physical())),ray.blockReach(),ray.blocker()))
            return null;
        frame.pose=ZoneInteractionFrame.upright(point(hit.localEye()),point(hit.localLook()),
            ray.eye().y()-ray.origin().y(),ray.blockReach(),ray.entityReach(),ray.blocker());
        return new LegacyPick(hit.cell(),point(hit.local()),hit.face(),frame.id);
    }

    Ray live(ZoneLoanSource<EntityPlayerMP> open, float yaw, float pitch, boolean dig, boolean repeat) {
        EntityPlayerMP p=open.player;
        Ray basis=Ray.read(open.request);
        Point from=LegacyInteraction.eye(p), look=com.nobodiiiii.nexus.zone.ZoneUse.direction(yaw,pitch);
        Ray ray=new Ray(LegacyInteraction.origin(p),from,look,yaw,pitch,basis.blockReach(),basis.entityReach(),7);
        if (!dig && !repeat) return ray;
        LegacyPick obstruction=LegacyPick.pick(world.box,p,ray);
        if (obstruction==null && !dig) return ray;
        double limit=obstruction==null ? ray.limit()+1 : obstruction.point.distance(from);
        return new Ray(ray.origin(),from,look,yaw,pitch,ray.blockReach(),ray.entityReach(),limit);
    }

    boolean owns(ZoneInteractionFrame frame, long at) {
        LegacyBox box=world.box;
        return box.manifest().ownsCell(at,box.special(),false,frame.id);
    }

    boolean material(ZoneInteractionFrame frame, long at) {
        return frame.id.equals(world.box.manifest().boundSpace(at));
    }

    boolean stillValid(ZoneInteractionFrame frame, long at) {
        return !frame.moving() || material(frame,at);
    }

    boolean matches(ZoneInteractionFrame frame, LegacyPick hit, Placement plan) {
        if (!frame.moving()) return true;
        if (hit==null || hit.entity!=null) return false;
        // Only a first placement may start on an unbound host-owned support.
        if (frame.cell!=null) return frame.cell==hit.position && stillValid(frame,hit.position);
        return stillValid(frame,hit.position) || plan!=null && plan.supportFlags()!=0;
    }

    boolean reserve(ZoneInteractionFrame frame, UUID id, EntityPlayerMP player, long at, long revision, boolean returned,
                    com.google.gson.JsonObject request) {
        LegacyBox box=world.box;
        if (!box.available(at) || !stillValid(frame,at) || !box.permits(ZoneCells.x(at),ZoneCells.y(at),ZoneCells.z(at))
                || !LegacyActions.mayEdit(player,world.level,at)) return false;
        if (!frame.reserving) frame.reserving = !returned && box.cells.waitingForReceipt() || box.cells.begin(id,revision);
        return frame.reserving && box.cells.reserve(id,at,revision,frame.id,ZonePlacementLease.expected(request));
    }

    boolean inSpace(Object actor, UUID id) {
        return world.thread==Thread.currentThread() && pose!=null && pose.player==actor && pose.space.equals(id);
    }

    Pose enter(EntityPlayerMP player, ZoneInteractionFrame frame) {
        return !frame.moving() || inSpace(player,frame.id) ? null : new Pose(player,frame.id,frame.pose);
    }

    /** Storage positions are only visible in this native call. Never send an observer teleport. */
    final class Pose implements AutoCloseable {
        final EntityPlayerMP player;
        final UUID space;
        final Pose previous;
        final double x,y,z;
        final float pitch,yaw,head,prevPitch,prevYaw,prevHead;
        Pose(EntityPlayerMP player,UUID space,Ray ray) {
            this.player=player;
            this.space=space;
            previous=pose;
            x=player.posX; y=player.posY; z=player.posZ;
            pitch=player.rotationPitch; yaw=player.rotationYaw; head=player.rotationYawHead;
            prevPitch=player.prevRotationPitch; prevYaw=player.prevRotationYaw; prevHead=player.prevRotationYawHead;
            Point p=ray.origin();
            player.setPosition(p.x(),p.y(),p.z());
            player.prevRotationPitch=player.rotationPitch=ray.pitch();
            player.prevRotationYawHead=player.prevRotationYaw=player.rotationYawHead=player.rotationYaw=ray.yaw();
            pose=this;
        }
        @Override public void close() {
            pose=previous;
            if (LegacyBindings.world(player) != world.level) return;
            player.setPosition(x,y,z);
            player.rotationPitch=pitch; player.rotationYaw=yaw; player.rotationYawHead=head;
            player.prevRotationPitch=prevPitch; player.prevRotationYaw=prevYaw; player.prevRotationYawHead=prevHead;
        }
    }
}
