package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.box.BlockCall.Method;
import com.nobodiiiii.nexus.box.BlockExchange.Previous;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.NeighborUpdates;
import com.nobodiiiii.nexus.box.NeighborUpdates.Kind;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import net.minecraft.util.EnumFacing;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import com.nobodiiiii.nexus.terrain.TerrainPage;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.*;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fluids.FluidRegistry;
import java.util.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

public final class LegacyTerrainAccess {
    private LegacyTerrainAccess() {}

    public static Object rayBlock(Object state,Object access,Object at,Object from,Object to,Object scope) {
        BlockPos pos=(BlockPos)at;
        if (scope instanceof LegacyBox && !((LegacyBox)scope).owns(pos.getX(),pos.getY(),pos.getZ())) return null;
        return ((IBlockState)state).collisionRayTrace((World)access,pos,(Vec3d)from,(Vec3d)to);
    }

    public static Object clip(Object access,Object from,Object to,boolean fluids,boolean ignore,boolean last,Object actor) {
        return LegacyRays.clip((World)access,(net.minecraft.util.math.Vec3d)from,(net.minecraft.util.math.Vec3d)to,
            fluids,ignore,last,(Entity)actor);
    }
    public static Object rayOrigin(Object access,Object from,boolean ignore) {
        return LegacyRays.begin((World)access,(Vec3d)from,ignore);
    }
    public static void rayCell(Object location,Object scope) {
        if (!(scope instanceof LegacyRays.ClientRay)) return;
        LegacyRays.ClientRay ray=(LegacyRays.ClientRay)scope;
        BlockPos pos=(BlockPos)location;
        if (!ray.foreign && valid(pos) && !ray.box.owns(pos.getX(),pos.getY(),pos.getZ())) ray.foreign=true;
    }
    public static Object worldRay(Object local,Object access,Object scope,Object to,boolean fluids,boolean last) {
        if (!(scope instanceof LegacyRays.ClientRay)) return local;
        return LegacyRays.worldRay((net.minecraft.util.math.RayTraceResult)local,(World)access,
            (LegacyRays.ClientRay)scope,(Vec3d)to,fluids,last);
    }
    public static Object pickTarget(Object hit,Object world) {
        return LegacyRays.pickTarget((net.minecraft.util.math.RayTraceResult)hit,(World)world);
    }
    public static Object blockPoint(Object hit,Object point) {
        return LegacyRays.blockPoint((net.minecraft.util.math.RayTraceResult)hit,(net.minecraft.util.math.Vec3d)point);
    }
    public static double distance(double original,Object entity,double x,double y,double z) {
        return LegacyRays.distance(original,(Entity)entity,x,y,z,0);
    }
    public static double distanceAt(double original,Object entity,Object value,boolean center) {
        BlockPos p=(BlockPos)value;
        double offset=center ? .5 : 0;
        return LegacyRays.distance(original,(Entity)entity,p.getX()+offset,p.getY()+offset,p.getZ()+offset,0);
    }

    // Forge 2860 computes this distance inline from the block centre to the
    // player's position plus 1.5. The original reach attribute check follows it.
    public static double diggingDistance(double original,Object handler,Object packet) {
        BlockPos pos=((net.minecraft.network.play.client.CPacketPlayerDigging)packet).getPosition();
        return LegacyRays.distance(original,LegacyNative.player(handler),pos.getX()+.5,pos.getY()+.5,pos.getZ()+.5,1.5);
    }

    public static Object spaceMotion(Object value,double x,double y,double z) {
        Entity actor=(Entity)value;
        boolean client=actor.world.isRemote;
        if (ZoneWorld.contacts(actor.world,client)==null || actor instanceof ActorReference) return null;
        boolean player=actor instanceof net.minecraft.entity.player.EntityPlayer;
        if (client) {
            net.minecraft.client.Minecraft mc=net.minecraft.client.Minecraft.getMinecraft();
            if (mc.world!=actor.world || !LegacyBindings.inOverworld(mc) || !mc.isCallingFromMinecraftThread()
                    || (player ? actor!=mc.player : actor.world.getEntityByID(actor.getEntityId())!=actor)) return null;
        } else if (player) return null;
        AxisAlignedBB b=actor.getEntityBoundingBox();
        boolean flying=client && player && ((net.minecraft.entity.player.EntityPlayer)actor).capabilities.isFlying;
        SpaceContacts.Step step=ZoneWorld.motion(actor,actor.world,client,actor.getEntityId(),
            client && !player ? actor.getUniqueID() : null,actor.ticksExisted,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ,
            x,y,z,flying,key -> NativeBodies.motionSample(key,actor));
        if (step==null) return null;
        SpaceMotion.Result result=step.result();
        if (result==null) return SpaceMotion.Vector.ZERO;
        actor.motionX=result.velocity().x();
        actor.motionY=result.velocity().y();
        actor.motionZ=result.velocity().z();
        if (result.has(SpaceMotion.STOP_SPRINT)) actor.setSprinting(false);
        return result.motion();
    }

    public static double spaceComponent(Object motion,double original,int axis) {
        if (motion==null) return original;
        SpaceMotion.Vector v=(SpaceMotion.Vector)motion;
        return axis==0 ? v.x() : axis==1 ? v.y() : v.z();
    }

    public static void spaceSupport(Object value) {
        Entity actor=(Entity)value;
        if (actor instanceof net.minecraft.entity.player.EntityPlayer || actor instanceof ActorReference
                || !actor.onGround || actor.noClip || actor.isRiding() || !actor.isEntityAlive() || actor.motionY>0
                || !ZoneWorld.needsSupport(actor,actor.world,actor.world.isRemote,actor.getEntityId(),actor.getUniqueID(),actor.ticksExisted)) return;
        if (actor.world.isRemote && (actor.world!=net.minecraft.client.Minecraft.getMinecraft().world
                || actor.world.getEntityByID(actor.getEntityId())!=actor)) return;
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_MOTION_SUPPORT_TICK.hit();
        actor.move(net.minecraft.entity.MoverType.SELF,0,actor.motionY,0);
    }

