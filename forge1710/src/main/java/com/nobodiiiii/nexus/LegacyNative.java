package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable;
import com.nobodiiiii.nexus.zone.ZoneCameraMath;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.play.client.*;
import net.minecraft.server.management.ItemInWorldManager;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;

import java.util.Random;

public final class LegacyNative {
    private LegacyNative() {}

    // Classic builds can use a different Tessellator on every mesh worker.
    // Observe its input before translation, without assuming a global instance or vertex stride.
    private static final class Model {
        ZoneModelGeometry layout;
        Block block;
        int x, y, z, meta;
        java.nio.ByteBuffer data = java.nio.ByteBuffer.allocate(12 * 16);
    }
    private static final ThreadLocal<Model> MODELS = new ThreadLocal<>();

    public static Object fluidView(Object access) {
        return LegacyFluidView.forMeshing((net.minecraft.world.IBlockAccess)access);
    }

    public static void beginModel(Object renderer, Object block, int x, int y, int z) {
        if (!ZoneModelGeometry.active()) return;
        ZoneModelGeometry layout = ZoneModelGeometry.watch(x,y,z);
        Model model = MODELS.get();
        if (model != null) model.layout = null;
        if (layout == null) return;
        net.minecraft.world.IBlockAccess access = ((net.minecraft.client.renderer.RenderBlocks)renderer).blockAccess;
        if (access == null) return;
        if (model == null) MODELS.set(model = new Model());
        model.meta = access.getBlockMetadata(x,y,z);
        model.block = (Block)block;
        model.x = x;
        model.y = y;
        model.z = z;
        model.data.clear();
        model.layout = layout;
    }

    public static void modelVertex(double x, double y, double z) {
        modelVertex(Tessellator.instance, x, y, z);
    }

    public static void modelVertex(Object tess, double x, double y, double z) {
        if (LegacyAppearance.capturing()) LegacyAppearance.captureVertex(tess, x, y, z);
        if (!ZoneModelGeometry.active()) return;
        Model model = MODELS.get();
        if (model == null || model.layout == null) return;
        if (model.data.remaining() < 12) {
            if (model.data.capacity() >= 12 * 4096) { model.layout = null; return; }
            java.nio.ByteBuffer grown = java.nio.ByteBuffer.allocate(model.data.capacity() * 2);
            model.data.flip();
            model.data = grown.put(model.data);
        }
        model.data.putFloat((float)(x - (model.x & ~15))).putFloat((float)(y - (model.y & ~15)))
            .putFloat((float)(z - (model.z & ~15)));
    }

    public static void endModel() {
        if (!ZoneModelGeometry.active()) return;
        Model model = MODELS.get();
        if (model == null || model.layout == null) return;
        ZoneModelGeometry layout = model.layout;
        model.layout = null;
        int layer = net.minecraftforge.client.ForgeHooksClient.getWorldRenderPass() == 1 || model.block.getRenderBlockPass() == 1
            ? ZoneModelGeometry.TRANSLUCENT : 0;
        int state = (Block.getIdFromBlock(model.block) << 4) | (model.meta & 15);
        layout.emitted(model.x, model.y, model.z, state, layer, model.data, 0, model.data.position(), 12);
        model.block = null;
    }

    public static void mouseInput(Object value) {
        net.minecraft.client.gui.GuiScreen screen=(net.minecraft.client.gui.GuiScreen)value;
        if (!LegacyNexus.InventoryEvents.cursorClick(screen)) screen.handleMouseInput();
    }

    public static void drainInput() {
        for (Runnable work; (work = LegacyBindings.INPUT_TASKS.poll()) != null;) work.run();
    }

    static ZoneCameraMath.Vec3 particleOrigin(Object particle) {
        EntityFX effect = (EntityFX)particle;
        return new ZoneCameraMath.Vec3(effect.posX, effect.posY, effect.posZ);
    }

    public static void renderParticle(Object particle, Object buffer, float partial,
                                      float x, float z, float yz, float xy, float xz) {
        if (LegacyHooks.drawParticle(particle))
            ((EntityFX)particle).renderParticle((Tessellator)buffer, partial, x, z, yz, xy, xz);
    }

