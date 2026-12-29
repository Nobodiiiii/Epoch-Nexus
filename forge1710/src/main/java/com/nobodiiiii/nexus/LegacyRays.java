package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.runtime.SpaceMotion.RayBlock;
import com.nobodiiiii.nexus.runtime.SpaceMotion.RayFluid;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.entity.Entity;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;

import java.util.UUID;

/** The block packet keeps the storage coordinates. Occlusion and reach use physical points. */
final class LegacyRays {
    private LegacyRays() {}

    static final class ProjectedHit extends MovingObjectPosition {
        final long layout;
        ProjectedHit(MovingObjectPosition hit,long layout) {
            super(hit.blockX,hit.blockY,hit.blockZ,hit.sideHit,hit.hitVec);
            this.layout=layout;
            subHit=hit.subHit;
            hitInfo=hit.hitInfo;
        }
    }
    static class OutlinedHit extends MovingObjectPosition {
        final java.util.List<SpaceMotion.Vector> outline;
        OutlinedHit(SpaceMotion.Hit hit) {
            super(ZoneCells.x(hit.cell()),ZoneCells.y(hit.cell()),ZoneCells.z(hit.cell()),hit.face(),vector(hit.physical()));
            outline=hit.outline();
        }
    }

    static final class MovingHit extends OutlinedHit {
        final UUID space;
        final Vec3 local;
        MovingHit(SpaceMotion.Hit hit) {
            // EntityLivingBase.rayTrace callers may expand a world-space entity search up to hitVec.
            super(hit);
            space=hit.space();
            local=vector(hit.local());
        }
    }

    private static Vec3 vector(SpaceMotion.Vector v) { return Vec3.createVectorHelper(v.x(),v.y(),v.z()); }
    private static Point point(Vec3 v) { return new Point(v.xCoord,v.yCoord,v.zCoord); }
    private static SpaceMotion.Vector motion(Vec3 v) { return new SpaceMotion.Vector(v.xCoord,v.yCoord,v.zCoord); }

    private static int faceFromVector(double dx,double dy,double dz) {
        double ax=Math.abs(dx),ay=Math.abs(dy),az=Math.abs(dz);
        if (ay>=ax && ay>=az) return dy>=0 ? 1 : 0;
        if (az>=ax) return dz>=0 ? 3 : 2;
        return dx>=0 ? 5 : 4;
    }

    static SpaceMotion.Answer solve(LegacyMobTerrain owner,SpaceMotion.Request query) {
        if (!(query instanceof SpaceMotion.Ray)) return null;
        SpaceMotion.Ray ray=(SpaceMotion.Ray)query;
        ActorBody body=ray.body();
        if (!owner.acceptsMotion(ray,body,body==null ? ray.viewer() : body.key())) return null;
        LegacyBox box=LegacyHooks.box(owner.world);
        if (box==null) return null;
        if (ray.shape()!=RayBlock.OUTLINE && ray.shape()!=RayBlock.OUTLINE_COLLIDABLE
                || ray.fluid()!=RayFluid.NONE && ray.fluid()!=RayFluid.SOURCE_ONLY) {
            Count.SPACE_RAY_REFUSED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceRayUnsupported",ray.shape()+"/"+ray.fluid());
            return null;
        }
        owner.raw++;
        try {
            Vec3 from=vector(ray.from()),to=vector(ray.to());
            MovingObjectPosition hit=trace(box,owner.world,vector(ray.from()),to,ray.fluids(),ray.shape()==RayBlock.OUTLINE_COLLIDABLE,true);
            boolean block=hit!=null && hit.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK;
            int x=hit==null ? MathHelper.floor_double(to.xCoord) : hit.blockX;
            int y=hit==null ? MathHelper.floor_double(to.yCoord) : hit.blockY;
            int z=hit==null ? MathHelper.floor_double(to.zCoord) : hit.blockZ;
            if (!LegacyTerrainAccess.valid(x,y,z)) return null;
            SpaceMotion.Vector p=hit==null || hit.hitVec==null ? ray.to() : motion(hit.hitVec);
            int face=hit==null || hit.sideHit<0 || hit.sideHit>=6
                ? faceFromVector(from.xCoord-to.xCoord,from.yCoord-to.yCoord,from.zCoord-to.zCoord) : hit.sideHit;
            return new SpaceMotion.Hit(null,ZoneCells.pack(x,y,z),p,p,face,false,block,null,null,
                block && ray.outline() ? outline(owner.world,x,y,z) : java.util.Collections.emptyList());
        } finally { owner.raw--; }
    }

