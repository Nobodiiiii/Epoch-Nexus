package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.box.BlockCall;
import com.nobodiiiii.nexus.box.NativeBlockAccess;
import com.nobodiiiii.nexus.box.NeighborUpdates;
import com.nobodiiiii.nexus.box.NeighborUpdates.Kind;
import com.nobodiiiii.nexus.box.BlockCall.Method;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.ModernPorts;
import com.nobodiiiii.nexus.box.NativeMethods;
import com.nobodiiiii.nexus.box.CapabilitySession;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.ColumnResources;
import com.nobodiiiii.nexus.box.ResourceScope;
import com.nobodiiiii.nexus.box.WorldResources;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.terrain.ColumnDemand;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.actor.ActorBody;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics;
import com.nobodiiiii.nexus.terrain.TerrainPage;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneUse;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.level.TickingTracker;
import net.minecraft.util.SortedArraySet;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** Modern native world bindings. Remote state descriptions can only be used in scoped reads. */
public final class ModernTerrain extends ZoneWorld implements BlockGetter, com.nobodiiiii.nexus.terrain.TerrainView.LightSource {
    private static final TicketType<ChunkPos> COLLISION = TicketType.create("nexus_collision",Comparator.comparingLong(ChunkPos::toLong));
    // Ticket.compareTo compares level, type and key, but omits the forceTicks bit.
    private static final TicketType<ChunkPos> FORCED_COLLISION = TicketType.create("nexus_forced_collision",Comparator.comparingLong(ChunkPos::toLong));
    private Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> regionSources;
    ZoneSpawnCounts census;
    final ZonePlayerIndex playerIndex = new ZonePlayerIndex();

    @Override void releasePlayerIndex() {
        ZoneSpawnCounts.withdraw(this);
        playerIndex.release(world);
    }

    @Override Object playerGeneration(ActorBody body) {
        if (body.key().playerEpoch() <= 0) return this;
        var session = ZoneLocalSession.state();
        var window = session == null ? null : session.counts();
        if (window == null) return null;
        var scope = window.scope;
        return scope.epoch() == body.key().playerEpoch() && !session.ownsAuthority(scope)
            && scope.layoutRevision() == view.layout() && residentObserver(body.key()) != null
            && !actors.local(body.key().uuid()) && actors.lookup(body.key()) != null ? window : null;
    }

    private final ServerLevel world;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private final Map<BlockState,State> names = new IdentityHashMap<>();
    private final Map<State,Optional<BlockState>> states = new HashMap<>();
    private final Map<List<Box>,VoxelShape> shapes = new HashMap<>();
    private LevelChunk column;
    private ChunkPos recentColumn;
    private ColumnResources columns;
    private final Map<ActorBody.Key,ActorReference> motionArguments = new HashMap<>();
    private ActorBody.Key recentPlayerArgument;

    private ModernTerrain(ServerLevel level) {
        super(level,ModernPlatform.devices(level));
        this.world = level;
    }

    @Override public boolean localColumn(com.nobodiiiii.nexus.zone.ZoneBounds bounds, int cx, int cz) {
        if (!MovingPlots.enabled() || !bounds.isBlockBox() || bounds.ownsColumn(cx,cz)) return false;
        if (recentColumn==null || recentColumn.x!=cx || recentColumn.z!=cz) recentColumn=new ChunkPos(cx,cz);
        return MovingPlots.id(world,recentColumn)!=null;
    }

    @Override public UUID storageColumn(int cx,int cz) {
        var box=BlockBoxWorldStore.session(world);
        return box==null ? null : box.materialColumn(cx,cz);
    }

    @Override public boolean ownsStorage(int x,int y,int z) {
        var box=BlockBoxWorldStore.session(world);
        return box!=null && box.owns(cursor.set(x,y,z));
    }

    @Override public boolean bound(com.nobodiiiii.nexus.zone.ZoneBounds bounds,int cx,int cz) {
        if (!MovingPlots.enabled()) return true;
        var box = BlockBoxWorldStore.session(world);
        return box==null || box.bound(cx,cz);
    }

    private ModernPorts.Host host() {
        return columns == null ? BlockBoxWorldStore.session(world) : columns;
    }

    static ModernPorts.Host portHost(ServerLevel level) {
        var state=(ModernTerrain)of(level);
        return state==null ? BlockBoxWorldStore.session(level) : state.host();
    }

    @Override WorldResources resources() {
        var host = host();
        return host == null ? null : host.resources();
    }
    @Override public CapabilitySession.Access access(long pos) { return NativeMethods.at(world,pos); }
    @Override public boolean represents(Resource resource) { return NativeMethods.represents(resource); }
    @Override public int stackLimit(Resource resource) { return NativeMethods.stackLimit(resource); }
    @Override Object portAt(long pos) {
        var host = host();
        if (host==null) return null;
        if (host.ports().hasBalance(BlockPos.of(pos))) return host.proxyAt(pos);
        var provider=lookup(world,pos,0,null,-1,false);
        return provider==null || provider.provider()==0 ? null : host.ports().lookup(pos,provider.provider(),0);
    }
    @Override void retirePort(long pos,long through) {
        var host = host();
        if (host==null || host.ports().revoke(pos,through)) ModernPlatform.invalidate(world,pos);
    }
    @Override void unloadPorts(int x, int z) {
        var host = host();
        if (host!=null) host.ports().unload(x,z);
    }
    @Override void refreshPorts() {
        var host=host();
        if (host!=null && blockSession()!=null)
            host.ports().resume(pos -> ModernPlatform.invalidate(world,pos));
    }

    @Override void resetPorts() {
        if (columns != null) {
            columns.close();
            columns = null;
            return;
        }
        clearPortBindings();
    }

    @Override void clearPortBindings() {
        var host = host();
        if (host != null) host.ports().clear();
    }

    private void updateColumns(ZoneSessionState session, String scopeId) {
        var pipe = ZoneLocalSession.boxLink();
        var lease = session.connectedLease();
        if (pipe == null || !pipe.open() || lease == null || !lease.settings().has("resourceHost")
            || !lease.settings().has("columnNative") || !lease.settings().get("scope").getAsString().equals(pipe.scope())
            || !pipe.scope().equals(scopeId)) {
            resetPorts();
            return;
        }
        try {
            if (columns == null || !columns.bound(pipe,view.layout())) {
                resetPorts();
                var scope = new ResourceScope.Columns(UUID.fromString(pipe.scope().substring(5)),view.bounds(),
                    lease.settings().get("resourceHost").getAsString(),lease.instance(),
                    lease.settings().get("resourceEpoch").getAsLong(),view.layout());
                columns = new ColumnResources(world,scope,view.special(),pipe,pos -> ZoneTicketManager.ownsPosition(world,pos));
            }
            columns.tick();
        } catch (java.io.IOException | RuntimeException failed) {
            resetPorts();
            pipe.close();
            ZoneLocalSession.platform().bridge().diagnostics.put("columnResourceError",failed.toString());
        }
    }

    static void endTick(ServerLevel level) {
        var box = BlockBoxWorldStore.session(level);
        if (box != null && !box.archived()) {
            var manifest = box.manifest();
            if (!box.live() || manifest.state()!=BlockBoxManifest.State.ACTIVE) {
                unavailable(level,ZoneProtocol.scope(manifest.zoneId()),manifest.bounds(),box.special(),
                    manifest.layoutRevision(),ZoneDrops.peer(manifest,box.special()),() -> new ModernTerrain(level));
                return;
            }
            ZoneWorld.tick(level, ZoneProtocol.scope(manifest.zoneId()), manifest.bounds(), box.special(),
                manifest.layoutRevision(), ZoneDrops.peer(manifest, box.special()), () -> new ModernTerrain(level));
            if (of(level) instanceof ModernTerrain terrain) terrain.updatePlayerTerrain();
            return;
        }
        var session = ZoneLocalSession.state();
        var current = session == null ? null : session.current();
        var link = ZoneLocalSession.environmentLink();
        if (current != null && !current.bounds().isBlockBox() && link != null && ZoneTicketManager.hasZone(level)) {
            ZoneWorld.tick(level, link.scope(), current.bounds(), com.nobodiiiii.nexus.bridge.AutoRuntime.managed(),
                current.layoutRevision(), Nexus.VERSION, () -> new ModernTerrain(level));
            if (of(level) instanceof ModernTerrain state) state.updateColumns(session, link.scope());
        } else detach(level);
    }

    private void updatePlayerTerrain() {
        var session=ZoneLocalSession.state();
        var current=session==null ? null : session.current();
        if (current!=null && current.bounds().isBlockBox() && session.ownsAuthority(current)
                && online()) {
            for (var player:world.players()) {
                if (!ZoneObserverSession.ownsPlayer(player,current.epoch())) continue;
                var foot=ZoneObserverSession.boxFoot(player);
                // BlockCollisions includes the neighbouring layer on every axis.
                var scan=player.getBoundingBox().inflate(1.0+1.0E-7);
                publishPlayerTerrain(session,current.epoch(),(int)Math.floor(foot.x),(int)Math.floor(foot.y),(int)Math.floor(foot.z),
                    key -> scan.intersects(key.x()*16,key.y()*16,key.z()*16,
                        (key.x()+1)*16,(key.y()+1)*16,(key.z()+1)*16));
                return;
            }
        }
        clearPlayerTerrain();
    }

    static boolean creature(Entity entity) { return !(entity instanceof ActorReference) && (entity instanceof LivingEntity && !(entity instanceof Player) || NativeActors.projectile(entity)); }

    static boolean nativeMob(Entity entity) {
        return creature(entity) && Nexus.VERSION.equals(entity.getPersistentData().getString(MOB_ORIGIN));
    }

    static boolean mark(Entity entity) {
        if (!creature(entity)) return false;
        var data = entity.getPersistentData();
        if (!data.contains(MOB_ORIGIN)) data.putString(MOB_ORIGIN, Nexus.VERSION);
        return Nexus.VERSION.equals(data.getString(MOB_ORIGIN));
    }

    /** Saving a vehicle in a shared page would copy all its passengers to the other server. */
    static boolean retained(Entity root) {
        return nativeMob(root) || root.isVehicle() && root.getSelfAndPassengers().anyMatch(ModernTerrain::nativeMob);
    }

    static net.minecraft.world.level.entity.ChunkEntities<Entity> nativePage(
            net.minecraft.world.level.entity.ChunkEntities<?> disk, List<Entity> projected) {
        var contents = new ArrayList<Entity>();
        var ids = new HashSet<UUID>();
        disk.getEntities().forEach(value -> {
            var entity = (Entity)value;
            if (retained(entity.getRootVehicle()) && ids.add(entity.getUUID())) contents.add(entity);
        });
        for (var root : projected) {
            if (root.getSelfAndPassengers().anyMatch(e -> ids.contains(e.getUUID()))) continue;
            root.getSelfAndPassengers().forEach(contents::add);
        }
        return new net.minecraft.world.level.entity.ChunkEntities<>(disk.getPos(),contents);
    }

