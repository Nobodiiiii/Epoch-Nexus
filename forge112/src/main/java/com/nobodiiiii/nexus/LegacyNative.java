package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumActionResult;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.server.management.PlayerInteractionManager;
import net.minecraft.network.play.client.CPacketPlayerTryUseItemOnBlock;
import net.minecraft.network.play.client.CPacketPlayerTryUseItem;
import net.minecraft.network.play.client.CPacketPlayerDigging;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.play.client.CPacketClickWindow;
import net.minecraft.network.play.client.CPacketCloseWindow;
import net.minecraft.network.play.client.CPacketConfirmTransaction;
import net.minecraft.network.play.client.CPacketCreativeInventoryAction;
import net.minecraft.network.play.client.CPacketCustomPayload;
import net.minecraft.network.play.client.CPacketEnchantItem;
import net.minecraft.network.play.server.SPacketCustomSound;
import net.minecraft.network.play.server.SPacketEffect;
import net.minecraft.network.play.server.SPacketSoundEffect;
import net.minecraft.network.play.client.CPacketPlaceRecipe;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.IChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.world.storage.SaveHandler;
import net.minecraft.world.storage.WorldInfo;


public final class LegacyNative {
    private LegacyNative() {}

    public static void settings(WorldInfo info,SaveHandler handler) {
        LegacyGeneration.settings(info,handler);
    }
    public static void terrainStorage(IChunkLoader loader,WorldServer world) {
        LegacyTerrainIndex.open(loader,world);
    }
    public static void terrainDirectory(java.io.File root) {
        LegacyTerrainIndex.register(root);
    }
    public static void terrainQueued(AnvilChunkLoader loader,ChunkPos pos) {
        LegacyTerrainIndex.queued(loader,pos.x,pos.z);
    }
    public static void regionOutput(java.io.File file,int x,int z) {
        LegacyTerrainIndex.output(file,x,z);
    }
    public static void regionWrite(java.io.File file,int x,int z) {
        LegacyTerrainIndex.output(file,x,z);
    }
    public static Chunk generate(IChunkGenerator generator,int x,int z,ChunkProviderServer provider) {
        return LegacyGeneration.generate(()->generator.generateChunk(x,z),x,z,provider);
    }
    public static boolean skipPopulation(Chunk chunk) {
        return LegacyGeneration.skipPopulation(chunk);
    }
    public static void endPopulation(Chunk chunk) {
        LegacyGeneration.endPopulation(chunk);
    }
    public static void recreate(IChunkGenerator generator,Chunk chunk,int x,int z) {
        if (LegacyGeneration.recreate(chunk)) generator.recreateStructures(chunk,x,z);
    }
    public static Chunk loadCarrier(ChunkProviderServer provider,Chunk chunk,NBTTagCompound root) {
        return LegacyGeneration.loaded(provider,chunk,root);
    }
    public static Chunk dormantCarrier(long key,World world) { return LegacyGeneration.dormant(key,world); }
    public static void removeCarrier(Object chunk) {
        if (chunk instanceof Chunk) LegacyGeneration.removed((Chunk)chunk);
    }
    public static void cacheBiome(int slot,int value,Chunk chunk) { LegacyGeneration.cacheBiome(chunk,slot,value); }
    public static void beforeCarrierSave(Chunk chunk,NBTTagCompound level) { LegacyGeneration.beforeSave(chunk,level); }
    public static void saveCarrier(NBTTagCompound root,Chunk chunk) { LegacyGeneration.save(chunk,root); }

    private static final class Emission {
        final ZoneModelGeometry layout;
        final Object state;
        final BufferBuilder out;
        final int x, y, z, start;

        Emission(ZoneModelGeometry layout, Object state, BufferBuilder out, int x, int y, int z) {
            this.layout = layout;
            this.state = state;
            this.out = out;
            this.x = x;
            this.y = y;
            this.z = z;
            start = out.getVertexCount();
        }
    }

    public static Object fluidView(Object region, Object position) {
        return LegacyFluidView.forMeshing((net.minecraft.world.IBlockAccess) region, (BlockPos) position);
    }

    public static Object beginBlock(Object source, Object position, Object output) {
        BlockPos pos = (BlockPos)position;
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        ZoneModelGeometry layout = ZoneModelGeometry.watch(x,y,z);
        return layout == null ? null : new Emission(layout, source, (BufferBuilder)output, x, y, z);
    }

