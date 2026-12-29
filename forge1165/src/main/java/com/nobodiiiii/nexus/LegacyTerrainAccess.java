package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainPage;
import com.nobodiiiii.nexus.box.BlockCall.Method;
import com.nobodiiiii.nexus.box.BlockExchange.Previous;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.NeighborUpdates;
import com.nobodiiiii.nexus.box.NeighborUpdates.Kind;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import net.minecraft.world.World;
import net.minecraft.world.IWorld;
import net.minecraft.world.IWorldReader;
import net.minecraft.util.Direction;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.fluid.FlowingFluid;
import net.minecraft.fluid.Fluids;
import net.minecraft.fluid.FluidState;
import net.minecraft.pathfinding.PathType;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.vector.Vector3d;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import net.minecraft.util.math.shapes.VoxelShape;
import net.minecraft.util.math.shapes.VoxelShapes;
import net.minecraft.world.LightType;
import net.minecraft.world.Region;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.util.palette.PalettedContainer;
import net.minecraft.world.gen.Heightmap;
import net.minecraft.world.server.ServerWorld;
import java.util.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

public final class LegacyTerrainAccess {
    private LegacyTerrainAccess() {}

    public static Vector3d motion(Vector3d movement,Entity actor) {
        boolean client=actor.level.isClientSide;
        if (ZoneWorld.contacts(actor.level,client)==null || actor instanceof ActorReference) return movement;
        boolean player=actor instanceof net.minecraft.entity.player.PlayerEntity;
        if (client) {
            net.minecraft.client.Minecraft mc=net.minecraft.client.Minecraft.getInstance();
            if (mc.level!=actor.level || !LegacyBindings.inOverworld(mc) || !mc.isSameThread()
                    || (player ? actor!=mc.player : actor.level.getEntity(actor.getId())!=actor)) return movement;
        } else if (player) return movement;
        AxisAlignedBB b=actor.getBoundingBox();
        boolean flying=client && player && ((net.minecraft.entity.player.PlayerEntity)actor).abilities.flying;
        SpaceContacts.Step step=ZoneWorld.motion(actor,actor.level,client,actor.getId(),
            client && !player ? actor.getUUID() : null,actor.tickCount,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ,
            movement.x,movement.y,movement.z,flying,key -> NativeBodies.motionSample(key,actor));
        if (step==null) return movement;
        SpaceMotion.Result result=step.result();
        if (result==null) return Vector3d.ZERO;
        actor.setDeltaMovement(result.velocity().x(),result.velocity().y(),result.velocity().z());
        if (result.has(SpaceMotion.STOP_SPRINT)) actor.setSprinting(false);
        return new Vector3d(result.motion().x(),result.motion().y(),result.motion().z());
    }

    public static void spaceSupport(Entity actor) {
        if (actor instanceof net.minecraft.entity.player.PlayerEntity || actor instanceof ActorReference
                || !actor.isOnGround() || actor.noPhysics || actor.isPassenger() || !actor.isAlive() || actor.getDeltaMovement().y>0
                || !ZoneWorld.needsSupport(actor,actor.level,actor.level.isClientSide,actor.getId(),actor.getUUID(),actor.tickCount)) return;
        if (actor.level.isClientSide && (actor.level!=net.minecraft.client.Minecraft.getInstance().level
                || actor.level.getEntity(actor.getId())!=actor)) return;
        Count.SPACE_MOTION_SUPPORT_TICK.hit();
        actor.move(net.minecraft.entity.MoverType.SELF,new Vector3d(0,actor.getDeltaMovement().y,0));
    }

    public static void contact(Entity actor) {
        SpaceContacts contacts=ZoneWorld.contacts(actor.level,actor.level.isClientSide);
        if (contacts==null) return;
        int hit=contacts.finish(actor,actor.verticalCollision);
        if ((hit & SpaceMotion.VERTICAL)!=0 && !actor.verticalCollision) {
            actor.verticalCollision=true;
            Vector3d v=actor.getDeltaMovement();
            actor.setDeltaMovement(v.x,0,v.z);
        }
        if ((hit & SpaceMotion.HORIZONTAL)!=0) actor.horizontalCollision=true;
        if ((hit & SpaceMotion.BELOW)!=0) actor.setOnGround(true);
    }

    static int chunkX(Chunk c) { return c.getPos().x; }
    static int chunkZ(Chunk c) { return c.getPos().z; }
    static net.minecraft.tileentity.TileEntity existing(ServerWorld level, int x, int y, int z) {
        if (y<0 || y>=256 || !LegacyBlocks.loaded(level,x>>4,z>>4)) return null;
        Chunk c = LegacyBlocks.chunk(level,x>>4,z>>4);
        return c.getBlockEntities().get(new BlockPos(x,y,z));
    }

    static void attach(LegacyProxyTile tile, ServerWorld level, int x, int y, int z) {
        tile.setLevelAndPosition(level,new BlockPos(x,y,z));
    }
    static void invalidate(LegacyProxyTile tile) { tile.setRemoved(); }

