package com.nobodiiiii.nexus;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.BlockCall;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.SpaceBlocks;
import com.nobodiiiii.nexus.box.SpaceCellViews;
import com.nobodiiiii.nexus.box.SpaceBlocks.Cell;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.*;

import static com.nobodiiiii.nexus.SablePlots.call;
import static com.nobodiiiii.nexus.SablePlots.handle;
import static com.nobodiiiii.nexus.SablePlots.type;

/** Native spatial transform and collision bindings. No block entity or mod state is imported. */
public final class SableStorage {
    private SableStorage() {}
    private static final class Api {
        final Method remove;
        final MethodHandle apply,rotation,world,container,lookup;
        final MethodHandle isRemoved,uniqueId,logical,mass,center,pivot,toWorld;
        final MethodHandle owner,plot,getBounds,setBounds,rebuildBounds,fromCells,selfMass;
        final MethodHandle loadedChunks,holderChunk,blockMass;
        final Object emptyBounds;
        final MethodHandle change;
        final Object removed;
        Api() throws ReflectiveOperationException {
            var transform=type("api.SubLevelAssemblyHelper$AssemblyTransform");
            apply=handle(transform,"apply",BlockPos.class);
            rotation=handle(transform,"getRotation");
            world=handle(transform,"getLevel");
            // A descriptor-specific lookup avoids resolving unrelated network event signatures.
            change=MethodHandles.publicLookup().findStatic(type("SableCommonEvents"),"handleBlockChange",
                MethodType.methodType(void.class,ServerLevel.class,LevelChunk.class,int.class,int.class,int.class,
                    BlockState.class,BlockState.class));
            var grid=type("api.sublevel.SubLevelContainer");
            container=handle(grid,"getContainer",Level.class);
            lookup=handle(grid,"getSubLevel",UUID.class);
            var reason=type("sublevel.storage.SubLevelRemovalReason");
            removed=reason.getField("REMOVED").get(null);
            remove=grid.getMethod("removeSubLevel",type("sublevel.SubLevel"),reason);
            var sub=type("sublevel.SubLevel");
            isRemoved=handle(sub,"isRemoved");
            uniqueId=handle(sub,"getUniqueId");
            var area=type("sublevel.plot.LevelPlot");
            loadedChunks=handle(area,"getLoadedChunks");
            holderChunk=handle(type("sublevel.plot.PlotChunkHolder"),"getChunk");
            blockMass=handle(type("physics.config.block_properties.PhysicsBlockPropertyHelper"),"getMass",
                net.minecraft.world.level.BlockGetter.class,BlockPos.class,BlockState.class);
            var bounds=type("companion.math.BoundingBox3i");
            owner=handle(area,"getSubLevel");
            plot=handle(sub,"getPlot");
            getBounds=handle(area,"getBoundingBox");
            setBounds=handle(area,"setBoundingBox",type("companion.math.BoundingBox3ic"));
            rebuildBounds=handle(area,"updateBoundingBox");
            fromCells=handle(bounds,"from",Iterable.class);
            emptyBounds=bounds.getField("EMPTY").get(null);
            selfMass=MethodHandles.publicLookup().findVirtual(type("sublevel.ServerSubLevel"),"getSelfMassTracker",
                MethodType.methodType(type("api.physics.mass.MassTracker")));
            logical=handle(sub,"logicalPose");
            mass=handle(type("api.physics.PhysicsPipelineBody"),"getMassTracker");
            center=handle(type("api.physics.mass.MassData"),"getCenterOfMass");
            var pose=type("companion.math.Pose3d");
            pivot=handle(pose,"rotationPoint");
            toWorld=handle(pose,"transformPosition",Vector3d.class);
        }
    }
    private static volatile Api api;
    static void bind() throws ReflectiveOperationException { api=new Api(); }

    public record Plan(List<BlockPos> local,SpaceBlocks.Prepared remote) {}