    @Override void bindCompanion(Object actor,long token) {
        var data=((Entity)actor).getPersistentData();
        if (token==0) data.remove(COMPANION);
        else data.putLong(COMPANION,token);
    }

    @Override Object residentObserver(ActorBody.Key key) {
        if (!com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver() || key.playerEpoch()<=0) return null;
        for (var player : world.players()) {
            if (ZoneObserverSession.observes(player)
                    && (player.getUUID().equals(key.uuid()) || ZoneObserverSession.relayPlayerId(player).equals(key.uuid())))
                return player;
        }
        return null;
    }

    @Override ActorReference createReference(ActorLink link) { return NativeActors.create(world,link); }
    @Override ZoneLoanTarget<?> menuLoan(long epoch) { return ZoneCrossInteraction.menuLoan(world,epoch); }
    // Native pushability can consult the block at the actor's feet. Sampling cannot request terrain.
    private boolean residentActor(Entity entity) {
        return world.getChunkSource().getChunkNow(entity.blockPosition().getX()>>4,entity.blockPosition().getZ()>>4)!=null;
    }
    @Override Object nativeActor(int id) { return world.getEntity(id); }
    @Override com.nobodiiiii.nexus.actor.ActorBody snapshot(Object value) {
        return value instanceof Entity && residentActor((Entity)value) ? NativeBodies.describe(this,(Entity)value) : null;
    }
    @Override Object activeEffect(Object receiver,String id) {
        return ModernPlatform.activeEffect((LivingEntity)receiver,id);
    }
    @Override com.nobodiiiii.nexus.actor.ActorCall.Payload describeEffect(Object instance,String id,String generation) {
        var effect=(net.minecraft.world.effect.MobEffectInstance)instance;
        return new com.nobodiiiii.nexus.actor.ActorCall.Payload(id,generation,effect.getDuration(),effect.getAmplifier(),
            (effect.isAmbient()?2:0) | (effect.isVisible()?4:0) | (effect.showIcon()?8:0));
    }
    @Override Boolean updateEffect(Object instance,com.nobodiiiii.nexus.actor.ActorCall.Payload p) {
        var effect=(net.minecraft.world.effect.MobEffectInstance)instance;
        var operand=ModernPlatform.registeredEffect(p.operand());
        if (operand==null) return null;
        return effect.update(new net.minecraft.world.effect.MobEffectInstance(operand,p.a(),p.b(),
            (p.flags()&2)!=0,(p.flags()&4)!=0,(p.flags()&8)!=0));
    }
    @Override Boolean invokeActor(Object target,com.nobodiiiii.nexus.actor.ActorCall request) {
        return NativeActors.invoke(this,(Entity)target,request);
    }

    @Override void population() {
        // The remote player may be moving without being published as a target.
        // Reuse the guarded argument while calls continue, still authorizing each query below.
        if (!motionArguments.isEmpty())
            motionArguments.keySet().removeIf(key -> !key.equals(recentPlayerArgument) && actors.lookup(key)==null);
        recentPlayerArgument=null;
        if (Features.SPACE && view.presenceDue()) MovingPlots.visibleBounds(world,box -> renderSpace(box.minX,box.minY,box.minZ,box.maxX,box.maxY,box.maxZ));
        for (var entity : world.getAllEntities()) {
            if (entity.isRemoved() || !residentActor(entity)) continue;
            if (!creature(entity)) {
                if (entity instanceof Player || ZoneTicketManager.ownsPosition(world,entity.blockPosition()))
                    NativeBodies.sample(this,entity);
                continue;
            }
            if (changedTerrain() && entity instanceof net.minecraft.world.entity.Mob mob) invalidatePath(mob);
            // The main native save already contained its inhabitants when an area was selected.
            if (!nativeMob(entity)) {
                if (view.special() && !view.bounds().contains(entity.getX(),entity.getY(),entity.getZ())) continue;
                if (!mark(entity)) continue;
            }
            NativeBodies.sample(this,entity);
            var box = entity.getBoundingBox();
            body(entity.getId(),Features.ENTITY_QUERY || Features.ENTITY && entity.isPickable(),entity.getX(),entity.getY(),entity.getZ(),
                box.minX,box.minY,box.minZ,box.maxX,box.maxY,box.maxZ);
        }
    }

    private static SpaceMotion.Vector vector(Vec3 v) { return new SpaceMotion.Vector(v.x,v.y,v.z); }
    private static Vec3 vector(SpaceMotion.Vector v) { return new Vec3(v.x(),v.y(),v.z()); }

    static BlockBoxWorldStore.Session session(Level level) {
        if (!BlockBoxWorldStore.hasSessions() || level==null || level.dimension()!=Level.OVERWORLD) return null;
        if (level instanceof ServerLevel server)
            return server.getServer().isSameThread() ? BlockBoxWorldStore.session(server) : null;
        if (!level.isClientSide) return null;
        var client=net.minecraft.client.Minecraft.getInstance();
        var server=client.getSingleplayerServer();
        return level==client.level && server!=null && client.isSameThread()
            ? BlockBoxWorldStore.session(server.overworld()) : null;
    }

    static final class RemoteHit extends BlockHitResult {
        final List<SpaceMotion.Vector> outline;
        RemoteHit(SpaceMotion.Hit hit) {
            super(vector(hit.local()),Direction.values()[hit.face()],BlockPos.of(hit.cell()),hit.inside());
            outline=hit.outline();
        }
    }

    static final class ProjectedHit extends BlockHitResult {
        final long layout;
        ProjectedHit(BlockHitResult hit,long layout) {
            super(hit.getLocation(),hit.getDirection(),hit.getBlockPos().immutable(),hit.isInside());
            this.layout=layout;
        }
    }

    // In a two-ended pick a projection must not terminate either traversal.
    // Keep the level and neighbour reads intact, including Sable's plot clips.
    static ClipContext ownedOutline(Level level, Vec3 from, Vec3 to, ClipContext.Fluid fluids, Entity actor) {
        return ownedClip(level,from,to,ClipContext.Block.OUTLINE,fluids,actor,false);
    }

    private static ClipContext ownedClip(Level level,Vec3 from,Vec3 to,ClipContext.Block shape,
                                         ClipContext.Fluid fluids,Entity actor,boolean requireCollision) {
        var box=session(level);
        return new ClipContext(from,to,shape,fluids,ForgeBindings.clipActor(actor)) {
            private boolean includes(BlockPos pos) {
                return box==null || box.owns(level,pos) || MovingPlots.id(level,new ChunkPos(pos))!=null;
            }
            // Legacy ignoreBlockWithoutBoundingBox is a filter before the
            // selection ray, not a request to intersect the collision shape.
            private boolean collidable(BlockState state,BlockGetter world,BlockPos pos) {
                return state.is(BlockTags.PORTALS) || !state.getCollisionShape(world,pos).isEmpty();
            }
            @Override public VoxelShape getBlockShape(BlockState state,BlockGetter world,BlockPos pos) {
                return includes(pos) && (!requireCollision || collidable(state,world,pos))
                    ? super.getBlockShape(state,world,pos) : Shapes.empty();
            }
            @Override public VoxelShape getFluidShape(FluidState state,BlockGetter world,BlockPos pos) {
                return includes(pos) && (!requireCollision || !state.isEmpty() && collidable(world.getBlockState(pos),world,pos))
                    ? super.getFluidShape(state,world,pos) : Shapes.empty();
            }
        };
    }

    // An Entity.pick delegates to the same BlockGetter.clip entry as a direct
    // world ray. Suppress only that exact context, never another ray cast by a shape.
    static final ThreadLocal<ClipContext> delegatedPick=new ThreadLocal<>();

    /** Entity.pick computes these endpoints and the fluid option. A client
     * sees only connection shapes outside its cells. Ask the native peer for
     * the full segment, preserving the nearer physical surface. */
    public static BlockHitResult clip(Level level,ClipContext context,Entity actor,boolean fluids) {
        BlockHitResult local;
        if (level.isClientSide && !MovingPlots.enabled()) {
            var previous=delegatedPick.get();
            delegatedPick.set(context);
            try { local=level.clip(context); }
            finally {
                if (previous==null) delegatedPick.remove();
                else delegatedPick.set(previous);
            }
        } else local=level.clip(context);
        return mergeClip(local,level,context,actor,ClipContext.Block.OUTLINE,
            fluids ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE,false);
    }

    static BlockHitResult mergeClip(BlockHitResult local,Level level,ClipContext context,Entity actor,
                                    ClipContext.Block shape,ClipContext.Fluid fluid,boolean independent) {
        if (actor instanceof ActorReference || level.isClientSide && actor!=null && actor!=net.minecraft.client.Minecraft.getInstance().player)
            return local;
        var box=session(level);
        if (box==null || box.archived() || !box.live()) return local;
        var from=context.getFrom();
        var to=context.getTo();
        // Traversal on the client must never consult a server-side plot container.
        var basis=box.manifest();
        boolean special=box.special();
        boolean owned=local.getType()==HitResult.Type.BLOCK && (BlockBoxGuards.owns(basis.bounds(),special,local.getBlockPos())
            || MovingPlots.id(level,new ChunkPos(local.getBlockPos()))!=null);
        var limit=owned ? MovingPlots.physical(level,local) : to;
        boolean terrain=level.isClientSide && BlockGetter.traverseBlocks(from,limit,basis.bounds(),
            (bounds,pos) -> BlockBoxGuards.owns(bounds,special,pos) ? null : Boolean.TRUE, bounds -> Boolean.FALSE);
        if (!terrain && ZoneWorld.contacts(level,level.isClientSide)==null) return local;
        var hit=ZoneWorld.clipSpace(actor,level,level.isClientSide,
            new ZoneUse.Point(from.x,from.y,from.z),new ZoneUse.Point(to.x,to.y,to.z),
            SpaceMotion.RayBlock.valueOf(shape.name()),SpaceMotion.RayFluid.valueOf(fluid.name()),terrain,
            level.isClientSide && !independent,independent,actor==null ? null : key -> NativeBodies.motionSample(key,actor));
        if (hit==null || box.manifest()!=basis) {
            return terrain && !owned && local.getType()==HitResult.Type.BLOCK
                ? new ProjectedHit(local,basis.layoutRevision()) : local;
        }
        if (terrain && !owned && local.getType()==HitResult.Type.BLOCK) {
            // A coarse preview can hide an owned surface behind a gap in
            // the foreign outline. Compare both real hits in world space.
            local=level.clip(ownedClip(level,from,to,shape,fluid,actor,false));
            owned=local.getType()==HitResult.Type.BLOCK;
            if (owned) limit=MovingPlots.physical(level,local);
        }
        var cell=BlockPos.of(hit.cell());
        if (owned && (!hit.block() || from.distanceToSqr(limit)<=from.distanceToSqr(vector(hit.physical()))))
            return local;
        boolean materialHere=BlockBoxGuards.owns(basis.bounds(),special,cell);
        if (hit.space()!=null) {
            var binding=basis.boundSpace(hit.cell());
            if (binding!=null && !hit.space().equals(binding)) return local;
            return new MovingPlots.SpaceHit(hit,materialHere && binding!=null);
        }
        if (!terrain) return local;
        var face=Direction.values()[hit.face()];
        if (!hit.block()) return BlockHitResult.miss(vector(hit.local()),face,cell);
        return materialHere ? local : new RemoteHit(hit);
    }