    static boolean visit(LegacyMobTerrain state, Entity entity, boolean movement) {
        AxisAlignedBB b = entity.getBoundingBox();
        return state.visit(entity,movement,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }

    private static final class PathRefresh {
        static final java.lang.reflect.Field DELAYED = com.nobodiiiii.nexus.bridge.NativeField.find(
            "navigation refresh",net.minecraft.pathfinding.PathNavigator.class,"hasDelayedRecomputation","field_188562_p");
    }
    static void invalidatePath(LegacyMobTerrain owner,Entity entity) {
        if (!(entity instanceof net.minecraft.entity.MobEntity)) return;
        net.minecraft.pathfinding.PathNavigator navigation = ((net.minecraft.entity.MobEntity)entity).getNavigation();
        net.minecraft.pathfinding.Path path = navigation.getPath();
        if (path==null) return;
        for (int i=path.getNextNodeIndex(); i<path.getNodeCount(); i++) {
            net.minecraft.pathfinding.PathPoint p = path.getNode(i);
            if (owner.touchesPath(p.x,p.y,p.z)) {
                ZoneWorld.deferPath(PathRefresh.DELAYED,navigation);
                return;
            }
        }
    }

    static void bind(LegacyMobTerrain owner,com.nobodiiiii.nexus.bridge.ChunkKey key,Chunk chunk,int first,int end) {
        for (int sy=first; sy<end; sy++) {
            ChunkSection section = chunk.getSections()[sy];
            owner.sections.bind(key,sy,section,section==null ? null : section.getStates());
        }
    }
    public static BlockState sectionBlock(Object storage,int x,int y,int z) {
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        if (owner==null) owner=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (owner==null) return null;
        SectionBindings.Binding binding=owner.sections.find(storage);
        if (binding==null) return null;
        int index=ZoneSpatialIndex.local(x,y,z);
        return serverRead(owner,null,binding.key.blockX(index),binding.key.blockY(index),binding.key.blockZ(index),
            storage==binding.section ? SECTION_READ : PALETTE_READ);
    }
    private static BlockState exchange(Object storage,int index,Object value,Method method,boolean lock) {
        SectionBindings.Binding binding=ZoneWorld.storageWrite(storage);
        if (binding==null || !(value instanceof BlockState)) return null;
        BlockState state=(BlockState)value;
        if (state.getBlock()==LegacyContent.PROXY) {
            denied();
            return nativeState(binding,index);
        }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (caller!=null) {
            BlockPos pos=new BlockPos(binding.key.blockX(index),binding.key.blockY(index),binding.key.blockZ(index));
            LegacyBlockAccess blocks=foreign(caller,caller.world,pos);
            if (blocks!=null) {
                caller.raw++;
                try {
                    Previous<BlockState> result=blocks.storage(caller.blockSession(blocks),pos,state,method,lock);
                    if (result!=null) return result.previous()!=null ? result.previous() : nativeState(binding,index);
                } finally { finish(caller); }
            }
        }
        if (LegacyMobTerrain.paletteWritable(storage,index)) return null;
        BlockState projected=sectionBlock(storage,index&15,index>>>8,index>>>4&15);
        return projected!=null ? projected : nativeState(binding,index);
    }

    public static BlockState sectionWrite(Object storage,int x,int y,int z,BlockState state,boolean lock) {
        return exchange(storage,ZoneSpatialIndex.local(x,y,z),state,SECTION_SET,lock);
    }
    public static BlockState paletteWrite(Object storage,int x,int y,int z,Object state,boolean lock) {
        return exchange(storage,ZoneSpatialIndex.local(x,y,z),state,lock ? PALETTE_EXCHANGE : PALETTE_UNCHECKED,lock);
    }
    public static FluidState sectionFluid(Object storage,int x,int y,int z) {
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        SectionBindings.Binding binding=caller==null ? null : caller.sections.find(storage);
        if (binding!=null) {
            int index=ZoneSpatialIndex.local(x,y,z);
            BlockPos pos=new BlockPos(binding.key.blockX(index),binding.key.blockY(index),binding.key.blockZ(index));
            LegacyBlockAccess blocks=foreign(caller,caller.world,pos,true);
            if (blocks!=null && caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ())) {
                BlockState state=request(caller,blocks,pos,SECTION_FLUID);
                if (state!=null) return state.getFluidState();
            }
        }
        TerrainCell cell = LegacyMobTerrain.sectionCell(storage,x,y,z,true);
        return cell==null ? null : liquid(cell);
    }
    private static BlockState nativeState(SectionBindings.Binding binding,int i) {
        return ((ChunkSection)binding.section).getBlockState(i&15,i>>>8,i>>>4&15);
    }
    public static int sectionEmpty(Object storage) {
        SectionBindings.Binding binding = SectionBindings.reading(storage);
        return binding==null ? -1 : binding.empty(i -> nativeState(binding,i),s -> ((BlockState)s).isAir());
    }
    private static Map<BlockState,Integer> counts(Object storage) {
        SectionBindings.Binding binding = SectionBindings.reading(storage);
        if (binding==null) return null;
        // The traversal suppresses native hooks. Capture the scoped reader before it starts.
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return binding.counts(i -> nativeState(binding,i),cell -> material(owner,cell));
    }
    public static int paletteMatches(Object storage,java.util.function.Predicate<BlockState> predicate) {
        Map<BlockState,Integer> projected = counts(storage);
        if (projected==null) return -1;
        for (BlockState state : projected.keySet()) if (predicate.test(state)) return 1;
        return 0;
    }
    public static boolean nativeCounts(Object storage,PalettedContainer.ICountConsumer<BlockState> consumer) {
        Map<BlockState,Integer> projected = counts(storage);
        if (projected==null) return true;
        projected.forEach(consumer::accept);
        return false;
    }
    public static void rawCount(PalettedContainer<BlockState> storage,PalettedContainer.ICountConsumer<BlockState> consumer) {
        LegacyMobTerrain world = LegacyMobTerrain.current();
        if (world!=null) world.raw++;
        try { storage.count(consumer); }
        finally { if (world!=null) world.raw--; }
    }
    public static int height(int original,Object storage,Heightmap.Type type,int x,int z) {
        LegacyMobTerrain owner = LegacyMobTerrain.current();
        if (owner==null) return original;
        Chunk chunk = (Chunk)storage;
        if (chunk.getLevel()!=owner.world) return original;
        int bx=chunk.getPos().x*16+(x&15), bz=chunk.getPos().z*16+(z&15);
        return owner.sections.height(original,bx,bz,0,256,
            y -> type.isOpaque().test(chunk.getBlockState(new BlockPos(bx,y,bz))),
            cell -> type.isOpaque().test(material(cell)));
    }