    /** Only the new, still empty plot can be discarded when preflight declines. */
    private static final class Unavailable extends RuntimeException {
        final UUID allocated;
        Unavailable(UUID allocated,BlockPos from,BlockPos to,String reason) {
            super("Storage unavailable at "+from.toShortString()+" -> "+to.toShortString()+" ("+reason+")");
            this.allocated=allocated;
        }
    }

    public static Object assemble(ServerLevel level, BlockPos anchor, Iterable<BlockPos> positions,
                                  Object bounds, Operation<Object> original) {
        var scope=ZoneWorld.beginBlockCallback(level);
        try {
            return original.call(level,anchor,positions,bounds);
        } catch (Unavailable denied) {
            if (denied.allocated==null) {
                rejected(denied);
                throw denied;
            }
            var grid=call(api.container,level);
            var sub=call(api.lookup,grid,denied.allocated);
            rejected(denied);
            if (sub!=null) {
                if (call(api.getBounds,call(api.plot,sub))!=api.emptyBounds) throw denied;
                call(api.remove,grid,sub,api.removed);
            }
            return null;
        } finally { if (scope!=null) scope.endBlockCallback(); }
    }

    private static void rejected(Unavailable denied) {
        ModernTerrain.moveRefused(denied.getMessage());
    }

    public static Plan check(ServerLevel level,BlockPos anchor,Object transform,Iterable<BlockPos> positions) {
        var box=BlockBoxWorldStore.session(level);
        if (box==null || box.archived()) return null;
        // assembleBlocks maps its anchor to the newly allocated plot's center.
        // A member of the input list is never proof of the allocation's identity.
        var center=(BlockPos)call(api.apply,transform,anchor);
        var allocated=SablePlots.idIn(call(api.container,level),new ChunkPos(center));
        if (allocated==null) throw new Unavailable(null,anchor,center,"missing_allocated_space");
        return plan(box,transform,positions,allocated);
    }

    private static Plan plan(BlockBoxWorldStore.Session box,Object transform,Iterable<BlockPos> positions,UUID allocated) {
        var level=box.level();
        var local=new ArrayList<BlockPos>();
        var remote=new ArrayList<Cell>();
        var landings=new ArrayList<Cell>();
        var caller=ZoneWorld.blockCaller();
        var grid=call(api.container,level);
        for (var p:positions) {
            var from=p.immutable();
            boolean nativeMove=box.owns(from);
            if (nativeMove) local.add(from);
            if (nativeMove && (allocated!=null || call(api.world,transform)!=level)) continue;
            var to=(BlockPos)call(api.apply,transform,from);
            if (nativeMove && box.permitsWrite(to)) continue;
            var source=SablePlots.idIn(grid,new ChunkPos(from));
            if (nativeMove && source==null) continue;
            if (!Features.SPACE_TRANSFER) throw new Unavailable(allocated,from,to,"space_transfer_disabled");
            var target=SablePlots.idIn(grid,new ChunkPos(to));
            if (caller==null || caller!=ZoneWorld.of(level) || box.blocks()==null)
                throw new Unavailable(allocated==null ? target : allocated,from,to,"unavailable_state");
            if ((target==null && source==null) || call(api.world,transform)!=level
                    || allocated!=null && !allocated.equals(target))
                throw new Unavailable(allocated==null ? target : allocated,from,to,"space_mismatch");
            var rotation=(Rotation)call(api.rotation,transform);
            var request=new BlockCall.Move(to.asLong(),source,target,rotation.ordinal());
            (nativeMove ? landings : remote).add(new Cell(from,to,request));
        }
        if (remote.isEmpty() && landings.isEmpty()) return null;
        var first=remote.isEmpty() ? landings.get(0) : remote.get(0);
        try {
            var prepared=SpaceBlocks.prepare(box,caller.blockSession(),remote,landings);
            Count.SPACE_MOVE_PREPARED.hit();
            return new Plan(local,prepared);
        } catch (IOException | IllegalArgumentException failure) {
            throw new Unavailable(allocated==null ? first.operation().targetSpace() : allocated,
                first.from(),first.to(),failure.getMessage());
        }
    }

