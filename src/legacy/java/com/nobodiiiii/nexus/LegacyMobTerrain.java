package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockCall;
import com.nobodiiiii.nexus.box.CapabilitySession;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.PortCall;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.terrain.ColumnDemand;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.WorldServer;
import java.io.IOException;
import java.util.*;

/** Shared Java 8 simulation policy for the three native pre-1.18 adapters. */
public final class LegacyMobTerrain extends ZoneWorld {
    final WorldServer world;
    private final Map<net.minecraft.block.Block,Map<Integer,TerrainCell.State>> names = new IdentityHashMap<>();
    private final Map<TerrainCell.State,Integer> states = new HashMap<>();

    private LegacyMobTerrain(WorldServer world) { super(world); this.world = world; }

    @Override com.nobodiiiii.nexus.box.WorldResources resources() {
        LegacyBox box = LegacyHooks.box(world);
        return box == null ? null : box.resources();
    }
    @Override public CapabilitySession.Access access(long pos) {
        LegacyBox box=LegacyHooks.box(world);
        TileEntity tile=box==null ? null : box.provider(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
        if (tile==null || tile instanceof LegacyBuffer) return null;
        return new CapabilitySession.Access() {
            private Object nativeHandler;
            @Override public Object provider() { return tile; }
            @Override public boolean current() {
                return !tile.isInvalid() && LegacyBlocks.loaded(world,ZoneCells.x(pos)>>4,ZoneCells.z(pos)>>4);
            }
            @Override public boolean has(PortCall.Query query) {
                return LegacyHandlers.has(tile,query.face(),query.kind());
            }
            @Override public com.nobodiiiii.nexus.box.PortGenerations.Handler handler(PortCall.Query query) {
                com.nobodiiiii.nexus.box.PortGenerations.Handler resolved=LegacyHandlers.resolve(tile,query.face(),query.kind(),false);
                nativeHandler=resolved.value();
                return resolved;
            }
            @Override public PortCall.Result invoke(PortCall.Query query) {
                if (nativeHandler==null) handler(query);
                return nativeHandler==null ? null : LegacyHandlers.dispatch(nativeHandler,query);
            }
            @Override public long fluidBalance(PortCall.Query query) {
                return LegacyHandlers.fluidBalance(nativeHandler,query);
            }
        };
    }
    @Override public boolean represents(Resource resource) { return LegacyResources.represents(resource); }
    @Override public int stackLimit(Resource resource) {
        net.minecraft.item.ItemStack item=LegacyItems.item(resource,1);
        return LegacyStacks.empty(item) ? 0 : item.getMaxStackSize();
    }
    @Override Object portAt(long pos) {
        LegacyBox box = LegacyHooks.box(world);
        if (box==null || !box.live()) return null;
        if (box.holdsResources(pos)) return box.proxyAt(pos);
        PortCall.Reply provider=lookup(world,pos,0,null,-1,false);
        return provider==null || provider.provider()==0 ? null : box.ports.lookup(pos,provider.provider(),0);
    }
    @Override void unloadPorts(int x,int z) {
        LegacyBox box = LegacyHooks.box(world);
        if (box != null) box.ports.unload(x,z);
    }
    @Override void retirePort(long pos,long through) {
        LegacyBox box = LegacyHooks.box(world);
        if (box != null) box.ports.retire(pos,through);
    }
    @Override void resetPorts() {
        LegacyBox box = LegacyHooks.box(world);
        if (box != null) box.ports.clear();
    }

    @Override com.nobodiiiii.nexus.box.TargetItem.Result nativeItem(com.nobodiiiii.nexus.box.TargetItem.Query request,
            Object entity,ActorReference player) throws IOException {
        return LegacyPickItems.answer(world,request,(Entity)entity,(EntityPlayer)player);
    }

    @Override com.nobodiiiii.nexus.runtime.SpaceMotion.Answer solveMotion(com.nobodiiiii.nexus.runtime.SpaceMotion.Request request) {
        return LegacyRays.solve(this,request);
    }

    static void endTick(LegacyBox box) {
        BlockBoxManifest manifest = box.manifest();
        if (box.live() && manifest.state() == BlockBoxManifest.State.ACTIVE) {
            ZoneWorld.tick(box.world,ZoneProtocol.scope(manifest.zoneId()),manifest.bounds(),box.special(),
                manifest.layoutRevision(), ZoneDrops.peer(manifest,box.special()), () -> new LegacyMobTerrain(box.world));
            ZoneWorld terrain = of(box.world);
            if (terrain != null) LegacyTerrainAccess.playerTerrain(terrain, box);
        } else if (!box.archived()) unavailable(box.world,ZoneProtocol.scope(manifest.zoneId()),manifest.bounds(),
            box.special(),manifest.layoutRevision(),ZoneDrops.peer(manifest,box.special()),() -> new LegacyMobTerrain(box.world));
        else detach(box.world);
    }

    static boolean creature(Entity entity) {
        return !(entity instanceof ActorReference) && (entity instanceof EntityLivingBase && !(entity instanceof EntityPlayer) || NativeActors.projectile(entity));
    }

    static boolean nativeMob(Entity entity) {
        return creature(entity) && LegacyBindings.VERSION.equals(entity.getEntityData().getString(MOB_ORIGIN));
    }

    private static boolean mark(Entity entity) {
        if (!entity.getEntityData().hasKey(MOB_ORIGIN))
            entity.getEntityData().setString(MOB_ORIGIN, LegacyBindings.VERSION);
        return nativeMob(entity);
    }

    static boolean admit(LegacyBox box, Entity entity) {
        int x=(int)Math.floor(entity.posX), y=(int)Math.floor(entity.posY), z=(int)Math.floor(entity.posZ);
        boolean local = box.owns(x,y,z);
        boolean resident = box.world.getEntityByID(entity.getEntityId()) == entity;
        if (!nativeMob(entity)) {
            if (!local && !resident) return false;
            if (!mark(entity)) return false;
        }
        if (!resident) return true; // Native load, never discard a saved creature waiting for terrain.
        if (box.special() && !box.live() || local && y >= 0 && y < 256 && !box.permits(x,y,z)) return false;
        ZoneWorld state = of(box.world);
        if (state == null) return local;
        return LegacyTerrainAccess.visit((LegacyMobTerrain)state,entity,true);
    }

    boolean visit(Entity entity, boolean movement, double x0, double y0, double z0, double x1, double y1, double z1) {
        if (!movement) {
            body(entity.getEntityId(),Features.ENTITY_QUERY || Features.ENTITY && entity.canBeCollidedWith(),
                entity.posX,entity.posY,entity.posZ,x0,y0,z0,x1,y1,z1);
            return true;
        }
        return view.ready(x0+Math.min(0,entity.motionX)-.125,y0+Math.min(0,entity.motionY)-.625,
            z0+Math.min(0,entity.motionZ)-.125,x1+Math.max(0,entity.motionX)+.125,
            y1+Math.max(0,entity.motionY)+.125,z1+Math.max(0,entity.motionZ)+.125);
    }

    @Override void bindCompanion(Object actor,long token) {
        net.minecraft.nbt.NBTTagCompound data=((Entity)actor).getEntityData();
        if (token==0) data.removeTag(COMPANION);
        else data.setLong(COMPANION,token);
    }

    @Override Object residentObserver(com.nobodiiiii.nexus.actor.ActorBody.Key key) {
        if (!com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver() || key.playerEpoch()<=0) return null;
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || !box.live()) return null;
        net.minecraft.entity.player.EntityPlayerMP player=box.owner.resident();
        return player!=null && !LegacyHooks.playerActive(player) ? player : null;
    }

