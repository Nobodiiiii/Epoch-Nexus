package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.SpaceCellViews.Pose;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.entity.Entity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.Direction;
import net.minecraft.util.math.*;
import net.minecraft.util.math.shapes.EntitySelectionContext;
import net.minecraft.util.math.shapes.ISelectionContext;
import net.minecraft.world.IBlockReader;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.util.math.vector.Vector3d;
import net.minecraft.world.World;
import net.minecraft.util.math.RayTraceContext.BlockMode;
import net.minecraft.util.math.RayTraceContext.FluidMode;

import java.util.UUID;

/** The block packet keeps the storage coordinates. Occlusion and reach use physical points. */
public final class LegacyRays {
    private LegacyRays() {}

    static final class ProjectedHit extends BlockRayTraceResult {
        final long layout;
        ProjectedHit(BlockRayTraceResult hit,long layout) {
            super(hit.getLocation(),hit.getDirection(),hit.getBlockPos(),hit.isInside());
            this.layout=layout;
            subHit=hit.subHit;
            hitInfo=hit.hitInfo;
        }
    }

    static class OutlinedHit extends BlockRayTraceResult {
        final java.util.List<SpaceMotion.Vector> outline;
        OutlinedHit(BlockRayTraceResult local,Vector3d physical,java.util.List<SpaceMotion.Vector> outline) {
            super(physical,local.getDirection(),local.getBlockPos(),local.isInside());
            this.outline=outline;
            subHit=local.subHit;
            hitInfo=local.hitInfo;
        }
        OutlinedHit(SpaceMotion.Hit hit) {
            super(vector(hit.physical()),Direction.from3DDataValue(hit.face()),LegacyBlockAccess.position(hit.cell()),hit.inside());
            outline=hit.outline();
        }
    }

    static final class MovingHit extends OutlinedHit {
        final UUID space;
        final BlockRayTraceResult local;
        MovingHit(SpaceMotion.Hit hit) {
            // Entity.rayTrace callers may expand a world-space entity search up to hitVec.
            super(hit);
            space=hit.space();
            local=new BlockRayTraceResult(vector(hit.local()),getDirection(),getBlockPos(),isInside());
        }
        MovingHit(UUID id,BlockRayTraceResult local,Vector3d physical,java.util.List<SpaceMotion.Vector> outline) {
            super(local,physical,outline);
            space=id;
            this.local=local;
        }
        @Override public BlockRayTraceResult withPosition(BlockPos pos) {
            return new MovingHit(space,local.withPosition(pos),getLocation(),outline);
        }
        @Override public BlockRayTraceResult withDirection(Direction dir) {
            return new MovingHit(space,local.withDirection(dir),getLocation(),outline);
        }
    }

    private static Vector3d vector(SpaceMotion.Vector v) { return new Vector3d(v.x(),v.y(),v.z()); }
    private static Point point(Vector3d v) { return new Point(v.x,v.y,v.z); }
    private static SpaceMotion.Vector motion(Vector3d v) { return new SpaceMotion.Vector(v.x,v.y,v.z); }

    static SpaceMotion.Answer solve(LegacyMobTerrain owner,SpaceMotion.Request query) {
        if (!(query instanceof SpaceMotion.Ray)) return null;
        SpaceMotion.Ray ray=(SpaceMotion.Ray)query;
        ActorBody body=ray.body();
        if (!owner.acceptsMotion(ray,body,body==null ? ray.viewer() : body.key())) return null;
        LegacyBox box=LegacyHooks.box(owner.world);
        if (box==null) return null;
        Vector3d from=vector(ray.from()),to=vector(ray.to());
        Entity actor=body==null ? null : (Entity)owner.argument(body);
        if (body!=null && actor==null) return null;
        if (ray.shape()==SpaceMotion.RayBlock.FALLDAMAGE_RESETTING || ray.fluid()==SpaceMotion.RayFluid.WATER) {
            Count.SPACE_RAY_REFUSED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceRayUnsupported",ray.shape()+"/"+ray.fluid());
            return null;
        }
        boolean collidable=ray.shape()==SpaceMotion.RayBlock.OUTLINE_COLLIDABLE;
        BlockMode mode=collidable ? BlockMode.OUTLINE : BlockMode.valueOf(ray.shape().name());
        RayTraceContext context=new RayTraceContext(from,to,mode,FluidMode.valueOf(ray.fluid().name()),actor);
        BlockRayTraceResult hit=trace(box,owner.world,context,context,collidable,null);
        BlockPos at=hit.getBlockPos();
        if (!LegacyTerrainAccess.valid(at)) return null;
        SpaceMotion.Vector p=motion(hit.getLocation());
        boolean block=hit.getType()==RayTraceResult.Type.BLOCK;
        return new SpaceMotion.Hit(null,at.asLong(),p,p,hit.getDirection().ordinal(),hit.isInside(),block,null,null,
            block && ray.outline() ? outline(context,owner.world,at,null) : java.util.Collections.emptyList());
    }