    // The lit pass precedes the regular pass that initializes interpPos.
    // Resolve the camera before projecting the body referenced by effects.
    public static void litParticles(Object manager,Object camera,float partial) {
        net.minecraft.client.particle.EffectRenderer particles=(net.minecraft.client.particle.EffectRenderer)manager;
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
        double oldX=EntityFX.interpPosX, oldY=EntityFX.interpPosY, oldZ=EntityFX.interpPosZ;
        try {
            EntityFX.interpPosX=x;
            EntityFX.interpPosY=y;
            EntityFX.interpPosZ=z;
            particles.renderLitParticles(view,partial);
        } finally {
            EntityFX.interpPosX=oldX;
            EntityFX.interpPosY=oldY;
            EntityFX.interpPosZ=oldZ;
            restore.restore();
        }
    }

    public static void unwatch(Object value,Object player) {
        Chunk chunk=(Chunk)value;
        ResidentColumns.watch(chunk.worldObj,player,chunk.xPosition,chunk.zPosition,false);
    }

    public static void spaceUpdated(Object world,int x,int y,int z) { LegacySpaceClient.updated(world,x,y,z); }
    public static void spaceAnimate() { LegacySpaceClient.animate(); }
    public static void spaceRender(Object camera,float partial) {
        LegacySpaceClient.render((net.minecraft.client.renderer.culling.ICamera)camera,partial);
    }
    public static double spaceDistance(double distance,double x,double y,double z) {
        return LegacySpaceClient.distance(distance,x,y,z);
    }
    public static double spacePacketDistance(double distance,Object eye,double x,double y,double z,Object world,Object packet) {
        return LegacySpaceClient.packetDistance(distance,eye,x,y,z,world,packet);
    }
    public static double spacePacketCoordinate(double value,Object packet,int axis) {
        return LegacySpaceClient.packetCoordinate(value,packet,axis);
    }
    public static void spaceBorn(Object particle) { LegacySpaceClient.born(particle); }