    @Override ActorReference createReference(ActorLink link) { return NativeActors.create(world,link); }
    @Override ZoneLoanTarget<?> menuLoan(long epoch) {
        LegacyWorld server=LegacyHooks.integrated();
        LegacyInteraction.Target open=server==null ? null : server.interactions.target();
        return open!=null && open.epoch==epoch && open.level==world && !open.inventory
            && open.menu!=open.player.inventoryContainer && server.interactions.borrowedMenu(open.player) ? open : null;
    }
    // Native pushability can consult the block at the actor's feet. Sampling cannot request terrain.
    private boolean residentActor(Entity entity) {
        return LegacyBlocks.loaded(world,((int)Math.floor(entity.posX))>>4,((int)Math.floor(entity.posZ))>>4);
    }
    @Override Object nativeActor(int id) { return world.getEntityByID(id); }
    @Override com.nobodiiiii.nexus.actor.ActorBody snapshot(Object value) {
        return value instanceof Entity && residentActor((Entity)value) ? NativeBodies.describe(this,(Entity)value) : null;
    }
    @Override Object activeEffect(Object receiver,String id) {
        return NativeActors.activeEffect(receiver,id);
    }
    @Override com.nobodiiiii.nexus.actor.ActorCall.Payload describeEffect(Object instance,String id,String generation) {
        return NativeActors.describeEffect(instance,id,generation);
    }
    @Override Boolean updateEffect(Object instance,com.nobodiiiii.nexus.actor.ActorCall.Payload p) {
        return NativeActors.updateEffect(instance,p);
    }
    @Override Boolean invokeActor(Object target,com.nobodiiiii.nexus.actor.ActorCall request) {
        return NativeActors.invoke(this,(Entity)target,request);
    }