    public static void spaceContact(Object value) {
        Entity actor=(Entity)value;
        SpaceContacts contacts=ZoneWorld.contacts(actor.world,actor.world.isRemote);
        if (contacts==null) return;
        int hit=contacts.finish(actor,actor.collidedVertically);
        if ((hit & SpaceMotion.VERTICAL)!=0 && !actor.collidedVertically) {
            actor.collidedVertically=true;
            actor.motionY=0;
        }
        if ((hit & SpaceMotion.HORIZONTAL)!=0) actor.collidedHorizontally=true;
        if ((hit & SpaceMotion.BELOW)!=0) actor.onGround=true;
        if ((hit & (SpaceMotion.HORIZONTAL|SpaceMotion.VERTICAL))!=0) actor.collided=true;
    }

    public static void movePlayer(Object value,Object type,double x,double y,double z) {
        net.minecraft.entity.player.EntityPlayerMP player=(net.minecraft.entity.player.EntityPlayerMP)value;
        ZoneWorld state=com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver() ? null : ZoneWorld.of(player.world);
        Object prior=state==null ? null : state.beginActor(player);
        try { player.move((net.minecraft.entity.MoverType)type,x,y,z); }
        finally {
            if (state!=null) state.endActor(prior);
            if (state!=null && prior==null) ZoneWorld.safePoint();
        }
    }

    public static int companionHurt(Object value,Object source,float amount) {
        if (!(value instanceof net.minecraft.entity.player.EntityPlayerMP)) return -1;
        net.minecraft.entity.player.EntityPlayerMP player=(net.minecraft.entity.player.EntityPlayerMP)value;
        if (LegacyHooks.playerActive(player)) return -1;
        ActorLink link=ZoneWorld.companionLink(player.world,player);
        if (link==null) return -1;
        return NativeDamage.forward(link,(net.minecraft.util.DamageSource)source,amount) ? 1 : 0;
    }

    public static void afterEffectHurt(Object value,Object damage,float amount) {
        if (value instanceof ActorReference) return;
        net.minecraft.entity.EntityLivingBase entity=(net.minecraft.entity.EntityLivingBase)value;
        ZoneWorld state=ZoneWorld.of(entity.world);
        if (state==null || !state.hasRemoteAttachment(entity)) return;
        net.minecraft.util.DamageSource source=(net.minecraft.util.DamageSource)damage;
        state.effectHurt(entity,source.getImmediateSource(),source.getTrueSource(),amount,
            "",source.getDamageType(),NativeDamage.flags(source),null);
    }

