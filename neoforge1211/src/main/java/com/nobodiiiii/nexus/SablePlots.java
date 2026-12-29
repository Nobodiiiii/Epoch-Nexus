package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.TerrainOccupancy;
import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.terrain.Presence;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import net.minecraft.world.entity.Entity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.serialization.Codec;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import org.joml.Quaterniondc;
import org.joml.Quaternionf;
import org.joml.Vector3dc;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.UUID;
import java.util.function.Consumer;

/** Optional Sable 2 public spatial API. Neither endpoint requires Sable to load Nexus. */
public final class SablePlots implements MovingPlots.Provider {
    private static SablePlots installed;
    private MethodHandle getPlot, plotBounds, toAabb;
    private final MethodHandle container, inBounds, plot, removed, uniqueId, logical, render;
    private final MethodHandle clipPose;
    private final MethodHandle origin, plotShift, sideShift, lookup, liveId;
    private final ThreadLocal<Grid> grids=new ThreadLocal<>();
    private final MethodHandle subLevels, boundingBox, toMojang;
    private final MethodHandle local, global, normal, orientation, scale, empty, byId;
    private final Method addTicket, removeTicket;
    private final Object ticketType;
    private final SableContacts contacts;

    static void register() {
        if (!ModList.get().isLoaded("sable")) {
            RuntimeDiagnostics.spatialAdapter("absent");
            return;
        }
        MovingPlots.requireReservation();
        if (!Features.SPACE) {
            RuntimeDiagnostics.spatialAdapter("disabled");
            return;
        }
        try {
            installed = new SablePlots();
            MovingPlots.install(installed);
            PlotModels.register();
            RuntimeDiagnostics.spatialAdapter("bound");
        }
        catch (ReflectiveOperationException | LinkageError unavailable) {
            RuntimeDiagnostics.spatialAdapter("failed:" + unavailable.getClass().getSimpleName());
            NexusLog.ERROR.log("Cannot bind Sable sub-level API: " + unavailable);
        }
    }