    public static void emitBlock(Object range) {
        if (range == null) return;
        Emission draw = (Emission)range;
        BufferBuilder out = draw.out;
        if (draw.start >= 0 && out.getVertexFormat() == net.minecraft.client.renderer.vertex.DefaultVertexFormats.BLOCK) {
            int stride = out.getVertexFormat().getSize();
            net.minecraft.util.BlockRenderLayer type = net.minecraftforge.client.MinecraftForgeClient.getRenderLayer();
            int layer = type == net.minecraft.util.BlockRenderLayer.TRANSLUCENT ? ZoneModelGeometry.TRANSLUCENT
                : type == null ? 0 : type.ordinal();
            draw.layout.emitted(draw.x,draw.y,draw.z, draw.state, layer, out.getByteBuffer(),
                draw.start * stride, out.getVertexCount() * stride, stride);
        }
    }

    static boolean emitBlock(Object renderer, Object source, Object position, Object region, Object output) {
        Object range = beginBlock(source,position,output);
        boolean rendered = ((net.minecraft.client.renderer.BlockRendererDispatcher)renderer)
            .renderBlock((IBlockState)source,(BlockPos)position,(net.minecraft.world.IBlockAccess)region,(BufferBuilder)output);
        emitBlock(range);
        return rendered;
    }