    private static java.util.List<SpaceMotion.Vector> outline(RayTraceContext context,World world,BlockPos at,Pose pose) {
        java.util.List<SpaceMotion.Vector> edges=new java.util.ArrayList<>();
        try {
            context.getBlockShape(world.getBlockState(at),world,at).forAllEdges((x0,y0,z0,x1,y1,z1) -> {
                if (edges.size()>=SpaceMotion.Hit.MAX_VERTICES) throw new IllegalArgumentException("Native outline too large");
                edges.add(corner(at,x0,y0,z0,pose));
                edges.add(corner(at,x1,y1,z1,pose));
            });
            return edges;
        } catch (RuntimeException | LinkageError failure) {
            Count.SPACE_OUTLINE_FAILED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceOutlineError",failure.toString());
            return java.util.Collections.emptyList();
        }
    }

    private static SpaceMotion.Vector corner(BlockPos at,double x,double y,double z,Pose pose) {
        x+=at.getX(); y+=at.getY(); z+=at.getZ();
        return pose==null ? new SpaceMotion.Vector(x,y,z) : pose.global(x,y,z);
    }

    // Use the native DDA and the two native clip operations only for cells owned by this world.
    private static BlockRayTraceResult trace(LegacyBox box,World world,RayTraceContext context,
                                             RayTraceContext shapes,boolean collidable,UUID grid) {
        Vector3d from=context.getFrom(),to=context.getTo();
        return IBlockReader.traverseBlocks(context,(ray,at) -> {
            if (!LegacyTerrainAccess.valid(at) || !box.owns(at.asLong())) return null;
            if (grid!=null && (!grid.equals(box.manifest().boundSpace(at.asLong()))
                    || SpaceClient.get(((ClientWorld)world).getChunkSource(),at.getX()>>4,at.getZ()>>4)==null)) return null;
            net.minecraft.block.BlockState state=world.getBlockState(at);
            if (collidable && !state.is(net.minecraft.tags.BlockTags.PORTALS) && state.getCollisionShape(world,at).isEmpty()) return null;
            net.minecraft.fluid.FluidState fluid=world.getFluidState(at);
            BlockRayTraceResult solid=world.clipWithInteractionOverride(from,to,at,shapes.getBlockShape(state,world,at),state);
            BlockRayTraceResult liquid=shapes.getFluidShape(fluid,world,at).clip(from,to,at);
            return liquid==null || solid!=null && from.distanceToSqr(solid.getLocation())<=from.distanceToSqr(liquid.getLocation())
                ? solid : liquid;
        }, ray -> BlockRayTraceResult.miss(to,Direction.getNearest(from.x-to.x,from.y-to.y,from.z-to.z),new BlockPos(to)));
    }

    private static final class Context {
        static final java.lang.reflect.Field ACTOR=NativeField.find("ray entity",RayTraceContext.class,"collisionContext","field_222258_e");
        static final java.lang.reflect.Field FLUID=NativeField.find("ray fluids",RayTraceContext.class,"fluid","field_222257_d");
        static final java.lang.reflect.Field BLOCK=NativeField.find("ray shape",RayTraceContext.class,"block","field_222256_c");
        static final ClassValue<Boolean> STANDARD=new ClassValue<Boolean>() {
            @Override protected Boolean computeValue(Class<?> type) {
                try {
                    for (java.lang.reflect.Method method:RayTraceContext.class.getDeclaredMethods()) {
                        if (method.getReturnType()==net.minecraft.util.math.shapes.VoxelShape.class
                                && !type.getMethod(method.getName(),method.getParameterTypes()).equals(method)) return false;
                    }
                    return true;
                } catch (NoSuchMethodException failure) { throw new IllegalStateException(failure); }
            }
        };
    }
    private static final ThreadLocal<RayTraceContext> delegated=new ThreadLocal<>();