    // Resolve the actual selection shape on the spatial host, in the same pose
    // as the hit. A rotated multipart shape cannot be represented by a world AABB.
    private List<SpaceMotion.Vector> outline(ClipContext context,BlockPos pos,MovingPlots.Pose pose) {
        try {
            var shape=context.getBlockShape(world.getBlockState(pos),world,pos);
            var edges=new ArrayList<SpaceMotion.Vector>();
            shape.forAllEdges((x0,y0,z0,x1,y1,z1)->{
                if (edges.size()>=SpaceMotion.Hit.MAX_VERTICES)
                    throw new IllegalStateException("Selection outline exceeds packet limit");
                var a=new Vec3(pos.getX()+x0,pos.getY()+y0,pos.getZ()+z0);
                var b=new Vec3(pos.getX()+x1,pos.getY()+y1,pos.getZ()+z1);
                edges.add(vector(pose==null ? a : pose.global(a)));
                edges.add(vector(pose==null ? b : pose.global(b)));
            });
            return edges;
        } catch (RuntimeException | LinkageError failure) {
            Count.SPACE_OUTLINE_FAILED.hit();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceOutlineError",failure.toString());
            return List.of();
        }
    }

    @Override com.nobodiiiii.nexus.box.TargetItem.Result nativeItem(com.nobodiiiii.nexus.box.TargetItem.Query request,
            Object entity,ActorReference player) {
        return ModernPick.answer(world,request,(Entity)entity,(Player)player);
    }

    @Override SpaceMotion.Answer solveMotion(SpaceMotion.Request request) {
        if (!(request instanceof SpaceMotion.Ray) && (!Features.SPACE || !MovingPlots.enabled())) return null;
        if (request instanceof SpaceMotion.Position position) {
            var session=ZoneLocalSession.state();
            var current=session==null ? null : session.current();
            if (current==null || current.layoutRevision()!=request.layout() || view.layout()!=request.layout()) return null;
            var box=BlockBoxWorldStore.session(world);
            var id=position.space();
            if (box==null || id==null || box.manifest().layoutRevision()!=request.layout()) return null;
            BlockPos pos;
            if (position.velocity()!=null) {
                // The drop can start above or beside the material. Authenticate the
                // actual storage column against both the lease and the native grid.
                pos=new BlockPos(net.minecraft.util.Mth.floor(position.local().x()),net.minecraft.util.Mth.floor(position.local().y()),
                    net.minecraft.util.Mth.floor(position.local().z()));
                int cx=pos.getX()>>4, cz=pos.getZ()>>4;
                var bound=box.materialColumn(cx,cz);
                if (!id.equals(bound==null ? box.manifest().bounds().storageSpace(cx,cz) : bound)) return null;
            } else {
                pos=BlockPos.of(position.cell());
                if (box.owns(pos) || !id.equals(box.manifest().boundSpace(position.cell()))) return null;
            }
            if (!id.equals(MovingPlots.id(world,new ChunkPos(pos)))) return null;
            var pose=MovingPlots.pose(world,pos.getX(),pos.getZ());
            return pose==null ? null : new SpaceMotion.Point(vector(pose.global(vector(position.local()))),
                position.velocity()==null ? null : vector(pose.normal(vector(position.velocity()))));
        }
        var body=request instanceof SpaceMotion.Ray ray ? ray.body() : ((SpaceMotion.Query)request).body();
        var identity=body==null ? ((SpaceMotion.Ray)request).viewer() : body.key();
        if (!acceptsMotion(request,body,identity)) return null;
        try {
            // A solve can change the argument's velocity, flags and support. Never lend the
            // live observer, or even an actor reference retained by a different native callback.
            ActorReference ref=null;
            if (body!=null) {
                ref=motionArguments.computeIfAbsent(identity,key -> NativeActors.motionArgument(world,new ActorLink(this,body)));
                if (ref==null) throw new IllegalStateException("Missing native movement argument guard");
                if (body.equals(ref.nexusLink().body())) ref.nexusRefresh();
                else ref.nexusLink().argument(ref,body);
                if (body.has(ActorBody.PLAYER)) recentPlayerArgument=identity;
            }
            if (request instanceof SpaceMotion.Ray ray) {
                boolean requireCollision=ray.shape()==SpaceMotion.RayBlock.OUTLINE_COLLIDABLE;
                var shape=requireCollision ? ClipContext.Block.OUTLINE : ClipContext.Block.valueOf(ray.shape().name());
                var context=ownedClip(world,vector(ray.from()),vector(ray.to()),shape,
                    ClipContext.Fluid.valueOf(ray.fluid().name()),(Entity)ref,requireCollision);
                var hit=world.clip(context);
                List<SpaceMotion.Vector> edges=List.of();
                var pos=hit.getBlockPos();
                boolean block=hit.getType()==HitResult.Type.BLOCK;
                var id=block ? MovingPlots.id(world,new ChunkPos(pos)) : null;
                Vec3 localEye=null, localLook=null, physical=hit.getLocation();
                if (id!=null) {
                    var box=BlockBoxWorldStore.session(world);
                    if (box==null || !box.owns(pos) && !id.equals(box.manifest().boundSpace(pos.asLong()))) return null;
                    var pose=MovingPlots.pose(world,hit);
                    if (pose==null) return null;
                    localEye=pose.local(vector(ray.from()));
                    localLook=pose.local(vector(ray.to())).subtract(localEye).normalize();
                    physical=pose.global(hit.getLocation());
                    if (ray.outline()) edges=outline(context,pos,pose);
                } else if (block && ray.outline()) edges=outline(context,pos,null);
                return new SpaceMotion.Hit(id,pos.asLong(),vector(hit.getLocation()),vector(physical),
                    hit.getDirection().ordinal(),hit.isInside(),block,id==null ? null : vector(localEye),id==null ? null : vector(localLook),edges);
            }
            var result=MovingPlots.collide(world,(Entity)ref,(SpaceMotion.Query)request);
            if (result!=null) {
                Count.SPACE_MOTION_SOLVED.hit();
                if (result.has(SpaceMotion.HORIZONTAL | SpaceMotion.VERTICAL | SpaceMotion.BELOW)) Count.SPACE_MOTION_CONTACT.hit();
            }
            return result;
        } catch (RuntimeException | LinkageError failed) {
            if (body!=null) motionArguments.remove(identity);
            Count.SPACE_MOTION_FAILED.hit();
            Throwable cause=failed;
            while (cause.getCause()!=null && cause.getCause()!=cause) cause=cause.getCause();
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceMotionError",cause.toString());
            return null;
        }
    }

    private static final class PathRefresh {
        static final java.lang.reflect.Field DELAYED = com.nobodiiiii.nexus.bridge.NativeField.find(
            "navigation refresh",net.minecraft.world.entity.ai.navigation.PathNavigation.class,
            "hasDelayedRecomputation","f_26506_");
    }

    private void invalidatePath(net.minecraft.world.entity.Mob mob) {
        var navigation = mob.getNavigation();
        var path = navigation.getPath();
        if (path==null) return;
        for (int i=path.getNextNodeIndex(); i<path.getNodeCount(); i++) {
            var node = path.getNode(i);
            if (touchesPath(node.x,node.y,node.z)) {
                deferPath(PathRefresh.DELAYED,navigation);
                return;
            }
        }
    }

    static boolean ready(ServerLevel level, Entity mob, boolean local) {
        var state = of(level);
        if (state == null) return local;
        if (!nativeMob(mob)) {
            if (!local || !mark(mob)) return false;
        }
        var a = mob.getBoundingBox().expandTowards(mob.getDeltaMovement());
        return state.view.ready(a.minX-.125,a.minY-.625,a.minZ-.125,a.maxX+.125,a.maxY+.125,a.maxZ+.125);
    }

    /** Replaces the dispatch only, including overrides in mod subclasses. */
    public static void tickMob(Entity entity) { tickEntity(entity,false); }
    public static void tickPassenger(Entity entity) { tickEntity(entity,true); }

    /** Establish an actor scope for ServerPlayer.doTick() on the server thread. */
    public static Runnable beginPlayerScope(net.minecraft.server.level.ServerPlayer player) {
        if (player==null || !ZoneObserverSession.permitsSimulation(player)) return null;
        var state=of(player.getCommandSenderWorld());
        if (state==null) return null;
        Object previous=state.beginActor(player);
        return () -> {
            state.endActor(previous);
            if (previous==null) safePoint();
        };
    }

    /** Establish an actor scope around ServerPlayer.move() inside handleMovePlayer(). */
    public static void movePlayer(net.minecraft.server.level.ServerPlayer player,
                                  net.minecraft.world.entity.MoverType type,Vec3 movement) {
        var state=player==null || ZoneObserverSession.observes(player) ? null : of(player.getCommandSenderWorld());
        Object previous=state==null ? null : state.beginActor(player);
        try { player.move(type,movement); }
        finally {
            if (state!=null) state.endActor(previous);
            if (state!=null && previous==null) safePoint();
        }
    }

    /** Companion redirect for frozen observers so cached owner references forward to the active peer player. */
    public static int companionHurt(net.minecraft.server.level.ServerPlayer player,
                                    net.minecraft.world.damagesource.DamageSource source,float amount) {
        if (player==null || !ZoneObserverSession.observes(player)) return -1;
        var link=companionLink(player.getCommandSenderWorld(),player);
        if (link==null) return -1;
        return NativeDamage.forward(link,source,amount) ? 1 : 0;
    }

    /** Synchronously advance peer-hosted companion effects inside the owner's native tickEffects phase. */
    public static void afterTickEffects(LivingEntity entity) {
        if (entity==null || entity instanceof ActorReference) return;
        var state=of(entity.getCommandSenderWorld());
        if (state!=null) state.effectTick(entity,entity.tickCount);
    }