    public static void move(ServerLevel level,Object transform,Iterable<BlockPos> positions,Operation<Void> original) {
        var box=BlockBoxWorldStore.session(level);
        if (box==null || box.archived()) {
            original.call(level,transform,positions);
            return;
        }
        var scope=ZoneWorld.beginBlockCallback(level);
        try {
            var plan=plan(box,transform,positions,null);
            if (plan==null) original.call(level,transform,positions);
            else commit(level,transform,plan,original);
        } catch (Unavailable denied) {
            rejected(denied);
            if (denied.allocated!=null) throw new IllegalStateException(denied.getMessage(),denied);
        } finally { if (scope!=null) scope.endBlockCallback(); }
    }

    /** The native helper moves attachments between preflight and movement. Use
     * the grant checked before those side effects and never open a second batch. */
    public static void commit(ServerLevel level,Object transform,Plan plan,Operation<Void> original) {
        var box=BlockBoxWorldStore.session(level);
        var scope=ZoneWorld.blockCaller();
        try {
            if (box==null || scope==null || scope!=ZoneWorld.of(level))
                throw new IOException("Space move grant changed after preflight");
            var grid=call(api.container,level);
            SpaceBlocks.commit(box,scope.blockSession(),plan.remote,(cell,result) -> {
                if (cell.operation().sourceSpace()!=null)
                    update(level,grid,cell.from(),cell.operation().sourceSpace(),null);
                if (cell.operation().targetSpace()!=null)
                    update(level,grid,cell.to(),cell.operation().targetSpace(),result);
                Nexus.bridge().diagnostics.put("spaceMove",cell.from().toShortString()+" -> "+cell.to().toShortString());
            });
        } catch (IOException | RuntimeException failure) {
            String message="Space batch failed ("+plan.local.size()+" local, "+plan.remote.cells().size()+" remote) "+failure;
            ModernTerrain.moveRefused(message);
            throw new IllegalStateException(message,failure);
        }
        if (!plan.local.isEmpty()) original.call(level,transform,plan.local);
        Count.SPACE_MOVE_APPLIED.hit();
    }

    /** Immutable native properties only. No world, mutable tile, or player crosses threads. */
    record View(UUID space,BlockState shape,BlockState material,BlockCall.SpaceView sample,
                VoxelShape collision,VoxelShape outline) {}
    private record Seen(UUID space,WeakReference<Object> body,View view) {}
    private static final class Index {
        final Map<Long,Seen> cells=new HashMap<>();
        final Map<Long,Set<Long>> chunks=new HashMap<>();
        final Map<Long,Integer> sections=new HashMap<>();
        final Set<Long> cold=new HashSet<>();
        final Map<Object,UUID> loading=new WeakHashMap<>();
        WeakReference<SpaceCellViews> connection=new WeakReference<>(null);
        final Set<Long> requested=new HashSet<>();
        long requestLayout=-1;
        private Map<Long,UUID> bindings;
        private final Map<UUID,List<Long>> bySpace=new HashMap<>();

        List<Long> positions(Map<Long,UUID> current,UUID id) {
            // The manifest freezes the bindings map. A new map also covers
            // rebinding a cell without changing the number of occupied cells.
            if (bindings!=current) {
                bySpace.clear();
                current.forEach((key,space) -> bySpace.computeIfAbsent(space,k -> new ArrayList<>()).add(key));
                bindings=current;
            }
            return bySpace.getOrDefault(id,List.of());
        }

        void set(BlockPos pos,Seen next) {
            long key=pos.asLong();
            requested.remove(key);
            var old=next==null ? cells.remove(key) : cells.put(key,next);
            cold.remove(key);
            boolean occupied=next!=null && next.view!=null;
            if ((old!=null && old.view!=null)==occupied) return;
            long column=ChunkPos.asLong(pos.getX()>>4,pos.getZ()>>4);
            long section=net.minecraft.core.SectionPos.asLong(pos);
            if (occupied) {
                chunks.computeIfAbsent(column,k -> new HashSet<>()).add(key);
                sections.merge(section,1,Integer::sum);
            } else {
                var positions=chunks.get(column);
                positions.remove(key);
                if (positions.isEmpty()) chunks.remove(column);
                sections.compute(section,(k,n) -> n==1 ? null : n-1);
            }
        }
    }
    private static final Map<ServerLevel,Index> active=new WeakHashMap<>();
    private static final Map<Object,Vector3dc> savedPivots=new WeakHashMap<>();

