package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockCall.Method;
import com.nobodiiiii.nexus.box.NeighborUpdates;
import com.nobodiiiii.nexus.box.NeighborUpdates.Kind;
import com.nobodiiiii.nexus.box.BlockExchange.Previous;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainPage;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.entity.Entity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.Vec3;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.world.ChunkCache;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.fluids.FluidRegistry;
import java.util.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

public final class LegacyTerrainAccess {
    private LegacyTerrainAccess() {}

    public static Object rayBlock(Object block,Object world,int x,int y,int z,Object from,Object to,Object scope) {
        if (scope instanceof LegacyBox && !((LegacyBox)scope).owns(x,y,z)) return null;
        return ((Block)block).collisionRayTrace((World)world,x,y,z,(Vec3)from,(Vec3)to);
    }
    public static Object rayOrigin(Object world,Object from,boolean ignore) {
        return LegacyRays.begin((World)world,(Vec3)from,ignore);
    }
    public static Block rayCell(World world,int x,int y,int z,Object scope) {
        if (scope instanceof LegacyRays.ClientRay) {
            LegacyRays.ClientRay ray=(LegacyRays.ClientRay)scope;
            if (!ray.foreign && valid(x,y,z) && !ray.box.owns(x,y,z)) ray.foreign=true;
        }
        return world.getBlock(x,y,z);
    }
    public static Object worldRay(Object local,Object access,Object scope,Object to,boolean fluids,boolean last) {
        if (!(scope instanceof LegacyRays.ClientRay)) return local;
        return LegacyRays.worldRay((MovingObjectPosition)local,(World)access,(LegacyRays.ClientRay)scope,(Vec3)to,fluids,last);
    }
    public static Object pickTarget(Object hit,Object world) {
        return LegacyRays.pickTarget((MovingObjectPosition)hit,(World)world);
    }

    public static Object clip(Object access,Object from,Object to,boolean fluids,boolean ignore,boolean last,Object actor) {
        return LegacyRays.clip((World)access,(net.minecraft.util.Vec3)from,(net.minecraft.util.Vec3)to,
            fluids,ignore,last,(Entity)actor);
    }
    public static Object blockPoint(Object hit) {
        return LegacyRays.blockPoint((net.minecraft.util.MovingObjectPosition)hit);
    }
    public static double distance(double original,Object entity,double x,double y,double z) {
        return LegacyRays.distance(original,(Entity)entity,x,y,z,0);
    }
    public static double diggingDistance(double original,Object handler,Object packet) {
        net.minecraft.network.play.client.C07PacketPlayerDigging dig=
            (net.minecraft.network.play.client.C07PacketPlayerDigging)packet;
        return LegacyRays.distance(original,LegacyNative.player(handler),
            dig.func_149505_c()+.5,dig.func_149503_d()+.5,dig.func_149502_e()+.5,1.5);
    }