    public static BlockRayTraceResult entityRay(World world,RayTraceContext ray) {
        if (LegacyHooks.integrated()==null) return world.clip(ray);
        RayTraceContext previous=delegated.get();
        delegated.set(ray);
        BlockRayTraceResult local;
        try { local=world.clip(ray); }
        finally {
            if (previous==null) delegated.remove();
            else delegated.set(previous);
        }
        return merge(local,world,ray,false);
    }

    public static BlockRayTraceResult worldRay(BlockRayTraceResult local,Object access,RayTraceContext ray) {
        if (!(access instanceof ClientWorld) || delegated.get()==ray || !Features.SPACE) return local;
        return merge(local,(World)access,ray,true);
    }

    private static BlockRayTraceResult merge(BlockRayTraceResult local,World world,RayTraceContext ray,boolean independent) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.box==null || local==null || !Context.STANDARD.get(ray.getClass())) return local;
        Vector3d from=ray.getFrom(),to=ray.getTo();
        if (!Double.isFinite(from.distanceToSqr(to)) || from.equals(to)) return local;
        Entity entity;
        BlockMode mode;
        FluidMode fluid;
        try {
            mode=(BlockMode)Context.BLOCK.get(ray);
            fluid=(FluidMode)Context.FLUID.get(ray);
            Object context=Context.ACTOR.get(ray);
            entity=context instanceof EntitySelectionContext ? ((EntitySelectionContext)context).getEntity() : null;
            if (entity==null && context!=ISelectionContext.empty()) return local;
        } catch (IllegalAccessException failure) { throw new IllegalStateException(failure); }
        if (entity instanceof ActorReference || (world.isClientSide
                ? world!=server.runtime.mc.level || entity!=null && entity!=server.runtime.mc.player || !LegacyBindings.inOverworld(server.runtime.mc)
                : world!=server.level)) return local;
        if (world.isClientSide && !server.runtime.mc.isSameThread()) return local;
        LegacyBox box=server.box;
        if (box==null || box.archived() || !box.live()) return local;
        BlockBoxManifest basis=box.manifest();
        boolean block=local.getType()==RayTraceResult.Type.BLOCK;
        boolean projected=block && LegacyTerrainAccess.valid(local.getBlockPos()) && !box.owns(LegacyBlockAccess.address(local.getBlockPos()));
        boolean blocker=block && !projected;
        boolean terrain=world.isClientSide && (projected || IBlockReader.traverseBlocks(new RayTraceContext(from,
            blocker ? local.getLocation() : to,mode,fluid,null),
            (ctx,at)->LegacyTerrainAccess.valid(at) && !box.owns(at.asLong()) ? Boolean.TRUE : null,ctx->Boolean.FALSE));
        SpaceMotion.Hit hit=ZoneWorld.clipSpace(entity,world,world.isClientSide,point(from),point(to),
            SpaceMotion.RayBlock.valueOf(mode.name()),SpaceMotion.RayFluid.valueOf(fluid.name()),terrain,
            world.isClientSide && !independent,independent,entity==null ? null : key->NativeBodies.motionSample(key,entity));
        BlockRayTraceResult nearest=nearest(local,world,ray,box,basis,hit,terrain,projected,blocker);
        if (!world.isClientSide || box.manifest()!=basis) return nearest;
        ClientWorld level=(ClientWorld)world;
        SpaceTracking.Watch watch=SpaceClient.current(level);
        if (watch!=null && watch.manifest==basis) {
            if (nearest instanceof MovingHit) {
                MovingHit moving=(MovingHit)nearest;
                BlockPos at=moving.getBlockPos();
                if (watch.owns(at) && watch.pose(moving.space)!=null && SpaceClient.get(level.getChunkSource(),at.getX()>>4,at.getZ()>>4)!=null)
                    nearest=local;
            }
            double limit=nearest.getType()==RayTraceResult.Type.BLOCK ? from.distanceToSqr(nearest.getLocation()) : Double.POSITIVE_INFINITY;
            for (java.util.Map.Entry<UUID,AxisAlignedBB> entry:watch.grids.entrySet()) {
                UUID id=entry.getKey();
                Pose pose=watch.pose(id);
                if (pose==null) continue;
                Vector3d a=vector(pose.local(from.x,from.y,from.z)),b=vector(pose.local(to.x,to.y,to.z));
                AxisAlignedBB bounds=entry.getValue();
                if (Math.max(a.x,b.x)<bounds.minX || Math.min(a.x,b.x)>bounds.maxX
                    || Math.max(a.y,b.y)<bounds.minY || Math.min(a.y,b.y)>bounds.maxY
                    || Math.max(a.z,b.z)<bounds.minZ || Math.min(a.z,b.z)>bounds.maxZ) continue;
                BlockRayTraceResult grid=trace(box,world,new RayTraceContext(a,b,mode,fluid,null),ray,false,id);
                if (grid.getType()!=RayTraceResult.Type.BLOCK) continue;
                Vector3d p=grid.getLocation(),physical=vector(pose.global(p.x,p.y,p.z));
                double distance=from.distanceToSqr(physical);
                if (distance>=limit) continue;
                nearest=new MovingHit(id,grid,physical,independent || !Features.OUTLINE ? java.util.Collections.emptyList()
                    : outline(ray,world,grid.getBlockPos(),pose));
                limit=distance;
            }
        }
        if (independent && nearest instanceof MovingHit) Count.SPACE_WORLD_RAY_SELECTED.hit();
        return nearest;
    }

    private static BlockRayTraceResult nearest(BlockRayTraceResult local,World world,RayTraceContext ray,LegacyBox box,
            BlockBoxManifest basis,SpaceMotion.Hit hit,boolean terrain,boolean projected,boolean blocker) {
        Vector3d from=ray.getFrom();
        if (hit==null || box.manifest()!=basis)
            return terrain && projected ? new ProjectedHit(local,basis.layoutRevision()) : local;
        if (terrain && projected) {
            local=trace(box,world,ray,ray,false,null);
            blocker=local!=null && local.getType()==RayTraceResult.Type.BLOCK;
        }
        if (blocker && (!hit.block()
                || from.distanceToSqr(local.getLocation())<=from.distanceToSqr(vector(hit.physical())))) return local;
        if (hit.space()!=null) {
            UUID id=basis.boundSpace(hit.cell());
            if (id!=null && !id.equals(hit.space())) return local;
            return new MovingHit(hit);
        }
        if (!terrain || !hit.block() || box.owns(hit.cell())) return local;
        return new OutlinedHit(hit);
    }

    public static Vector3d blockPoint(BlockRayTraceResult hit) {
        return hit instanceof MovingHit ? ((MovingHit)hit).local.getLocation() : hit.getLocation();
    }

    public static double distance(double original,Entity actor,double x,double y,double z,double offsetY) {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyBox box=server==null ? null : server.box;
        if (box==null || (actor.level.isClientSide
                ? actor.level!=server.runtime.mc.level || !LegacyBindings.inOverworld(server.runtime.mc)
                : actor.level!=server.level || Thread.currentThread()!=server.thread)) return original;
        BlockPos pos=new BlockPos(x,y,z);
        if (!LegacyTerrainAccess.valid(pos)) return original;
        long cell=LegacyBlockAccess.address(pos);
        UUID space=box.manifest().boundSpace(cell);
        if (space==null || !box.owns(cell) || LegacyInteraction.inSpace(actor,space)) return original;
        SpaceMotion.Vector point=ZoneWorld.physical(actor.level,actor.level.isClientSide,space,cell,new SpaceMotion.Vector(x,y,z));
        if (point==null) return original;
        double dx=point.x()-actor.getX(),dy=point.y()-actor.getY()-offsetY,dz=point.z()-actor.getZ();
        return dx*dx+dy*dy+dz*dz;
    }
}