    static boolean loading(ServerLevel level) {
        var index=active.get(level);
        return index!=null && !index.loading.isEmpty();
    }

    /** The container checks mass before the physics observer gets its first
     * chance to attach remote materials. Never defer removal of a replacement. */
    public static boolean loadingBody(Level level,Object container,Object body) {
        if (!(level instanceof ServerLevel server)) return false;
        var index=active.get(server);
        if (index==null || index.loading.isEmpty()) return false;
        var id=index.loading.get(body);
        return id!=null && id.equals(call(api.uniqueId,body)) && call(api.lookup,container,id)==body;
    }

    public static boolean loadingPlot(Level level,Object container,Object plot) {
        return level instanceof ServerLevel server && loading(server)
            && loadingBody(level,container,call(api.owner,plot));
    }

    public static boolean hasCells(ServerLevel level,net.minecraft.core.SectionPos section) {
        var index=active.get(level);
        return index!=null && index.sections.containsKey(section.asLong());
    }

    public static void bounds(LevelChunk chunk,java.util.function.BiConsumer<BlockPos,BlockState> include) {
        if (!(chunk.getLevel() instanceof ServerLevel server) || !server.getServer().isSameThread()) return;
        var index=active.get(server);
        if (index==null) return;
        var keys=index.chunks.get(chunk.getPos().toLong());
        if (keys==null) return;
        // The same storage column can be reallocated before refresh retires its
        // old samples. Resolve the current body once for the entire column.
        var box=BlockBoxWorldStore.session(server);
        if (box==null || box.archived()) return;
        var grid=call(api.container,server);
        var space=grid==null ? null : SablePlots.idIn(grid,chunk.getPos());
        var body=space==null ? null : call(api.lookup,grid,space);
        if (body==null || SablePlots.test(api.isRemoved,body)) return;
        var bindings=box.manifest().spaces();
        for (long key:keys) {
            var cell=index.cells.get(key);
            if (cell==null || cell.view==null || cell.body.get()!=body
                    || !space.equals(cell.space) || !space.equals(bindings.get(key))) continue;
            var pos=BlockPos.of(key);
            if (!box.nativeStorage(pos)) include.accept(pos,cell.view.shape);
        }
    }

    /** An explicit region does not create per-cell material bindings. The
     * native plot would be destroyed if its last occupied or massive cells
     * were retired. The receiver may still retain an unrepresentable cell. */
    static ZoneCells requiredRemainder(ServerLevel level,UUID id,java.util.function.Predicate<BlockPos> clearing)
            throws IOException {
        var grid=call(api.container,level);
        var body=grid==null ? null : call(api.lookup,grid,id);
        if (body==null || SablePlots.test(api.isRemoved,body) || !id.equals(call(api.uniqueId,body)))
            throw new BoxMigration.Pending("移动空间尚未加载 "+id);
        var plot=call(api.plot,body);
        var index=active.get(level);
        if (call(api.owner,plot)!=body || index!=null && index.loading.containsKey(body)
                || !connectedGridReady(level,body))
            throw new BoxMigration.Pending("移动空间材料尚未就绪 "+id);
        var occupied=new ZoneCells.Builder();
        var massive=new ZoneCells.Builder();
        boolean remaining=false;
        // The remote shape is for collisions. Use the material actually passed
        // to the native mass tracker, and only for confirmed live bindings.
        if (index!=null) {
            var box=BlockBoxWorldStore.session(level);
            if (box!=null) for (var key:index.positions(box.manifest().spaces(),id)) {
                var pos=BlockPos.of(key);
                var cell=ownerCell(level,pos);
                if (cell==null || cell.view==null) continue;
                if (blockMass(level,pos,cell.view.material)>0) return null;
                remaining=true;
            }
        }
        for (var holder:(Collection<?>)call(api.loadedChunks,plot)) {
            var chunk=(LevelChunk)call(api.holderChunk,holder);
            if (chunk==null || chunk.getLevel()!=level || !id.equals(SablePlots.idIn(grid,chunk.getPos())))
                throw new BoxMigration.Pending("移动空间区块尚未就绪 "+id);
            var scope=ModernTerrain.beginRawHeightmaps(chunk);
            try {
                var sections=chunk.getSections();
                for (int sy=0;sy<sections.length;sy++) {
                    var section=sections[sy];
                    if (section.hasOnlyAir()) continue;
                    int base=chunk.getSectionYFromSectionIndex(sy)<<4;
                    for (int i=0;i<4096;i++) {
                        int x=i&15,y=i>>8,z=i>>4&15;
                        var state=section.getBlockState(x,y,z);
                        if (state.isAir()) continue;
                        var pos=new BlockPos(chunk.getPos().getMinBlockX()+x,base+y,chunk.getPos().getMinBlockZ()+z);
                        double value=blockMass(level,pos,state);
                        if (!clearing.test(pos)) {
                            if (value>0) return null;
                            remaining=true;
                            continue;
                        }
                        occupied.set(pos.asLong(),true);
                        if (value>0) massive.set(pos.asLong(),true);
                    }
                }
            } finally { ModernTerrain.endRaw(scope); }
        }
        if (massive.size()!=0) return massive.build();
        return !remaining && occupied.size()!=0 ? occupied.build() : null;
    }