    /** Synchronously forward removeAllEffects to peer-hosted companion effects. */
    public static boolean afterRemoveAllEffects(boolean removed,LivingEntity entity) {
        if (entity==null) return removed;
        var state=of(entity.getCommandSenderWorld());
        return state!=null && state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ALL,"",0) || removed;
    }

    /** Pass the actual stack through the same loss-checked item codec used by native ports. */
    public static boolean afterCureItem(boolean removed,LivingEntity entity,net.minecraft.world.item.ItemStack stack) {
        if (entity==null || stack==null || stack.isEmpty()) return removed;
        var state=of(entity.getCommandSenderWorld());
        if (state==null || !(entity instanceof ActorReference) && !state.hasRemoteAttachment(entity)) return removed;
        try {
            var unit=ModernItems.unit(stack).encoded().toString();
            return state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ITEM,unit,stack.getCount()) || removed;
        } catch (java.io.IOException | IllegalArgumentException invalid) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_UNAVAILABLE.hit();
            return removed;
        }
    }

    private static void tickEntity(Entity entity, boolean passenger) {
        var level=entity.getCommandSenderWorld();
        boolean terrain=creature(entity);
        var state=terrain ? enter(level) : of(level);
        Object previous=state==null ? null : state.beginActor(entity);
        try {
            if (passenger) entity.rideTick(); else entity.tick();
        } finally {
            if (state!=null) state.endActor(previous);
            if (terrain) exit(state);
            if (state!=null && previous==null) safePoint();
        }
    }

    public static ZoneWorld beginMachineTick(Level world, BlockState block) {
        return block.getBlock() instanceof ZoneProxyBlock ? null : enterMachine(world);
    }

    static <T extends BlockEntity> void tickMachine(BlockEntityTicker<T> ticker, Level world,
                                                    BlockPos pos, BlockState block, T tile) {
        if (!ZoneTicketManager.canRunTicker(world, pos)) return;
        var state = beginMachineTick(world, block);
        try { ticker.tick(world,pos,block,tile); }
        finally { exitMachine(state); }
    }

    // The native callback owns the channel lifetime. Nested operations borrow the same
    // direction and a failed native write is never reissued locally.
    public static Runnable beginTaskScope() {
        var lease=beginServerTask();
        var parent=ZoneHeldUse.taskScope(null);
        if (parent!=null) return () -> {
            try { if (lease!=null) lease.endBlockCallback(); }
            finally { ZoneHeldUse.taskScope(parent); }
        };
        return lease==null ? null : lease::endBlockCallback;
    }

    public static Runnable beginBlockEventScope(Level level) {
        var lease=beginBlockCallback(level);
        return lease==null ? null : lease::endBlockCallback;
    }

    public static void endScope(Runnable scope) {
        if (scope!=null) scope.run();
    }

    public static void runTask(Runnable task) {
        var scope=beginTaskScope();
        try { task.run(); }
        finally { endScope(scope); }
    }

    // The iterator can outlive the caller or stop after the first collision.
    // Only scope one native computeNext invocation, never the iterator itself.
    public static ZoneWorld beginCollisionScan(CollisionGetter access) {
        if (access instanceof Level level && level.isClientSide && hasPlayerTerrain() && session(level)!=null)
            return enterClientScan();
        return enterCollisionScan(access);
    }

    public static void endCollisionScan(ZoneWorld scope) {
        exitCollisionScan(scope);
    }

    public static boolean blockEvent(BlockState block,Level level,BlockPos pos,int type,int data) {
        var lease=beginBlockCallback(level);
        try { return block.triggerEvent(level,pos,type,data); }
        finally { if (lease!=null) lease.endBlockCallback(); }
    }

    public static boolean pendingTick(ServerLevel level,BlockPos pos) {
        var chunk=level.getChunkAt(pos);
        var queues=chunk.getTicksForSerialization();
        if (queues.blocks() instanceof net.minecraft.world.ticks.LevelChunkTicks<?> blocks
                && queues.fluids() instanceof net.minecraft.world.ticks.LevelChunkTicks<?> fluids) {
            var block=scheduledAt(blocks,pos);
            var fluid=scheduledAt(fluids,pos);
            if (Boolean.TRUE.equals(block) || Boolean.TRUE.equals(fluid)) return true;
            if (block!=null && fluid!=null) return false;
        }
        for (var tick:NativeTicks.snapshot(level,chunk)) {
            if (tick.x==pos.getX() && tick.y==pos.getY() && tick.z==pos.getZ()) return true;
        }
        return false;
    }

    // getAll covers the live queue. count also includes saved ticks that have
    // not been unpacked yet, for which only the serialization view is complete.
    private static Boolean scheduledAt(net.minecraft.world.ticks.LevelChunkTicks<?> queue,BlockPos pos) {
        int remaining=queue.count();
        if (remaining==0) return false;
        try (var ticks=queue.getAll()) {
            var it=ticks.iterator();
            while (it.hasNext()) {
                if (it.next().pos().equals(pos)) return true;
                remaining--;
            }
        }
        return remaining==0 ? Boolean.FALSE : null;
    }

    private NativeBlockAccess foreign(BlockPos pos) {
        var box=BlockBoxWorldStore.session(world);
        return box==null || box.nativeStorage(pos) ? null : box.blocks();
    }

    private NativeBlockAccess movedBlocks;

    @Override public BlockCall.Reply perform(BlockCall call) throws java.io.IOException {
        if (columns!=null && call.matches(columns.manifest())) {
            var pos=BlockPos.of(call.position());
            if (!columns.owns(pos) || !ZoneTicketManager.ownsPosition(world,pos) || !world.hasChunkAt(pos))
                return BlockCall.Reply.DENIED;
            raw++;
            try { return NativeBlockAccess.signal(world,pos,call); }
            finally { raw--; }
        }
        var box=BlockBoxWorldStore.session(world);
        if (box==null || !call.matches(box.manifest())) return BlockCall.Reply.DENIED;
        var blocks=box.blocks();
        if (blocks==null) return BlockCall.Reply.DENIED;
        if (call.method()==Method.MOVE) movedBlocks=blocks;
        raw++;
        try { return blockReceipt(call,blocks.perform(call)); }
        finally { raw--; }
    }

    @Override void afterService() {
        var blocks=movedBlocks;
        if (blocks==null) return;
        movedBlocks=null;
        var scope=beginBlockCallback(world);
        try { blocks.notifyMoved(); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    /** Storage, export and the placement ledger inspect this JVM's actual palette. */
    public static BlockState storedBlock(BlockGetter access,BlockPos pos) {
        var state=of(accessLevel(access));
        if (state==null) return access.getBlockState(pos);
        state.raw++;
        try { return access.getBlockState(pos); }
        finally { state.raw--; }
    }

    // The client's palette follows this server's chunk, including when a
    // handoff has already made the other owner's shape visible to queries.
    public static BlockState packetBlock(BlockGetter access,BlockPos pos) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_PACKET.entered();
        return storedBlock(access,pos);
    }

    public static BlockState packetBlock(LevelChunkSection section,int x,int y,int z) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_PACKET.entered();
        var scope=reading();
        if (scope==null) scope=blockCaller();
        if (scope!=null) scope.raw++;
        try { return section.getBlockState(x,y,z); }
        finally { endRaw(scope); }
    }

    // markAndNotifyBlock checks the written state by identity before dirtying
    // the mesh. Keep the check and the original callbacks, even on a seam.
    public static BlockState writtenBlock(Level level,BlockPos pos) {
        if (!level.isClientSide) return level.getBlockState(pos);
        return clientStorage(level,()->level.getBlockState(pos));
    }

    public static BlockCall.Reply sampleSpace(ServerLevel level,BlockPos pos) {
        // Only the material comes from raw storage. Native shapes can query
        // neighbours across the ownership boundary using the normal read scope.
        var scope=beginBlockCallback(level);
        try { return com.nobodiiiii.nexus.box.SpaceBlocks.view(level,pos,storedBlock(level,pos),0); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    private void finishBlockCall() {
        raw--;
        endBlockCall();
    }

    public static void moveRefused(String message) {
        Count.SPACE_MOVE_REFUSED.hit();
        if (!message.equals(Nexus.bridge().diagnostics.put("spaceMoveRefused",message)))
            NexusLog.WARNING.log(message);
    }

    public static void refused(Method method,BlockPos pos,BlockCall.Status reason) {
        Nexus.bridge().diagnostics.put("lastBlockRefusal",method+" "+pos.toShortString()+" "+reason);
    }

    private static int missingValue(Object access,BlockPos pos,Method method,String reason) {
        // Client and worker reads never had a synchronous channel to the owner.
        if (method==Method.HARDNESS && accessLevel(access) instanceof ServerLevel level && level.getServer().isSameThread()) {
            Count.BLOCK_HARDNESS_BYPASS.rejected(pos.asLong(),null,reason);
            RuntimeDiagnostics.hardness(pos.asLong(),-1);
        }
        return -1;
    }

    private static int readValue(Object access,BlockPos pos,Method method,int argument) {
        var caller=(ModernTerrain)blockCaller();
        if (caller==null) return missingValue(access,pos,method,"NO_CALLER");
        if (accessLevel(access)!=caller.world) return missingValue(access,pos,method,"OTHER_LEVEL");
        // Capturing a placement only makes the acquired cells local. Scalar
        // observations of the other cells follow the same rule as readForeign.
        var box=BlockBoxWorldStore.session(caller.world);
        if (box==null && caller.columns!=null && method.signal() && !caller.columns.owns(pos)) {
            caller.raw++;
            try {
                var result=caller.blockSession().block(new BlockCall(caller.columns.manifest(),pos.asLong(),
                    method,ANONYMOUS,argument,0));
                return result.status()==BlockCall.Status.VALUE ? result.value() : -1;
            } catch (java.io.IOException failed) { throw new java.io.UncheckedIOException(failed); }
            finally { caller.finishBlockCall(); }
        }
        if (box==null) return missingValue(access,pos,method,"NO_BOX");
        if (box.nativeStorage(pos)) return missingValue(access,pos,method,"NATIVE_STORAGE");
        var blocks=box.readableBlocks();
        if (blocks==null) return missingValue(access,pos,method,"PROJECTION_OR_RESTORE");
        caller.raw++;
        try {
            int value=blocks.value(caller.blockSession(blocks),pos,method,argument,caller.isolatedRead());
            if (method==Method.HARDNESS) RuntimeDiagnostics.hardness(pos.asLong(),value);
            return value;
        }
        finally { caller.finishBlockCall(); }
    }

    public static int signal(Object access,BlockPos pos,Direction face) {
        return face==null ? -1 : readValue(access,pos,Method.SIGNAL,face.get3DDataValue());
    }
    public static int directSignal(Object access,BlockPos pos,Direction face) {
        return face==null ? -1 : readValue(access,pos,Method.DIRECT_SIGNAL,face.get3DDataValue());
    }
    public static int analogSignal(Object access,BlockPos pos) {
        return readValue(access,pos,Method.ANALOG,0);
    }

    public static int destroySpeed(BlockGetter access,BlockPos pos) {
        return readValue(access,pos,Method.HARDNESS,0);
    }

    private BlockState readForeign(BlockPos pos,Method method) {
        var box=BlockBoxWorldStore.session(world);
        if (box==null || box.nativeStorage(pos)) return null;
        var blocks=method==Method.PROBE ? box.blocks() : box.readableBlocks();
        if (blocks==null) return null;
        raw++;
        try { return blocks.read(blockSession(blocks),pos,method,box.singleBlocks().capture()); }
        finally { finishBlockCall(); }
    }

    public static boolean canRequestWrite(ServerLevel level,BlockPos pos) {
        var caller=(ModernTerrain)blockCaller();
        return caller!=null && caller.world==level && caller.readForeign(pos,Method.PROBE)!=null;
    }

    public static int setNative(Level level,BlockPos pos,BlockState state,int flags,int depth) {
        var caller=(ModernTerrain)blockCaller();
        if (caller!=null && caller.world==level) {
            var blocks=caller.foreign(pos);
            if (blocks!=null) {
                caller.raw++;
                try { return blocks.set(caller.blockSession(blocks),pos,state,flags,depth); }
                finally { caller.finishBlockCall(); }
            }
        }
        return nativeCallback(level,pos) ? -1 : 0;
    }

    public static int destroyNative(Level level,BlockPos pos,boolean drops,Entity by,int depth) {
        var caller=(ModernTerrain)blockCaller();
        if (caller!=null && caller.world==level) {
            var blocks=caller.foreign(pos);
            if (blocks!=null) {
                if (by!=null) return 0;
                caller.raw++;
                try { return blocks.destroy(caller.blockSession(blocks),pos,drops,depth); }
                finally { caller.finishBlockCall(); }
            }
        }
        return nativeCallback(level,pos) ? -1 : 0;
    }

    static boolean canForwardChunk(LevelChunk chunk,BlockPos pos) {
        var caller=(ModernTerrain)blockCaller();
        return caller!=null && caller.world==chunk.getLevel() && caller.foreign(pos)!=null;
    }

    /** The entry guard has admitted either a local call or a request. A foreign
     * call can continue locally only after the native ownership check succeeds. */
    public static NativeBlockAccess.ChunkResult chunkWrite(LevelChunk chunk,BlockPos pos,BlockState state,boolean moving) {
        var caller=(ModernTerrain)blockCaller();
        if (caller==null || caller.world!=chunk.getLevel()) return null;
        var blocks=caller.foreign(pos);
        if (blocks==null) return null;
        caller.raw++;
        try { return blocks.storage(caller.blockSession(blocks),pos,state,Method.CHUNK_SET,moving); }
        finally { caller.finishBlockCall(); }
    }

    @Override public boolean loaded(Section section) {
        if (section.y()*16 < world.getMinBuildHeight() || section.y()*16 >= world.getMaxBuildHeight()) return false;
        column = world.getChunkSource().getChunkNow(section.x(),section.z());
        return column != null;
    }

    @Override Object watchingPlayer(long epoch) {
        for (var player:world.players()) {
            if (!player.isRemoved() && ZoneObserverSession.ownsPlayer(player,epoch)
                    && (!player.isSpectator() || world.getGameRules().getBoolean(
                        net.minecraft.world.level.GameRules.RULE_SPECTATORSGENERATECHUNKS))) return player;
        }
        return null;
    }

    // DistanceManager inserts region tickets and explicit forced chunks into
    // TickingTracker alongside player centers. This source map excludes both
    // propagated levels and the transient UNKNOWN tickets from getChunk.
    private static final class RegionSources {
        static final int FULL=ForgeWorldAdapter.fullTicket();
        static final java.lang.reflect.Field TRACKER=NativeField.find("区域票追踪器",
            DistanceManager.class,"tickingTicketsTracker","f_183901_");
        static final java.lang.reflect.Field TICKETS=NativeField.find("区域票来源",
            TickingTracker.class,"tickets","f_184143_");

        @SuppressWarnings("unchecked")
        static Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> bind(ServerLevel world) {
            if (TRACKER==null || TICKETS==null) throw new IllegalStateException("无法绑定原生区域票来源");
            try {
                var tracker=TRACKER.get(world.getChunkSource().chunkMap.getDistanceManager());
                return (Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>>)TICKETS.get(tracker);
            } catch (IllegalAccessException | RuntimeException failed) {
                throw new IllegalStateException("无法读取原生区域票来源",failed);
            }
        }

        static boolean independent(TicketType<?> type) {
            return type!=TicketType.PLAYER && type!=COLLISION && type!=FORCED_COLLISION
                && !ZoneTicketManager.ownsTicket(type) && !BlockBoxWorldStore.projectionTicket(type);
        }
    }

    @Override void collectRegionTickets(Map<ChunkKey,ColumnDemand> tickets) {
        if (!world.getServer().isSameThread()) throw new IllegalStateException("原生区域票必须在服务器线程读取");
        // Both the tracker and its map are final for the lifetime of this level.
        if (regionSources==null) regionSources=RegionSources.bind(world);
        var entries=regionSources.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry=entries.next();
            var sources=entry.getValue();
            // Common case for forwarded columns. Avoid an iterator or key allocation.
            if (sources.isEmpty() || sources.size()==1 && !RegionSources.independent(sources.first().getType())) continue;
            long pos=entry.getLongKey();
            int x=ChunkPos.getX(pos), z=ChunkPos.getZ(pos);
            if (x < -ChunkKey.LIMIT || x>=ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z>=ChunkKey.LIMIT
                    || MovingPlots.enabled() && MovingPlots.reserved(world,new ChunkPos(pos))) continue;
            var key=new ChunkKey(x,z);
            for (var ticket:sources) {
                if (!RegionSources.independent(ticket.getType())) continue;
                int radius=RegionSources.FULL-ticket.getTicketLevel();
                if (radius<0) continue;
                tickets.merge(key,ColumnDemand.of(radius,ticket.isForceTicks()),ColumnDemand::merge);
            }
        }
    }

    @Override void updateCollisionTickets(Map<ChunkKey,ColumnDemand> previous,Map<ChunkKey,ColumnDemand> next) {
        changeTickets(next,previous,true);
        changeTickets(previous,next,false);
    }

    private void changeTickets(Map<ChunkKey,ColumnDemand> demands,Map<ChunkKey,ColumnDemand> other,boolean add) {
        var cache=world.getChunkSource();
        demands.forEach((key,demand)->{
            var prior=other.get(key);
            if (demand.equals(prior)) return;
            var pos=new ChunkPos(key.x,key.z);
            if (demand.resident()>=0 && (prior==null || demand.resident()!=prior.resident())) {
                if (add) cache.addRegionTicket(COLLISION,pos,demand.resident(),pos,false);
                else cache.removeRegionTicket(COLLISION,pos,demand.resident(),pos,false);
            }
            if (demand.forced()>=0 && (prior==null || demand.forced()!=prior.forced())) {
                if (add) cache.addRegionTicket(FORCED_COLLISION,pos,demand.forced(),pos,true);
                else cache.removeRegionTicket(FORCED_COLLISION,pos,demand.forced(),pos,true);
            }
        });
    }

    @Override void bindSections(ChunkKey column,Object nativeChunk,int first,int end) {
        var chunk = (LevelChunk)nativeChunk;
        var storage = chunk.getSections();
        for (int sy=first; sy<end; sy++) {
            var section = storage[sy-world.getMinSection()];
            sections.bind(column,sy,section,section==null ? null : section.getStates());
        }
    }

    @Override void reconcileChunkLight(Object chunk) {
        ModernOptics.reconcileLoadedChunk(world, (LevelChunk)chunk);
    }

    @Override public boolean hasOptics() { return true; }

    @Override public com.nobodiiiii.nexus.terrain.OpticalPage.Reader optics(Section key) {
        if (column==null || column!=resident(key)) return null;
        return ModernOptics.captureSection(world, column, key);
    }

    @Override public void opticsChanged(Section section, BitSet cells,
                                        com.nobodiiiii.nexus.terrain.OpticalPage previous,
                                        com.nobodiiiii.nexus.terrain.OpticalPage current) {
        ModernOptics.applyOpticsChanged(world, section, cells, previous, current);
    }

    @Override public TerrainPage.Reader base(Section key) {
        if (column==null || column!=resident(key)) return null;
        var section = column.getSections()[key.y()-world.getMinSection()];
        if (section==null || section.hasOnlyAir()) return TerrainPage.Reader.AIR;
        var palette = section.getStates();
        return i -> {
            var block = palette.get(i & 15,i >>> 8,i >>> 4 & 15);
            if (block.isAir()) return AIR_STATE;
            if (block.getBlock() instanceof ZoneProxyBlock) return ANONYMOUS;
            return names.computeIfAbsent(block,ModernTerrain::identity);
        };
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    public static State identity(BlockState state) {
        var key = ModernPlatform.BLOCKS.getKey(state.getBlock());
        if (key == null) return ANONYMOUS;
        if (!key.getNamespace().equals("minecraft") || state.hasBlockEntity()) return State.reference(key.toString());
        var properties = new TreeMap<String,String>();
        for (var property : state.getProperties()) properties.put(property.getName(),value(state,property));
        return new State(key.toString(),properties);
    }

    private static <T extends Comparable<T>> BlockState property(BlockState state, Property<T> key, String text) {
        var value = key.getValue(text);
        return value.isEmpty() ? null : state.setValue(key,value.get());
    }

    public static Optional<BlockState> resolve(State id) {
        if (!id.exact()) return Optional.empty();
        var key = ResourceLocation.tryParse(id.name());
        if (key == null || !ModernPlatform.BLOCKS.containsKey(key)) return Optional.empty();
        var block = ModernPlatform.BLOCKS.get(key);
        if (block == null || block instanceof ZoneProxyBlock) return Optional.empty();
        var state = block.defaultBlockState();
        for (var pair : id.properties().entrySet()) {
            var property = block.getStateDefinition().getProperty(pair.getKey());
            if (property == null || (state = property(state,property,pair.getValue())) == null) return Optional.empty();
        }
        return !state.hasBlockEntity() && !state.isAir() && identity(state).equals(id) ? Optional.of(state) : Optional.empty();
    }

    private static Box box(net.minecraft.world.phys.AABB a) {
        return Box.of(a.minX,a.minY,a.minZ,a.maxX,a.maxY,a.maxZ);
    }

    public static List<Box> boxes(VoxelShape shape) {
        if (shape.isEmpty()) return EMPTY;
        if (shape == Shapes.block()) return FULL;
        var list = shape.toAabbs();
        if (list.size() > MAX_BOXES) return List.of(box(shape.bounds()));
        var result = new ArrayList<Box>(list.size());
        for (var a : list) result.add(box(a));
        return result;
    }

    static VoxelShape shape(List<Box> boxes) {
        if (boxes.isEmpty()) return Shapes.empty();
        if (boxes.equals(FULL)) return Shapes.block();
        VoxelShape result = Shapes.empty();
        for (var b : boxes) result = Shapes.or(result, Shapes.box(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()));
        return result;
    }

    @Override public int light(int x,int y,int z) {
        var pos=cursor.set(x,y,z);
        return world.getBrightness(LightLayer.SKY,pos)<<4 | world.getBrightness(LightLayer.BLOCK,pos);
    }

    @Override public TerrainCell sample(int x, int y, int z) {
        var pos = cursor.set(x,y,z);
        BlockState state = column.getBlockState(pos);
        int sky = world.getBrightness(LightLayer.SKY,pos), block = world.getBrightness(LightLayer.BLOCK,pos);
        if (state.isAir()) return OPEN.lit(sky,block);
        if (state.getBlock() instanceof ZoneProxyBlock) return UNKNOWN;
        var geometry = boxes(state.getCollisionShape(this,pos));
        int flags = state.canOcclude() ? OPAQUE : 0;
        if (ModernPlatform.pathfindable(state, this, pos)) flags |= LAND;
        if (state.is(BlockTags.FIRE)) flags |= HAZARD;
        var liquid = state.getFluidState();
        if (Fluids.WATER.isSame(liquid.getType())) flags |= WATER;
        if (Fluids.LAVA.isSame(liquid.getType())) flags |= LAVA | HAZARD;
        int amount = (flags & (WATER|LAVA)) == 0 ? 0 : 2*liquid.getAmount();
        if (amount > 0 && liquid.getValue(net.minecraft.world.level.material.FlowingFluid.FALLING)) flags |= FALLING;
        return new TerrainCell(names.computeIfAbsent(state,ModernTerrain::identity),geometry,flags,amount,sky<<4 | block);
    }

    private static ModernTerrain context(Object access) {
        var state = (ModernTerrain)reading();
        if (state == null) return null;
        if (access == state.world || access == state) return state;
        if (access instanceof LevelChunk chunk) return chunk.getLevel() == state.world ? state : null;
        return state.sameRegion(access,PathNavigationRegion.class,Level.class) ? state : null;
    }

    // Native neighbour-dependent shapes cannot cause a synchronous load. During a collision query
    // the same facade supplies an unloaded foreign column without fabricating a LevelChunk.
    @Override public int getHeight() { return world.getHeight(); }
    @Override public int getMinBuildHeight() { return world.getMinBuildHeight(); }
    private LevelChunk resident(BlockPos pos) {
        return world.getChunkSource().getChunkNow(pos.getX() >> 4,pos.getZ() >> 4);
    }
    @Override public BlockState getBlockState(BlockPos pos) {
        var projected = block(this,pos);
        if (projected != null) return projected;
        var chunk = resident(pos);
        return chunk == null ? Nexus.ZONE_PROXY.get().defaultBlockState() : chunk.getBlockState(pos);
    }
    @Override public BlockEntity getBlockEntity(BlockPos pos) {
        if (!nativeStorage(world,pos) && remotePort(pos.getX(),pos.getY(),pos.getZ())) return null;
        var chunk = resident(pos);
        return chunk == null ? null : chunk.getBlockEntities().get(pos);
    }
    @Override public FluidState getFluidState(BlockPos pos) {
        var projected = liquid(this,pos);
        if (projected != null) return projected;
        var chunk = resident(pos);
        return chunk == null ? Fluids.EMPTY.defaultFluidState() : chunk.getFluidState(pos);
    }
    public static BlockGetter collisionChunk(Object access, int x, int z) {
        var context = context(access);
        if (context == null || context.world.getChunkSource().getChunkNow(x,z) != null) return null;
        var relation = context.view.bounds().classifyColumn(x,z);
        return relation != (context.view.special() ? com.nobodiiiii.nexus.zone.ZoneBounds.RegionRelation.INSIDE
                : com.nobodiiiii.nexus.zone.ZoneBounds.RegionRelation.OUTSIDE) ? context : null;
    }

    private static BlockBoxWorldStore.Session serverBox(Level level) {
        if (!(level instanceof ServerLevel server)) return null;
        var box=BlockBoxWorldStore.session(server);
        return box!=null && server.getServer().isSameThread() ? box : null;
    }

    private static boolean nativeStorage(Level level,BlockPos pos) {
        var box=serverBox(level);
        return box!=null && box.nativeStorage(pos);
    }

    static FluidState fluid(TerrainCell cell) {
        if (cell.fluid()==0) return Fluids.EMPTY.defaultFluidState();
        var type = cell.has(LAVA) ? Fluids.LAVA : Fluids.WATER;
        return cell.fluid()==16 && !cell.has(FALLING) ? type.getSource(false)
            : type.getFlowing(Math.max(1,cell.fluid()/2), cell.has(FALLING));
    }

    private Optional<BlockState> localState(TerrainCell cell) {
        if (projectionOnly() || !cell.state().exact()) return Optional.empty();
        if (states.size() >= 8192) states.clear();
        return states.computeIfAbsent(cell.state(),ModernTerrain::resolve);
    }

    private static final Box LOWER_HALF = new Box(0,0,0,1,.5f,1);
    private static final Box UPPER_HALF = new Box(0,.5f,0,1,1,1);

    // State-keyed engines bake a shape without the world position used by collision().
    private static ZoneProxyBlock.Shape proxyShape(TerrainCell cell,boolean precise) {
        if (!cell.detailed()) return cell.has(AIR) ? ZoneProxyBlock.Shape.EMPTY : ZoneProxyBlock.Shape.FULL;
        var boxes = cell.collision();
        if (boxes.isEmpty()) return ZoneProxyBlock.Shape.PASSABLE;
        if (precise && !boxes.equals(FULL)) {
            if (boxes.size()==1) {
                if (LOWER_HALF.equals(boxes.get(0))) return ZoneProxyBlock.Shape.SLAB_BOTTOM;
                if (UPPER_HALF.equals(boxes.get(0))) return ZoneProxyBlock.Shape.SLAB_TOP;
            }
        }
        return ZoneProxyBlock.Shape.FULL;
    }

    BlockState material(TerrainCell cell) {
        if (cell.has(AIR)) return Blocks.AIR.defaultBlockState();
        var nativeState = localState(cell);
        if (nativeState.isPresent()) return nativeState.get();
        if (!projectionOnly() && cell.fluid() > 0 && cell.collision().isEmpty()) return fluid(cell).createLegacyBlock();
        return proxy(cell,true);
    }

    private static BlockState proxy(TerrainCell cell,boolean precise) {
        return Nexus.ZONE_PROXY.get().defaultBlockState()
            .setValue(ZoneProxyBlock.SHAPE, proxyShape(cell,precise))
            .setValue(ZoneProxyBlock.OPAQUE,cell.has(OPAQUE)).setValue(ZoneProxyBlock.DORMANT,cell==UNKNOWN);
    }

    private static Level accessLevel(Object access) {
        return access instanceof Level level ? level : access instanceof LevelChunk chunk ? chunk.getLevel()
            : access instanceof MovingPlots.LevelView view ? view.nexus$level() : null;
    }

    /** The integrated client can read shape hints, never a remote server object.
     * No client or worker thread may use the synchronous server channel. */
    private static BlockState shapeHint(Level level,BlockPos pos) {
        if (level==null || !BlockBoxWorldStore.hasSessions()) return null;
        if (level instanceof ServerLevel server) {
            var session=BlockBoxWorldStore.session(server);
            if (session==null || !server.getServer().isSameThread()) return null;
            var caller=of(server);
            return caller!=null && caller.raw!=0 ? null : session.proxySync().view(pos);
        }
        if (!level.isClientSide || level.dimension()!=Level.OVERWORLD) return null;
        var client=net.minecraft.client.Minecraft.getInstance();
        var server=client.getSingleplayerServer();
        if (client.level!=level || server==null) return null;
        var grid=MovingPlots.geometry(level,pos);
        if (grid!=null) return grid;
        var session=BlockBoxWorldStore.session(server.overworld());
        if (session==null || session.archived()) return null;
        // Once subscribed, client block states and tiles must advance in
        // native packet order, even if a newer server hint is already visible.
        if (!session.spatialHost() && session.materialColumn(pos.getX()>>4,pos.getZ()>>4)!=null
                && level.hasChunkAt(pos) && session.owns(pos)) return null;
        return session.proxySync().clientView(pos);
    }

    private static BlockPos normalizeChunkPos(Object access, BlockPos pos) {
        if (pos != null && access instanceof LevelChunk chunk) {
            var cp = chunk.getPos();
            int x = pos.getX(), z = pos.getZ();
            if ((x >> 4) != cp.x || (z >> 4) != cp.z) {
                return new BlockPos(cp.getMinBlockX() + (x & 15), pos.getY(), cp.getMinBlockZ() + (z & 15));
            }
        }
        return pos;
    }

    public static BlockState block(Object access, BlockPos pos) {
        return readView(access,normalizeChunkPos(access,pos),access instanceof LevelChunk ? Method.CHUNK_READ : Method.READ,
            state -> state,(world,cell) -> world!=null ? world.material(cell)
                : cell.has(AIR) ? Blocks.AIR.defaultBlockState() : proxy(cell,true));
    }

    /** A native accelerator may hold a loaded chunk before its section has
     * been indexed. Use the known absolute address at this read boundary. */
    public static BlockState unboundBlock(LevelChunk chunk,BlockPos pos) {
        var caller=blockCaller();
        if (caller==null || !caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ()) || caller!=of(chunk.getLevel())
                || chunk.getPos().x!=(pos.getX()>>4) || chunk.getPos().z!=(pos.getZ()>>4)
                || chunk.isOutsideBuildHeight(pos)) return null;
        var section=chunk.getSection(chunk.getSectionIndex(pos.getY()));
        return caller.sections.find(section)==null ? block(chunk,pos) : null;
    }

    // Callbacks must observe the owner's last write. Ordinary observations
    // subscribe once per section, even when a native accelerator scans its palette.
    private static <T> T readView(Object access,BlockPos pos,Method method,
                                  java.util.function.Function<BlockState,T> nativeValue,
                                  java.util.function.BiFunction<ModernTerrain,TerrainCell,T> projected) {
        var context=context(access);
        var directLevel=accessLevel(access);
        var level=context==null ? directLevel : context.world;
        if (level!=null && level.isClientSide && readingClientStorage(level)) return null;
        var active=context!=null ? context : of(level);
        if (active!=null && active.raw!=0) return null;
        var box=serverBox(level);
        // The layout predates captured writes until all cells commit together.
        if (box!=null && box.nativeStorage(pos)) return null;
        var caller=(ModernTerrain)blockCaller();
        if (caller!=null && caller.world!=directLevel) caller=null;
        boolean sync=caller!=null && (box!=null && box.singleBlocks().capture()!=null
            || caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ()));
        if (sync) {
            var value=caller.readForeign(pos,method);
            if (value!=null) return nativeValue.apply(value);
        }
        if (context==null) context=caller;
        if (MovingPlots.enabled() && active!=null) {
            var grid=MovingPlots.geometry(level,pos);
            if (grid!=null) return nativeValue.apply(grid);
        }
        TerrainCell sample=null;
        if (context!=null) {
            boolean liquid=method==Method.FLUID || method==Method.CHUNK_FLUID || method==Method.SECTION_FLUID;
            int x=pos.getX(), y=pos.getY(), z=pos.getZ();
            if (!sync && caller!=null) {
                sample=context.view.observe(x,y,z,liquid);
                if (sample!=null && sample.has(BASIC) && !sample.has(AIR) && context.localState(sample).isEmpty())
                    sample=context.view.observe(x,y,z,true);
            } else sample=liquid && !context.readingCollisions() ? context.view.detail(x,y,z) : context.query(x,y,z);
            if (sample!=null && sample!=UNKNOWN && !(sample.has(AIR) && box!=null && box.singleBlocks().support(pos)!=0)
                    && (!sample.has(BASIC) || sample.has(AIR) || context.localState(sample).isPresent()))
                return projected.apply(context,sample);
        }
        var hint=shapeHint(level,pos);
        if (hint!=null && (!(hint.getBlock() instanceof ZoneProxyBlock) || !hint.getValue(ZoneProxyBlock.DORMANT)))
            return nativeValue.apply(hint);
        // Outside the one-cell seam the guest has no stored ground. Only borrow
        // geometry here; synchronous callbacks above still consult the actual writer.
        if (hint==null && level!=null && level.isClientSide && hasPlayerTerrain()) {
            var surface=playerCell(session(level),pos);
            if (surface!=null && surface!=UNKNOWN) return projected.apply(null,surface);
        }
        if (!sync && caller!=null && caller.blockSession().blockWindow()!=0) {
            var value=caller.readForeign(pos,method);
            if (value!=null) return nativeValue.apply(value);
        }
        if (hint!=null) return nativeValue.apply(hint);
        return sample==null ? null : projected.apply(context,sample);
    }

    private static int index(int x,int y,int z) {
        return com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(x,y,z);
    }

    private static <T> T fromSection(Object storage,int x,int y,int z,Method method,
                                     java.util.function.Function<BlockState,T> nativeValue,
                                     java.util.function.BiFunction<ModernTerrain,TerrainCell,T> projected) {
        var state=(ModernTerrain)reading();
        if (state==null) state=(ModernTerrain)blockCaller();
        if (state==null) return null;
        var bound=state.sections.find(storage);
        if (bound==null) return null;
        var key=bound.key;
        var box=BlockBoxWorldStore.session(state.world);
        if (box!=null && box.nativeSection(state.view,key.x(),key.y(),key.z())) return null;
        int i=index(x,y,z);
        int bx=key.blockX(i), by=key.blockY(i), bz=key.blockZ(i);
        if (box!=null && box.nativeTerrain(bx,by,bz)) return null;
        var pos=new BlockPos(bx,by,bz);
        return readView(state.world,pos,method,nativeValue,projected);
    }

    public static BlockState sectionBlock(Object storage,int x,int y,int z) {
        return fromSection(storage,x,y,z,storage instanceof LevelChunkSection ? Method.SECTION_READ : Method.PALETTE_READ,
            state -> state,ModernTerrain::material);
    }

    public static FluidState sectionFluid(Object storage,int x,int y,int z) {
        return fromSection(storage,x,y,z,Method.SECTION_FLUID,BlockState::getFluidState,(world,cell) -> fluid(cell));
    }

    private static BlockState nativeState(SectionBindings.Binding binding,int i) {
        return ((LevelChunkSection)binding.section).getBlockState(i&15,i>>>8,i>>>4&15);
    }

    public static int sectionEmpty(Object storage) {
        var binding = SectionBindings.reading(storage);
        return binding==null ? -1 : binding.empty(i -> nativeState(binding,i),state -> ((BlockState)state).isAir());
    }

    private static Map<BlockState,Integer> projectedCounts(Object storage) {
        var binding = SectionBindings.reading(storage);
        return binding==null ? null : binding.counts(i -> nativeState(binding,i),((ModernTerrain)reading())::material);
    }

    public static int paletteMatches(Object storage,java.util.function.Predicate<BlockState> predicate) {
        var counts = projectedCounts(storage);
        if (counts==null) return -1;
        for (var state : counts.keySet()) if (predicate.test(state)) return 1;
        return 0;
    }

    public static boolean nativePalette(Object storage,java.util.function.Consumer<BlockState> consumer) {
        var counts = projectedCounts(storage);
        if (counts==null) return true;
        counts.keySet().forEach(consumer);
        return false;
    }

    public static boolean nativeCounts(Object storage,PalettedContainer.CountConsumer<BlockState> consumer) {
        var counts = projectedCounts(storage);
        if (counts==null) return true;
        counts.forEach(consumer::accept);
        return false;
    }

    private record ClientRawToken(Object previous) {}

    public static ZoneWorld beginRawHeightmaps(ChunkAccess chunk) {
        var world=chunk instanceof LevelChunk resident ? of(resident.getLevel()) : blockCaller();
        if (world!=null) world.raw++;
        return world;
    }

    public static void endRaw(ZoneWorld world) {
        if (world!=null) world.raw--;
    }

    /** Isolates native Heightmap reads (primeHeightmaps and update) on both integrated server and client. */
    public static Object beginNativeHeightmap(ChunkAccess chunk) {
        if (chunk instanceof LevelChunk resident && resident.getLevel().isClientSide) {
            return new ClientRawToken(enterClientStorage(resident.getLevel()));
        }
        return beginRawHeightmaps(chunk);
    }

    public static void endNativeHeightmap(Object token) {
        if (token instanceof ClientRawToken client) exitClientStorage(client.previous);
        else if (token instanceof ZoneWorld world) world.raw--;
    }

    public static void rawHeightmaps(ChunkAccess chunk,Set<Heightmap.Types> types) {
        var token=beginNativeHeightmap(chunk);
        try { Heightmap.primeHeightmaps(chunk,types); }
        finally { endNativeHeightmap(token); }
    }

    /** Raw native block read for Heightmap.update downward scan on both server and client. */
    public static BlockState rawHeightmapBlock(ChunkAccess chunk, BlockPos pos) {
        var token=beginNativeHeightmap(chunk);
        try { return chunk.getBlockState(pos); }
        finally { endNativeHeightmap(token); }
    }

    /** Native recounts must never persist a projected count even inside a machine callback. */
    public static void rawCount(PalettedContainer<BlockState> storage,PalettedContainer.CountConsumer<BlockState> consumer) {
        var world = reading();
        if (world==null) world=blockCaller();
        if (world!=null) world.raw++;
        try { storage.count(consumer); }
        finally { if (world!=null) world.raw--; }
    }

    public static int height(int original,Object access,Heightmap.Types type,int x,int z) {
        var world = context(access);
        if (world==null || !(access instanceof LevelChunk chunk)) return original;
        int bx = chunk.getPos().getMinBlockX()+(x&15), bz = chunk.getPos().getMinBlockZ()+(z&15);
        var test = type.isOpaque();
        var cursor=new BlockPos.MutableBlockPos();
        return world.sections.height(original,bx,bz,world.getMinBuildHeight(),world.world.getMaxBuildHeight(),
            y -> test.test(chunk.getBlockState(cursor.set(bx,y,bz))),cell -> test.test(world.material(cell)));
    }

    /** Preserve the native section locking flag and the caller's palette operation.
     * A borrowed shape can never be written as material, including in a local cell. */
    private static BlockState writeStorage(Object storage,int x,int y,int z,BlockState state,Method method,boolean flag) {
        if (state.getBlock() instanceof ZoneProxyBlock) {
            Count.WORLD_PROXY_DENIED.hit();
            Count.WORLD_WRITE_DENIED.hit();
            if (method==Method.PALETTE_SET) return state;
            return storage instanceof LevelChunkSection section ? section.getBlockState(x,y,z)
                : (BlockState)((PalettedContainer<?>)storage).get(x,y,z);
        }
        var binding=ZoneWorld.storageWrite(storage);
        if (binding==null) return null;
        int i=index(x,y,z);
        var caller=(ModernTerrain)blockCaller();
        if (caller!=null) {
            var key=binding.key;
            var pos=new BlockPos(key.blockX(i),key.blockY(i),key.blockZ(i));
            var blocks=caller.foreign(pos);
            if (blocks!=null) {
                NativeBlockAccess.ChunkResult result;
                caller.raw++;
                try { result=blocks.storage(caller.blockSession(blocks),pos,state,method,flag); }
                finally { caller.finishBlockCall(); }
                if (result!=null) {
                    if (method==Method.PALETTE_SET) return state; // void method, only suppress local replay
                    return result.previous()==null ? nativeState(binding,i) : result.previous();
                }
            }
        }
        return method==Method.SECTION_SET ? paletteWrite(storage,i) : null;
    }

    public static BlockState sectionWrite(Object storage,int x,int y,int z,BlockState state,boolean locked) {
        return writeStorage(storage,x,y,z,state,Method.SECTION_SET,locked);
    }

    public static BlockState paletteExchange(Object storage,int x,int y,int z,Object state) {
        return state instanceof BlockState block ? writeStorage(storage,x,y,z,block,Method.PALETTE_EXCHANGE,false) : null;
    }

    public static BlockState paletteUnchecked(Object storage,int x,int y,int z,Object state) {
        return state instanceof BlockState block ? writeStorage(storage,x,y,z,block,Method.PALETTE_UNCHECKED,false) : null;
    }

    public static boolean paletteSet(Object storage,int x,int y,int z,Object state) {
        return !(state instanceof BlockState block) || writeStorage(storage,x,y,z,block,Method.PALETTE_SET,false)==null;
    }

    @Override boolean permitsLocalWrite(int x,int y,int z) {
        return ZoneTicketManager.canEditTile(world, new BlockPos(x,y,z));
    }

    @Override java.util.function.LongPredicate pendingWrites() {
        var box=BlockBoxWorldStore.session(world);
        return box==null ? null : box.pendingWrites();
    }

    public static BlockState paletteWrite(Object storage,int i) {
        var binding = ZoneWorld.storageWrite(storage);
        if (binding==null) return null;
        if (binding.writable(i)) {
            binding.changed(i);
            return null;
        }
        var context = (ModernTerrain)reading();
        if (context == null) return nativeState(binding,i);
        var projected = binding.get(i,false);
        return projected == null ? nativeState(binding,i) : context.material(projected);
    }

    public static boolean paletteWritable(Object storage,int i) {
        return paletteWrite(storage,i)==null;
    }

    public static FluidState liquid(Object access, BlockPos pos) {
        return readView(access,normalizeChunkPos(access,pos),access instanceof LevelChunk ? Method.CHUNK_FLUID : Method.FLUID,
            BlockState::getFluidState,(world,cell) -> fluid(cell));
    }

    public static FluidState chunkLiquid(Object access, int x, int y, int z) {
        var chunk=(LevelChunk)access;
        var level=chunk.getLevel();
        if (!BlockBoxWorldStore.hasSessions() && (level==null || !level.isClientSide || !hasPlayerTerrain())
                && reading()==null && blockCaller()==null && of(level)==null) return null;
        var pos=chunk.getPos();
        int bx=pos.getMinBlockX()+(x&15), bz=pos.getMinBlockZ()+(z&15);
        var box=serverBox(level);
        if (box!=null && box.nativeTerrain(bx,y,bz)) return null;
        return liquid(access,new BlockPos(bx,y,bz));
    }

    public static void tileChanged(Object world, BlockPos pos) {
        ZoneWorld.tileChanged(world,pos.getX(),pos.getY(),pos.getZ());
    }

    public static void lightChanged(Object source, net.minecraft.core.SectionPos section) {
        relit(((net.minecraft.server.level.ServerChunkCache)source).getLevel(),section.x(),section.y(),section.z());
    }

    /** Movement reuses the supporting state for the landing, bounce and step callbacks.
     * Keep vanilla fall physics but never invoke a foreign block's behaviour on this server. */
    public static BlockState ground(BlockState original, Entity entity, BlockPos pos) {
        if (reading() == null || original.isAir() || nativeCallback(entity.getCommandSenderWorld(),pos)) return original;
        return Nexus.ZONE_PROXY.get().defaultBlockState();
    }

    private static TerrainCell playerCell(BlockBoxWorldStore.Session box,BlockPos pos) {
        if (box==null || box.archived()) return null;
        return movementCell(box.level(),box.manifest().layoutRevision(),pos.getX(),pos.getY(),pos.getZ());
    }

    private VoxelShape shapeOf(List<Box> boxes) {
        if (shapes.size() > 2048) shapes.clear();
        return shapes.computeIfAbsent(boxes,ModernTerrain::shape);
    }

    public static VoxelShape collision(BlockGetter access, BlockPos pos) {
        var context=context(access);
        var level=context==null ? accessLevel(access) : context.world;
        var box=serverBox(level);
        if (box!=null && box.nativeStorage(pos)) return null;
        if (MovingPlots.enabled()) {
            var grid=MovingPlots.shape(level!=null ? level : access,pos,false);
            if (grid!=null) return grid;
        }
        boolean scoped=context!=null;
        if (!scoped) {
            var caller=(ModernTerrain)blockCaller();
            if (caller!=null && caller.world==level) context=caller;
        }
        if (context == null) {
            if (level==null || !level.isClientSide || !hasPlayerTerrain()) return null;
            var surface=playerCell(session(level),pos);
            if (surface==null) return null;
            if (surface==UNKNOWN) {
                Count.WORLD_HELD_PENDING.hit();
                if (!clientScanning()) return null;
                var hint=shapeHint(level,pos);
                if (hint!=null) return hint.getBlock() instanceof ZoneProxyBlock
                    ? hint.getValue(ZoneProxyBlock.SHAPE).collision() : null;
                // Same temporary traversal boundary as the integrated server.
                movementPending(pos.getX(),pos.getY(),pos.getZ());
                return Shapes.block();
            }
            (surface.collision().isEmpty() ? Count.WORLD_HELD_CLEAR : Count.WORLD_HELD_COLLISION).hit();
            return shape(surface.collision());
        }
        var sample = scoped ? context.view.detail(pos.getX(),pos.getY(),pos.getZ())
            : context.view.observe(pos.getX(),pos.getY(),pos.getZ(),true);
        if (sample==null || sample.has(AIR) && box!=null && box.singleBlocks().support(pos)!=0) return null;
        // The mover's readiness check normally defers before this point. A late collision
        // query with no failure value must prevent traversal, without publishing a solid state.
        if (sample==UNKNOWN) {
            var hint=shapeHint(context.world,pos);
            if (hint!=null) return hint.getBlock() instanceof ZoneProxyBlock ? hint.getValue(ZoneProxyBlock.SHAPE).collision() : null;
            var surface=playerCell(box,pos);
            if (surface!=null && surface.has(AIR)) return Shapes.empty();
            return context.view.status(pos.getX(),pos.getY(),pos.getZ())
                ==com.nobodiiiii.nexus.terrain.TerrainView.Status.OUT_OF_HEIGHT ? Shapes.empty() : Shapes.block();
        }
        return context.shapeOf(sample.collision());
    }

    public static VoxelShape proxyCollision(BlockGetter access, BlockPos pos) {
        var direct=collision(access,pos);
        if (direct!=null) return direct;
        if (!(accessLevel(access) instanceof ServerLevel server)) return null;
        var active=(ModernTerrain)of(server);
        if (active==null || active.raw!=0) return null;
        var box=serverBox(server);
        if (box!=null && box.nativeStorage(pos)) return null;
        var sample=active.view.observe(pos.getX(),pos.getY(),pos.getZ(),true);
        if (sample==null || !sample.detailed() || sample.has(AIR) && box!=null && box.singleBlocks().support(pos)!=0) return null;
        return active.shapeOf(sample.collision());
    }

    private static int light(Object access,BlockPos pos,Method method,int argument) {
        var context=context(access);
        var level=accessLevel(access);
        if (nativeStorage(context==null ? level : context.world,pos)) return -1;
        var caller=(ModernTerrain)blockCaller();
        if (caller!=null && caller.world!=level) caller=null;
        boolean sync=caller!=null && caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ());
        if (sync) {
            int value=readValue(access,pos,method,argument);
            if (value>=0) return value;
        }
        if (context==null) context=caller;
        if (context==null) return -1;
        var sample=!sync && caller!=null ? context.view.observe(pos.getX(),pos.getY(),pos.getZ(),true)
            : context.view.detail(pos.getX(),pos.getY(),pos.getZ());
        if (sample==null || !sample.detailed()) return -1;
        if (method==Method.RAW_LIGHT) return Math.max(sample.block(),sample.sky()-argument);
        return argument==1 ? sample.sky() : sample.block();
    }

    public static int brightness(Object access, LightLayer layer, BlockPos pos) {
        return light(access,pos,Method.LIGHT,layer==LightLayer.SKY ? 1 : 0);
    }

    public static int rawBrightness(Object access, BlockPos pos, int darken) {
        return light(access,pos,Method.RAW_LIGHT,darken);
    }

    public static int path(BlockGetter access, BlockPos pos, PathComputationType type) {
        var state=context(access);
        if (state==null || nativeStorage(state.world,pos)) return -1;
        var sample=state.view.detail(pos.getX(),pos.getY(),pos.getZ());
        if (sample == null || state.localState(sample).isPresent()) return -1;
        if (sample==UNKNOWN || sample.has(HAZARD)) return 0;
        if (type == PathComputationType.WATER) return sample.has(WATER) ? 1 : 0;
        return (type == PathComputationType.LAND ? sample.has(LAND) : sample.collision().isEmpty()) ? 1 : 0;
    }

    public static boolean nativeTile(Object access, BlockEntity tile) {
        return nativeRemoval(access,tile.getBlockPos());
    }

    public static boolean nativeRemoval(Object access,BlockPos pos) {
        if (!nativeCallback(access,pos)) return false;
        replacing(access instanceof LevelChunk chunk ? chunk.getLevel() : access,pos.getX(),pos.getY(),pos.getZ());
        return true;
    }

    public static BlockEntity tile(Object access, BlockPos pos) {
        var state = context(access);
        return state==null || nativeStorage(state.world,pos) ? null
            : (BlockEntity)ZoneWorld.blockEntity(state.world,pos.getX(),pos.getY(),pos.getZ());
    }

    public static boolean replaceable(BlockState state) { return ForgeWorldAdapter.replaceable(state); }

    public static boolean neighborChanged(Level level,BlockPos at,Block block,BlockPos origin,boolean moved) {
        return localNeighbor(level,at,origin,Kind.CHANGE,block,null,null,moved ? 1 : 0,0);
    }

    public static boolean neighborShape(LevelAccessor level,Direction direction,BlockState source,BlockPos at,
                                        BlockPos origin,int flags,int depth) {
        return localNeighbor(level,at,origin,Kind.SHAPE,null,source,direction,flags,depth);
    }

    public static void neighborOutput(BlockState state,LevelReader level,BlockPos at,BlockPos origin) {
        if (localNeighbor(level,at,origin,Kind.OUTPUT,null,null,null,0,0))
            state.onNeighborChange(level,at,origin);
    }

    // These are native, already selected recipients. In particular the Block
    // argument of a normal change can be the OLD block, even after destruction.
    private static boolean localNeighbor(Object access,BlockPos at,BlockPos origin,Kind kind,Block block,
                                         BlockState source,Direction direction,int flags,int depth) {
        if (!(access instanceof ServerLevel level) || !level.getServer().isSameThread()
                || level.isOutsideBuildHeight(at)) return true;
        var box=BlockBoxWorldStore.session(level);
        ColumnResources columns=null;
        if (box!=null && !box.archived()) {
            if (box.nativeStorage(at)) return true;
            if (box.projecting() || level.restoringBlockSnapshots) return false;
            if (!box.live() && !box.saving() || !box.singleBlocks().available(at.asLong())) {
                Count.BLOCK_NEIGHBOR_STALE.hit();
                return false;
            }
        } else {
            if (!(of(level) instanceof ModernTerrain active) || (columns=active.columns)==null)
                return nativeCallback(level,at);
            if (columns.owns(at)) return true;
            if (level.restoringBlockSnapshots) return false;
        }
        if (level.isOutsideBuildHeight(origin)) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return false;
        }
        var id=source!=null ? identity(source) : block!=null ? identity(block.defaultBlockState()) : ANONYMOUS;
        var update=new NeighborUpdates.Update(kind,at.asLong(),origin.asLong(),id,
            direction==null ? -1 : direction.get3DDataValue(),flags,depth,
            columns==null ? box.neighborSpace(at) : null);
        if (columns!=null) columns.neighbors.enqueue(update);
        else box.neighbor(update);
        return false;
    }

    private static Block neighborBlock(State source) {
        var key=ResourceLocation.tryParse(source.name());
        if (key!=null && ModernPlatform.BLOCKS.containsKey(key)) return ModernPlatform.BLOCKS.get(key);
        Count.BLOCK_NEIGHBOR_PROJECTED.hit();
        return Nexus.ZONE_PROXY.get();
    }

    public static void dispatchNeighbor(ServerLevel level,NeighborUpdates.Update call) {
        var at=BlockPos.of(call.target());
        var origin=BlockPos.of(call.origin());
        var box=BlockBoxWorldStore.session(level);
        if (level.isOutsideBuildHeight(at) || !level.hasChunkAt(at)
                || !ZoneTicketManager.ownsPosition(level,at)
                || !Objects.equals(call.space(),box==null ? null : box.neighborSpace(at))) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return;
        }
        // A remote edit cannot dirty the receiving chunk. LevelChunkTicks
        // does not mark it unsaved when a callback schedules work alone.
        var chunk=level.getChunkSource().getChunkNow(at.getX()>>4,at.getZ()>>4);
        int pending=chunk==null ? 0 : chunk.getBlockTicks().count()+chunk.getFluidTicks().count();
        switch (call.kind()) {
            case CHANGE -> {
                ForgeWorldAdapter.neighborChanged(level,at,neighborBlock(call.source()),origin,call.flags()!=0);
                Count.BLOCK_NEIGHBOR_CHANGED.hit();
            }
            case SHAPE, OBSERVED -> {
                if (call.direction()<0) { Count.BLOCK_NEIGHBOR_STALE.hit(); return; }
                var source=call.source().equals(AIR_STATE) ? Blocks.AIR.defaultBlockState()
                    : resolve(call.source()).orElseGet(() -> {
                        Count.BLOCK_NEIGHBOR_PROJECTED.hit();
                        return level.getBlockState(origin);
                    });
                ForgeWorldAdapter.neighborShape(level,Direction.from3DDataValue(call.direction()),source,at,origin,
                    call.flags(),call.depth());
                Count.BLOCK_NEIGHBOR_SHAPE.hit();
            }
            case OUTPUT -> {
                level.getBlockState(at).onNeighborChange(level,at,origin);
                Count.BLOCK_NEIGHBOR_OUTPUT.hit();
            }
        }
        if (chunk!=null && pending!=chunk.getBlockTicks().count()+chunk.getFluidTicks().count())
            chunk.setUnsaved(true);
    }

    public static boolean nativeCallback(Object access, BlockPos pos) {
        var state = context(access);
        return state==null || nativeStorage(state.world,pos) || !state.remotePort(pos.getX(),pos.getY(),pos.getZ());
    }
}