    public static Object feedbackExclusion(Object excluded, Object packet) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.FEEDBACK.entered();
        if (excluded==null || !(Features.FEEDBACK_EVENT && packet instanceof net.minecraft.network.play.server.S28PacketEffect
                || Features.FEEDBACK_SOUND && packet instanceof net.minecraft.network.play.server.S29PacketSoundEffect)) return excluded;
        if (LegacyHooks.feedbackExclusion(excluded)!=null) return excluded;
        ZoneHeldUse prediction=ZoneItemUse.prediction(excluded);
        if (prediction!=null && packet instanceof net.minecraft.network.play.server.S29PacketSoundEffect) {
            net.minecraft.network.play.server.S29PacketSoundEffect sound=(net.minecraft.network.play.server.S29PacketSoundEffect)packet;
            if (prediction.predicted(null,new net.minecraft.util.ResourceLocation(sound.func_149212_c()),
                    sound.func_149207_d(),sound.func_149211_e(),sound.func_149210_f())) return excluded;
        }
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_FEEDBACK_ADMITTED.hit();
        return null;
    }
    static EntityPlayerMP player(Object handler) { return ((NetHandlerPlayServer)handler).playerEntity; }

    private static final class CloseWindow {
        static final java.lang.reflect.Field ID = com.nobodiiiii.nexus.bridge.NativeField.find(
            "container close", C0DPacketCloseWindow.class, "field_149556_a");
    }

    private static boolean forMenu(Object packet, int id, LegacyInteraction.Target open) {
        if (packet instanceof C0EPacketClickWindow) return ((C0EPacketClickWindow)packet).func_149548_c() == id;
        if (packet instanceof C11PacketEnchantItem) return ((C11PacketEnchantItem)packet).func_149539_c() == id;
        if (packet instanceof C0FPacketConfirmTransaction) return ((C0FPacketConfirmTransaction)packet).func_149532_c() == id;
        if (packet instanceof C10PacketCreativeInventoryAction) return open.inventory && open.player.capabilities.isCreativeMode;
        if (packet instanceof C0DPacketCloseWindow) {
            try { return CloseWindow.ID != null && CloseWindow.ID.getInt(packet) == id; }
            catch (IllegalAccessException failed) {
                com.nobodiiiii.nexus.bridge.NativeField.warn("container close", failed);
                return false;
            }
        }
        return packet instanceof C17PacketCustomPayload;
    }

    public static void useKey(int code, boolean down) {
        net.minecraft.client.settings.KeyBinding.setKeyBindState(code, down);
        if (!down && code == net.minecraft.client.Minecraft.getMinecraft().gameSettings.keyBindUseItem.getKeyCode())
            ZoneHeldUse.releaseKey();
    }

    public static void turn(Object value, float x, float y) {
        net.minecraft.client.entity.EntityClientPlayerMP actor = (net.minecraft.client.entity.EntityClientPlayerMP)value;
        if (!ZoneHeldUse.turn(x, -y, () -> {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            if (mc.thePlayer == actor && mc.currentScreen == null && org.lwjgl.opengl.Display.isActive()) actor.setAngles(x, y);
        })) actor.setAngles(x, y);
    }

    public static int wheel(int delta) {
        return delta != 0 && ZoneHeldUse.scroll(0, delta / 120.0) ? 0 : delta;
    }

    public static boolean deferPrediction(Object player,Object hit) {
        return ZoneHeldUse.deferPrediction(player,LegacyHeldUse.Hand.MAIN,hit);
    }

    public static void airFallback(boolean active) {
        ZoneHeldUse.airFallback(active ? LegacyHeldUse.Hand.MAIN : null);
    }

    public static void afterNetworkTick(Object handler) {
        LegacyWorld world=LegacyHooks.integrated();
        if (world==null || Thread.currentThread()!=world.thread) return;
        LegacyInteraction.Target open=world.interactions.target();
        if (open!=null && open.input!=null && open.player==player(handler))
            open.input.afterNetworkTick(((NetHandlerPlayServer)handler).netManager);
    }

    public static void beforeItem(Object player,Object stack) {
        ZoneItemUse.beforeItem(player,stack,LegacyHeldUse.Hand.MAIN,null);
    }

    public static boolean useAir(Object owner,Object actor,Object access,Object item) {
        ItemInWorldManager manager=(ItemInWorldManager)owner;
        EntityPlayer player=(EntityPlayer)actor;
        World level=(World)access;
        ItemStack stack=(ItemStack)item;
        LegacyWorld world=LegacyHooks.integrated();
        LegacyInteraction.Target open=world==null ? null : world.interactions.target();
        if (open==null || open.input==null || !world.interactions.acting() || player!=open.player || level!=world.level)
            return manager.tryUseItem(player,level,stack);
        if (open.use.split(false)) {
            world.interactions.resume(open,false,com.nobodiiiii.nexus.zone.ZoneUse.Stage.AIR);
            return false;
        }
        boolean result=manager.tryUseItem(player,level,stack);
        if (result) { open.acted=true; open.input.stopHands(); }
        return result;
    }

    public static boolean useOn(Object owner, Object actor, Object access, Object item,
                                int x, int y, int z, int side, float hx, float hy, float hz) {
        ItemInWorldManager manager = (ItemInWorldManager)owner;
        EntityPlayer player = (EntityPlayer)actor;
        World level = (World)access;
        ItemStack stack = (ItemStack)item;
        LegacyWorld world = LegacyHooks.integrated();
        LegacyInteraction.Target open = world == null ? null : world.interactions.target();
        if (open == null || open.input == null || !world.interactions.acting() || player != open.player
                || level != world.level || ZoneCells.pack(x, y, z) != open.hit.position)
            return manager.activateBlockOrUseItem(player, level, stack, x, y, z, side, hx, hy, hz);
        boolean result;
        LegacyHeldUse input=open.input;
        if (!open.use.capture(false)) {
            java.util.Optional<Boolean> used=LegacyActions.useOn(manager,player,level,stack,x,y,z,side,hx,hy,hz,
                open.use.split(false),input);
            if (!used.isPresent()) {
                if (!LegacyStacks.empty(stack) && player.getHeldItem()==stack)
                    world.interactions.resume(open,false,com.nobodiiiii.nexus.zone.ZoneUse.Stage.USE_ON);
                else input.stopHands();
                return false;
            }
            result=used.get();
        } else {
            ZonePlacementLease.Invocation<Boolean> call=new ZonePlacementLease.Invocation<>(
                () -> LegacyActions.useOn(manager,player,level,stack,x,y,z,side,hx,hy,hz,false,input).get(),
                Boolean::booleanValue,world.box.cells::hasWrites);
            try {
                if (!world.interactions.place(open,false,call)) return false;
                result=call.result;
            } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }
        if (result) input.stopHands();
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_SERVER.hit();
        open.acted |= result;
        return result;
    }

    /** Keep a packet tied to the actual container that was open when the connection received it. */
    public static boolean packet(Object handler, Object packet) {
        LegacyWorld world = LegacyHooks.integrated();
        if (world == null) return true;
        LegacyInteraction.Target open = world.interactions.target();
        LegacyHeldUse input = open == null ? null : open.input;
        if (input != null && open.player == player(handler) && input.bound() && input.accepts(packet)
                && open.player.playerNetServerHandler == handler && open.player.playerNetServerHandler.netManager.isLocalChannel()) {
            if (world.interactions.acting()) return true;
            C17PacketCustomPayload custom = packet instanceof C17PacketCustomPayload ? (C17PacketCustomPayload)packet : null;
            Cancellable task = new Cancellable() {
                @Override public void run() {
                    if (open.input == input && input.bound() && world.resident() == open.player
                            && open.player.playerNetServerHandler == handler)
                        world.interactions.handleUse(open, packet, () -> {
                            if (custom != null) open.player.playerNetServerHandler.processVanilla250Packet(custom);
                            else ((net.minecraft.network.Packet)packet).processPacket(open.player.playerNetServerHandler);
                        });
                }
                @Override public void discard() {}
            };
            if (Thread.currentThread()==world.thread) task.run();
            else world.input(task);
            return false;
        }
        if (packet instanceof C08PacketPlayerBlockPlacement || packet instanceof C07PacketPlayerDigging
                || packet instanceof C09PacketHeldItemChange)
            return LegacyHooks.packet(handler, false);
        if (!LegacyHooks.packet(handler, true)) return false;
        if (open == null || open.player != player(handler)) return true;
        net.minecraft.inventory.Container menu = open.menu;
        if (menu == null || open.player.openContainer != menu || !forMenu(packet, menu.windowId, open)) return false;
        if (Thread.currentThread() == world.thread) return true;
        NetHandlerPlayServer connection = (NetHandlerPlayServer)handler;
        C17PacketCustomPayload payload = packet instanceof C17PacketCustomPayload ? (C17PacketCustomPayload)packet : null;
        world.input(() -> {
            if (world.serving() && world.resident() == open.player && open.player.playerNetServerHandler == connection)
                world.interactions.handleMenu(open, menu, () -> {
                    if (payload != null) connection.processVanilla250Packet(payload);
                    else ((net.minecraft.network.Packet)packet).processPacket(connection);
                });
        });
        return false;
    }

    static boolean movementCommand(Object packet) {
        int action = ((net.minecraft.network.play.client.C0BPacketEntityAction)packet).func_149513_d();
        return action == 1 || action == 2 || action == 4 || action == 5; // Sneak and sprint edges
    }
    static void updateMining(EntityPlayerMP player) { player.theItemInWorldManager.updateBlockRemoving(); }

    public static boolean blockEvent(Object block, Object world, int x, int y, int z, int type, int data) {
        ZoneWorld scope = ZoneWorld.beginBlockCallback(world);
        try { return ((Block)block).onBlockEventReceived((World)world, x, y, z, type, data); }
        finally { if (scope != null) scope.endBlockCallback(); }
    }

    public static void changed(boolean changed, Object value, int x, int y, int z) {
        Chunk c = (Chunk)value;
        if (changed) LegacyHooks.changed(c.worldObj,(c.xPosition << 4)+x,y,(c.zPosition << 4)+z);
    }

    public static void tile(Object value) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.TILE_TICK.entered();
        TileEntity tile = (TileEntity)value;
        if (!(tile instanceof LegacyProxyTile) && !LegacyHooks.simulate(tile.getWorldObj(),tile.xCoord,tile.yCoord,tile.zCoord)) return;
        ZoneWorld state = tile instanceof LegacyProxyTile ? null : ZoneWorld.enterMachine(tile.getWorldObj());
        try { tile.updateEntity(); }
        finally { ZoneWorld.exitMachine(state); }
    }

    // AnvilChunkLoader calls this queue-only API even before the guest is serving reads.
    public static boolean queueTick(Object world,int x,int y,int z) {
        LegacyBox box=LegacyHooks.box(world);
        if (box!=null && box.special() && Thread.currentThread()==box.owner.thread
                && !com.nobodiiiii.nexus.bridge.WorldAccess.draining() && !box.live() && LegacyTerrainAccess.valid(x,y,z)
                && !box.cells.waitingForReceipt() && box.owns(x,y,z)) {
            com.nobodiiiii.nexus.box.BlockBoxManifest.State state=box.manifest().state();
            if (state==com.nobodiiiii.nexus.box.BlockBoxManifest.State.ACTIVE
                    || state==com.nobodiiiii.nexus.box.BlockBoxManifest.State.DEGRADED) return true;
        }
        return LegacyHooks.mayWrite(world,x,y,z);
    }

    public static void keepScheduled(Object level,Object tick,Object indexed,Object sorted) {
        net.minecraft.world.NextTickListEntry update = (net.minecraft.world.NextTickListEntry)tick;
        LegacyHooks.retainTick(level,update.xCoord,update.yCoord,update.zCoord,tick,indexed,sorted);
    }

    public static void scheduled(Object block, Object world, int x, int y, int z, Object random) {
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook.BLOCK_TICK.entered();
        if (!LegacyHooks.simulate(world,x,y,z)) return;
        ZoneWorld scope = ZoneWorld.enterMachine(world);
        try { ((Block)block).updateTick((World)world,x,y,z,(Random)random); }
        finally { ZoneWorld.exitMachine(scope); }
    }

    public static void settings(net.minecraft.world.storage.WorldInfo info,net.minecraft.world.storage.SaveHandler handler) {
        LegacyGeneration.settings(info,handler);
    }
    public static void terrainDirectory(java.io.File root) { LegacyTerrainIndex.register(root); }
    public static void terrainStorage(net.minecraft.world.chunk.storage.IChunkLoader loader,net.minecraft.world.WorldServer world) {
        LegacyTerrainIndex.open(loader,world);
    }
    public static void terrainQueued(AnvilChunkLoader loader,ChunkCoordIntPair pos) {
        LegacyTerrainIndex.queued(loader,pos.chunkXPos,pos.chunkZPos);
    }
    public static void startAnvilWrite(ChunkCoordIntPair pos,AnvilChunkLoader loader) { LegacyAnvil.writing(loader,pos,true); }
    public static void endAnvilWrite(ChunkCoordIntPair pos,AnvilChunkLoader loader) { LegacyAnvil.writing(loader,pos,false); }
    public static void regionOutput(java.io.File file,int x,int z) { LegacyTerrainIndex.output(file,x,z); }
    public static void regionWrite(java.io.File file,int x,int z) { LegacyTerrainIndex.output(file,x,z); }
    public static Chunk generate(IChunkProvider generator,int x,int z,ChunkProviderServer provider) {
        return LegacyGeneration.generate(()->generator.provideChunk(x,z),x,z,provider);
    }
    public static void recreate(IChunkProvider generator,int x,int z,Chunk chunk) {
        if (LegacyGeneration.recreate(chunk)) generator.recreateStructures(x,z);
    }
    public static boolean skipPopulation(Chunk chunk) { return LegacyGeneration.skipPopulation(chunk); }
    public static void endPopulation(Chunk chunk) { LegacyGeneration.endPopulation(chunk); }
    public static Chunk dormantCarrier(long key,World world) { return LegacyGeneration.dormant(key,world); }
    public static void removeCarrier(Object chunk) {
        if (chunk instanceof Chunk) LegacyGeneration.removed((Chunk)chunk);
    }
    public static Chunk loadCarrier(ChunkProviderServer provider,Chunk chunk,NBTTagCompound root) {
        return LegacyGeneration.loaded(provider,chunk,root);
    }
    // The executor returns the stage-1 value even after stage 2 installed its replacement.
    public static Chunk syncCarrier(Chunk read,ChunkProviderServer provider) {
        if (read==null || !LegacyAnvil.wasReplaced(read)) return read;
        Object installed=provider.loadedChunkHashMap.getValueByKey(ChunkCoordIntPair.chunkXZ2Int(read.xPosition,read.zPosition));
        if (!(installed instanceof Chunk) || installed==read)
            throw new IllegalStateException("已交接的区块尚未进入原生加载表 "+read.getChunkCoordIntPair());
        return (Chunk)installed;
    }
    public static void beforeCarrierSave(Chunk chunk,NBTTagCompound level) { LegacyGeneration.beforeSave(chunk,level); }
    public static void saveCarrier(NBTTagCompound root,Chunk chunk) { LegacyGeneration.save(chunk,root); }
    public static void cacheBiome(int slot,int value,Chunk chunk) { LegacyGeneration.cacheBiome(chunk,slot,value); }
}