    private static double blockMass(ServerLevel level,BlockPos pos,BlockState state) {
        try { return (double)api.blockMass.invoke(level,pos,state); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("Cannot read native plot mass",failure); }
    }

    public static void splitRefused(BlockPos anchor) {
        String message="assembly declined at "+anchor.toShortString();
        if (!message.equals(Nexus.bridge().diagnostics.put("spaceSplitRefused",message)))
            NexusLog.WARNING.log(message);
    }

    /** fullyLoad rejects an empty local palette before the material server is
     * attached. Keep just the verified address range until refresh has sampled
     * those cells. No mass, block state or contact is inferred from ownership. */
    public static void loadedBounds(ServerLevel level,Object plot) {
        if (call(api.getBounds,plot)!=api.emptyBounds) return;
        var body=call(api.owner,plot);
        var id=(UUID)call(api.uniqueId,body);
        try {
            var positions=BlockBoxWorldStore.remoteCells(level,id);
            if (positions.isEmpty()) return;
            var grid=call(api.container,level);
            for (var pos:positions) if (!id.equals(SablePlots.idIn(grid,new ChunkPos(pos))))
                throw new IllegalStateException("Space storage mismatch at "+pos+" for "+id);
            call(api.setBounds,plot,call(api.fromCells,positions));
            active.computeIfAbsent(level,k -> new Index()).loading.put(body,id);
        } catch (IOException failed) {
            throw new UncheckedIOException("Cannot resolve stored bounds for space "+id,failed);
        }
    }

    /** A normal save can precede the first owner reply. Preserve the loaded
     * transform in the serializer without installing a synthetic mass. */
    public static Vector3dc saveCenter(Object tracker,Vector3dc center) {
        return center==null ? savedPivots.get(tracker) : center;
    }

    /** Saves use the full body's center. At the loader's teleport the engine
     * only has the local palette. Change the pivot and its world point together
     * so adding the owner's cells later preserves the saved transform. */
    public static Vector3dc loadedCenter(ServerLevel level,Object body,Vector3dc original) {
        var tracker=call(api.mass,body);
        var center=tracker==null ? null : (Vector3dc)call(api.center,tracker);
        var pose=call(api.logical,body);
        var pivot=(Vector3d)call(api.pivot,pose);
        if (center==null) {
            var index=active.get(level);
            if (index!=null && index.loading.containsKey(body)) savedPivots.put(call(api.selfMass,body),new Vector3d(pivot));
            return original;
        }
        if (pivot.equals(center)) return original;
        var id=(UUID)call(api.uniqueId,body);
        try {
            if (BlockBoxWorldStore.remoteCells(level,id).isEmpty()) return original;
        } catch (IOException failed) {
            throw new UncheckedIOException("Cannot resolve material ownership for space "+id,failed);
        }
        var position=(Vector3d)call(api.toWorld,pose,new Vector3d(center));
        pivot.set(center);
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_POSE_REBASED.hit();
        return position;
    }