    public static Object spaceMotion(Object value,double x,double y,double z) {
        Entity actor=(Entity)value;
        boolean client=actor.worldObj.isRemote;
        if (ZoneWorld.contacts(actor.worldObj,client)==null || actor instanceof ActorReference) return null;
        boolean player=actor instanceof net.minecraft.entity.player.EntityPlayer;
        if (client) {
            net.minecraft.client.Minecraft mc=net.minecraft.client.Minecraft.getMinecraft();
            if (mc.theWorld!=actor.worldObj || !LegacyBindings.inOverworld(mc) || !mc.func_152345_ab()
                    || (player ? actor!=mc.thePlayer : actor.worldObj.getEntityByID(actor.getEntityId())!=actor)) return null;
        } else if (player) return null;
        AxisAlignedBB b=actor.boundingBox;
        boolean flying=client && player && ((net.minecraft.entity.player.EntityPlayer)actor).capabilities.isFlying;
        SpaceContacts.Step step=ZoneWorld.motion(actor,actor.worldObj,client,actor.getEntityId(),
            client && !player ? actor.getUniqueID() : null,actor.ticksExisted,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ,
            x,y,z,flying,key -> NativeBodies.motionSample(key,actor));
        if (step==null) return null;
        SpaceMotion.Result result=step.result();
        if (result==null) {
            if (step.support()==null) return null;
            ZoneLocalSession.platform().bridge().diagnostics.put("spaceMotionDeferred","missing reply on support "+step.support());
            return SpaceMotion.Vector.ZERO;
        }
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
                || !ZoneWorld.needsSupport(actor,actor.worldObj,actor.worldObj.isRemote,actor.getEntityId(),actor.getUniqueID(),actor.ticksExisted)) return;
        if (actor.worldObj.isRemote && (actor.worldObj!=net.minecraft.client.Minecraft.getMinecraft().theWorld
                || actor.worldObj.getEntityByID(actor.getEntityId())!=actor)) return;
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.SPACE_MOTION_SUPPORT_TICK.hit();
        actor.moveEntity(0,actor.motionY,0);
    }

    public static void spaceContact(Object value) {
        Entity actor=(Entity)value;
        SpaceContacts contacts=ZoneWorld.contacts(actor.worldObj,actor.worldObj.isRemote);
        if (contacts==null) return;
        int hit=contacts.finish(actor,actor.isCollidedVertically);
        if ((hit & SpaceMotion.VERTICAL)!=0 && !actor.isCollidedVertically) {
            actor.isCollidedVertically=true;
            actor.motionY=0;
        }
        if ((hit & SpaceMotion.HORIZONTAL)!=0) actor.isCollidedHorizontally=true;
        if ((hit & SpaceMotion.BELOW)!=0) actor.onGround=true;
        if ((hit & (SpaceMotion.HORIZONTAL|SpaceMotion.VERTICAL))!=0) actor.isCollided=true;
    }

    public static void movePlayer(Object value,double x,double y,double z) {
        net.minecraft.entity.player.EntityPlayerMP player=(net.minecraft.entity.player.EntityPlayerMP)value;
        ZoneWorld state=com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver() ? null : ZoneWorld.of(player.worldObj);
        Object prior=state==null ? null : state.beginActor(player);
        try { player.moveEntity(x,y,z); }
        finally {
            if (state!=null) state.endActor(prior);
            if (state!=null && prior==null) ZoneWorld.safePoint();
        }
    }

    public static int companionHurt(Object value,Object source,float amount) {
        if (!(value instanceof net.minecraft.entity.player.EntityPlayerMP)) return -1;
        net.minecraft.entity.player.EntityPlayerMP player=(net.minecraft.entity.player.EntityPlayerMP)value;
        if (LegacyHooks.playerActive(player)) return -1;
        ActorLink link=ZoneWorld.companionLink(player.worldObj,player);
        if (link==null) return -1;
        return NativeDamage.forward(link,(net.minecraft.util.DamageSource)source,amount) ? 1 : 0;
    }

    public static void afterEffectHurt(Object value,Object damage,float amount) {
        if (value instanceof ActorReference) return;
        net.minecraft.entity.EntityLivingBase entity=(net.minecraft.entity.EntityLivingBase)value;
        ZoneWorld state=ZoneWorld.of(entity.worldObj);
        if (state==null || !state.hasRemoteAttachment(entity)) return;
        net.minecraft.util.DamageSource source=(net.minecraft.util.DamageSource)damage;
        state.effectHurt(entity,source.getSourceOfDamage(),source.getEntity(),amount,
            "",source.getDamageType(),NativeDamage.flags(source),null);
    }

    public static void afterCureItem(Object value,Object stack) {
        if (!(value instanceof net.minecraft.entity.EntityLivingBase)) return;
        net.minecraft.item.ItemStack item=(net.minecraft.item.ItemStack)stack;
        if (LegacyStacks.empty(item)) return;
        net.minecraft.entity.EntityLivingBase entity=(net.minecraft.entity.EntityLivingBase)value;
        ZoneWorld state=ZoneWorld.of(entity.worldObj);
        if (state==null || !(entity instanceof ActorReference) && !state.hasRemoteAttachment(entity)) return;
        try {
            String unit=LegacyItems.display(LegacyStacks.copy(item,1)).toString();
            state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ITEM,unit,item.stackSize);
        } catch (java.io.IOException invalid) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_UNAVAILABLE.hit();
        }
    }

    static int chunkX(Chunk c) { return c.xPosition; }
    static int chunkZ(Chunk c) { return c.zPosition; }
    static net.minecraft.tileentity.TileEntity existing(WorldServer level, int x, int y, int z) {
        if (y<0 || y>=256 || !LegacyBlocks.loaded(level,x>>4,z>>4)) return null;
        Chunk c = LegacyBlocks.chunk(level,x>>4,z>>4);
        return c.getTileEntityUnsafe(x&15,y,z&15);
    }

    static void attach(LegacyProxyTile tile, WorldServer level, int x, int y, int z) {
        tile.setWorldObj(level);
        tile.xCoord=x;
        tile.yCoord=y;
        tile.zCoord=z;
    }
    static void invalidate(LegacyProxyTile tile) { tile.invalidate(); }

    static boolean visit(LegacyMobTerrain state, Entity entity, boolean movement) {
        AxisAlignedBB b = entity.boundingBox;
        return state.visit(entity,movement,b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
    }

    static void invalidatePath(LegacyMobTerrain owner,Entity entity) {
        if (!(entity instanceof net.minecraft.entity.EntityLiving)) return;
        net.minecraft.pathfinding.PathNavigate navigation = ((net.minecraft.entity.EntityLiving)entity).getNavigator();
        net.minecraft.pathfinding.PathEntity path = navigation.getPath();
        if (path==null) return;
        for (int i=path.getCurrentPathIndex(); i<path.getCurrentPathLength(); i++) {
            net.minecraft.pathfinding.PathPoint p = path.getPathPointFromIndex(i);
            if (owner.touchesPath(p.xCoord,p.yCoord,p.zCoord)) {
                navigation.clearPathEntity();
                return;
            }
        }
    }

    static void bind(LegacyMobTerrain owner,com.nobodiiiii.nexus.bridge.ChunkKey key,Chunk chunk,int first,int end) {
        for (int sy=first; sy<end; sy++) owner.sections.bind(key,sy,chunk.getBlockStorageArray()[sy],null);
    }

    private static Integer sectionState(Object storage,int x,int y,int z) {
        LegacyMobTerrain owner=(LegacyMobTerrain)ZoneWorld.reading();
        if (owner==null) owner=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (owner==null) return null;
        SectionBindings.Binding binding=owner.sections.find(storage);
        if (binding==null) return null;
        int i=ZoneSpatialIndex.local(x,y,z);
        return read(owner.world,binding.key.blockX(i),binding.key.blockY(i),binding.key.blockZ(i),SECTION_READ);
    }
    public static Object sectionBlock(Object section,int x,int y,int z) {
        Integer state=sectionState(section,x,y,z);
        return state==null ? null : LegacyBlockAccess.blockOf(state);
    }
    public static int sectionMeta(Object section,int x,int y,int z) {
        Integer state=sectionState(section,x,y,z);
        return state==null ? -1 : LegacyBlockAccess.metaOf(state);
    }
    public static int sectionEmpty(Object storage) {
        SectionBindings.Binding binding = SectionBindings.reading(storage);
        if (binding==null) return -1;
        ExtendedBlockStorage section = (ExtendedBlockStorage)binding.section;
        return binding.empty(i -> section.getBlockByExtId(i&15,i>>>8,i>>>4&15),b -> b==LegacyBlocks.AIR);
    }
    public static int height(int original,Object storage,int x,int z) {
        LegacyMobTerrain owner = LegacyMobTerrain.current();
        if (owner==null) return original;
        Chunk chunk = (Chunk)storage;
        if (chunk.worldObj!=owner.world) return original;
        return 1+owner.sections.height(original-1,chunk.xPosition*16+(x&15),chunk.zPosition*16+(z&15),0,256,
            y -> chunk.getBlock(x&15,y,z&15).getLightOpacity()>0,
            cell -> LegacyBlockAccess.blockOf(material(owner,cell)).getLightOpacity()>0);
    }

    static TerrainPage.Reader base(LegacyMobTerrain owner,Chunk chunk,int sy) {
        ExtendedBlockStorage section = chunk.getBlockStorageArray()[sy];
        if (section==null || section.isEmpty()) return TerrainPage.Reader.AIR;
        return i -> {
            int x=i&15, y=i>>>8, z=i>>>4&15;
            Block block = section.getBlockByExtId(x,y,z);
            if (block==LegacyBlocks.AIR) return AIR_STATE;
            if (block==LegacyContent.PROXY || block==null) return ANONYMOUS;
            String name = LegacyBlocks.name(block);
            if (name==null || !name.startsWith("minecraft:")) return State.reference(name);
            return owner.identity(block,section.getExtBlockMetadata(x,y,z));
        };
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

    public static int opacity(Object block,Object world,int x,int y,int z) {
        return LegacyOptics.opacity((Block)block,(IBlockAccess)world,x,y,z);
    }
    public static int emission(Object block,Object world,int x,int y,int z) {
        return LegacyOptics.emission((Block)block,(IBlockAccess)world,x,y,z);
    }
    public static boolean canSeeSky(boolean visible,Object chunk,int x,int y,int z) {
        return LegacyOptics.canSeeSky(visible,(Chunk)chunk,x,y,z);
    }

    static TerrainCell sample(LegacyMobTerrain owner, int x, int y, int z) {
        WorldServer w = owner.world;
        Block b = w.getBlock(x,y,z);
        int sky = w.getSavedLightValue(EnumSkyBlock.Sky,x,y,z), block = w.getSavedLightValue(EnumSkyBlock.Block,x,y,z);
        if (b == LegacyBlocks.AIR || b.isAir(w,x,y,z)) return OPEN.lit(sky,block);
        if (b == LegacyContent.PROXY) return UNKNOWN;
        int meta = w.getBlockMetadata(x,y,z);
        List<AxisAlignedBB> geometry = new ArrayList<>();
        b.addCollisionBoxesToList(w,x,y,z,AxisAlignedBB.getBoundingBox(x-4,y-4,z-4,x+5,y+5,z+5),geometry,null);
        List<Box> boxes = new ArrayList<>();
        for (AxisAlignedBB a : geometry) {
            if (LegacyBlocks.emptyShape(a)) continue;
            if (boxes.size() >= MAX_BOXES) return UNKNOWN;
            boxes.add(Box.of(a.minX-x,a.minY-y,a.minZ-z,a.maxX-x,a.maxY-y,a.maxZ-z));
        }
        int flags = b.isOpaqueCube() ? OPAQUE : 0;
        if (b.getBlocksMovement(w,x,y,z)) flags |= LAND;
        Material m = b.getMaterial();
        if (m == Material.water) flags |= WATER;
        if (m == Material.lava) flags |= LAVA | HAZARD;
        if (m == Material.fire) flags |= HAZARD;
        int fluid = (flags & (WATER|LAVA)) == 0 ? 0 : (meta >= 8 ? 16 : 16 - 2*meta);
        if (fluid > 0 && meta >= 8) flags |= FALLING;
        return new TerrainCell(owner.identity(b,meta),boxes,flags,fluid,sky<<4|block,0);
    }

    static boolean valid(int x,int y,int z) {
        return y>=0 && y<256 && x>=-30000000 && x<30000000 && z>=-30000000 && z<30000000;
    }

    private static World level(Object access) {
        if (access instanceof World) return (World)access;
        if (access instanceof Chunk) return ((Chunk)access).worldObj;
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.sameRegion(access,ChunkCache.class,World.class) ? owner.world : null;
    }

    private static LegacyMobTerrain context(Object access) {
        LegacyMobTerrain owner=LegacyMobTerrain.current();
        return owner!=null && owner.world==level(access) ? owner : null;
    }

    private static int worldX(Object access,int x) {
        return access instanceof Chunk ? (((Chunk)access).xPosition<<4)+(x&15) : x;
    }
    private static int worldZ(Object access,int z) {
        return access instanceof Chunk ? (((Chunk)access).zPosition<<4)+(z&15) : z;
    }

    static void playerTerrain(ZoneWorld terrain, LegacyBox box) {
        ZoneSessionState.State active = ZoneLocalSession.activeBoxOwner();
        if (active != null && terrain.online() && box.manifest().layoutRevision() == terrain.view.layout()
                && active.epoch() == box.owner.player.epoch() && box.owner.player.owns()) {
            Entity player = box.owner.resident();
            if (player != null) {
                AxisAlignedBB body = player.boundingBox;
                AxisAlignedBB scan = body.expand(1.0000001,1.0000001,1.0000001);
                terrain.publishPlayerTerrain(ZoneLocalSession.state(), active.epoch(), (int)Math.floor(player.posX),
                    (int)Math.floor(body.minY), (int)Math.floor(player.posZ),
                    key -> scan.intersectsWith(AxisAlignedBB.getBoundingBox(key.x()*16, key.y()*16, key.z()*16,
                        (key.x()+1)*16, (key.y()+1)*16, (key.z()+1)*16)));
                return;
            }
        }
        terrain.clearPlayerTerrain();
    }

    static TerrainCell cell(Object access, int x, int y, int z) {
        LegacyMobTerrain state=context(access);
        if (state==null) return null;
        int wx=worldX(access,x),wz=worldZ(access,z);
        if (!valid(wx,y,wz)) return null;
        LegacyBox box=LegacyHooks.box(state.world);
        long key=ZoneCells.pack(wx,y,wz);
        if (box!=null && box.nativeStorage(key)) return null;
        TerrainCell sample=state.view.detail(wx,y,wz);
        if (box!=null && (sample==UNKNOWN && box.proxy(key) || sample!=null && sample.has(AIR) && box.support(key)!=0))
            return null;
        if (box!=null && sample==UNKNOWN && ZoneWorld.hasPlayerTerrain()) {
            TerrainCell surface=ZoneWorld.movementCell(box.world,box.manifest().layoutRevision(),wx,y,wz);
            if (surface!=null && surface.has(AIR)) return surface;
        }
        return sample;
    }

    public static Object tile(Object access, int x, int y, int z) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.TILE_LOOKUP.entered();
        return ZoneWorld.blockEntity(level(access),worldX(access,x),y,worldZ(access,z));
    }

    public static boolean nativeDevice(Object access,int x,int y,int z) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.CONTAINER.entered();
        if (!nativeCallback(access,x,y,z)) return false;
        Chunk chunk = (Chunk)access;
        ZoneWorld.replacing(chunk.worldObj,chunk.xPosition*16+(x&15),y,chunk.zPosition*16+(z&15));
        return true;
    }

    public static void neighborChanged(Object world,int x,int y,int z,Object block,int ox,int oy,int oz) {
        if (localNeighbor(world,x,y,z,(Block)block,ox,oy,oz,Kind.CHANGE))
            ((World)world).notifyBlockOfNeighborChange(x,y,z,(Block)block);
    }
    public static void neighborOutput(Object block,Object world,int x,int y,int z,int ox,int oy,int oz) {
        if (localNeighbor(world,x,y,z,null,ox,oy,oz,Kind.OUTPUT))
            ((Block)block).onNeighborChange((IBlockAccess)world,x,y,z,ox,oy,oz);
    }
    private static boolean localNeighbor(Object access,int x,int y,int z,Block block,int ox,int oy,int oz,Kind kind) {
        LegacyBox box=LegacyHooks.box(access);
        if (box==null || box.archived() || Thread.currentThread()!=box.owner.thread || !valid(x,y,z)) return true;
        long target=ZoneCells.pack(x,y,z);
        if (box.nativeStorage(target)) return true;
        if (box.projection.writing() || box.world.restoringBlockSnapshots) return false;
        if (!box.live() && !box.saving() || !valid(ox,oy,oz)) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return false;
        }
        State id=ANONYMOUS;
        if (block==LegacyBlocks.AIR) id=AIR_STATE;
        else if (block!=null && block!=LegacyContent.PROXY) {
            LegacyMobTerrain terrain=(LegacyMobTerrain)ZoneWorld.of(access);
            String name=LegacyBlocks.name(block);
            id=terrain!=null && name.startsWith("minecraft:") ? terrain.identity(block,0) : State.reference(name);
        }
        box.cells.neighbor(box.projection.neighbors,new NeighborUpdates.Update(kind,target,
            ZoneCells.pack(ox,oy,oz),id,-1,0,0,box.spaces.column(x,z)));
        return false;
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
        int x=ZoneCells.x(call.target()),y=ZoneCells.y(call.target()),z=ZoneCells.z(call.target());
        if (!valid(x,y,z) || !box.owns(call.target()) || !box.loaded(call.target())
                || !Objects.equals(call.space(),box.spaces.column(x,z))) {
            Count.BLOCK_NEIGHBOR_STALE.hit();
            return;
        }
        if (call.kind()==Kind.OUTPUT) {
            long origin=call.origin();
            world.getBlock(x,y,z).onNeighborChange(world,x,y,z,ZoneCells.x(origin),ZoneCells.y(origin),ZoneCells.z(origin));
            Count.BLOCK_NEIGHBOR_OUTPUT.hit();
        } else {
            world.notifyBlockOfNeighborChange(x,y,z,neighborBlock(world,call.source()));
            if (call.kind()==Kind.CHANGE) Count.BLOCK_NEIGHBOR_CHANGED.hit();
            else Count.BLOCK_NEIGHBOR_SHAPE.hit();
        }
        LegacyBlocks.dirty(LegacyBlocks.chunk(world,x>>4,z>>4));
    }

    public static boolean nativeCallback(Object access, int x, int y, int z) {
        LegacyMobTerrain state=context(access);
        if (state==null) return true;
        int wx=worldX(access,x),wz=worldZ(access,z);
        if (!valid(wx,y,wz)) return true;
        LegacyBox box=LegacyHooks.box(state.world);
        return box!=null && box.nativeStorage(ZoneCells.pack(wx,y,wz)) || !state.remotePort(wx,y,wz);
    }

    static int proxyMeta(int flags) {
        ProxyBlockFlags value=ProxyBlockFlags.unpack(flags);
        return LegacyPlatform.proxyShape(value.collisionShape().ordinal(),value.opaque());
    }

    static int proxyLight(IBlockAccess access,int x,int y,int z) {
        if (!valid(x,y,z)) return 0;
        World w=level(access);
        if (w!=null && w.isRemote) {
            LegacyWorld server=LegacyHooks.integrated();
            LegacyBox box=server==null ? null : server.box;
            if (box==null || box.archived()) return 0;
            int flags=box.pages.cached(x,y,z);
            return flags==0 ? 0 : ProxyBlockFlags.unpack(flags).lightLevel();
        }
        LegacyBox box=w==null ? null : LegacyHooks.box(w);
        if (box==null || box.archived()) return 0;
        long at=ZoneCells.pack(x,y,z);
        int flags=box.support(at);
        if (flags==0) flags=box.pages.cached(x,y,z);
        return flags==0 ? 0 : ProxyBlockFlags.unpack(flags).lightLevel();
    }

    private static LegacyBlockAccess foreign(LegacyMobTerrain caller,World level,int x,int y,int z) {
        return foreign(caller,level,x,y,z,false);
    }

    private static LegacyBlockAccess foreign(LegacyMobTerrain caller,World level,int x,int y,int z,boolean read) {
        if (caller==null || caller.world!=level || !valid(x,y,z)) return null;
        LegacyBox box=LegacyHooks.box(level);
        if (box==null || box.nativeStorage(ZoneCells.pack(x,y,z))) return null;
        if (read ? box.projection.writing() || level.restoringBlockSnapshots : !box.canCall()) return null;
        return box.blocks;
    }

    private static void finish(LegacyMobTerrain caller) {
        caller.raw--;
        caller.endBlockCall();
    }

    private static Integer request(LegacyMobTerrain caller,LegacyBlockAccess blocks,long pos,Method method) {
        caller.raw++;
        try { return blocks.read(caller.blockSession(blocks),pos,method,blocks.capture()); }
        finally { finish(caller); }
    }

    private static Integer read(World world,int x,int y,int z,Method method) {
        if (world==null || !valid(x,y,z) || LegacyOptics.inLightCheck()) return null;
        if (world.isRemote) {
            LegacyWorld server=LegacyHooks.integrated();
            if (server==null || world!=server.runtime.mc.theWorld || !LegacyBindings.inOverworld(server.runtime.mc)) return null;
            LegacyBox box=server.box;
            if (box==null || box.archived() || ZoneWorld.readingClientStorage(world)) return null;
            if (box.spaces.client.nativeColumn(x,y,z) && world.getChunkProvider().provideChunk(x>>4,z>>4).isChunkLoaded) return null;
            Integer material=box.spaces.clientState(x,y,z);
            if (material!=null) return material;
            int flags=box.pages.cached(x,y,z);
            if (flags!=0) return LegacyBlockAccess.pack(LegacyContent.PROXY,proxyMeta(flags));
            if (!ZoneWorld.hasPlayerTerrain()) return null;
            TerrainCell surface=ZoneWorld.movementCell(box.world,box.manifest().layoutRevision(),x,y,z);
            return surface==null || surface==UNKNOWN ? null : material(null,surface);
        }
        LegacyMobTerrain active=(LegacyMobTerrain)ZoneWorld.of(world);
        if (active==null || active.raw!=0) return null;
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && (box.archived() || box.projection.writing() || box.nativeSection(active.view,x>>4,y>>4,z>>4))) return null;
        long at=ZoneCells.pack(x,y,z);
        if (box!=null && box.nativeStorage(at)) return null;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,x,y,z,true);
        boolean sync=blocks!=null && (box.cells.placing() || caller.synchronousRead(x,y,z));
        if (sync) {
            Integer state=request(caller,blocks,at,method);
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
            if (!sample.has(BASIC) || sample.has(AIR) || context.resolve(sample)>=0)
                return material(context,sample);
        }
        int hintFlags=support!=0 ? support : box==null ? 0 : box.pages.cached(x,y,z);
        if (hintFlags!=0) return LegacyBlockAccess.pack(LegacyContent.PROXY,proxyMeta(hintFlags));
        if (observe && caller.blockSession().blockWindow()!=0) {
            Integer state=request(caller,blocks,at,method);
            if (state!=null) return state;
        }
        return sample==null ? null : material(context,sample);
    }

    private static int material(LegacyMobTerrain owner,TerrainCell sample) {
        if (sample.has(AIR)) return 0;
        int code=owner==null ? -1 : owner.resolve(sample);
        if (code>=0) return code;
        if ((owner==null || !owner.projectionOnly()) && sample.fluid()>0 && sample.collision().isEmpty())
            return LegacyBlockAccess.pack((sample.has(LAVA) ? FluidRegistry.LAVA : FluidRegistry.WATER).getBlock(),
                LegacyMobTerrain.liquid(sample));
        return LegacyBlockAccess.pack(LegacyContent.PROXY,
            LegacyPlatform.proxyShape(LegacyMobTerrain.shape(sample),sample.has(OPAQUE)));
    }

    public static Object block(Object access, int x, int y, int z) {
        Integer state=read(level(access),worldX(access,x),y,worldZ(access,z),access instanceof Chunk ? CHUNK_READ : READ);
        return state==null ? null : LegacyBlockAccess.blockOf(state);
    }

    public static int meta(Object access, int x, int y, int z) {
        Integer state=read(level(access),worldX(access,x),y,worldZ(access,z),access instanceof Chunk ? CHUNK_READ : READ);
        return state==null ? -1 : LegacyBlockAccess.metaOf(state);
    }

    public static boolean forwardingPick(Object block,Object target,Object access,int x,int y,int z) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.PICK_ITEM.entered();
        LegacyWorld server=LegacyHooks.integrated();
        if (server==null || server.box==null || server.box.archived() || access==null
                || block==LegacyBlocks.AIR || !valid(x,y,z)) return false;
        World world=(World)access;
        if (world.isRemote ? world!=server.runtime.mc.theWorld || !server.runtime.mc.func_152345_ab()
                : world!=server.level || server.thread!=Thread.currentThread()) return false;
        long pos=ZoneCells.pack(x,y,z);
        if (world.isRemote ? LegacyPickItems.localOwner(server.box,pos,(MovingObjectPosition)target) : server.box.owns(pos)) return false;
        Integer projected=read(world,x,y,z,READ);
        return projected!=null && LegacyBlockAccess.blockOf(projected)==block;
    }
    public static Object pickItem(Object target,Object world,int x,int y,int z,Object player,boolean detailed) {
        return LegacyPickItems.block((World)world,x,y,z,detailed,(MovingObjectPosition)target,(net.minecraft.entity.player.EntityPlayer)player);
    }
    public static void onBlockAdded(Object receiver,Object access,int x,int y,int z) {
        LegacyBox box=LegacyHooks.box(access);
        if (box!=null && box.projection.consumeImport(receiver,x,y,z)) return;
        ((Block)receiver).onBlockAdded((World)access,x,y,z);
    }

    private static Block nativeBlock(Object access,int x,int y,int z) {
        return access instanceof Chunk ? ((Chunk)access).getBlock(x,y,z) : ((World)access).getBlock(x,y,z);
    }
    private static int nativeMeta(Object access,int x,int y,int z) {
        return access instanceof Chunk ? ((Chunk)access).getBlockMetadata(x,y,z) : ((World)access).getBlockMetadata(x,y,z);
    }
    // The classic multi-change packet samples chunk-local coordinates. Keep the
    // two native reads distinct, including their order, and suppress projection only inside them.
    public static Object packetBlock(Object access,int x,int y,int z) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_PACKET.entered();
        ZoneWorld owner=ZoneWorld.of(level(access));
        if (owner!=null) owner.raw++;
        try { return nativeBlock(access,x,y,z); }
        finally { if (owner!=null) owner.raw--; }
    }
    public static int packetMeta(Object access,int x,int y,int z) {
        ZoneWorld owner=ZoneWorld.of(level(access));
        if (owner!=null) owner.raw++;
        try { return nativeMeta(access,x,y,z); }
        finally { if (owner!=null) owner.raw--; }
    }
    public static Object beforeBlock(Object access,int x,int y,int z) {
        World world=level(access);
        return world!=null && world.isRemote ? ZoneWorld.clientStorage(world,() -> nativeBlock(access,x,y,z)) : nativeBlock(access,x,y,z);
    }
    public static int beforeMeta(Object access,int x,int y,int z) {
        World world=level(access);
        return world!=null && world.isRemote ? ZoneWorld.clientStorage(world,() -> nativeMeta(access,x,y,z)) : nativeMeta(access,x,y,z);
    }

    public static Object snapshot(Object access,int x,int y,int z,int flags) {
        World world=(World)access;
        ZoneWorld owner=ZoneWorld.of(world);
        if (owner!=null) owner.raw++;
        try { return net.minecraftforge.common.util.BlockSnapshot.getBlockSnapshot(world,x,y,z,flags); }
        finally { if (owner!=null) owner.raw--; }
    }

    private static int denied() { Count.WORLD_WRITE_DENIED.hit(); return 0; }

    public static int placeBlock(Object access,int x,int y,int z,Object value,int meta,int flags) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.MUTATION.entered();
        World world=(World)access;
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || box.archived()) return -1;
        Block block=(Block)value;
        if (block==LegacyContent.PROXY) return denied();
        if (Thread.currentThread()==box.owner.thread && box.cells.placing()
                && world.captureBlockSnapshots && !world.restoringBlockSnapshots) {
            if (valid(x,y,z)) return -1;
            box.cells.reject();
            return 0;
        }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,x,y,z);
        if (blocks!=null) {
            caller.raw++;
            try { return blocks.set(caller.blockSession(blocks),ZoneCells.pack(x,y,z),LegacyBlockAccess.pack(block,meta),flags,512); }
            finally { finish(caller); }
        }
        return LegacyHooks.mayWrite(world,x,y,z) ? -1 : 0;
    }

    public static int placeMeta(Object access,int x,int y,int z,int meta,int flags) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.MUTATION.entered();
        World world=(World)access;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,x,y,z);
        if (blocks!=null) {
            Integer existing=read(world,x,y,z,READ);
            if (existing!=null) {
                caller.raw++;
                try { return blocks.set(caller.blockSession(blocks),ZoneCells.pack(x,y,z),
                    LegacyBlockAccess.pack(LegacyBlockAccess.blockOf(existing),meta),flags,512); }
                finally { finish(caller); }
            }
        }
        return LegacyHooks.mayWrite(world,x,y,z) ? -1 : 0;
    }

    public static int destroy(Object access,int x,int y,int z,boolean drops) {
        World world=(World)access;
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,x,y,z);
        if (blocks==null) return LegacyHooks.mayWrite(world,x,y,z) ? -1 : 0;
        caller.raw++;
        try { return blocks.destroy(caller.blockSession(blocks),ZoneCells.pack(x,y,z),drops,512); }
        finally { finish(caller); }
    }

    public static int chunk(Object access,int x,int y,int z,Object value,int meta) {
        Chunk chunk=(Chunk)access;
        World world=chunk.worldObj;
        LegacyBox box=LegacyHooks.box(world);
        if (box==null) return -1;
        int wx=(chunk.xPosition<<4)+(x&15),wz=(chunk.zPosition<<4)+(z&15);
        Block block=(Block)value;
        if (block==LegacyContent.PROXY) return denied();
        int packed=LegacyBlockAccess.pack(block,meta);
        if (Thread.currentThread()==box.owner.thread && box.cells.placing()
                && world.captureBlockSnapshots && !world.restoringBlockSnapshots) {
            List<net.minecraftforge.common.util.BlockSnapshot> snapshots=world.capturedBlockSnapshots;
            if (!snapshots.isEmpty()) {
                net.minecraftforge.common.util.BlockSnapshot last=snapshots.get(snapshots.size()-1);
                if (last.x==wx && last.y==y && last.z==wz
                        && (last.getReplacedBlock()!=block || last.meta!=meta))
                    return LegacyHooks.placeBlock(world,wx,y,wz) ? -1 : 0;
            }
        }
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,wx,y,wz);
        if (blocks!=null) {
            caller.raw++;
            try {
                Previous<Integer> result=blocks.storage(caller.blockSession(blocks),ZoneCells.pack(wx,y,wz),packed,CHUNK_SET);
                if (result!=null) return result.previous()!=null ? 1 : 0;
            } finally { finish(caller); }
        }
        return LegacyHooks.mayWrite(world,wx,y,wz) ? -1 : 0;
    }

    public static int chunkMeta(Object access,int x,int y,int z,int meta) {
        Chunk chunk=(Chunk)access;
        World world=chunk.worldObj;
        LegacyBox box=LegacyHooks.box(world);
        if (box==null) return -1;
        int wx=(chunk.xPosition<<4)+(x&15),wz=(chunk.zPosition<<4)+(z&15);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,world,wx,y,wz);
        if (blocks!=null) {
            Integer existing=read(world,wx,y,wz,CHUNK_READ);
            if (existing!=null) {
                int next=LegacyBlockAccess.pack(LegacyBlockAccess.blockOf(existing),meta);
                caller.raw++;
                try {
                    Previous<Integer> result=blocks.storage(caller.blockSession(blocks),ZoneCells.pack(wx,y,wz),next,CHUNK_SET);
                    if (result!=null) return result.previous()!=null ? 1 : 0;
                } finally { finish(caller); }
            }
        }
        return LegacyHooks.mayWrite(world,wx,y,wz) ? -1 : 0;
    }

    public static boolean sectionWritable(Object storage,int x,int y,int z,Object value) {
        SectionBindings.Binding binding=ZoneWorld.storageWrite(storage);
        if (binding==null) return true;
        Block block=(Block)value;
        if (block==LegacyContent.PROXY) { denied(); return false; }
        int i=ZoneSpatialIndex.local(x,y,z);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (caller!=null) {
            int wx=binding.key.blockX(i),wy=binding.key.blockY(i),wz=binding.key.blockZ(i);
            LegacyBlockAccess blocks=foreign(caller,caller.world,wx,wy,wz);
            if (blocks!=null) {
                int meta=((ExtendedBlockStorage)storage).getExtBlockMetadata(x&15,y&15,z&15);
                caller.raw++;
                try {
                    if (blocks.storage(caller.blockSession(blocks),ZoneCells.pack(wx,wy,wz),
                            LegacyBlockAccess.pack(block,meta),SECTION_SET)!=null) return false;
                } finally { finish(caller); }
            }
        }
        return LegacyMobTerrain.paletteWritable(storage,i);
    }

    public static boolean sectionMetaWritable(Object storage,int x,int y,int z,int meta) {
        SectionBindings.Binding binding=ZoneWorld.storageWrite(storage);
        if (binding==null) return true;
        int i=ZoneSpatialIndex.local(x,y,z);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        if (caller!=null) {
            int wx=binding.key.blockX(i),wy=binding.key.blockY(i),wz=binding.key.blockZ(i);
            LegacyBlockAccess blocks=foreign(caller,caller.world,wx,wy,wz);
            if (blocks!=null) {
                Block block=((ExtendedBlockStorage)storage).getBlockByExtId(x&15,y&15,z&15);
                caller.raw++;
                try {
                    if (blocks.storage(caller.blockSession(blocks),ZoneCells.pack(wx,wy,wz),
                            LegacyBlockAccess.pack(block,meta),SECTION_SET)!=null) return false;
                } finally { finish(caller); }
            }
        }
        return LegacyMobTerrain.paletteWritable(storage,i);
    }

    public static void tileChanged(Object world, int x, int y, int z) {
        ZoneWorld.tileChanged(world,x,y,z);
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && Thread.currentThread()==box.owner.thread && !box.archived())
            box.spaces.dirty(x,y,z);
    }

    public static void lightChanged(Object access, int y) {
        Chunk c = (Chunk)access;
        int section=y>>4;
        ZoneWorld.relit(c.worldObj,c.xPosition,section,c.zPosition);
        LegacyBox box=LegacyHooks.box(c.worldObj);
        if (box!=null && !box.archived() && Thread.currentThread()==box.owner.thread) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.LIGHT_TRACKING.entered();
            box.lighting.changed(c,section);
        }
    }

    public static void beginScan(Object world) { ZoneWorld.enterCollisionScan(world); }
    public static void endScan(Object world) { ZoneWorld.exitCollisionScan(ZoneWorld.of(world)); }

    private static int scalar(Object access,int x,int y,int z,Method method,int argument) {
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,level(access),x,y,z,true);
        if (blocks==null) return -1;
        caller.raw++;
        try {
            long key=ZoneCells.pack(x,y,z);
            int value=blocks.value(caller.blockSession(blocks),key,method,argument,caller.isolatedRead());
            if (method==HARDNESS) com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.hardness(key,value);
            return value;
        }
        finally { finish(caller); }
    }
    public static int signal(Object access,int x,int y,int z,int face) {
        return face<0 || face>=6 ? -1 : scalar(access,x,y,z,SIGNAL,face);
    }
    public static int directSignal(Object access,int x,int y,int z,int face) {
        return face<0 || face>=6 ? -1 : scalar(access,x,y,z,DIRECT_SIGNAL,face);
    }
    public static int analog(Object access,int x,int y,int z) { return scalar(access,x,y,z,ANALOG,0); }
    public static int hardness(Object access,int x,int y,int z) { return scalar(access,x,y,z,HARDNESS,0); }

    private static int brightness(Object access,int x,int y,int z,Method method,int argument) {
        if (LegacyOptics.inLightCheck()) return -1;
        World level=level(access);
        int wx=worldX(access,x),wz=worldZ(access,z);
        LegacyMobTerrain caller=(LegacyMobTerrain)ZoneWorld.blockCaller();
        LegacyBlockAccess blocks=foreign(caller,level,wx,y,wz,true);
        boolean sync=blocks!=null && caller.synchronousRead(wx,y,wz);
        if (sync) {
            int value=scalar(level,wx,y,wz,method,argument);
            if (value>=0) return value;
        }
        LegacyMobTerrain context=context(access);
        if (context==null && blocks!=null) context=caller;
        if (context==null || !valid(wx,y,wz)) return -1;
        LegacyBox box=LegacyHooks.box(level);
        if (box!=null && box.nativeStorage(ZoneCells.pack(wx,y,wz))) return -1;
        TerrainCell sample=!sync && blocks!=null ? context.view.observe(wx,y,wz,true) : context.view.detail(wx,y,wz);
        if (sample==null || !sample.detailed()) return !sync && blocks!=null ? scalar(level,wx,y,wz,method,argument) : -1;
        if (method==RAW_LIGHT) return Math.max(sample.sky()-argument,sample.block());
        return argument==1 ? sample.sky() : sample.block();
    }
    public static int light(Object access, Object channel, int x, int y, int z) {
        return brightness(access,x,y,z,LIGHT,channel==EnumSkyBlock.Sky ? 1 : 0);
    }
    public static int combined(Object access, int x, int y, int z) {
        return brightness(access,x,y,z,RAW_LIGHT,((World)access).skylightSubtracted);
    }

    @SuppressWarnings("unchecked")
    public static void collide(Object block, Object access, int x, int y, int z, Object query, Object output, Object actor) {
        AxisAlignedBB bounds = (AxisAlignedBB)query;
        List<AxisAlignedBB> boxes = (List<AxisAlignedBB>)output;
        TerrainCell sample = cell(access,x,y,z);
        if (sample==null && ((World)access).isRemote && ZoneWorld.hasPlayerTerrain()) {
            LegacyWorld server=LegacyHooks.integrated();
            if (server!=null && access==server.runtime.mc.theWorld && LegacyBindings.inOverworld(server.runtime.mc)
                    && server.box!=null && !server.box.archived()) {
                TerrainCell surface=ZoneWorld.movementCell(server.level,server.box.manifest().layoutRevision(),x,y,z);
                if (surface==UNKNOWN) {
                    Count.WORLD_HELD_PENDING.hit();
                    if (server.box.pages.cached(x,y,z)==0) {
                        ZoneWorld.movementPending(x,y,z);
                        sample=UNKNOWN;
                    }
                } else if (surface!=null) {
                    sample=surface;
                    (sample.collision().isEmpty() ? Count.WORLD_HELD_CLEAR : Count.WORLD_HELD_COLLISION).hit();
                }
            }
        }
        if (sample == null) {
            ((Block)block).addCollisionBoxesToList((World)access,x,y,z,bounds,boxes,(Entity)actor);
            return;
        }
        for (Box b : sample==UNKNOWN ? FULL : sample.collision()) {
            AxisAlignedBB a = AxisAlignedBB.getBoundingBox(x+(double)b.x0(),y+(double)b.y0(),z+(double)b.z0(),
                x+(double)b.x1(),y+(double)b.y1(),z+(double)b.z1());
            if (bounds.intersectsWith(a)) boxes.add(a);
        }
    }

    public static void contact(Object block, Object access, int x, int y, int z, Object actor) {
        if (cell(access,x,y,z) == null) ((Block)block).onEntityCollidedWithBlock((World)access,x,y,z,(Entity)actor);
    }
    public static void walk(Object block, Object access, int x, int y, int z, Object actor) {
        if (cell(access,x,y,z) == null) ((Block)block).onEntityWalking((World)access,x,y,z,(Entity)actor);
    }
}