    // RenderGlobal uses the selected world-space AABB, independently of
    // collision boxes. Only sample the single native hit of a preview ray.
    private static java.util.List<SpaceMotion.Vector> outline(World world,int x,int y,int z) {
        try {
            net.minecraft.block.Block block=world.getBlock(x,y,z);
            block.setBlockBoundsBasedOnState(world,x,y,z);
            net.minecraft.util.AxisAlignedBB box=block.getSelectedBoundingBoxFromPool(world,x,y,z);
            if (box==null || LegacyBlocks.emptyShape(box)) return java.util.Collections.emptyList();
            SpaceMotion.Vector[] corners=new SpaceMotion.Vector[8];
            java.util.List<SpaceMotion.Vector> edges=new java.util.ArrayList<>(24);
            for (int i=0;i<8;i++) {
                corners[i]=new SpaceMotion.Vector((i&1)==0 ? box.minX : box.maxX,
                    (i&2)==0 ? box.minY : box.maxY,(i&4)==0 ? box.minZ : box.maxZ);
                for (int axis=1;axis<=4;axis<<=1) if ((i&axis)!=0) {
                    edges.add(corners[i^axis]);
                    edges.add(corners[i]);
                }
            }
            return edges;
        } catch (RuntimeException | LinkageError failure) {
            Count.SPACE_OUTLINE_FAILED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceOutlineError",failure.toString());
            return java.util.Collections.emptyList();
        }
    }

    // Consume the delegation once at World entry. The native method keeps
    // its own scope even when a shape callback casts another ray.
    private static final ThreadLocal<Object> delegated=new ThreadLocal<>();
    private static MovingObjectPosition trace(Object scope,World world,Vec3 from,Vec3 to,
                                        boolean fluids,boolean ignore,boolean last) {
        delegated.set(scope);
        try { return world.func_147447_a(from,to,fluids,ignore,last); }
        finally { delegated.remove(); }
    }

    // Observe the cells the native DDA actually reaches, including projected
    // air. A separate traversal would disagree at ties and beyond its step limit.
    static final class ClientRay {
        final LegacyBox box;
        final BlockBoxManifest layout;
        final Entity actor;
        final Vec3 from;
        final boolean ignore;
        boolean foreign;

        ClientRay(LegacyBox box,Entity actor,Vec3 from,boolean ignore) {
            this.box=box;
            this.layout=box.manifest();
            this.actor=actor;
            this.from=copy(from);
            this.ignore=ignore;
        }
    }