    static TerrainPage.Reader base(LegacyMobTerrain owner,Chunk chunk,int sy) {
        net.minecraft.world.chunk.ChunkSection section = chunk.getSections()[sy];
        if (section==null || section.isEmpty()) return TerrainPage.Reader.AIR;
        return i -> {
            BlockState state = section.getBlockState(i&15,i>>>8,i>>>4&15);
            if (state.isAir()) return AIR_STATE;
            if (state.getBlock()==LegacyContent.PROXY) return ANONYMOUS;
            return owner.identity(state.getBlock(),Block.getId(state));
        };
    }

    static TerrainCell sample(LegacyMobTerrain owner, int x, int y, int z) {
        ServerWorld w = owner.world;
        BlockPos pos = new BlockPos(x,y,z);
        BlockState state = w.getBlockState(pos);
        int sky = w.getBrightness(LightType.SKY,pos), block = w.getBrightness(LightType.BLOCK,pos);
        if (state.isAir()) return OPEN.lit(sky,block);
        if (state.getBlock() == LegacyContent.PROXY) return UNKNOWN;
        VoxelShape geometry = state.getCollisionShape(w,pos);
        List<Box> boxes = new ArrayList<>();
        for (AxisAlignedBB a : geometry.toAabbs()) {
            if (boxes.size() >= MAX_BOXES) return UNKNOWN;
            boxes.add(Box.of(a.minX,a.minY,a.minZ,a.maxX,a.maxY,a.maxZ));
        }
        int flags = state.canOcclude() ? OPAQUE : 0;
        if (state.isPathfindable(w,pos,PathType.LAND)) flags |= LAND;
        if (state.is(BlockTags.FIRE)) flags |= HAZARD;
        FluidState fluid = state.getFluidState();
        if (Fluids.WATER.isSame(fluid.getType())) flags |= WATER;
        if (Fluids.LAVA.isSame(fluid.getType())) flags |= LAVA | HAZARD;
        int amount = (flags & (WATER|LAVA)) == 0 ? 0 : 2*fluid.getAmount();
        if (amount > 0 && fluid.getValue(FlowingFluid.FALLING)) flags |= FALLING;
        return new TerrainCell(owner.identity(state.getBlock(),Block.getId(state)),boxes,flags,amount,sky<<4|block);
    }

    static boolean valid(BlockPos pos) {
        return pos.getY()>=0 && pos.getY()<256 && pos.getX()>=-30000000 && pos.getX()<30000000
            && pos.getZ()>=-30000000 && pos.getZ()<30000000;
    }

    private static World level(Object access) {
        if (access instanceof World) return (World)access;
        if (access instanceof Chunk) return ((Chunk)access).getLevel();
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.sameRegion(access,Region.class,World.class) ? owner.world : null;
    }

    private static LegacyMobTerrain context(Object access) {
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.world==level(access) ? owner : null;
    }

    static void playerTerrain(ZoneWorld terrain, LegacyBox box) {
        ((LegacyMobTerrain)terrain).syncIndex();
        ZoneSessionState.State active = ZoneLocalSession.activeBoxOwner();
        if (active != null && terrain.online() && box.manifest().layoutRevision() == terrain.view.layout()
                && active.epoch() == box.owner.player.epoch() && box.owner.player.owns()) {
            Entity player = box.owner.resident();
            if (player != null) {
                AxisAlignedBB body = player.getBoundingBox();
                AxisAlignedBB scan = body.inflate(1.0 + 1.0E-7);
                terrain.publishPlayerTerrain(ZoneLocalSession.state(), active.epoch(), (int)Math.floor(player.getX()),
                    (int)Math.floor(body.minY), (int)Math.floor(player.getZ()),
                    key -> scan.intersects(key.x()*16, key.y()*16, key.z()*16,
                        (key.x()+1)*16, (key.y()+1)*16, (key.z()+1)*16));
                return;
            }
        }
        terrain.clearPlayerTerrain();
    }