    static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName("dev.ryanhcode.sable." + name, false, SablePlots.class.getClassLoader());
    }

    SablePlots() throws ReflectiveOperationException {
        SableTerrain.bind();
        SableStorage.bind();
        contacts = new SableContacts();
        var grid = type("api.sublevel.SubLevelContainer");
        var server = type("api.sublevel.ServerSubLevelContainer");
        var sub = type("sublevel.SubLevel");
        var serverSub = type("sublevel.ServerSubLevel");
        var area = type("sublevel.plot.LevelPlot");
        var pose = type("companion.math.Pose3dc");
        var ticket = type("api.sublevel.ticket.SubLevelLoadingTicketType");
        container = handle(grid,"getContainer", Level.class);
        subLevels = handle(grid,"getAllSubLevels");
        boundingBox = handle(sub,"boundingBox");
        toMojang = handle(type("companion.math.BoundingBox3dc"),"toMojang");
        inBounds = handle(grid,"inBounds", ChunkPos.class);
        plot = handle(grid,"getPlot", ChunkPos.class);
        byId = handle(grid,"getSubLevel", UUID.class);
        origin=handle(grid,"getOrigin");
        plotShift=handle(grid,"getLogPlotSize");
        sideShift=handle(grid,"getLogSideLength");
        lookup=handle(grid,"getSubLevel",int.class,int.class)
            .asType(MethodType.methodType(Object.class,Object.class,int.class,int.class));
        empty = handle(area,"newEmptyChunk", ChunkPos.class);
        removed = handle(sub,"isRemoved");
        uniqueId = handle(sub,"getUniqueId");
        var absent=MethodHandles.dropArguments(MethodHandles.constant(UUID.class,null),0,sub);
        liveId=MethodHandles.guardWithTest(removed,absent,uniqueId)
            .asType(MethodType.methodType(UUID.class,Object.class));
        logical = handle(sub,"logicalPose");
        render = handle(type("sublevel.ClientSubLevel"),"renderPose");
        clipPose = handle(type("mixinterface.clip_overwrite.LevelPoseProviderExtension"),"sable$getPose",sub);
        local = handle(pose,"transformPositionInverse", Vec3.class);
        global = handle(pose,"transformPosition", Vec3.class);
        normal = handle(pose,"transformNormal", Vec3.class);
        orientation = handle(pose,"orientation");
        scale = handle(pose,"scale");
        addTicket = server.getMethod("addForceLoadTicket", serverSub, ticket, Object.class);
        removeTicket = server.getMethod("removeForceLoadTicket", serverSub, ticket, Object.class);
        ticketType = ticket.getMethod("create", ResourceLocation.class, Codec.class)
            .invoke(null, ResourceLocation.fromNamespaceAndPath(ModIdentity.ID, "plot"), Codec.STRING);
    }

    static Object call(Method method, Object target, Object... args) {
        try { return method.invoke(target, args); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException(method.getName(), error); }
    }

    static MethodHandle handle(Class<?> type,String name,Class<?>... parameters) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().unreflect(type.getMethod(name,parameters));
    }

    static Object call(MethodHandle method,Object target) {
        try { return method.invoke(target); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(method.toString(),failure); }
    }

    static Object call(MethodHandle method,Object target,Object argument) {
        try { return method.invoke(target,argument); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(method.toString(),failure); }
    }

    static boolean test(MethodHandle method,Object target) {
        try { return (boolean)method.invoke(target); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(method.toString(),failure); }
    }

    private static boolean test(MethodHandle method,Object target,Object argument) {
        try { return (boolean)method.invoke(target,argument); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(method.toString(),failure); }
    }

    // Resolve optional renderer classes only on first capture. Unknown renderers
    // and the single-block path must retain the normal capture.
    private static final class Layers {
        static final Layers INSTANCE=bind();
        final Class<?> fancy=type("sublevel.render.fancy.FancySubLevelRenderData");
        final Class<?> chunked=type("sublevel.render.vanilla.VanillaChunkedSubLevelRenderData");
        final MethodHandle data=handle(type("sublevel.ClientSubLevel"),"getRenderData");
        final MethodHandle occlusion=handle(fancy,"getOcclusionData");
        final MethodHandle hasLayer=handle(occlusion.type().returnType(),"hasLayer",RenderType.class);
        final MethodHandle sections=handle(chunked,"allRenderSections");

        Layers() throws ReflectiveOperationException {}
        static Layers bind() {
            try { return new Layers(); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                ZoneRenderSession.diagnostic("zoneSpaceLayerFallback",unavailable.toString());
                return null;
            }
        }
    }

    public static boolean hasLayer(Collection<?> spaces,RenderType layer) {
        var api=Layers.INSTANCE;
        if (api==null) return true;
        try {
            for (var space:spaces) {
                var data=call(api.data,space);
                if (data==null) return true;
                if (data.getClass()==api.fancy) {
                    if (test(api.hasLayer,call(api.occlusion,data),layer)) return true;
                } else if (data.getClass()==api.chunked) {
                    for (var section:(Iterable<?>)call(api.sections,data))
                        if (!(section instanceof SectionRenderDispatcher.RenderSection part)
                                || !part.getCompiled().isEmpty(layer)) return true;
                } else return true;
            }
            return false;
        } catch (RuntimeException | LinkageError unavailable) {
            ZoneRenderSession.diagnostic("zoneSpaceLayerFallback",unavailable.toString());
            return true;
        }
    }

    // ClientSubLevel.boundingBox() encloses the last two logical poses.
    // A rotating corner can travel outside both, so also transform the
    // padded local plot at the actual pose used by both render dispatchers.
    public static ZoneCameraMath.ScissorRect screenArea(ZoneCameraMath.CameraFramePacket camera, Collection<?> spaces) {
        var api = installed;
        if (api != null) try {
            if (api.toAabb == null) {
                api.getPlot = handle(type("sublevel.SubLevel"),"getPlot");
                api.plotBounds = handle(type("sublevel.plot.LevelPlot"),"getBoundingBox");
                api.toAabb = handle(type("companion.math.BoundingBox3ic"),"toAABB");
            }
            var boxes = new ArrayList<Presence>(spaces.size());
            for (var space : spaces) {
                var world = (AABB)call(api.toMojang, call(api.boundingBox, space));
                var local = (AABB)call(api.toAabb, call(api.plotBounds, call(api.getPlot, space)));
                local = local.inflate(ZoneCameraMath.MODEL_REACH);
                var pose = call(api.render, space);
                for (int i = 0; i < 8; i++) {
                    var corner = new Vec3((i & 1) == 0 ? local.minX : local.maxX,
                        (i & 2) == 0 ? local.minY : local.maxY, (i & 4) == 0 ? local.minZ : local.maxZ);
                    var point = (Vec3)call(api.global, pose, corner);
                    world = world.minmax(new AABB(point, point));
                }
                boxes.add(new Presence(Presence.SPACE, world.minX, world.minY, world.minZ,
                    world.maxX, world.maxY, world.maxZ, false));
            }
            return ZoneCameraMath.actorArea(camera, boxes);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            ZoneRenderSession.diagnostic("zoneSpaceClipFallback", unavailable.toString());
        }
        return new ZoneCameraMath.ScissorRect(0, 0, camera.width, camera.height);
    }

    @Override public com.nobodiiiii.nexus.zone.ZoneCells requiredRemainder(ServerLevel level, UUID id,
            java.util.function.Predicate<BlockPos> clearing) throws java.io.IOException {
        return SableStorage.requiredRemainder(level,id,clearing);
    }

    // Read global bounds on the server even when the peer has stopped requesting frames.
    @Override public void visibleBounds(ServerLevel level, Consumer<AABB> visit) {
        var grid = call(container,level);
        if (grid == null) return;
        for (var sub : (Iterable<?>)call(subLevels,grid)) {
            if (!test(removed,sub))
                visit.accept((AABB)call(toMojang,call(boundingBox,sub)));
        }
    }

    @Override public boolean reserved(Level level, ChunkPos column) {
        var grid = call(container,level);
        return grid != null && test(inBounds,grid,column);
    }

    // SubLevelContainer.inBounds compares (chunk >> logPlotSize) - origin
    // with [0, 1 << logSideLength). These four fields are final on the level's
    // container. Keep the entire grid reserved, including plots not yet occupied.
    @Override public boolean excludeReserved(ServerLevel level,TerrainOccupancy occupancy) {
        var grid=call(container,level);
        if (grid==null) return false;
        var base=(org.joml.Vector2i)call(origin,grid);
        int shift=(int)call(plotShift,grid), logSide=(int)call(sideShift,grid);
        if (shift<0 || shift>30 || logSide<0 || logSide>30
                || Math.abs((long)base.x)>Integer.MAX_VALUE-ChunkKey.LIMIT
                || Math.abs((long)base.y)>Integer.MAX_VALUE-ChunkKey.LIMIT) {
            occupancy.disable();
            NexusLog.ERROR.log("移动空间保留范围超出可验证的区块坐标");
            return true;
        }
        long side=1L<<logSide;
        long x0=Math.max(-ChunkKey.LIMIT,(long)base.x<<shift), z0=Math.max(-ChunkKey.LIMIT,(long)base.y<<shift);
        long x1=Math.min(ChunkKey.LIMIT,(base.x+side)<<shift), z1=Math.min(ChunkKey.LIMIT,(base.y+side)<<shift);
        if (x0<x1 && z0<z1) occupancy.exclude((int)x0,(int)z0,(int)x1,(int)z1);
        return true;
    }

    @Override public SpaceMotion.Result collide(ServerLevel level, Entity actor, SpaceMotion.Query query) {
        var grid=call(container,level);
        if (grid==null) return null;
        var prior=query.support()==null ? null : call(byId,grid,query.support());
        if (prior!=null && test(removed,prior)) prior=null;
        return contacts.solve(level,actor,query,prior,uniqueId);
    }
    // Grid geometry is final for the lifetime of a container. The occupant,
    // removal flag and UUID are mutable even within a single simulation tick.
    private static final class Grid {
        final WeakReference<Object> container;
        final int x,z,shift,side;
        Grid(Object grid,org.joml.Vector2i origin,int shift,int side) {
            this.container=new WeakReference<>(grid);
            x=origin.x;
            z=origin.y;
            this.shift=shift;
            this.side=side;
        }
    }

    private Object occupant(Object grid,ChunkPos column) {
        return occupant(grid,column.x,column.z);
    }

    private Object occupant(Object grid,int cx,int cz) {
        if (grid==null) return null;
        var cached=grids.get();
        if (cached==null || cached.container.get()!=grid) {
            cached=new Grid(grid,(org.joml.Vector2i)call(origin,grid),(int)call(plotShift,grid),1<<(int)call(sideShift,grid));
            grids.set(cached);
        }
        int x=(cx>>cached.shift)-cached.x, z=(cz>>cached.shift)-cached.z;
        if (x<0 || z<0 || x>=cached.side || z>=cached.side) return null;
        try { return (Object)lookup.invokeExact(grid,x,z); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(failure); }
    }

    @Override public UUID id(Level level, ChunkPos column) {
        return identity(occupant(call(container,level),column));
    }
    @Override public UUID id(Level level,int cx,int cz) {
        return identity(occupant(call(container,level),cx,cz));
    }
    static UUID idIn(Object grid,int cx,int cz) {
        return installed.identity(installed.occupant(grid,cx,cz));
    }
    static UUID idIn(Object grid,ChunkPos column) {
        return installed.identity(installed.occupant(grid,column));
    }
    private UUID identity(Object sub) {
        if (sub==null) return null;
        try {
            UUID value=(UUID)liveId.invokeExact(sub);
            RuntimeDiagnostics.space(value);
            return value;
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException(failure); }
    }
    @Override public BlockState geometry(Level level,BlockPos pos) {
        return SableStorage.geometry(level,pos);
    }
    @Override public net.minecraft.world.phys.shapes.VoxelShape shape(Level level,BlockPos pos,boolean outline) {
        var view=SableStorage.view(level,pos);
        if (view==null) return null;
        if (!outline) RuntimeDiagnostics.Count.SPACE_GRID_COLLISION.hit();
        return outline ? view.outline() : view.collision();
    }
    @Override public MovingPlots.Pose pose(Level level, ChunkPos column) {
        var sub = occupant(call(container,level),column);
        return sub == null || test(removed,sub) ? null : transform(call(level.isClientSide ? render : logical, sub));
    }

    /** Sable has already compared terrain and all sub-levels. For a world
     * query hitting a peer-owned cell expose its point in the input frame,
     * using the very pose supplier selected by the native clip. */
    public static BlockHitResult worldHit(BlockGetter access,ClipContext ray,BlockHitResult hit) {
        var api=installed;
        if (api==null || !(access instanceof Level level) || !level.isClientSide
                || hit.getType()!=HitResult.Type.BLOCK || hit instanceof MovingPlots.SpaceHit) return hit;
        var box=ModernTerrain.session(level);
        if (box==null || !box.live()) return hit;
        var pos=hit.getBlockPos();
        var expected=box.manifest().boundSpace(pos.asLong());
        if (expected==null || box.owns(level,pos)) return hit;
        var grid=call(api.container,level);
        var sub=api.occupant(grid,pos.getX()>>4,pos.getZ()>>4);
        if (!expected.equals(api.identity(sub))) return hit;
        var origin=BlockPos.containing(ray.getFrom());
        if (api.occupant(grid,origin.getX()>>4,origin.getZ()>>4)!=null) return hit;
        var pose=api.transform(call(api.clipPose,level,sub));
        return new MovingPlots.SpaceHit(expected,hit,pose.global(hit.getLocation()),false);
    }
    static MovingPlots.Pose renderPose(Level level,ChunkPos column,UUID expected) {
        var api=installed;
        var sub=api.occupant(call(api.container,level),column);
        return expected.equals(api.identity(sub)) ? api.transform(call(api.render,sub)) : null;
    }

    static SpaceCellViews.Poses clientPoses(Level level,ChunkPos column,UUID expected) {
        var api=installed;
        var sub=api.occupant(call(api.container,level),column);
        if (!expected.equals(api.identity(sub))) return null;
        var at=new Vec3(column.getMinBlockX(),0,column.getMinBlockZ());
        return new SpaceCellViews.Poses(api.snapshot(call(api.logical,sub),at),api.snapshot(call(api.render,sub),at));
    }

    private SpaceCellViews.Pose snapshot(Object pose,Vec3 at) {
        var p=(Vec3)call(global,pose,at);
        var q=(Quaterniondc)call(orientation,pose);
        var s=(Vector3dc)call(scale,pose);
        return new SpaceCellViews.Pose(new SpaceMotion.Vector(at.x,at.y,at.z),new SpaceMotion.Vector(p.x,p.y,p.z),
            q.x(),q.y(),q.z(),q.w(),s.x(),s.y(),s.z());
    }
    // Always call Sable's renderPose for this partial tick. Only the adapter
    // around the native pose object can be reused across frames.
    private final ThreadLocal<PoseAdapter> adapters=new ThreadLocal<>();

    MovingPlots.Pose transform(Object pose) {
        var cached=adapters.get();
        if (cached==null || cached.pose!=pose) {
            cached=new PoseAdapter(pose);
            adapters.set(cached);
        }
        return cached;
    }

    private final class PoseAdapter implements MovingPlots.Pose {
        private final Object pose;
        PoseAdapter(Object pose) { this.pose=pose; }
        @Override public Vec3 local(Vec3 point) { return (Vec3)call(local, pose, point); }
        @Override public Vec3 global(Vec3 point) { return (Vec3)call(global, pose, point); }
        @Override public Vec3 normal(Vec3 direction) { return (Vec3)call(normal, pose, direction); }
        @Override public void rotate(PoseStack stack) {
            stack.mulPose(new Quaternionf((Quaterniondc)call(orientation, pose)));
            var size = (Vector3dc)call(scale, pose);
            stack.scale((float)size.x(), (float)size.y(), (float)size.z());
        }
    }
    @Override public boolean ensure(ServerLevel level, ChunkPos column, UUID expected) {
        var grid=call(container,level);
        if (!expected.equals(identity(occupant(grid,column)))) return false;
        if (level.getChunkSource().getChunkNow(column.x, column.z) == null)
            call(empty, call(plot,grid,column),column);
        return level.getChunkSource().getChunkNow(column.x, column.z) != null;
    }
    @Override public void ticket(ServerLevel level, UUID id, UUID zone, boolean add) {
        var grid = call(container,level);
        if (grid == null) return;
        var sub = call(byId, grid, id);
        if (sub != null) call(add ? addTicket : removeTicket, grid, sub, ticketType, zone.toString());
    }
}