    @Override void population() {
        for (Object value : world.loadedEntityList) {
            Entity entity = (Entity)value;
            if (entity.isDead || !residentActor(entity)) continue;
            if (!creature(entity)) {
                if (entity instanceof EntityPlayer || view.bounds().contains(entity.posX,entity.posY,entity.posZ)==view.special())
                    NativeBodies.sample(this,entity);
                continue;
            }
            if (changedTerrain()) LegacyTerrainAccess.invalidatePath(this,entity);
            if (!nativeMob(entity)) {
                if (view.special() && !view.bounds().contains(entity.posX,entity.posY,entity.posZ)) continue;
                if (!mark(entity)) continue;
            }
            NativeBodies.sample(this,entity);
            LegacyTerrainAccess.visit(this,entity,false);
        }
    }

    public static void tickMob(Object entity) { tickEntity((Entity)entity,false); }
    public static void tickPassenger(Object entity) { tickEntity((Entity)entity,true); }
    public static void tickPlayer(Object value) {
        net.minecraft.entity.player.EntityPlayerMP player=(net.minecraft.entity.player.EntityPlayerMP)value;
        if (ZoneEntry.waiting(LegacyBindings.server(player))) return;
        ZoneWorld state=LegacyHooks.playerActive(player) ? of(LegacyBindings.world(player)) : null;
        Object prior=state==null ? null : state.beginActor(player);
        try { player.onUpdateEntity(); }
        finally {
            if (state!=null) state.endActor(prior);
            if (state!=null && prior==null) safePoint();
        }
    }
    public static void afterTickEffects(Object value) {
        if (!(value instanceof EntityLivingBase) || value instanceof ActorReference) return;
        EntityLivingBase entity=(EntityLivingBase)value;
        ZoneWorld state=of(LegacyBindings.world(entity));
        if (state!=null) state.effectTick(entity,entity.ticksExisted);
    }
    public static void afterClearEffects(Object value) {
        if (!(value instanceof EntityLivingBase)) return;
        EntityLivingBase entity=(EntityLivingBase)value;
        ZoneWorld state=of(LegacyBindings.world(entity));
        if (state!=null) state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ALL,"",0);
    }
    private static void tickEntity(Entity entity, boolean passenger) {
        boolean terrain=creature(entity);
        ZoneWorld state=terrain ? enter(LegacyBindings.world(entity)) : of(LegacyBindings.world(entity));
        Object prior=state==null ? null : state.beginActor(entity);
        try {
            if (passenger) entity.updateRidden(); else entity.onUpdate();
        } finally {
            if (state!=null) state.endActor(prior);
            if (terrain) exit(state);
            if (state!=null && prior==null) safePoint();
        }
    }

    @Override public UUID storageColumn(int cx,int cz) {
        LegacyBox box=LegacyHooks.box(world);
        return box==null ? null : box.spaces.column(cx<<4,cz<<4);
    }

    @Override public boolean ownsStorage(int x,int y,int z) {
        LegacyBox box=LegacyHooks.box(world);
        return box!=null && box.owns(x,y,z);
    }

    @Override public boolean loaded(Section section) {
        return section.y()>=0 && section.y()<16 && LegacyBlocks.loaded(world,section.x(),section.z());
    }
    @Override public TerrainCell sample(int x, int y, int z) {
        return LegacyTerrainAccess.sample(this,x,y,z);
    }

    @Override public com.nobodiiiii.nexus.terrain.TerrainPage.Reader base(Section section) {
        net.minecraft.world.chunk.Chunk chunk = (net.minecraft.world.chunk.Chunk)resident(section);
        return chunk==null ? null : LegacyTerrainAccess.base(this,chunk,section.y());
    }

    @Override public boolean hasOptics() { return LegacyTerrainAccess.hasOptics(); }
    @Override public com.nobodiiiii.nexus.terrain.OpticalPage.Reader optics(Section section) {
        return LegacyTerrainAccess.optics(this,section);
    }
    @Override public void opticsChanged(Section section,BitSet changed,com.nobodiiiii.nexus.terrain.OpticalPage before,
                                        com.nobodiiiii.nexus.terrain.OpticalPage after) {
        LegacyTerrainAccess.opticsChanged(this,section,changed,before,after);
    }

    @Override Object watchingPlayer(long epoch) {
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || !box.owner.player.owns() || box.owner.player.epoch()!=epoch) return null;
        net.minecraft.entity.player.EntityPlayerMP player=box.owner.resident();
        return player!=null && !player.isDead && (LegacyPlayers.mode(player)!=3
            || LegacyBindings.rule(world.getGameRules(),"spectatorsGenerateChunks")) ? player : null;
    }

    @Override void collectRegionTickets(Map<ChunkKey,ColumnDemand> tickets) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null) LegacyTickets.collect(box,tickets);
    }

    @Override void updateCollisionTickets(Map<ChunkKey,ColumnDemand> previous,Map<ChunkKey,ColumnDemand> next) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null) LegacyTickets.change(box,previous,next);
        else if (!next.isEmpty()) throw new IllegalStateException("Missing collision ticket owner");
    }

    @Override void bindSections(ChunkKey column,Object chunk,int first,int end) {
        LegacyTerrainAccess.bind(this,column,(net.minecraft.world.chunk.Chunk)chunk,first,end);
    }

    @Override void reconcileChunkLight(Object chunk) {
        LegacyTerrainAccess.reconcileLoadedChunk(this,(net.minecraft.world.chunk.Chunk)chunk);
    }

    TerrainCell.State identity(net.minecraft.block.Block block, int meta) {
        Map<Integer,TerrainCell.State> variants = names.computeIfAbsent(block,ignored -> new HashMap<>());
        TerrainCell.State identity = variants.get(meta);
        if (identity == null) {
            identity = describe(block,meta);
            variants.put(meta,identity);
        }
        return identity;
    }

    private static TerrainCell.State describe(net.minecraft.block.Block block, int meta) {
        String name = LegacyBlocks.name(block);
        if (name == null || !name.startsWith("minecraft:") || LegacyBlocks.hasEntity(block,meta))
            return TerrainCell.State.reference(name);
        try {
            int code = LegacyStates.code(block,meta);
            LegacyPalette.State raw = LegacyStates.raw(code);
            return new TerrainCell.State(raw.name(),raw.properties());
        } catch (IOException | IllegalArgumentException absent) { return TerrainCell.State.reference(name); }
    }

    int resolve(TerrainCell cell) {
        return projectionOnly() ? -1 : resolve(cell.state());
    }

    int resolve(TerrainCell.State name) {
        if (!name.exact()) return -1;
        Integer known = states.get(name);
        if (known != null) return known;
        int code = -1;
        try {
            LegacyPalette.State key = new LegacyPalette.State(name.name(),name.properties());
            int id = LegacyStates.decode(key);
            if (LegacyStates.raw(id).equals(key)) code = id;
        } catch (IOException | IllegalArgumentException absent) { /* only exact native states have an identity */ }
        if (states.size() >= 8192) states.clear();
        states.put(name,code);
        return code;
    }

    @Override public BlockCall.Reply perform(BlockCall call) throws IOException {
        LegacyBox box=LegacyHooks.box(world);
        if (box==null || !call.matches(box.manifest()) || !box.canCall()) return BlockCall.Reply.DENIED;
        raw++;
        if (call.method()==BlockCall.Method.MOVE) moved=box.spaces;
        try { return blockReceipt(call,box.blocks.perform(call)); }
        finally { raw--; }
    }

    private LegacySpaces moved;
    @Override void afterService() {
        LegacySpaces batch=moved;
        if (batch==null) return;
        moved=null;
        ZoneWorld scope=beginBlockCallback(world);
        try { batch.notifyMoved(); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    @Override java.util.function.LongPredicate pendingWrites() {
        LegacyBox box=LegacyHooks.box(world);
        return box==null ? null : box.pendingWrites();
    }

    @Override boolean permitsLocalWrite(int x,int y,int z) {
        return LegacyHooks.mayWrite(world,x,y,z);
    }

    static LegacyMobTerrain current() { return (LegacyMobTerrain)reading(); }

    static TerrainCell sectionCell(Object storage,int x,int y,int z,boolean detail) {
        SectionBindings.Binding binding = SectionBindings.reading(storage);
        return binding==null ? null : binding.get(com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(x,y,z),detail);
    }

    public static boolean sectionWritable(Object storage,int x,int y,int z) {
        return paletteWritable(storage,com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(x,y,z));
    }

    public static boolean paletteWritable(Object storage,int i) {
        SectionBindings.Binding binding = ZoneWorld.storageWrite(storage);
        if (binding==null) return true;
        if (!binding.writable(i)) return false;
        binding.changed(i);
        return true;
    }

    static boolean passable(TerrainCell cell) {
        return cell != null && cell.has(TerrainCell.LAND) && !cell.has(TerrainCell.HAZARD);
    }

    static int liquid(TerrainCell cell) {
        return cell.has(TerrainCell.FALLING) ? 8 : Math.max(0,8-cell.fluid()/2);
    }
    static int shape(TerrainCell cell) {
        if (cell.collision().isEmpty()) return 4;
        if (cell.collision().size() == 1) {
            TerrainCell.Box shape = cell.collision().get(0);
            if (shape.y1() <= .5) return 2;
            if (shape.y0() >= .5) return 3;
        }
        return 1;
    }
}
