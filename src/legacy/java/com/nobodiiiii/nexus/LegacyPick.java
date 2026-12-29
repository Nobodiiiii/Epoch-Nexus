package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse.*;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.WorldServer;

/** Walk the six-block ray through loaded cells. Native blocks still supply the hit shape. */
final class LegacyPick {
    final long position;
    final Point point;
    final Entity entity;
    final Face face;
    final java.util.UUID space;
    final long projectedLayout;

    LegacyPick(long position, Point point, int side) {
        this(position,point,side,null);
    }
    LegacyPick(long position,Point point,int side,java.util.UUID space) {
        this(position,point,side,space,-1);
    }
    LegacyPick(long position,Point point,int side,java.util.UUID space,long projectedLayout) {
        this.projectedLayout=projectedLayout;
        this.space=space;
        this.position = position;
        this.point = point;
        this.entity = null;
        this.face = Face.values()[side];
    }
    LegacyPick(Entity entity, Point point) {
        this.projectedLayout=-1;
        this.space=null;
        this.position = cell(entity);
        this.point = point;
        this.entity = entity;
        this.face = null;
    }
    static long cell(Entity e) {
        return ZoneCells.pack(floor(e.posX), Math.max(0, Math.min(255, floor(e.posY))), floor(e.posZ));
    }
    int x() { return ZoneCells.x(position); }
    int y() { return ZoneCells.y(position); }
    int z() { return ZoneCells.z(position); }
    float u() { return (float)(point.x() - x()); }
    float v() { return (float)(point.y() - y()); }
    float w() { return (float)(point.z() - z()); }

    private static int floor(double n) { return (int)Math.floor(n); }
    private static double until(double at, double delta) {
        if (delta == 0) return Double.POSITIVE_INFINITY;
        return (floor(at) + (delta > 0 ? 1 : 0) - at) / delta;
    }

    /** Test the actual block mask, including sparse cells outside the player region. */
    static boolean crosses(LegacyBox box,Point from,Point to) {
        int x=floor(from.x()),y=floor(from.y()),z=floor(from.z());
        double dx=to.x()-from.x(),dy=to.y()-from.y(),dz=to.z()-from.z();
        double tx=until(from.x(),dx),ty=until(from.y(),dy),tz=until(from.z(),dz);
        while (true) {
            if (y>=0 && y<256 && !box.owns(x,y,z)) return true;
            if (Math.min(tx,Math.min(ty,tz))>1) return false;
            if (tx<=ty && tx<=tz) { x+=dx>0 ? 1 : -1; tx+=1/Math.abs(dx); }
            else if (ty<=tz) { y+=dy>0 ? 1 : -1; ty+=1/Math.abs(dy); }
            else { z+=dz>0 ? 1 : -1; tz+=1/Math.abs(dz); }
        }
    }

    private static LegacyPick block(LegacyBox box, Ray ray) {
        Point from = ray.eye(), to = ray.end(), dir = ray.look();
        int x = floor(from.x()), y = floor(from.y()), z = floor(from.z());
        double tx = until(from.x(), dir.x()), ty = until(from.y(), dir.y()), tz = until(from.z(), dir.z());
        for (int i=0; i<20; i++) {
            if (y >= 0 && y < 256 && box.owns(x,y,z) && LegacyBlocks.loaded(box.world, x >> 4, z >> 4)) {
                LegacyPick hit = LegacyActions.clip(box.world, x, y, z, from, to);
                if (hit != null && hit.point.distance(from) <= ray.blockReach()) return hit;
            }
            if (Math.min(tx, Math.min(ty, tz)) > ray.limit()) break;
            if (tx <= ty && tx <= tz) {
                x += dir.x() > 0 ? 1 : -1;
                tx += 1/Math.abs(dir.x());
            } else if (ty <= tz) {
                y += dir.y() > 0 ? 1 : -1;
                ty += 1/Math.abs(dir.y());
            } else {
                z += dir.z() > 0 ? 1 : -1;
                tz += 1/Math.abs(dir.z());
            }
        }
        return null;
    }

    static LegacyPick pick(LegacyBox box, EntityPlayerMP player, Ray ray) {
        return pick(box, player, ray, true);
    }

    static LegacyPick pickRemote(LegacyBox box, EntityPlayerMP player, Ray ray) {
        return pick(box, player, ray, Features.ENTITY);
    }

    private static LegacyPick pick(LegacyBox box, EntityPlayerMP player, Ray ray, boolean entities) {
        LegacyPick best = block(box, ray);
        double nearest = ray.blocker();
        if (best != null && ZoneInteractionRules.admits(best.point.distance(ray.eye()), ray.blockReach(), nearest))
            nearest = best.point.distance(ray.eye());
        else best = null;
        if (!entities) return best;
        WorldServer level = box.world;
        for (Object obj : LegacyActions.nearby(level, player, ray.eye(), ray.end())) {
            Entity other = (Entity)obj;
            if (!other.canBeCollidedWith() || other.isDead || !box.owns(cell(other)) && !LegacyMobTerrain.nativeMob(other)) continue;
            Point hit = LegacyActions.clip(other, ray.eye(), ray.end());
            if (hit == null) continue;
            double distance = hit.distance(ray.eye());
            if (!ZoneInteractionRules.admits(distance, ray.entityReach(), nearest)) continue;
            nearest = distance;
            best = new LegacyPick(other, hit);
        }
        return best;
    }
}