    public static void afterCureItem(Object value,Object stack) {
        if (!(value instanceof net.minecraft.entity.EntityLivingBase)) return;
        net.minecraft.item.ItemStack item=(net.minecraft.item.ItemStack)stack;
        if (item==null || item.isEmpty()) return;
        net.minecraft.entity.EntityLivingBase entity=(net.minecraft.entity.EntityLivingBase)value;
        ZoneWorld state=ZoneWorld.of(entity.world);
        if (state==null || !(entity instanceof ActorReference) && !state.hasRemoteAttachment(entity)) return;
        try {
            String unit=LegacyItems.display(LegacyStacks.copy(item,1)).toString();
            state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ITEM,unit,item.getCount());
        } catch (java.io.IOException invalid) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_UNAVAILABLE.hit();
        }
    }

    static int chunkX(Chunk c) { return c.x; }
    static int chunkZ(Chunk c) { return c.z; }
    static net.minecraft.tileentity.TileEntity existing(WorldServer level, int x, int y, int z) {
        if (y<0 || y>=256 || !LegacyBlocks.loaded(level,x>>4,z>>4)) return null;
        Chunk c = LegacyBlocks.chunk(level,x>>4,z>>4);
        return c.getTileEntityMap().get(new BlockPos(x,y,z));
    }

    static void attach(LegacyProxyTile tile, WorldServer level, int x, int y, int z) {
        tile.setWorld(level);
        tile.setPos(new BlockPos(x,y,z));
    }
    static void invalidate(LegacyProxyTile tile) { tile.invalidate(); }

    static boolean visit(LegacyMobTerrain state, Entity entity, boolean movement) {
        AxisAlignedBB b = entity.getEntityBoundingBox();
        return state.visit(entity,movement,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }

    private static final class PathRefresh {
        static final java.lang.reflect.Field DELAYED = com.nobodiiiii.nexus.bridge.NativeField.find(
            "navigation refresh",net.minecraft.pathfinding.PathNavigate.class,"tryUpdatePath","field_188562_p");
    }
    static void invalidatePath(LegacyMobTerrain owner,Entity entity) {
        if (!(entity instanceof net.minecraft.entity.EntityLiving)) return;
        net.minecraft.pathfinding.PathNavigate navigation = ((net.minecraft.entity.EntityLiving)entity).getNavigator();
        net.minecraft.pathfinding.Path path = navigation.getPath();
        if (path==null) return;
        for (int i=path.getCurrentPathIndex(); i<path.getCurrentPathLength(); i++) {
            net.minecraft.pathfinding.PathPoint p = path.getPathPointFromIndex(i);
            if (owner.touchesPath(p.x,p.y,p.z)) {
                ZoneWorld.deferPath(PathRefresh.DELAYED,navigation);
                return;
            }
        }
    }

    static void bind(LegacyMobTerrain owner,com.nobodiiiii.nexus.bridge.ChunkKey key,Chunk chunk,int first,int end) {
        for (int sy=first; sy<end; sy++) {
            net.minecraft.world.chunk.storage.ExtendedBlockStorage section = chunk.getBlockStorageArray()[sy];
            owner.sections.bind(key,sy,section,section==null ? null : section.getData());
        }
    }
    public static Object sectionBlock(Object storage,int x,int y,int z) {
        LegacyMobTerrain owner=(LegacyMobTerrain)ZoneWorld.reading();
        if (owner==null) owner=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (owner==null) return null;
        SectionBindings.Binding binding=owner.sections.find(storage);
        if (binding==null) return null;
        int i=ZoneSpatialIndex.local(x,y,z);
        return serverRead(owner,null,binding.key.blockX(i),binding.key.blockY(i),binding.key.blockZ(i),
            storage==binding.section ? SECTION_READ : PALETTE_READ);
    }
    public static int sectionEmpty(Object storage) {
        SectionBindings.Binding binding = SectionBindings.reading(storage);
        if (binding==null) return -1;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage section =
            (net.minecraft.world.chunk.storage.ExtendedBlockStorage)binding.section;
        return binding.empty(i -> section.get(i&15,i>>>8,i>>>4&15),s -> ((IBlockState)s).getBlock()==LegacyBlocks.AIR);
    }
    public static boolean emptyInRange(Object storage, boolean empty) {
        // A native nonempty section can carry light data even with no blocks.
        return empty && sectionEmpty(storage)!=0;
    }
    public static int height(int original,Object storage,int x,int z) {
        LegacyMobTerrain owner = LegacyMobTerrain.current();
        if (owner==null) return original;
        Chunk chunk = (Chunk)storage;
        if (chunk.getWorld()!=owner.world) return original;
        return 1+owner.sections.height(original-1,chunk.x*16+(x&15),chunk.z*16+(z&15),0,256,
            y -> chunk.getBlockState(x&15,y,z&15).getLightOpacity()>0,
            cell -> material(owner,cell).getLightOpacity()>0);
    }

    static TerrainPage.Reader base(LegacyMobTerrain owner,Chunk chunk,int sy) {
        net.minecraft.world.chunk.storage.ExtendedBlockStorage section = chunk.getBlockStorageArray()[sy];
        if (section==null || section.isEmpty()) return TerrainPage.Reader.AIR;
        return i -> {
            IBlockState state = section.get(i&15,i>>>8,i>>>4&15);
            Block block = state.getBlock();
            if (block==LegacyBlocks.AIR) return AIR_STATE;
            if (block==LegacyContent.PROXY) return ANONYMOUS;
            String name = LegacyBlocks.name(block);
            if (name==null || !name.startsWith("minecraft:")) return State.reference(name);
            int meta = block.getMetaFromState(state);
            if (block.getStateFromMeta(meta)!=state) return State.reference(LegacyBlocks.name(block));
            return owner.identity(block,meta);
        };
    }

    // Publication is serialized on the owner thread. TerrainCell copies the
    // collision list, so neither the cursor nor the scratch arrays escape.
    private static final class SampleBuffers {
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        final List<AxisAlignedBB> geometry = new ArrayList<>();
        final List<Box> boxes = new ArrayList<>();
    }
    private static final ThreadLocal<SampleBuffers> BUFFERS = ThreadLocal.withInitial(SampleBuffers::new);

    static TerrainCell sample(LegacyMobTerrain owner, int x, int y, int z) {
        WorldServer w = owner.world;
        SampleBuffers buffers = BUFFERS.get();
        BlockPos p = buffers.cursor.setPos(x,y,z);
        IBlockState s = w.getBlockState(p);
        Block b = s.getBlock();
        int sky = w.getLightFor(EnumSkyBlock.SKY,p), block = w.getLightFor(EnumSkyBlock.BLOCK,p);
        if (b == LegacyBlocks.AIR || b.isAir(s,w,p)) return OPEN.lit(sky,block);
        if (b == LegacyContent.PROXY) return UNKNOWN;
        int meta = b.getMetaFromState(s);
        List<AxisAlignedBB> geometry = buffers.geometry;
        geometry.clear();
        s.addCollisionBoxToList(w,p,new AxisAlignedBB(x-4,y-4,z-4,x+5,y+5,z+5),geometry,null,false);
        List<Box> boxes = buffers.boxes;
        boxes.clear();
        AxisAlignedBB merged = null;
        int count = 0;
        for (AxisAlignedBB a : geometry) {
            if (LegacyBlocks.emptyShape(a)) continue;
            merged = merged == null ? a : merged.union(a);
            if (++count <= MAX_BOXES)
                boxes.add(Box.of(a.minX-x,a.minY-y,a.minZ-z,a.maxX-x,a.maxY-y,a.maxZ-z));
        }
        if (count > MAX_BOXES) {
            boxes.clear();
            boxes.add(Box.of(merged.minX-x,merged.minY-y,merged.minZ-z,merged.maxX-x,merged.maxY-y,merged.maxZ-z));
        }
        int flags = s.isOpaqueCube() ? OPAQUE : 0;
        if (b.isPassable(w,p)) flags |= LAND;
        Material m = s.getMaterial();
        if (m == Material.WATER) flags |= WATER;
        if (m == Material.LAVA) flags |= LAVA | HAZARD;
        if (m == Material.FIRE) flags |= HAZARD;
        int fluid = (flags & (WATER|LAVA)) == 0 ? 0 : (meta >= 8 ? 16 : 16 - 2*meta);
        if (fluid > 0 && meta >= 8) flags |= FALLING;
        return new TerrainCell(owner.identity(b,meta),boxes,flags,fluid,sky<<4|block);
    }

    static boolean valid(BlockPos pos) {
        return pos.getY()>=0 && pos.getY()<256 && pos.getX()>=-30000000 && pos.getX()<30000000
            && pos.getZ()>=-30000000 && pos.getZ()<30000000;
    }

    private static World level(Object access) {
        if (access instanceof World) return (World)access;
        if (access instanceof Chunk) return ((Chunk)access).getWorld();
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.sameRegion(access,ChunkCache.class,World.class) ? owner.world : null;
    }

    private static LegacyMobTerrain context(Object access) {
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.world==level(access) ? owner : null;
    }

    static void playerTerrain(ZoneWorld terrain, LegacyBox box) {
        ZoneSessionState.State active = ZoneLocalSession.activeBoxOwner();
        if (active != null && terrain.online() && box.manifest().layoutRevision() == terrain.view.layout()
                && active.epoch() == box.owner.player.epoch() && box.owner.player.owns()) {
            Entity player = box.owner.resident();
            if (player != null) {
                AxisAlignedBB body = player.getEntityBoundingBox();
                AxisAlignedBB scan = body.grow(1.0 + 1.0E-7);
                terrain.publishPlayerTerrain(ZoneLocalSession.state(), active.epoch(), (int)Math.floor(player.posX),
                    (int)Math.floor(body.minY), (int)Math.floor(player.posZ),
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

    static TerrainCell proxyCell(IBlockAccess access, BlockPos pos) {
        if (access == null || !valid(pos)) return null;
        if (access instanceof World && ((World)access).isRemote) {
            if (!ZoneWorld.hasPlayerTerrain()) return null;
            LegacyWorld server = LegacyHooks.integrated();
            if (server == null || access != server.runtime.mc.world || !LegacyBindings.inOverworld(server.runtime.mc)
                    || server.box == null || server.box.archived()) return null;
            TerrainCell surface = playerCell(server.box, pos);
            return surface != null && surface.detailed() ? surface : null;
        }
        TerrainCell sample = cell(access, pos);
        if (sample != null) return sample.detailed() ? sample : null;
        World world = level(access);
        if (!(world instanceof WorldServer)) return null;
        LegacyMobTerrain active = (LegacyMobTerrain)ZoneWorld.of(world);
        if (active == null || active.raw != 0) return null;
        LegacyBox box = LegacyHooks.box(world);
        long key = LegacyBlockAccess.address(pos);
        if (box != null && box.nativeStorage(key)) return null;
        sample = active.view.observe(pos.getX(), pos.getY(), pos.getZ(), true);
        if (sample == null || !sample.detailed() || sample.has(AIR) && box != null && box.support(key) != 0) return null;
        return sample;
    }

    public static Object tile(Object access, Object at) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.TILE_LOOKUP.entered();
        BlockPos p=(BlockPos)at;
        return ZoneWorld.blockEntity(level(access),p.getX(),p.getY(),p.getZ());
    }

    public static boolean nativeDevice(Object access,Object at) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.CONTAINER.entered();
        if (!nativeCallback(access,at)) return false;
        BlockPos p=(BlockPos)at;
        ZoneWorld.replacing(((Chunk)access).getWorld(),p.getX(),p.getY(),p.getZ());
        return true;
    }

    public static boolean neighborChanged(Object access,Object at,Object source,Object origin,boolean observed) {
        return localNeighbor(access,(BlockPos)at,(Block)source,(BlockPos)origin,observed ? Kind.OBSERVED : Kind.CHANGE);
    }

    public static void neighborOutput(Object block,Object access,Object at,Object origin) {
        if (localNeighbor(access,(BlockPos)at,null,(BlockPos)origin,Kind.OUTPUT))
            ((Block)block).onNeighborChange((IBlockAccess)access,(BlockPos)at,(BlockPos)origin);
    }

    private static boolean localNeighbor(Object access,BlockPos at,Block block,BlockPos origin,Kind kind) {
        LegacyBox box=LegacyHooks.box(access);
        if (box==null || box.archived() || Thread.currentThread()!=box.owner.thread || !valid(at)) return true;
        long target=LegacyBlockAccess.address(at);
        if (box.nativeStorage(target)) return true;
        if (box.projection.writing() || box.world.restoringBlockSnapshots) return false;
        if (!box.live() && !box.saving() || !valid(origin)) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return false;
        }
        LegacyMobTerrain terrain=(LegacyMobTerrain)ZoneWorld.of(access);
        State id=ANONYMOUS;
        int face=-1;
        if (kind==Kind.OBSERVED) {
            // Legacy observation passes the old Block. Its modern counterpart
            // consumes the current state and the face from recipient to source.
            for (EnumFacing direction:EnumFacing.VALUES)
                if (at.offset(direction).equals(origin)) { face=direction.getIndex(); break; }
            IBlockState current=box.world.getBlockState(origin);
            id=sourceIdentity(terrain,current);
        } else if (kind==Kind.CHANGE) id=sourceIdentity(terrain,block.getDefaultState());
        // Legacy does not expose a shape recursion budget. Use the modern
        // default for the first neighbour hop (512 - 1), without a second fanout.
        boolean shape=kind==Kind.OBSERVED;
        box.cells.neighbor(box.projection.neighbors,new NeighborUpdates.Update(kind,target,
            LegacyBlockAccess.address(origin),id,face,shape ? 2 : 0,shape ? 511 : 0,box.spaces.column(at.getX(),at.getZ())));
        return false;
    }

    private static State sourceIdentity(LegacyMobTerrain terrain,IBlockState state) {
        Block block=state.getBlock();
        if (block==LegacyBlocks.AIR) return AIR_STATE;
        if (block==LegacyContent.PROXY) return ANONYMOUS;
        String name=LegacyBlocks.name(block);
        if (terrain==null || !name.startsWith("minecraft:")) return State.reference(name);
        return terrain.identity(block,block.getMetaFromState(state));
    }

    private static Block neighborBlock(WorldServer world,State id) {
        if (AIR_STATE.equals(id)) return LegacyBlocks.AIR;
        LegacyMobTerrain terrain=(LegacyMobTerrain)ZoneWorld.of(world);
        int code=terrain==null ? -1 : terrain.resolve(id);
        if (code>=0) return Block.getBlockById(code>>4);
        Block registered=id.name().isEmpty() ? null : LegacyBlocks.registered(id.name());
        if (registered==null) Count.BLOCK_NEIGHBOR_PROJECTED.hit();
        return registered==null ? LegacyContent.PROXY : registered;
    }

    static void dispatchNeighbor(LegacyBox box,NeighborUpdates.Update call) {
        WorldServer world=box.world;
        BlockPos at=LegacyBlockAccess.position(call.target());
        BlockPos origin=LegacyBlockAccess.position(call.origin());
        if (!valid(at) || !box.owns(call.target()) || !world.isBlockLoaded(at)
                || !Objects.equals(call.space(),box.spaces.column(at.getX(),at.getZ()))) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return;
        }
        // The originating edit dirtied a chunk in another save. A callback
        // that only adds a TileTick must participate in this world's next save.
        Block block=world.getBlockState(at).getBlock();
        boolean pending=world.isUpdateScheduled(at,block);
        switch (call.kind()) {
            case CHANGE:
                world.neighborChanged(at,neighborBlock(world,call.source()),origin);
                Count.BLOCK_NEIGHBOR_CHANGED.hit();
                break;
            case SHAPE: case OBSERVED:
                world.observedNeighborChanged(at,neighborBlock(world,call.source()),origin);
                Count.BLOCK_NEIGHBOR_SHAPE.hit();
                break;
            case OUTPUT:
                world.getBlockState(at).getBlock().onNeighborChange(world,at,origin);
                Count.BLOCK_NEIGHBOR_OUTPUT.hit();
                break;
        }
        if (!pending && world.isUpdateScheduled(at,block)) {
            Chunk chunk=world.getChunkProvider().getLoadedChunk(at.getX()>>4,at.getZ()>>4);
            if (chunk!=null) chunk.markDirty();
        }
    }

    public static boolean nativeCallback(Object access,Object at) {
        LegacyMobTerrain state=context(access);
        BlockPos pos=(BlockPos)at;
        if (state==null || !valid(pos)) return true;
        LegacyBox box=LegacyHooks.box(state.world);
        return box!=null && box.nativeStorage(LegacyBlockAccess.address(pos))
            || !state.remotePort(pos.getX(),pos.getY(),pos.getZ());
    }

    public static Object block(Object access,Object at) {
        if (LegacyOptics.inLightCheck()) return null;
        BlockPos pos=(BlockPos)at;
        if (access instanceof Chunk) {
            Chunk chunk=(Chunk)access;
            int y=pos.getY();
            if (y<0 || y>=256) return null;
            int x=chunk.x*16+(pos.getX()&15), z=chunk.z*16+(pos.getZ()&15);
            if (x!=pos.getX() || z!=pos.getZ()) pos=new BlockPos(x,y,z);
            return read(chunk.getWorld(),pos,CHUNK_READ);
        }
        return read(level(access),pos,READ);
    }

    public static Object pickItem(Object receiver,Object value,Object target,Object access,Object at,Object player) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.PICK_ITEM.entered();
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.box==null || access==null || value==null || at==null
                || ((IBlockState)value).getBlock()!=receiver || receiver==LegacyBlocks.AIR)
            return null;
        World world=(World)access;
        BlockPos pos=(BlockPos)at;
        if (world.isRemote ? world!=server.runtime.mc.world || !server.runtime.mc.isCallingFromMinecraftThread()
                : world!=server.level || server.thread!=Thread.currentThread()) return null;
        net.minecraft.util.math.RayTraceResult hit=(net.minecraft.util.math.RayTraceResult)target;
        if (!LegacyTerrainAccess.valid(pos) || (world.isRemote
                ? LegacyPickItems.localOwner(server.box,pos,hit) : server.box.owns(LegacyBlockAccess.address(pos)))
                || read(world,pos,READ)!=value) return null;
        return LegacyPickItems.block(world,pos,true,hit,(net.minecraft.entity.player.EntityPlayer)player);
    }

    private static IBlockState nativeState(Object access,BlockPos pos) {
        return access instanceof Chunk ? ((Chunk)access).getBlockState(pos) : ((World)access).getBlockState(pos);
    }

    // Both packet constructors must see the same palette as SPacketChunkData,
    // even after the retiring server has installed a foreign shape at this cell.
    public static Object packetBlock(Object access,Object at) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_PACKET.entered();
        ZoneWorld owner=ZoneWorld.of(level(access));
        if (owner!=null) owner.raw++;
        try { return nativeState(access,(BlockPos)at); }
        finally { if (owner!=null) owner.raw--; }
    }

    // Forge samples old light in World, then Chunk compares the old state by
    // identity. A projected match must not skip removal of a real client block.
    public static Object beforeWrite(Object access,Object at) {
        World world=level(access);
        if (world!=null && world.isRemote)
            return ZoneWorld.clientStorage(world,()->nativeState(access,(BlockPos)at));
        return nativeState(access,(BlockPos)at);
    }

    public static Object chunkBlock(Object access,int x,int y,int z) {
        if (LegacyOptics.inLightCheck()) return null;
        Chunk chunk=(Chunk)access;
        World world=chunk.getWorld();
        if (world==null || y<0 || y>=256) return null;
        x=chunk.x*16+(x&15);
        z=chunk.z*16+(z&15);
        if (world.isRemote) return x< -30000000 || x>=30000000 || z< -30000000 || z>=30000000
            ? null : clientRead(world,x,y,z);
        LegacyMobTerrain active=(LegacyMobTerrain)ZoneWorld.of(world);
        if (active==null || active.raw!=0 || x< -30000000 || x>=30000000 || z< -30000000 || z>=30000000) return null;
        return serverRead(active,null,x,y,z,CHUNK_READ);
    }

    static IBlockState shape(int flags) {
        if (flags==0) return null;
        ProxyBlockFlags value=ProxyBlockFlags.unpack(flags);
        int meta=LegacyPlatform.proxyShape(value.collisionShape().ordinal(),value.opaque());
        return LegacyContent.view(meta,value.lightLevel());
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

    private static IBlockState request(LegacyMobTerrain caller,LegacyBlockAccess blocks,BlockPos pos,Method method) {
        caller.raw++;
        try { return blocks.read(caller.blockSession(blocks),pos,method,blocks.capture()); }
        finally { finish(caller); }
    }

    private static IBlockState clientRead(World world,int x,int y,int z) {
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || world!=server.runtime.mc.world || !LegacyBindings.inOverworld(server.runtime.mc)) return null;
        LegacyBox box=server.box;
        if (box==null || box.archived() || ZoneWorld.readingClientStorage(world)) return null;
        if (box.spaces.client.nativeColumn(x,y,z) && world.getChunkProvider().getLoadedChunk(x>>4,z>>4)!=null)
            return null;
        IBlockState material=box.spaces.clientState(x,y,z);
        if (material!=null) return material;
        IBlockState hint=shape(box.pages.cached(x,y,z));
        if (hint!=null || !ZoneWorld.hasPlayerTerrain()) return hint;
        TerrainCell surface=ZoneWorld.movementCell(box.world,box.manifest().layoutRevision(),x,y,z);
        return surface==null || surface==UNKNOWN ? null : material(null,surface);
    }

    private static IBlockState read(World world,BlockPos pos,Method method) {
        if (world==null || !valid(pos)) return null;
        int x=pos.getX(),y=pos.getY(),z=pos.getZ();
        if (world.isRemote) return clientRead(world,x,y,z);
        // A scoped terrain page remains readable independently of the live call channel.
        LegacyMobTerrain active=(LegacyMobTerrain)ZoneWorld.of(world);
        if (active==null || active.raw!=0) return null;
        return serverRead(active,pos,x,y,z,method);
    }

    private static IBlockState serverRead(LegacyMobTerrain active,BlockPos pos,int x,int y,int z,Method method) {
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
            IBlockState state=request(caller,blocks,pos,method);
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
                IBlockState projected=material(context,sample);
                if (projected.getBlock()!=LegacyContent.PROXY || box==null) return projected;
                int flags=support!=0 ? support : box.pages.cached(x,y,z);
                if (flags==0) return projected;
                return LegacyContent.view(LegacyContent.PROXY.getMetaFromState(projected),
                    ProxyBlockFlags.unpack(flags).lightLevel());
            }
        }
        IBlockState hint=shape(support!=0 ? support : box==null ? 0 : box.pages.cached(x,y,z));
        if (hint!=null) return hint;
        if (observe && caller.blockSession().blockWindow()!=0) {
            IBlockState state=request(caller,blocks,pos==null ? new BlockPos(x,y,z) : pos,method);
            if (state!=null) return state;
        }
        return sample==null ? null : material(context,sample);
    }

    private static IBlockState material(LegacyMobTerrain owner,TerrainCell sample) {
        if (sample.has(AIR)) return LegacyBlocks.AIR.getDefaultState();
        int code=owner==null ? -1 : owner.resolve(sample);
        if (code>=0) return Block.getBlockById(code>>4).getStateFromMeta(code&15);
        if ((owner==null || !owner.projectionOnly()) && sample.fluid()>0 && sample.collision().isEmpty())
            return (sample.has(LAVA) ? FluidRegistry.LAVA : FluidRegistry.WATER).getBlock().getStateFromMeta(LegacyMobTerrain.liquid(sample));
        return LegacyContent.PROXY.getStateFromMeta(LegacyPlatform.proxyShape(LegacyMobTerrain.shape(sample),sample.has(OPAQUE)));
    }

    /** Forge restores this snapshot on cancellation. A borrowed shape must
     * never become the old palette value or supply a tile to that snapshot. */
    public static Object snapshot(Object access,Object at,int flags) {
        World world=(World)access;
        ZoneWorld owner=ZoneWorld.of(world);
        if (owner!=null) owner.raw++;
        try { return net.minecraftforge.common.util.BlockSnapshot.getBlockSnapshot(world,(BlockPos)at,flags); }
        finally { if (owner!=null) owner.raw--; }
    }

    /** Keep Forge's snapshot gate and World.checkLight around the original chunk write. */
    public static void onBlockAdded(Object receiver,Object access,Object at,Object value) {
        LegacyBox box=LegacyHooks.box(access);
        BlockPos pos=(BlockPos)at;
        if (box!=null && box.projection.consumeImport(receiver,pos.getX(),pos.getY(),pos.getZ())) return;
        ((Block)receiver).onBlockAdded((World)access,pos,(IBlockState)value);
    }

    /** The world method captures the old state before it calls Chunk.setBlockState.
     * Only that exact chunk mutation may reserve a cell for an item. */
    public static int placeBlock(Object access,Object at,Object value,int flags) {
        World world=(World)access;
        LegacyBox box=LegacyHooks.box(world);
        BlockPos pos=(BlockPos)at;
        if (box==null) return LegacyHooks.openingWrite(world,pos.getX(),pos.getY(),pos.getZ()) ? -1 : denied();
        if (box.archived()) return -1;
        IBlockState state=(IBlockState)value;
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
            try { return blocks.set(caller.blockSession(blocks),pos,state,flags,512); }
            finally { finish(caller); }
        }
        return LegacyNative.write(world,pos,"SET") ? -1 : 0;
    }

    private static int denied() { Count.WORLD_WRITE_DENIED.hit(); return 0; }

    public static int destroy(Object access,Object at,boolean drops) {
        World world=(World)access;
        BlockPos pos=(BlockPos)at;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,pos);
        if (blocks==null) return LegacyNative.write(world,pos,"DESTROY") ? -1 : 0;
        caller.raw++;
        try { return blocks.destroy(caller.blockSession(blocks),pos,drops,512); }
        finally { finish(caller); }
    }

    private static final Previous<IBlockState> REJECTED=new Previous<>(null);
    public static Object chunk(Object access,Object at,Object value) {
        Chunk chunk=(Chunk)access;
        World world=chunk.getWorld();
        LegacyBox box=LegacyHooks.box(world);
        BlockPos pos=(BlockPos)at;
        if (box==null) return LegacyHooks.openingWrite(world,pos.getX(),pos.getY(),pos.getZ()) ? null : REJECTED;
        IBlockState state=(IBlockState)value;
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
        if (blocks!=null && chunk.x==pos.getX()>>4 && chunk.z==pos.getZ()>>4) {
            caller.raw++;
            try {
                Previous<IBlockState> result=blocks.storage(caller.blockSession(blocks),pos,state,CHUNK_SET);
                if (result!=null) return result;
            } finally { finish(caller); }
        }
        return LegacyNative.write(world,pos,"CHUNK_SET") ? null : REJECTED;
    }
    public static Object previous(Object reply) { return ((Previous<?>)reply).previous(); }

    private static boolean writable(Object storage,int i,IBlockState state,Method method) {
        SectionBindings.Binding binding=ZoneWorld.storageWrite(storage);
        if (binding==null) return true;
        if (state.getBlock()==LegacyContent.PROXY) { denied(); return false; }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (caller!=null) {
            BlockPos pos=new BlockPos(binding.key.blockX(i),binding.key.blockY(i),binding.key.blockZ(i));
            LegacyBlockAccess blocks=foreign(caller,caller.world,pos);
            if (blocks!=null) {
                caller.raw++;
                try {
                    if (blocks.storage(caller.blockSession(blocks),pos,state,method)!=null) return false;
                } finally { finish(caller); }
            }
        }
        return method==PALETTE_SET || LegacyMobTerrain.paletteWritable(storage,i);
    }
    public static boolean sectionWritable(Object storage,int x,int y,int z,Object state) {
        return writable(storage,ZoneSpatialIndex.local(x,y,z),(IBlockState)state,SECTION_SET);
    }
    public static boolean paletteWritable(Object storage,int x,int y,int z,Object state) {
        return writable(storage,ZoneSpatialIndex.local(x,y,z),(IBlockState)state,PALETTE_SET);
    }

    // Repacking retains native values, even in a frozen section. The permission
    // belongs to one virtual call and is consumed before any nested writes.
    private static final class PaletteCopy {
        final PaletteCopy parent;
        PaletteCopy child;
        Object storage,state;
        int index;
        PaletteCopy(PaletteCopy parent) { this.parent=parent; }
    }
    private static final ThreadLocal<PaletteCopy> COPY=ThreadLocal.withInitial(() -> new PaletteCopy(null));

    public static void beginPaletteCopy(int index,Object state,Object storage) {
        // A subclass may resize a second palette before invoking super.set.
        PaletteCopy current=COPY.get();
        if (current.child==null) current.child=new PaletteCopy(current);
        PaletteCopy copy=current.child;
        COPY.set(copy);
        copy.storage=storage;
        copy.index=index;
        copy.state=state;
    }
    public static void endPaletteCopy() {
        PaletteCopy copy=COPY.get();
        copy.storage=copy.state=null;
        COPY.set(copy.parent);
    }
    public static boolean paletteWritable(Object storage,int index,Object state) {
        PaletteCopy copy=COPY.get();
        if (copy.storage==storage && copy.index==index && copy.state==state) {
            copy.storage=copy.state=null;
            return true;
        }
        return LegacyMobTerrain.paletteWritable(storage,index);
    }

    public static void tileChanged(Object world, Object at) {
        BlockPos pos = (BlockPos)at;
        ZoneWorld.tileChanged(world,pos.getX(),pos.getY(),pos.getZ());
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && Thread.currentThread()==box.owner.thread && !box.archived())
            box.spaces.dirty(pos.getX(),pos.getY(),pos.getZ());
    }

    public static void lightChanged(Object access, Object at) {
        Chunk c = (Chunk)access;
        BlockPos pos=(BlockPos)at;
        int section=pos.getY()>>4;
        ZoneWorld terrain=ZoneWorld.of(c.getWorld());
        if (terrain!=null) terrain.view.lighting(c.x*16+(pos.getX()&15),pos.getY(),c.z*16+(pos.getZ()&15));
        else ZoneWorld.relit(c.getWorld(),c.x,section,c.z);
        LegacyBox box=LegacyHooks.box(c.getWorld());
        if (box!=null && !box.archived() && Thread.currentThread()==box.owner.thread) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.LIGHT_TRACKING.entered();
            box.lighting.changed(c,section);
        }
    }

    public static void beginScan(Object world) { ZoneWorld.enterCollisionScan(world); }
    public static void endScan(Object world) { ZoneWorld.exitCollisionScan(ZoneWorld.of(world)); }

    public static Object ground(Object original, Object actor, Object at) {
        if (LegacyMobTerrain.current()==null || ((IBlockState)original).getBlock()==LegacyBlocks.AIR
            || nativeCallback(LegacyBindings.world((Entity)actor),at)) return original;
        return LegacyContent.PROXY.getDefaultState();
    }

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
        return face==null ? -1 : scalar(access,(BlockPos)at,SIGNAL,((EnumFacing)face).getIndex());
    }
    public static int directSignal(Object access,Object at,Object face) {
        return face==null ? -1 : scalar(access,(BlockPos)at,DIRECT_SIGNAL,((EnumFacing)face).getIndex());
    }
    public static int analog(Object access,Object at) { return scalar(access,(BlockPos)at,ANALOG,0); }
    public static int hardness(Object access,Object at) { return scalar(access,(BlockPos)at,HARDNESS,0); }

    private static int brightness(Object access,BlockPos pos,Method method,int argument) {
        if (LegacyOptics.inLightCheck()) return -1;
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
    public static int light(Object access,Object channel,Object at) {
        return brightness(access,(BlockPos)at,LIGHT,channel==EnumSkyBlock.SKY ? 1 : 0);
    }
    public static int combined(Object world,Object at) {
        return combined(world,at,((World)world).getSkylightSubtracted());
    }
    public static int combined(Object access,Object at,int darken) {
        return brightness(access,(BlockPos)at,RAW_LIGHT,darken);
    }

    @SuppressWarnings("unchecked")
    public static void collide(Object state, Object access, Object at, Object query, Object output, Object actor, boolean actual) {
        AxisAlignedBB bounds = (AxisAlignedBB)query;
        List<AxisAlignedBB> boxes = (List<AxisAlignedBB>)output;
        BlockPos pos = (BlockPos)at;
        TerrainCell sample = cell(access,pos);
        if (sample == null && ((World)access).isRemote && ZoneWorld.hasPlayerTerrain()) {
            LegacyWorld server = LegacyHooks.integrated();
            if (server != null && access == server.runtime.mc.world && LegacyBindings.inOverworld(server.runtime.mc)
                    && server.box != null && !server.box.archived()) {
                TerrainCell surface = playerCell(server.box,pos);
                if (surface == UNKNOWN) {
                    Count.WORLD_HELD_PENDING.hit();
                    if (server.box.pages.cached(pos.getX(),pos.getY(),pos.getZ())==0) {
                        ZoneWorld.movementPending(pos.getX(),pos.getY(),pos.getZ());
                        sample=UNKNOWN;
                    }
                }
                else if (surface != null) {
                    sample = surface;
                    (sample.collision().isEmpty() ? Count.WORLD_HELD_CLEAR : Count.WORLD_HELD_COLLISION).hit();
                }
            }
        }
        if (sample == null) {
            ((IBlockState)state).addCollisionBoxToList((World)access,pos,bounds,boxes,(Entity)actor,actual);
            return;
        }
        for (Box b : sample==UNKNOWN ? FULL : sample.collision()) {
            AxisAlignedBB a = new AxisAlignedBB(b.x0(),b.y0(),b.z0(),b.x1(),b.y1(),b.z1()).offset(pos);
            if (bounds.intersects(a)) boxes.add(a);
        }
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

    public static void beginLightCheck(Object world) { LegacyOptics.beginLightCheck(world); }
    public static void endLightCheck(Object world) { LegacyOptics.endLightCheck(world); }
    public static void beginNativeOpacity() { LegacyOptics.beginNativeOpacity(); }
    public static void endNativeOpacity() { LegacyOptics.endNativeOpacity(); }
    public static void observeLightCheck(Object world,Object pos) { LegacyOptics.observeLightCheck(world,pos); }
    public static int opticBlockOpacity(Object block,Object state,Object access,Object pos) {
        return LegacyOptics.opticBlockOpacity(block,state,access,pos);
    }
    public static int opticBlockLight(Object block,Object state,Object access,Object pos) {
        return LegacyOptics.opticBlockLight(block,state,access,pos);
    }
    public static int opticStateLightQuery(Object access,Object pos) {
        return LegacyOptics.opticStateLightQuery(access,pos);
    }
    public static int opticStateOpacityQuery(Object access,Object pos) {
        return LegacyOptics.opticStateOpacityQuery(access,pos);
    }
    public static boolean canSeeSky(boolean nativeCanSee,Object chunk,Object pos) {
        return LegacyOptics.canSeeSky(nativeCanSee,chunk,pos);
    }
    public static int emptySubtractedLight(int result,Object chunk,Object pos,int amount) {
        return LegacyOptics.emptySubtractedLight(result,chunk,pos,amount);
    }
    public static void setSkyLight(Object storageObj,int lx,int ly,int lz,int value,Object chunkObj) {
        net.minecraft.world.chunk.storage.ExtendedBlockStorage storage=
            (net.minecraft.world.chunk.storage.ExtendedBlockStorage)storageObj;
        storage.setSkyLight(lx,ly,lz,value);
        int sy=storage.getYLocation()>>4;
        LegacyOptics.onDirectSkyLight((Chunk)chunkObj,lx,(sy<<4)|ly,lz,sy);
    }
    public static int opticStateOpacity(Object state,Object access,Object pos) {
        return LegacyOptics.opticStateOpacity(state,access,pos);
    }
    public static int opticLightmap(Object state,Object access,Object pos) {
        return LegacyOptics.opticLightmap(state,access,pos);
    }
    public static int opticFlatLightmap(Object state,Object access,Object pos) {
        return LegacyOptics.opticFlatLightmap(state,access,pos);
    }
    public static float opticAo(Object state,Object access,Object pos) {
        return LegacyOptics.opticAo(state,access,pos);
    }
    public static float opticAoAt(Object access,Object pos) {
        return LegacyOptics.opticAoAt(access,pos);
    }
    public static boolean opticTranslucentAt(Object access,Object pos) {
        return LegacyOptics.opticTranslucentAt(access,pos);
    }
    public static boolean opticOpaqueCubeAt(Object access,Object pos) {
        return LegacyOptics.opticOpaqueCubeAt(access,pos);
    }

    public static void contact(Object block, Object access, Object pos, Object state, Object actor) {
        if (cell(access,(BlockPos)pos) == null) ((Block)block).onEntityCollision((World)access,(BlockPos)pos,(IBlockState)state,(Entity)actor);
    }
    public static void walk(Object block, Object access, Object pos, Object actor) {
        if (cell(access,(BlockPos)pos) == null) ((Block)block).onEntityWalk((World)access,(BlockPos)pos,(Entity)actor);
    }
}
