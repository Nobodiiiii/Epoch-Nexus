package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.runtime.SpaceMotion.RayBlock;
import com.nobodiiiii.nexus.runtime.SpaceMotion.RayFluid;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.UUID;

/** The block packet keeps the storage coordinates. Occlusion and reach use physical points. */
final class LegacyRays {
    private LegacyRays() {}

    static final class ProjectedHit extends RayTraceResult {
        final long layout;
        ProjectedHit(RayTraceResult hit,long layout) {
            super(hit.hitVec,hit.sideHit,hit.getBlockPos());
            this.layout=layout;
            subHit=hit.subHit;
            hitInfo=hit.hitInfo;
        }
    }

    static class OutlinedHit extends RayTraceResult {
        final java.util.List<SpaceMotion.Vector> outline;
        OutlinedHit(SpaceMotion.Hit hit) {
            super(vector(hit.physical()),EnumFacing.byIndex(hit.face()),LegacyBlockAccess.position(hit.cell()));
            outline=hit.outline();
        }
    }

    static final class MovingHit extends OutlinedHit {
        final UUID space;
        final Vec3d local;
        MovingHit(SpaceMotion.Hit hit) {
            // Entity.rayTrace callers may expand a world-space entity search up to hitVec.
            super(hit);
            space=hit.space();
            local=vector(hit.local());
        }
    }

    private static Vec3d vector(SpaceMotion.Vector v) { return new Vec3d(v.x(),v.y(),v.z()); }
    private static Point point(Vec3d v) { return new Point(v.x,v.y,v.z); }
    private static SpaceMotion.Vector motion(Vec3d v) { return new SpaceMotion.Vector(v.x,v.y,v.z); }

    static SpaceMotion.Answer solve(LegacyMobTerrain owner,SpaceMotion.Request query) {
        if (!(query instanceof SpaceMotion.Ray)) return null;
        SpaceMotion.Ray ray=(SpaceMotion.Ray)query;
        ActorBody body=ray.body();
        if (!owner.acceptsMotion(ray,body,body==null ? ray.viewer() : body.key())) return null;
        LegacyBox box=LegacyHooks.box(owner.world);
        if (box==null) return null;
        // World.rayTraceBlocks has one outline test and an optional bounding-box
        // prefilter. BlockLiquid.canCollideCheck only admits source fluid.
        if (ray.shape()!=RayBlock.OUTLINE && ray.shape()!=RayBlock.OUTLINE_COLLIDABLE
                || ray.fluid()!=RayFluid.NONE && ray.fluid()!=RayFluid.SOURCE_ONLY) {
            Count.SPACE_RAY_REFUSED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceRayUnsupported",ray.shape()+"/"+ray.fluid());
            return null;
        }
        Vec3d from=vector(ray.from()),to=vector(ray.to());
        RayTraceResult hit=trace(box,owner.world,from,to,ray.fluids(),ray.shape()==RayBlock.OUTLINE_COLLIDABLE,true);
        boolean block=hit!=null && hit.typeOfHit==RayTraceResult.Type.BLOCK;
        BlockPos at=hit==null ? new BlockPos(to) : hit.getBlockPos();
        if (at==null || !LegacyTerrainAccess.valid(at)) return null;
        SpaceMotion.Vector p=hit==null ? ray.to() : motion(hit.hitVec);
        EnumFacing face=hit==null || hit.sideHit==null
            ? EnumFacing.getFacingFromVector((float)(from.x-to.x),(float)(from.y-to.y),(float)(from.z-to.z)) : hit.sideHit;
        return new SpaceMotion.Hit(null,LegacyBlockAccess.address(at),p,p,face.getIndex(),false,block,null,null,
            block && ray.outline() ? outline(owner.world,at) : java.util.Collections.emptyList());
    }