    /** A freshly deserialized plot has its local palette before the other server
     * supplies its cells. Only this body's connectivity scan needs that input. */
    public static boolean connectedGridReady(ServerLevel level,Object body) {
        if (SablePlots.test(api.isRemoved,body)) return false;
        var box=BlockBoxWorldStore.session(level);
        if (box==null || box.manifest().spaces().isEmpty()) return true;
        var grid=call(api.container,level);
        var id=(UUID)call(api.uniqueId,body);
        if (grid==null || call(api.lookup,grid,id)!=body) return true;
        var seen=active.computeIfAbsent(level,k -> new Index());
        for (var key:seen.positions(box.manifest().spaces(),id)) {
            if (box.owns(BlockPos.of(key))) continue;
            var cell=seen.cells.get(key);
            if (cell==null || !id.equals(cell.space) || cell.body.get()!=body || seen.cold.contains(key)) return false;
        }
        return true;
    }

    /** The voxel classifier reads a section directly, bypassing LevelChunk. It must
     * see the same geometry passed to Sable's block change notification. */
    public static BlockState geometry(Level level,BlockPos pos) {
        if (level instanceof ServerLevel server) {
            var cell=ownerCell(server,pos);
            return cell==null ? null : cell.view==null ? Blocks.AIR.defaultBlockState() : cell.view.shape;
        }
        var view=level.isClientSide ? PlotModels.view(level,pos) : null;
        return view==null ? null : view.shape;
    }

    static View view(Level level,BlockPos pos) {
        if (level.isClientSide) return PlotModels.view(level,pos);
        var cell=level instanceof ServerLevel server ? ownerCell(server,pos) : null;
        return cell==null ? null : cell.view;
    }

    private static Seen ownerCell(ServerLevel server,BlockPos pos) {
        if (!server.getServer().isSameThread()) return null;
        var seen=active.get(server);
        if (seen==null || seen.cells.isEmpty()) return null;
        var cell=seen.cells.get(pos.asLong());
        if (cell==null) return null;
        var box=BlockBoxWorldStore.session(server);
        if (box==null || box.archived() || !cell.space.equals(box.manifest().spaces().get(pos.asLong())) || box.nativeStorage(pos)) return null;
        var body=cell.body.get();
        var grid=call(api.container,server);
        return body!=null && grid!=null && !SablePlots.test(api.isRemoved,body) && body==call(api.lookup,grid,cell.space)
            && cell.space.equals(SablePlots.idIn(grid,pos.getX()>>4,pos.getZ()>>4)) ? cell : null;
    }

    private static void update(ServerLevel level,Object grid,BlockPos pos,UUID space,BlockCall.Reply reply) {
        var body=call(api.lookup,grid,space);
        var index=active.computeIfAbsent(level,k->new Index());
        var seen=index.cells.get(pos.asLong());
        if (body==null || !space.equals(SablePlots.idIn(grid,new ChunkPos(pos)))) {
            if (seen!=null && seen.space.equals(space)) index.set(pos,null);
            return;
        }
        var old=seen!=null && seen.body.get()==body ? seen.view : null;
        var sample=reply==null ? null : reply.view();
        var prior=old==null ? Blocks.AIR.defaultBlockState() : old.material;
        var shape=sample==null ? Blocks.AIR.defaultBlockState()
            : Nexus.ZONE_PROXY.get().projection(ProxyBlockFlags.unpack(reply.projection()),false,false);
        // Only the physics adapter uses an exact material to select Sable's
        // mass, friction and restitution. The owner still supplies both shapes.
        var next=sample==null ? shape : ModernTerrain.resolve(reply.state()).orElse(shape);
        var view=sample==null ? null : new View(space,shape,next,sample,
            ModernTerrain.shape(sample.collision()),ModernTerrain.shape(sample.outline()));
        index.set(pos,reply==null ? null : new Seen(space,new WeakReference<>(body),view));
        Count.SPACE_PROXY_UPDATE.hit();
        if (prior==next && (old==null || sample!=null && old.sample.collision().equals(sample.collision()))) return;
        try {
            api.change.invokeExact(level,level.getChunkAt(pos),pos.getX(),pos.getY(),pos.getZ(),prior,next);
            Count.SPACE_SHAPE_CHANGE.hit();
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("Sable block notification at "+pos,failure); }
    }