    static Object begin(World world,Vec3 from,boolean ignore) {
        Object scope=delegated.get();
        if (scope!=null) delegated.remove();
        if (scope instanceof LegacyBox) return scope;
        if (!world.isRemote) return null;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.box==null || server.box.archived() || !server.box.live()
                || world!=server.runtime.mc.theWorld || !server.runtime.mc.func_152345_ab()
                || !LegacyBindings.inOverworld(server.runtime.mc)
                || scope!=null && scope!=server.runtime.mc.thePlayer) return null;
        return new ClientRay(server.box,(Entity)scope,from,ignore);
    }

    static Vec3 copy(Vec3 v) { return Vec3.createVectorHelper(v.xCoord,v.yCoord,v.zCoord); }

    static MovingObjectPosition worldRay(MovingObjectPosition local,World world,ClientRay ray,Vec3 to,boolean fluids,boolean last) {
        double d=ray.from.squareDistanceTo(to);
        if (d==0 || !Double.isFinite(d) || LegacyHooks.integrated()!=ray.box.owner
                || ray.box.owner.box!=ray.box || ray.box.manifest()!=ray.layout) return local;
        return merge(local,world,ray.from,to,fluids,ray.ignore,last,ray.actor,ray.foreign);
    }

    static MovingObjectPosition clip(World world,Vec3 from,Vec3 to,boolean fluids,boolean ignore,boolean last,Entity entity) {
        // World.func_147447_a mutates the supplied start vector while walking the grid.
        if (world.isRemote) return trace(entity,world,from,to,fluids,ignore,last);
        Vec3 start=copy(from);
        return merge(world.func_147447_a(from,to,fluids,ignore,last),world,start,to,fluids,ignore,last,entity,false);
    }

    private static MovingObjectPosition merge(MovingObjectPosition local,World world,Vec3 from,Vec3 to,boolean fluids,
                                              boolean ignore,boolean last,Entity entity,boolean foreign) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || entity instanceof ActorReference || !world.isRemote && world!=server.level) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived() || !box.live()) return local;
        BlockBoxManifest basis=box.manifest();
        boolean owned=local!=null && local.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK
            && LegacyTerrainAccess.valid(local.blockX,local.blockY,local.blockZ)
            && box.owns(local.blockX,local.blockY,local.blockZ);
        boolean projected=!owned && local!=null && local.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK;
        boolean terrain=world.isRemote && (projected || foreign);
        if (!terrain && ZoneWorld.contacts(world,world.isRemote)==null) return local;
        SpaceMotion.Hit hit=ZoneWorld.clipSpace(entity,world,world.isRemote,point(from),point(to),
            ignore ? RayBlock.OUTLINE_COLLIDABLE : RayBlock.OUTLINE,fluids ? RayFluid.SOURCE_ONLY : RayFluid.NONE,
            terrain,world.isRemote,entity==null,entity==null ? null : key->NativeBodies.motionSample(key,entity));
        if (hit==null || box.manifest()!=basis) return terrain && projected ? new ProjectedHit(local,basis.layoutRevision()) : local;
        if (terrain && projected) {
            local=trace(box,world,copy(from),to,fluids,ignore,last);
            owned=local!=null && local.typeOfHit==MovingObjectPosition.MovingObjectType.BLOCK;
        }
        if (owned && (!hit.block()
                || from.squareDistanceTo(local.hitVec)<=from.squareDistanceTo(vector(hit.physical())))) return local;
        if (hit.space()!=null) {
            UUID id=basis.boundSpace(hit.cell());
            if (id!=null && !id.equals(hit.space())) return local;
            if (entity==null) Count.SPACE_WORLD_RAY_SELECTED.hit();
            return new MovingHit(hit);
        }
        if (!terrain || !hit.block() || box.owns(hit.cell())) return local;
        return new OutlinedHit(hit);
    }

    static Vec3 blockPoint(MovingObjectPosition hit) { return hit instanceof MovingHit ? ((MovingHit)hit).local : hit.hitVec; }

    static MovingObjectPosition pickTarget(MovingObjectPosition hit,World world) {
        if (!(hit instanceof MovingHit)) return hit;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.theWorld || !LegacyBindings.inOverworld(server.runtime.mc)
                || server.box==null || server.box.archived() || !LegacyTerrainAccess.valid(hit.blockX,hit.blockY,hit.blockZ)) return hit;
        long cell=ZoneCells.pack(hit.blockX,hit.blockY,hit.blockZ);
        if (!LegacyPickItems.localOwner(server.box,cell,hit)
                || !((MovingHit)hit).space.equals(server.box.manifest().boundSpace(cell))) return hit;
        MovingObjectPosition local=new MovingObjectPosition(hit.blockX,hit.blockY,hit.blockZ,hit.sideHit,blockPoint(hit));
        local.entityHit=hit.entityHit;
        local.subHit=hit.subHit;
        local.hitInfo=hit.hitInfo;
        return local;
    }

    static double distance(double original,Entity actor,double x,double y,double z,double offsetY) {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyBox box=server==null ? null : server.box;
        if (box==null || box.archived() || actor.worldObj==null || (actor.worldObj.isRemote
                ? actor.worldObj!=server.runtime.mc.theWorld || !LegacyBindings.inOverworld(server.runtime.mc)
                : actor.worldObj!=server.level || Thread.currentThread()!=server.thread)) return original;
        int bx=MathHelper.floor_double(x),by=MathHelper.floor_double(y),bz=MathHelper.floor_double(z);
        if (!LegacyTerrainAccess.valid(bx,by,bz)) return original;
        long cell=ZoneCells.pack(bx,by,bz);
        UUID space=box.manifest().boundSpace(cell);
        if (space==null || !box.owns(cell) || LegacyInteraction.inSpace(actor,space)) return original;
        SpaceMotion.Vector point=ZoneWorld.physical(actor.worldObj,actor.worldObj.isRemote,space,cell,new SpaceMotion.Vector(x,y,z));
        if (point==null) return original;
        double dx=point.x()-actor.posX,dy=point.y()-actor.posY-offsetY,dz=point.z()-actor.posZ;
        return dx*dx+dy*dy+dz*dz;
    }
}