    private static TerrainCell playerCell(LegacyBox box,BlockPos pos) {
        return ZoneWorld.movementCell(box.world,box.manifest().layoutRevision(),pos.getX(),pos.getY(),pos.getZ());
    }

    static TerrainCell cell(Object access,BlockPos pos) {
        LegacyMobTerrain state=context(access);
        if (state==null || !valid(pos)) return null;
        LegacyBox box=LegacyHooks.box(state.world);
        long key=LegacyBlockAccess.address(pos);
        if (box!=null && box.nativeStorage(key)) return null;
        TerrainCell sample=state.view.detail(pos.getX(),pos.getY(),pos.getZ());
        if (box!=null && (sample==UNKNOWN && box.proxy(key) || sample!=null && sample.has(AIR) && box.support(key)!=0))
            return null;
        if (box!=null && sample==UNKNOWN && ZoneWorld.hasPlayerTerrain()) {
            TerrainCell surface=playerCell(box,pos);
            if (surface!=null && surface.has(AIR)) return surface;
        }
        return sample;
    }

    static TerrainCell proxyCell(net.minecraft.world.IBlockReader access, BlockPos pos) {
        if (access == null || !valid(pos)) return null;
        if (access instanceof World && ((World)access).isClientSide) {
            if (!ZoneWorld.hasPlayerTerrain()) return null;
            LegacyWorld server = LegacyHooks.integrated();
            if (server == null || access != server.runtime.mc.level || !LegacyBindings.inOverworld(server.runtime.mc)
                    || server.box == null || server.box.archived()) return null;
            TerrainCell surface = playerCell(server.box, pos);
            return surface != null && surface.detailed() ? surface : null;
        }
        TerrainCell sample = cell(access, pos);
        if (sample != null) return sample.detailed() ? sample : null;
        World world = level(access);
        if (!(world instanceof ServerWorld)) return null;
        LegacyMobTerrain active = (LegacyMobTerrain)ZoneWorld.of(world);
        if (active == null || active.raw != 0) return null;
        LegacyBox box = LegacyHooks.box(world);
        long key = LegacyBlockAccess.address(pos);
        if (box != null && box.nativeStorage(key)) return null;
        sample = active.view.observe(pos.getX(), pos.getY(), pos.getZ(), true);
        if (sample == null || !sample.detailed() || sample.has(AIR) && box != null && box.support(key) != 0) return null;
        return sample;
    }