    static boolean refresh(ServerLevel level) {
        var box=BlockBoxWorldStore.session(level);
        if (box==null || box.archived()) {
            active.remove(level);
            return true;
        }
        var bindings=box.manifest().spaces();
        var index=active.computeIfAbsent(level,k -> new Index());
        var seen=index.cells;
        var channel=ZoneWorld.spaceViews(level);
        boolean reconnect=channel!=null && index.connection.get()!=channel;
        long layout=box.manifest().layoutRevision();
        if (reconnect || layout!=index.requestLayout) {
            index.requested.clear();
            index.requestLayout=layout;
            index.cold.retainAll(bindings.keySet());
        }
        if (bindings.isEmpty() && seen.isEmpty() && index.loading.isEmpty()) {
            if (channel!=null) channel.drain(box.manifest().layoutRevision(),ignored -> {});
            return true;
        }
        var grid=call(api.container,level);
        List<Long> expired=null;
        for (var entry:seen.entrySet()) {
            var key=entry.getKey();
            var old=entry.getValue();
            if (old.space.equals(bindings.get(key)) && !box.owns(BlockPos.of(key))
                    && old.body.get()!=null && old.body.get()==call(api.lookup,grid,old.space)) continue;
            if (expired==null) expired=new ArrayList<>();
            expired.add(key);
        }
        if (expired!=null) for (long key:expired) {
            var pos=BlockPos.of(key);
            update(level,grid,pos,seen.get(key).space,null);
            index.set(pos,null);
        }
        var cold=index.cold;
        if (reconnect) {
            cold.addAll(seen.keySet());
            index.connection=new WeakReference<>(channel);
        }
        if (channel!=null) channel.drain(layout,change -> {
            if (change.invalidated()) return;
            long key=change.position();
            index.requested.remove(key);
            var pos=BlockPos.of(key);
            if (!change.space().equals(bindings.get(key)) || box.owns(pos)) return;
            if (change.layout()!=layout || !MovingPlots.ensure(level,new ChunkPos(pos),change.space())) {
                cold.add(key);
                return;
            }
            update(level,grid,pos,change.space(),change.sample());
        });
        // Reuse the owner's ordered material stream. Never open a synchronous
        // block window for each missing cell or advance a partially loaded grid.
        Map<Long,UUID> missing=null;
        boolean ready=true;
        for (var entry:bindings.entrySet()) {
            var key=entry.getKey();
            if (seen.containsKey(key) && !cold.contains(key)) continue;
            var space=entry.getValue();
            if (box.owns(BlockPos.of(key)) || call(api.lookup,grid,space)==null) continue;
            ready=false;
            if (channel==null || !box.live()) return false;
            if (index.requested.contains(key)) continue;
            if (missing==null) missing=new LinkedHashMap<>();
            missing.put(key,space);
            if (missing.size()==SpaceCellViews.BATCH) break;
        }
        if (missing!=null) {
            try {
                if (channel.request(layout,missing)) index.requested.addAll(missing.keySet());
            } catch (IOException failure) {
                throw new UncheckedIOException("Space baseline request failed",failure);
            }
        }
        if (!ready) return false;
        index.loading.entrySet().removeIf(entry -> {
            var body=entry.getKey();
            if (body==call(api.lookup,grid,entry.getValue()) && !SablePlots.test(api.isRemoved,body))
                call(api.rebuildBounds,call(api.plot,body));
            savedPivots.remove(call(api.selfMass,body));
            return true;
        });
        return true;
    }
}