    static ZoneCameraMath.Vec3 particleOrigin(Object particle) {
        net.minecraft.util.math.AxisAlignedBB box = ((Particle)particle).getBoundingBox();
        return new ZoneCameraMath.Vec3((box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2);
    }

    public static boolean renderParticle(Object particle) { return LegacyHooks.drawParticle(particle); }

    // The lit pass precedes the regular pass that initializes interpPos.
    // Resolve the camera before projecting the body referenced by effects.
    public static void litParticles(Object manager,Object camera,float partial) {
        net.minecraft.client.particle.ParticleManager particles=(net.minecraft.client.particle.ParticleManager)manager;
        Entity view=(Entity)camera;
        LegacyRuntime runtime=LegacyRuntime.current;
        double x=view.lastTickPosX+(view.posX-view.lastTickPosX)*partial;
        double y=view.lastTickPosY+(view.posY-view.lastTickPosY)*partial;
        double z=view.lastTickPosZ+(view.posZ-view.lastTickPosZ)*partial;
        LegacyView restore=runtime==null ? null : runtime.frames.particleView();
        if (restore==null) {
            particles.renderLitParticles(view,partial);
            return;
        }
        double oldX=Particle.interpPosX, oldY=Particle.interpPosY, oldZ=Particle.interpPosZ;
        try {
            Particle.interpPosX=x;
            Particle.interpPosY=y;
            Particle.interpPosZ=z;
            particles.renderLitParticles(view,partial);
        } finally {
            Particle.interpPosX=oldX;
            Particle.interpPosY=oldY;
            Particle.interpPosZ=oldZ;
            restore.restore();
        }
    }

    public static void spaceUpdated(Object world,Object pos) { LegacySpaceClient.updated(world,pos); }
    public static void spaceAnimate() { LegacySpaceClient.animate(); }
    public static void spaceRender(Object camera,float partial) {
        LegacySpaceClient.render((net.minecraft.client.renderer.culling.ICamera)camera,partial);
    }
    public static double spaceDistance(double distance,double x,double y,double z) {
        return LegacySpaceClient.distance(distance,x,y,z);
    }
    public static double spacePacketDistance(Object eye,double x,double y,double z,Object world,Object player,Object packet) {
        return LegacySpaceClient.packetDistance(eye,x,y,z,world,player,packet);
    }
    public static double spacePacketCoordinate(double value,Object packet,int axis) {
        return LegacySpaceClient.packetCoordinate(value,packet,axis);
    }
    public static void spaceBorn(Object particle) { LegacySpaceClient.born(particle); }

    public static Object feedbackExclusion(Object excluded, Object packet) {
        RuntimeDiagnostics.Hook.FEEDBACK.entered();
        if (excluded == null || !(Features.FEEDBACK_EVENT && packet instanceof SPacketEffect
                || Features.FEEDBACK_SOUND && (packet instanceof SPacketSoundEffect
                || packet instanceof SPacketCustomSound))) return excluded;
        if (LegacyHooks.feedbackExclusion(excluded) != null) return excluded;
        ZoneHeldUse prediction = ZoneItemUse.prediction(excluded);
        if (prediction != null && packet instanceof SPacketSoundEffect) {
            SPacketSoundEffect sound = (SPacketSoundEffect)packet;
            if (prediction.predicted(sound.getCategory(), sound.getSound().getSoundName(),
                    sound.getX(), sound.getY(), sound.getZ())) return excluded;
        } else if (prediction != null && packet instanceof SPacketCustomSound) {
            SPacketCustomSound sound = (SPacketCustomSound)packet;
            if (prediction.predicted(sound.getCategory(), sound.getSoundName(),
                    sound.getX(), sound.getY(), sound.getZ())) return excluded;
        }
        RuntimeDiagnostics.Count.BLOCK_FEEDBACK_ADMITTED.hit();
        return null;
    }
    public static boolean excludesCrackRecipient(int recipientId, int actorId, Object pos) {
        BlockPos p = (BlockPos)pos;
        return LegacyHooks.excludesCrackRecipient(recipientId,actorId,p.getX(),p.getY(),p.getZ());
    }
    static EntityPlayerMP player(Object handler) { return ((NetHandlerPlayServer)handler).player; }

    private static final class CloseWindow {
        static final java.lang.reflect.Field ID = com.nobodiiiii.nexus.bridge.NativeField.find(
            "container close",CPacketCloseWindow.class,"windowId","field_149556_a");
    }

    private static boolean forMenu(Object packet, int id, LegacyInteraction.Target open) {
        if (packet instanceof CPacketClickWindow) return ((CPacketClickWindow)packet).getWindowId() == id;
        if (packet instanceof CPacketEnchantItem) return ((CPacketEnchantItem)packet).getWindowId() == id;
        if (packet instanceof CPacketConfirmTransaction) return ((CPacketConfirmTransaction)packet).getWindowId() == id;
        if (packet instanceof CPacketPlaceRecipe) return ((CPacketPlaceRecipe)packet).func_194318_a() == id;
        if (packet instanceof CPacketCreativeInventoryAction) return open.inventory && open.player.capabilities.isCreativeMode;
        if (packet instanceof CPacketCloseWindow) {
            try { return CloseWindow.ID != null && CloseWindow.ID.getInt(packet) == id; }
            catch (IllegalAccessException failed) {
                com.nobodiiiii.nexus.bridge.NativeField.warn("container close",failed);
                return false;
            }
        }
        return packet instanceof CPacketCustomPayload;
    }

    public static void useKey(int code,boolean down) {
        net.minecraft.client.settings.KeyBinding.setKeyBindState(code,down);
        if (!down && code==net.minecraft.client.Minecraft.getMinecraft().gameSettings.keyBindUseItem.getKeyCode())
            ZoneHeldUse.releaseKey();
    }

    public static boolean turn(Object value,float x,float y) {
        net.minecraft.client.entity.EntityPlayerSP actor=(net.minecraft.client.entity.EntityPlayerSP)value;
        return !ZoneHeldUse.turn(x,-y,()->{
            net.minecraft.client.Minecraft mc=net.minecraft.client.Minecraft.getMinecraft();
            if (mc.player==actor && mc.currentScreen==null && org.lwjgl.opengl.Display.isActive()) actor.turn(x,y);
        });
    }

    public static int wheel(int delta) {
        return delta!=0 && ZoneHeldUse.scroll(0,delta/120.0) ? 0 : delta;
    }

    public static Object useAir(Object owner,Object actor,Object access,Object item,Object slot) {
        PlayerInteractionManager manager=(PlayerInteractionManager)owner;
        EntityPlayer player=(EntityPlayer)actor;
        World level=(World)access;
        ItemStack stack=(ItemStack)item;
        EnumHand hand=(EnumHand)slot;
        LegacyWorld world=LegacyHooks.integrated();
        LegacyInteraction.Target open=world==null ? null : world.interactions.target();
        if (open==null || open.input==null || !world.interactions.acting() || player!=open.player || level!=world.level)
            return manager.processRightClick(player,level,stack,hand);
        boolean off=hand==EnumHand.OFF_HAND;
        if (open.use.split(off)) {
            world.interactions.resume(open,off,com.nobodiiiii.nexus.zone.ZoneUse.Stage.AIR);
            return EnumActionResult.PASS;
        }
        EnumActionResult result=manager.processRightClick(player,level,stack,hand);
        if (result==EnumActionResult.SUCCESS) {
            open.acted=true;
            open.input.stopHands();
        }
        return result;
    }

    public static Object useOn(Object owner,Object actor,Object access,Object item,Object slot,Object at,Object facing,
                               float x,float y,float z) {
        PlayerInteractionManager manager=(PlayerInteractionManager)owner;
        EntityPlayer player=(EntityPlayer)actor;
        World level=(World)access;
        ItemStack stack=(ItemStack)item;
        EnumHand hand=(EnumHand)slot;
        BlockPos pos=(BlockPos)at;
        EnumFacing face=(EnumFacing)facing;
        LegacyWorld world=LegacyHooks.integrated();
        LegacyInteraction.Target open=world==null ? null : world.interactions.target();
        if (open==null || open.input==null || !world.interactions.acting() || player!=open.player
                || level!=world.level || !pos.equals(LegacyBlockAccess.position(open.hit.position)))
            return manager.processRightClickBlock(player,level,stack,hand,pos,face,x,y,z);
        LegacyHeldUse input=open.input;
        boolean off=hand==EnumHand.OFF_HAND;
        Boolean split=open.use.split(off) ? Boolean.valueOf(off) : null;
        EnumActionResult result;
        if (!open.use.capture(off)) {
            java.util.Optional<EnumActionResult> used=LegacyActions.useOn(manager,player,level,stack,hand,pos,face,x,y,z,split,input);
            if (!used.isPresent()) {
                if (!stack.isEmpty() && player.getHeldItem(hand)==stack)
                    world.interactions.resume(open,off,com.nobodiiiii.nexus.zone.ZoneUse.Stage.USE_ON);
                else input.stopHands();
                return EnumActionResult.PASS;
            }
            result=used.get();
        } else {
            ZonePlacementLease.Invocation<EnumActionResult> call=new ZonePlacementLease.Invocation<>(
                ()->LegacyActions.useOn(manager,player,level,stack,hand,pos,face,x,y,z,null,input).get(),
                value->value==EnumActionResult.SUCCESS,world.box.cells::hasWrites);
            try {
                if (!world.interactions.place(open,off,call)) return EnumActionResult.FAIL;
                result=call.result;
            } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }
        if (result==EnumActionResult.SUCCESS) input.stopHands();
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_SERVER.hit();
        open.acted|=result==EnumActionResult.SUCCESS;
        return result;
    }

    /** Keep a packet tied to the actual container that was open when the connection received it. */
    @SuppressWarnings("unchecked")
    public static boolean packet(Object handler, Object packet) {
        LegacyWorld world = LegacyHooks.integrated();
        if (world == null) return true;
        LegacyInteraction.Target open = world.interactions.target();
        LegacyHeldUse input=open==null ? null : open.input;
        if (input!=null && open.player==player(handler) && input.bound() && input.accepts(packet)
                && open.player.connection==handler && open.player.connection.netManager.isLocalChannel()) {
            if (Thread.currentThread()==world.thread) return world.interactions.acting();
            CPacketCustomPayload custom=packet instanceof CPacketCustomPayload ? (CPacketCustomPayload)packet : null;
            if (custom!=null) custom.getBufferData().retain();
            Cancellable task=new Cancellable() {
                @Override public void run() {
                    try {
                        if (open.input==input && input.bound() && world.resident()==open.player && open.player.connection==handler)
                            world.interactions.handleUse(open,packet,()->{
                                if (custom!=null) open.player.connection.processCustomPayload(custom);
                                else ((net.minecraft.network.Packet<NetHandlerPlayServer>)packet).processPacket(open.player.connection);
                            });
                    } finally { discard(); }
                }
                @Override public void discard() { if (custom!=null) custom.getBufferData().release(); }
            };
            // Use the same native FIFO as a preceding custom payload's addScheduledTask.
            input.packets.submit(task);
            return false;
        }
        if (packet instanceof CPacketPlayerTryUseItemOnBlock || packet instanceof CPacketPlayerTryUseItem
                || packet instanceof CPacketPlayerDigging || packet instanceof net.minecraft.network.play.client.CPacketHeldItemChange)
            return LegacyHooks.packet(handler,false);
        if (!LegacyHooks.packet(handler,true)) return false;
        if (open == null || open.player != player(handler)) return true;
        net.minecraft.inventory.Container menu = open.menu;
        if (menu == null || open.player.openContainer != menu || !forMenu(packet,menu.windowId,open)) return false;
        // The scheduled packet re-enters here on the server thread after handleMenu revalidation.
        if (Thread.currentThread() == world.thread) return true;
        NetHandlerPlayServer connection = (NetHandlerPlayServer)handler;
        CPacketCustomPayload payload = packet instanceof CPacketCustomPayload ? (CPacketCustomPayload)packet : null;
        // CPacketCustomPayload.processPacket releases its own reference when this hook returns.
        // Hold exactly one reference until the scheduled dispatch or stale-packet rejection.
        if (payload != null) payload.getBufferData().retain();
        try {
            world.level.addScheduledTask(() -> {
                try {
                    if (world.serving() && world.resident() == open.player && open.player.connection == connection)
                        world.interactions.handleMenu(open, menu, () -> {
                            if (payload != null) connection.processCustomPayload(payload);
                            else ((net.minecraft.network.Packet<NetHandlerPlayServer>)packet).processPacket(connection);
                        });
                } finally { if (payload != null) payload.getBufferData().release(); }
            });
        } catch (RuntimeException failed) {
            if (payload != null) payload.getBufferData().release();
            throw failed;
        }
        return false;
    }
    static boolean movementCommand(Object packet) {
        switch (((net.minecraft.network.play.client.CPacketEntityAction)packet).getAction()) {
            case START_SNEAKING: case STOP_SNEAKING: case START_SPRINTING: case STOP_SPRINTING: return true;
            default: return false;
        }
    }
    static void updateMining(EntityPlayerMP player) { player.interactionManager.updateBlockRemoving(); }

    public static void beforeLayer(Object layer) {
        if (layer == BlockRenderLayer.TRANSLUCENT) LegacyHooks.translucent();
    }

    public static void afterLayer(Object layer) {
        if (layer == BlockRenderLayer.SOLID) LegacyHooks.solidTerrain();
        else if (layer == BlockRenderLayer.TRANSLUCENT) LegacyHooks.afterTranslucent();
        else if (layer == BlockRenderLayer.CUTOUT || layer == BlockRenderLayer.CUTOUT_MIPPED)
            LegacyHooks.cutoutTerrain(layer == BlockRenderLayer.CUTOUT_MIPPED);
    }

    public static void meshPass(int count, Object layer) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (layer == BlockRenderLayer.SOLID && runtime != null) runtime.frames.meshPass(count);
    }