    public static void runTask(Runnable task) {
        ZoneWorld scope=ZoneWorld.beginServerTask();
        try { task.run(); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    public static boolean blockEvent(BlockState state,World world,BlockPos at,int type,int data) {
        ZoneWorld scope=ZoneWorld.beginBlockCallback(world);
        try { return state.triggerEvent(world,at,type,data); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    public static boolean neighborChanged(World world,BlockPos at,Block source,BlockPos origin) {
        return localNeighbor(world,at,origin,Kind.CHANGE,source.defaultBlockState(),null,0,0);
    }

    public static BlockState neighborShape(BlockState state,Direction face,BlockState source,IWorld world,
                                           BlockPos at,BlockPos origin,int flags,int depth) {
        return localNeighbor(world,at,origin,Kind.SHAPE,source,face,flags,depth)
            ? state.updateShape(face,source,world,at,origin) : state;
    }

    public static void neighborOutput(BlockState state,IWorldReader world,BlockPos at,BlockPos origin) {
        if (localNeighbor(world,at,origin,Kind.OUTPUT,null,null,0,0)) state.onNeighborChange(world,at,origin);
    }

    private static boolean localNeighbor(Object world,BlockPos at,BlockPos origin,Kind kind,BlockState source,
                                         Direction face,int flags,int depth) {
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || box.archived() || Thread.currentThread()!=box.owner.thread || !valid(at)) return true;
        long target=LegacyBlockAccess.address(at);
        if (box.nativeStorage(target)) return true;
        if (box.projection.writing() || box.world.restoringBlockSnapshots) return false;
        if (!box.live() && !box.saving() || !valid(origin)) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return false;
        }
        LegacyMobTerrain terrain=(LegacyMobTerrain)ZoneWorld.of(world);
        State id=ANONYMOUS;
        if (source!=null && source.getBlock()!=LegacyContent.PROXY)
            id=terrain==null ? State.reference(LegacyBlocks.name(source.getBlock()))
                : terrain.identity(source.getBlock(),Block.getId(source));
        box.cells.neighbor(box.projection.neighbors,new NeighborUpdates.Update(kind,target,
            LegacyBlockAccess.address(origin),id,face==null ? -1 : face.get3DDataValue(),flags,depth,
            box.spaces.column(at.getX(),at.getZ())));
        return false;
    }

    static void dispatchNeighbor(LegacyBox box,NeighborUpdates.Update call) {
        ServerWorld world=box.world;
        BlockPos at=LegacyBlockAccess.position(call.target()), origin=LegacyBlockAccess.position(call.origin());
        if (!valid(at) || !box.owns(call.target()) || !world.hasChunkAt(at)
                || !Objects.equals(call.space(),box.spaces.column(at.getX(),at.getZ()))) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return;
        }
        int pending=world.getBlockTicks().size()+world.getLiquidTicks().size();
        LegacyMobTerrain terrain=(LegacyMobTerrain)ZoneWorld.of(world);
        int code=terrain==null ? -1 : terrain.resolve(call.source());
        BlockState source=code<0 ? null : Block.stateById(code);
        switch (call.kind()) {
            case CHANGE:
                Block block=source!=null ? source.getBlock() : call.source().name().isEmpty() ? null :
                    net.minecraftforge.registries.ForgeRegistries.BLOCKS.getValue(new net.minecraft.util.ResourceLocation(call.source().name()));
                if (block==null) Count.BLOCK_NEIGHBOR_PROJECTED.hit();
                world.neighborChanged(at,block==null ? LegacyContent.PROXY : block,origin);
                Count.BLOCK_NEIGHBOR_CHANGED.hit();
                break;
            case SHAPE: case OBSERVED:
                if (call.direction()<0) { Count.BLOCK_NEIGHBOR_STALE.hit(); return; }
                if (source==null) {
                    Count.BLOCK_NEIGHBOR_PROJECTED.hit();
                    source=world.getBlockState(origin);
                }
                BlockState current=world.getBlockState(at);
                BlockState next=current.updateShape(Direction.from3DDataValue(call.direction()),source,world,at,origin);
                Block.updateOrDestroy(current,next,world,at,call.flags(),call.depth());
                Count.BLOCK_NEIGHBOR_SHAPE.hit();
                break;
            case OUTPUT:
                world.getBlockState(at).onNeighborChange(world,at,origin);
                Count.BLOCK_NEIGHBOR_OUTPUT.hit();
                break;
        }
        if (pending!=world.getBlockTicks().size()+world.getLiquidTicks().size()) {
            Chunk chunk=world.getChunkSource().getChunkNow(at.getX()>>4,at.getZ()>>4);
            if (chunk!=null) chunk.setUnsaved(true);
        }
    }

    public static boolean nativeCallback(Object access,BlockPos pos) {
        LegacyMobTerrain state=context(access);
        if (state==null || !valid(pos)) return true;
        LegacyBox box=LegacyHooks.box(state.world);
        return box!=null && box.nativeStorage(LegacyBlockAccess.address(pos))
            || !state.remotePort(pos.getX(),pos.getY(),pos.getZ());
    }

    public static BlockState block(Object access,BlockPos pos) {
        if (access instanceof Chunk) {
            Chunk chunk=(Chunk)access;
            int y=pos.getY();
            if (y<0 || y>=256) return null;
            int x=chunk.getPos().x*16+(pos.getX()&15), z=chunk.getPos().z*16+(pos.getZ()&15);
            if (x!=pos.getX() || z!=pos.getZ()) pos=new BlockPos(x,y,z);
            return read(chunk.getLevel(),pos,CHUNK_READ);
        }
        return read(level(access),pos,READ);
    }

    private static LegacyBlockAccess foreign(LegacyMobTerrain caller,World level,BlockPos pos) {
        return foreign(caller,level,pos,false);
    }

    private static LegacyBlockAccess foreign(LegacyMobTerrain caller,World level,BlockPos pos,boolean read) {
        if (caller==null || caller.world!=level || !valid(pos)) return null;
        LegacyBox box=LegacyHooks.box(level);
        if (box==null || box.nativeStorage(LegacyBlockAccess.address(pos))) return null;
        if (read ? box.projection.writing() || level.restoringBlockSnapshots : !box.canCall()) return null;
        return box.blocks;
    }

    private static void finish(LegacyMobTerrain caller) {
        caller.raw--;
        caller.endBlockCall();
    }

    private static BlockState request(LegacyMobTerrain caller,LegacyBlockAccess blocks,BlockPos pos,Method method) {
        caller.raw++;
        try { return blocks.read(caller.blockSession(blocks),pos,method,blocks.capture()); }
        finally { finish(caller); }
    }

    private static BlockState clientRead(World world,int x,int y,int z) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.level || !LegacyBindings.inOverworld(server.runtime.mc)) return null;
        LegacyBox box=server.box;
        if (box==null || box.archived() || ZoneWorld.readingClientStorage(world)) return null;
        if (SpaceClient.get(server.runtime.mc.level.getChunkSource(),x>>4,z>>4)!=null && box.owns(x,y,z)) return null;
        BlockState material=box.spaces.clientState(x,y,z);
        if (material!=null) return material;
        BlockState hint=shape(box.pages.cached(x,y,z));
        if (hint!=null || !ZoneWorld.hasPlayerTerrain()) return hint;
        TerrainCell surface=ZoneWorld.movementCell(box.world,box.manifest().layoutRevision(),x,y,z);
        return surface==null || surface==UNKNOWN ? null : material(null,surface);
    }

    private static BlockState read(World world,BlockPos pos,Method method) {
        if (world==null || !valid(pos)) return null;
        int x=pos.getX(),y=pos.getY(),z=pos.getZ();
        if (world.isClientSide) return clientRead(world,x,y,z);
        // A scoped terrain page remains readable independently of the live call channel.
        LegacyMobTerrain active=(LegacyMobTerrain)ZoneWorld.of(world);
        if (active==null || active.raw!=0) return null;
        return serverRead(active,pos,x,y,z,method);
    }

    private static BlockState serverRead(LegacyMobTerrain active,BlockPos pos,int x,int y,int z,Method method) {
        World world=active.world;
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && (box.archived() || box.projection.writing()
                || box.nativeSection(active.view,x>>4,y>>4,z>>4))) return null;
        long at=ZoneCells.pack(x,y,z);
        if (box!=null && box.nativeStorage(at)) return null;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=caller!=null && box!=null && !world.restoringBlockSnapshots ? box.blocks : null;
        boolean sync=blocks!=null && (box.cells.placing() || caller.synchronousRead(x,y,z));
        if (sync) {
            if (pos==null) pos=new BlockPos(x,y,z);
            BlockState state=request(caller,blocks,pos,method);
            if (state!=null) return state;
        }
        int support=box==null ? 0 : box.support(at);
        LegacyMobTerrain context=LegacyMobTerrain.current();
        if (context==null) context=caller;
        boolean observe=!sync && blocks!=null;
        TerrainCell sample=observe ? context.view.observe(x,y,z,false) : context==null ? null : context.query(x,y,z);
        if (observe && sample!=null && sample.has(BASIC) && !sample.has(AIR) && context.resolve(sample)<0)
            sample=context.view.observe(x,y,z,true);
        if (sample!=null && sample!=UNKNOWN && !(sample.has(AIR) && support!=0)) {
            if (!sample.has(BASIC) || sample.has(AIR) || context.resolve(sample)>=0) {
                BlockState projected=material(context,sample);
                if (projected.getBlock()!=LegacyContent.PROXY || box==null) return projected;
                int flags=support!=0 ? support : box.pages.cached(x,y,z);
                if (flags==0) return projected;
                return projected.setValue(LegacyContent.CODE,
                    projected.getValue(LegacyContent.CODE) & ~240 | ProxyBlockFlags.unpack(flags).lightLevel() << 4);
            }
        }
        BlockState hint=shape(support!=0 ? support : box==null ? 0 : box.pages.cached(x,y,z));
        if (hint!=null) return hint;
        if (observe && caller.blockSession().blockWindow()!=0) {
            BlockState state=request(caller,blocks,pos==null ? new BlockPos(x,y,z) : pos,method);
            if (state!=null) return state;
        }
        return sample==null ? null : material(context,sample);
    }

    public static net.minecraftforge.common.util.BlockSnapshot snapshot(net.minecraft.util.RegistryKey<World> key,
            IWorld world,BlockPos pos,int flags) {
        ZoneWorld owner=ZoneWorld.of(world);
        if (owner!=null) owner.raw++;
        try { return net.minecraftforge.common.util.BlockSnapshot.create(key,world,pos,flags); }
        finally { if (owner!=null) owner.raw--; }
    }

    public static BlockState beforeWrite(net.minecraft.world.IBlockReader access,BlockPos pos) {
        World world=level(access);
        if (world!=null && world.isClientSide)
            return ZoneWorld.clientStorage(world,()->access.getBlockState(pos));
        return access.getBlockState(pos);
    }

    public static BlockState packetBlock(net.minecraft.world.IBlockReader access,BlockPos pos) {
        RuntimeDiagnostics.Hook.BLOCK_PACKET.entered();
        ZoneWorld owner=ZoneWorld.of(level(access));
        if (owner!=null) owner.raw++;
        try { return access.getBlockState(pos); }
        finally { if (owner!=null) owner.raw--; }
    }

    public static int placeBlock(Object access,Object at,Object value,int flags,int depth) {
        RuntimeDiagnostics.Hook.MUTATION.entered();
        World world=(World)access;
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || box.archived()) return -1;
        BlockPos pos=(BlockPos)at;
        BlockState state=(BlockState)value;
        if (state.getBlock()==LegacyContent.PROXY) return denied();
        if (Thread.currentThread()==box.owner.thread && box.cells.placing()
                && world.captureBlockSnapshots && !world.restoringBlockSnapshots) {
            if (valid(pos)) return -1;
            box.cells.reject();
            return 0;
        }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,pos);
        if (blocks!=null) {
            caller.raw++;
            try { return blocks.set(caller.blockSession(blocks),pos,state,flags,depth); }
            finally { finish(caller); }
        }
        return LegacyHooks.mayWrite(world,pos.getX(),pos.getY(),pos.getZ(),"SET") ? -1 : 0;
    }

    private static int denied() { Count.WORLD_WRITE_DENIED.hit(); return 0; }

    public static int destroy(Object access,Object at,boolean drops,Entity actor,int depth) {
        World world=(World)access;
        BlockPos pos=(BlockPos)at;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,pos);
        if (blocks==null) return LegacyHooks.mayWrite(world,pos.getX(),pos.getY(),pos.getZ(),"DESTROY") ? -1 : 0;
        if (actor!=null) return denied();
        caller.raw++;
        try { return blocks.destroy(caller.blockSession(blocks),pos,drops,depth); }
        finally { finish(caller); }
    }

    private static final Previous<BlockState> REJECTED=new Previous<>(null);
    public static Object chunk(Object access,Object at,Object value,boolean moving) {
        Chunk chunk=(Chunk)access;
        World world=chunk.getLevel();
        LegacyBox box=LegacyHooks.box(world);
        if (box==null) return null;
        BlockPos pos=(BlockPos)at;
        BlockState state=(BlockState)value;
        if (state.getBlock()==LegacyContent.PROXY) { denied(); return REJECTED; }
        if (Thread.currentThread()==box.owner.thread && box.cells.placing()
                && world.captureBlockSnapshots && !world.restoringBlockSnapshots) {
            List<net.minecraftforge.common.util.BlockSnapshot> snapshots=world.capturedBlockSnapshots;
            if (!snapshots.isEmpty()) {
                net.minecraftforge.common.util.BlockSnapshot last=snapshots.get(snapshots.size()-1);
                if (last.getPos().equals(pos) && last.getReplacedBlock()!=state)
                    return LegacyHooks.placeBlock(world,pos.getX(),pos.getY(),pos.getZ()) ? null : REJECTED;
            }
        }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,pos);
        if (blocks!=null && chunk.getPos().x==pos.getX()>>4 && chunk.getPos().z==pos.getZ()>>4) {
            caller.raw++;
            try {
                Previous<BlockState> result=blocks.storage(caller.blockSession(blocks),pos,state,CHUNK_SET,moving);
                if (result!=null) return result;
            } finally { finish(caller); }
        }
        return LegacyHooks.mayWrite(world,pos.getX(),pos.getY(),pos.getZ(),"CHUNK_SET") ? null : REJECTED;
    }
    public static BlockState previous(Object reply) { return (BlockState)((Previous<?>)reply).previous(); }

    private static int scalar(Object access,BlockPos pos,Method method,int argument) {
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,level(access),pos,true);
        if (blocks==null) return -1;
        caller.raw++;
        try {
            int value=blocks.value(caller.blockSession(blocks),pos,method,argument,caller.isolatedRead());
            if (method==HARDNESS) RuntimeDiagnostics.hardness(LegacyBlockAccess.address(pos),value);
            return value;
        }
        finally { finish(caller); }
    }
    public static int signal(Object access,Object at,Object face) {
        return face==null ? -1 : scalar(access,(BlockPos)at,SIGNAL,((Direction)face).get3DDataValue());
    }
    public static int directSignal(Object access,Object at,Object face) {
        return face==null ? -1 : scalar(access,(BlockPos)at,DIRECT_SIGNAL,((Direction)face).get3DDataValue());
    }
    public static int analog(Object access,Object at) { return scalar(access,(BlockPos)at,ANALOG,0); }
    public static int hardness(Object access,Object at) { return scalar(access,(BlockPos)at,HARDNESS,0); }

    private static int brightness(Object access,BlockPos pos,Method method,int argument) {
        World level=level(access);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,level,pos,true);
        boolean sync=blocks!=null && caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ());
        if (sync) {
            int value=scalar(level,pos,method,argument);
            if (value>=0) return value;
        }
        LegacyMobTerrain context=context(access);
        if (context==null && blocks!=null) context=caller;
        if (context==null || !valid(pos)) return -1;
        LegacyBox box=LegacyHooks.box(level);
        if (box!=null && box.nativeStorage(LegacyBlockAccess.address(pos))) return -1;
        TerrainCell sample=!sync && blocks!=null ? context.view.observe(pos.getX(),pos.getY(),pos.getZ(),true)
            : context.view.detail(pos.getX(),pos.getY(),pos.getZ());
        // detail() subscribed on a miss. Let the hooked world/chunk read its
        // native light arrays while the sample is pending (negative sentinel).
        if (sample==null || !sample.detailed()) return -1;
        if (method==RAW_LIGHT) return Math.max(sample.sky()-argument,sample.block());
        return argument==1 ? sample.sky() : sample.block();
    }
    static boolean hasOptics() { return true; }
    static com.nobodiiiii.nexus.terrain.OpticalPage.Reader optics(LegacyMobTerrain owner,com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section section) {
        return LegacyOptics.captureSection(owner,section);
    }
    static void opticsChanged(LegacyMobTerrain owner,com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section section,BitSet changed,
                              com.nobodiiiii.nexus.terrain.OpticalPage before,com.nobodiiiii.nexus.terrain.OpticalPage after) {
        LegacyOptics.applyOpticsChanged(owner,section,changed,before,after);
    }
    static void reconcileLoadedChunk(LegacyMobTerrain owner,Chunk chunk) {
        LegacyOptics.reconcileLoadedChunk(owner,chunk);
    }

    static BlockState shape(int flags) {
        if (flags==0) return null;
        return LegacyContent.PROXY.defaultBlockState().setValue(LegacyContent.CODE,
            LegacyPlatform.proxyMeta(ProxyBlockFlags.unpack(flags)));
    }

    private static FluidState liquid(TerrainCell sample) {
        if (sample.fluid() == 0) return Fluids.EMPTY.defaultFluidState();
        FlowingFluid type = sample.has(LAVA) ? Fluids.LAVA : Fluids.WATER;
        return sample.fluid()==16 && !sample.has(FALLING) ? type.getSource(false) :
            type.getFlowing(Math.max(1,sample.fluid()/2),sample.has(FALLING));
    }

    private static BlockState material(TerrainCell sample) {
        return sample == null ? null : material(LegacyMobTerrain.current(), sample);
    }

    private static BlockState material(LegacyMobTerrain owner, TerrainCell sample) {
        if (sample.has(AIR)) return LegacyBlocks.AIR.defaultBlockState();
        int code = owner==null ? -1 : owner.resolve(sample);
        if (code >= 0) return Block.stateById(code);
        if ((owner==null || !owner.projectionOnly()) && sample.fluid() > 0 && sample.collision().isEmpty()) return liquid(sample).createLegacyBlock();
        return LegacyContent.PROXY.defaultBlockState().setValue(LegacyContent.CODE,LegacyMobTerrain.shape(sample));
    }

    public static FluidState chunkLiquid(Object access, int x, int y, int z) {
        Chunk chunk = (Chunk)access;
        return fluid(chunk,new BlockPos(chunk.getPos().x*16+(x&15),y,chunk.getPos().z*16+(z&15)));
    }
    public static FluidState fluid(Object access, BlockPos pos) {
        World world=level(access);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,pos,true);
        if (blocks!=null && caller.synchronousRead(pos.getX(),pos.getY(),pos.getZ())) {
            BlockState state=request(caller,blocks,pos,access instanceof Chunk ? CHUNK_FLUID : FLUID);
            if (state!=null) return state.getFluidState();
        }
        TerrainCell sample = cell(access,pos);
        return sample == null ? null : liquid(sample);
    }

    public static void tileChanged(Object world, BlockPos pos) {
        ZoneWorld.tileChanged(world,pos.getX(),pos.getY(),pos.getZ());
    }

    public static void lightChanged(Object source, net.minecraft.util.math.SectionPos section) {
        RuntimeDiagnostics.Hook.LIGHT_TRACKING.entered();
        ZoneWorld.relit(((net.minecraft.world.server.ServerChunkProvider)source).getLevel(),section.x(),section.y(),section.z());
    }

    public static BlockState ground(BlockState original, Entity actor, BlockPos pos) {
        if (LegacyMobTerrain.current()==null || original.isAir() || nativeCallback(actor.level,pos)) return original;
        return LegacyContent.PROXY.defaultBlockState();
    }

    public static int light(Object access, LightType channel, BlockPos pos) {
        return brightness(access,pos,LIGHT,channel==LightType.SKY ? 1 : 0);
    }

    public static int combined(Object access, BlockPos pos, int darken) {
        return brightness(access,pos,RAW_LIGHT,darken);
    }

    public static VoxelShape collision(Object access, BlockPos pos) {
        TerrainCell sample = cell(access,pos);
        if (sample == null) return null;
        if (sample==UNKNOWN || sample.collision().equals(FULL)) return VoxelShapes.block();
        VoxelShape result = VoxelShapes.empty();
        for (Box b : sample.collision()) result = VoxelShapes.or(result,VoxelShapes.box(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()));
        return result;
    }

    public static int path(Object access, BlockPos pos, PathType type) {
        TerrainCell sample = cell(access,pos);
        if (sample == null || LegacyMobTerrain.current().resolve(sample) >= 0) return -1;
        if (sample==UNKNOWN || sample.has(HAZARD)) return 0;
        if (type == PathType.WATER) return sample.has(WATER) ? 1 : 0;
        return (type == PathType.LAND ? sample.has(LAND) : sample.collision().isEmpty()) ? 1 : 0;
    }

    public static net.minecraft.tileentity.TileEntity tile(Object access, BlockPos p) {
        RuntimeDiagnostics.Hook.TILE_LOOKUP.entered();
        return (net.minecraft.tileentity.TileEntity)ZoneWorld.blockEntity(level(access),p.getX(),p.getY(),p.getZ());
    }

    public static void onPlace(BlockState state,World world,BlockPos pos,BlockState previous,boolean moved) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && box.projection.consumeImport(state,pos.getX(),pos.getY(),pos.getZ())) return;
        state.onPlace(world,pos,previous,moved);
    }

    public static boolean nativeDevice(Object access,BlockPos pos) {
        RuntimeDiagnostics.Hook.CONTAINER.entered();
        if (!nativeCallback(access,pos)) return false;
        ZoneWorld.replacing(((Chunk)access).getLevel(),pos.getX(),pos.getY(),pos.getZ());
        return true;
    }


}