    // RenderGlobal uses the selected world-space AABB, independently of
    // collision boxes. Only sample the single native hit of a preview ray.
    private static java.util.List<SpaceMotion.Vector> outline(World world,BlockPos at) {
        try {
            net.minecraft.util.math.AxisAlignedBB box=world.getBlockState(at).getSelectedBoundingBox(world,at);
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
    private static RayTraceResult trace(Object scope,World world,Vec3d from,Vec3d to,
                                        boolean fluids,boolean ignore,boolean last) {
        delegated.set(scope);
        try { return world.rayTraceBlocks(from,to,fluids,ignore,last); }
        finally { delegated.remove(); }
    }

    // Observe the cells the native DDA actually reaches, including projected
    // air. A separate traversal would disagree at ties and beyond its step limit.
    static final class ClientRay {
        final LegacyBox box;
        final BlockBoxManifest layout;
        final Entity actor;
        final Vec3d from;
        final boolean ignore;
        boolean foreign;

        ClientRay(LegacyBox box,Entity actor,Vec3d from,boolean ignore) {
            this.box=box;
            this.layout=box.manifest();
            this.actor=actor;
            this.from=from;
            this.ignore=ignore;
        }
    }

    static Object begin(World world,Vec3d from,boolean ignore) {
        Object scope=delegated.get();
        if (scope!=null) delegated.remove();
        if (scope instanceof LegacyBox) return scope;
        if (!world.isRemote) return null;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.box==null || server.box.archived() || !server.box.live()
                || world!=server.runtime.mc.world || !server.runtime.mc.isCallingFromMinecraftThread()
                || !LegacyBindings.inOverworld(server.runtime.mc)
                || scope!=null && scope!=server.runtime.mc.player) return null;
        return new ClientRay(server.box,(Entity)scope,from,ignore);
    }

    static RayTraceResult clip(World world,Vec3d from,Vec3d to,boolean fluids,boolean ignore,boolean last,Entity entity) {
        // The client merges at World return exactly once, whether or not
        // Entity.rayTrace supplied an actor. Server world rays have no viewer.
        if (world.isRemote) return trace(entity,world,from,to,fluids,ignore,last);
        return merge(world.rayTraceBlocks(from,to,fluids,ignore,last),world,from,to,fluids,ignore,last,entity,false);
    }

    private static boolean finite(Vec3d v) {
        return Double.isFinite(v.lengthSquared());
    }

    static RayTraceResult worldRay(RayTraceResult local,World world,ClientRay ray,Vec3d to,boolean fluids,boolean last) {
        if (!finite(ray.from) || !finite(to) || ray.from.equals(to) || LegacyHooks.integrated()!=ray.box.owner
                || ray.box.owner.box!=ray.box || ray.box.manifest()!=ray.layout) return local;
        return merge(local,world,ray.from,to,fluids,ray.ignore,last,ray.actor,ray.foreign);
    }

    private static RayTraceResult merge(RayTraceResult local,World world,Vec3d from,Vec3d to,boolean fluids,
                                         boolean ignore,boolean last,Entity entity,boolean foreign) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || entity instanceof ActorReference || !world.isRemote && world!=server.level) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived() || !box.live()) return local;
        BlockBoxManifest basis=box.manifest();
        boolean block=local!=null && local.typeOfHit==RayTraceResult.Type.BLOCK;
        boolean projected=block && LegacyTerrainAccess.valid(local.getBlockPos()) && !box.owns(LegacyBlockAccess.address(local.getBlockPos()));
        boolean blocker=block && !projected;
        boolean terrain=world.isRemote && (projected || foreign);
        if (!terrain && ZoneWorld.contacts(world,world.isRemote)==null) return local;
        SpaceMotion.Hit hit=ZoneWorld.clipSpace(entity,world,world.isRemote,point(from),point(to),
            ignore ? RayBlock.OUTLINE_COLLIDABLE : RayBlock.OUTLINE,fluids ? RayFluid.SOURCE_ONLY : RayFluid.NONE,
            terrain,world.isRemote,entity==null,entity==null ? null : key->NativeBodies.motionSample(key,entity));
        if (hit==null || box.manifest()!=basis)
            return terrain && projected ? new ProjectedHit(local,basis.layoutRevision()) : local;
        if (terrain && projected) {
            local=trace(box,world,from,to,fluids,ignore,last);
            blocker=local!=null && local.typeOfHit==RayTraceResult.Type.BLOCK;
        }
        if (blocker && (!hit.block()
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

    static Vec3d blockPoint(RayTraceResult hit) { return blockPoint(hit,hit.hitVec); }
    static Vec3d blockPoint(RayTraceResult hit,Vec3d nativePoint) {
        return hit instanceof MovingHit ? ((MovingHit)hit).local : nativePoint;
    }

    static RayTraceResult pickTarget(RayTraceResult hit,World world) {
        if (!(hit instanceof MovingHit)) return hit;
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.world || !LegacyBindings.inOverworld(server.runtime.mc)
                || server.box==null || server.box.archived() || !LegacyTerrainAccess.valid(hit.getBlockPos())) return hit;
        long cell=LegacyBlockAccess.address(hit.getBlockPos());
        if (!LegacyPickItems.localOwner(server.box,hit.getBlockPos(),hit)
                || !((MovingHit)hit).space.equals(server.box.manifest().boundSpace(cell))) return hit;
        // Forge passes this result directly to virtual Block.getPickBlock.
        // Keep the original camera ray physical for other users of objectMouseOver.
        RayTraceResult local=new RayTraceResult(hit.typeOfHit,blockPoint(hit),hit.sideHit,hit.getBlockPos());
        local.entityHit=hit.entityHit;
        local.subHit=hit.subHit;
        local.hitInfo=hit.hitInfo;
        return local;
    }

    static double distance(double original,Entity actor,double x,double y,double z,double offsetY) {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyBox box=server==null ? null : server.box;
        if (box==null || box.archived() || actor.world==null || (actor.world.isRemote
                ? actor.world!=server.runtime.mc.world || !LegacyBindings.inOverworld(server.runtime.mc)
                : actor.world!=server.level || Thread.currentThread()!=server.thread)) return original;
        BlockPos pos=new BlockPos(x,y,z);
        if (!LegacyTerrainAccess.valid(pos)) return original;
        long cell=LegacyBlockAccess.address(pos);
        UUID space=box.manifest().boundSpace(cell);
        if (space==null || !box.owns(cell) || LegacyInteraction.inSpace(actor,space)) return original;
        SpaceMotion.Vector point=ZoneWorld.physical(actor.world,actor.world.isRemote,space,cell,new SpaceMotion.Vector(x,y,z));
        if (point==null) return original;
        double dx=point.x()-actor.posX,dy=point.y()-actor.posY-offsetY,dz=point.z()-actor.posZ;
        return dx*dx+dy*dy+dz*dz;
    }
}