    public static void mesh(Object source, Object compiled, Object layer) {
        if (layer != BlockRenderLayer.SOLID) return;
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null || !runtime.frames.meshRead() || compiled != CompiledChunk.DUMMY) return;
        BlockPos p = ((RenderChunk)source).getPosition();
        int x = p.getX() >> 4, y = p.getY() >> 4, z = p.getZ() >> 4;
        if (y < 0 || y >= 16 || !runtime.frames.checkMesh(x,y,z)) return;
        net.minecraft.client.multiplayer.WorldClient level = runtime.mc.world;
        Chunk loaded = level == null ? null : level.getChunkProvider().getLoadedChunk(x,z);
        if (loaded != null) {
            net.minecraft.world.chunk.storage.ExtendedBlockStorage section = loaded.getBlockStorageArray()[y];
            if (section == null || section.isEmpty()) return;
        }
        runtime.frames.missingMesh(x,y,z,loaded != null);
    }

    /** Both the VBO and display-list paths call this before drawing a section. */
    public static void transparentSection(Object section) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null || !runtime.frames.routingSections()) return;
        BlockPos p = ((RenderChunk)section).getPosition();
        runtime.frames.section(p.getX(), p.getY(), p.getZ());
    }

    public static Runnable useSend(Runnable write,Object connection) {
        return LegacyUsePackets.bindSend(write,connection);
    }
    public static boolean queueUse(java.util.Queue<Object> tasks,Object value,Object server) {
        return LegacyUsePackets.enqueue(tasks,value,server);
    }
    public static Object inlineUse(java.util.concurrent.Callable<?> task,Object server) throws Exception {
        return LegacyUsePackets.inline(task,server);
    }
    public static Object pausedTask(java.util.concurrent.FutureTask<?> task,org.apache.logging.log4j.Logger logger) {
        return LegacyUsePackets.run(task,logger);
    }
    public static Object runTask(java.util.concurrent.FutureTask<?> task,org.apache.logging.log4j.Logger logger) {
        ZoneWorld scope=ZoneWorld.beginServerTask();
        try { return LegacyUsePackets.run(task,logger); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    public static boolean blockEvent(Object state,Object world,Object at,int type,int data) {
        ZoneWorld scope=ZoneWorld.beginBlockCallback(world);
        try { return ((IBlockState)state).onBlockEventReceived((World)world,(BlockPos)at,type,data); }
        finally { if (scope!=null) scope.endBlockCallback(); }
    }

    public static boolean write(Object w, Object location) {
        return write(w,location,"NATIVE");
    }

    // Anvil loads TileTicks through scheduleBlockUpdate. Unlike updateBlockTick
    // this method only inserts into the native queue, even while loading.
    public static boolean queueTick(Object world,Object location) {
        LegacyBox box=LegacyHooks.box(world);
        BlockPos pos=(BlockPos)location;
        if (box!=null && box.special() && Thread.currentThread()==box.owner.thread
                && !WorldAccess.draining() && !box.live() && pos.getY()>=0 && pos.getY()<256
                && !box.cells.waitingForReceipt() && box.owns(pos.getX(),pos.getY(),pos.getZ())) {
            BlockBoxManifest.State state=box.manifest().state();
            if (state==BlockBoxManifest.State.ACTIVE || state==BlockBoxManifest.State.DEGRADED) return true;
        }
        return write(world,location);
    }

    static boolean write(Object w,Object location,String operation) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.MUTATION.entered();
        BlockPos p = (BlockPos)location;
        return LegacyHooks.mayWrite(w,p.getX(),p.getY(),p.getZ(),operation);
    }

    public static void changed(Object previous, Object chunk, Object location) {
        BlockPos p = (BlockPos)location;
        if (previous != null) LegacyHooks.changed(((Chunk)chunk).getWorld(),p.getX(),p.getY(),p.getZ());
    }

    // Null refuses just this invocation. A normal native update with no
    // cross-world scope still runs, without allocating a token for every tick.
    private static final Object UNSCOPED = new Object();

    public static Object tile(Object tickable, Object level) {
        if (((World)level).isRemote) return UNSCOPED;
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.TILE_TICK.entered();
        if (!(tickable instanceof TileEntity)) {
            if (LegacyHooks.box(level) != null)
                throw new IllegalStateException("Missing block position for a native tile update");
            return UNSCOPED;
        }
        return machine(level,((TileEntity)tickable).getPos());
    }

    public static boolean keepScheduled(Object level,Object tick,Object indexed,Object sorted) {
        BlockPos p = ((net.minecraft.world.NextTickListEntry)tick).position;
        return LegacyHooks.retainTick(level,p.getX(),p.getY(),p.getZ(),tick,indexed,sorted);
    }

    public static Object scheduled(Object world, Object pos) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_TICK.entered();
        return machine(world,(BlockPos)pos);
    }

    private static Object machine(Object world, BlockPos p) {
        if (!LegacyHooks.simulate(world,p.getX(),p.getY(),p.getZ())) return null;
        ZoneWorld scope = ZoneWorld.enterMachine(world);
        return scope == null ? UNSCOPED : scope;
    }

    public static void endMachine(Object scope) {
        if (scope != UNSCOPED) ZoneWorld.exitMachine((ZoneWorld)scope);
    }

    public static Object random(Object world, Object pos) {
        BlockPos p = (BlockPos)pos;
        if (!LegacyHooks.simulate(world,p.getX(),p.getY(),p.getZ())) return null;
        ZoneWorld scope=ZoneWorld.beginRandom(world);
        return scope == null ? UNSCOPED : scope;
    }

    public static void endRandom(Object scope) {
        if (scope != UNSCOPED) ((ZoneWorld)scope).endRandom();
    }
}
