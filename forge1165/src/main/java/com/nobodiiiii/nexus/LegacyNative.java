package com.nobodiiiii.nexus;

import com.mojang.blaze3d.matrix.MatrixStack;
import com.mojang.blaze3d.vertex.IVertexBuilder;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.*;
import net.minecraft.block.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.network.play.ServerPlayNetHandler;
import net.minecraft.network.play.client.*;
import net.minecraft.server.management.PlayerInteractionManager;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Hand;
import net.minecraft.util.ActionResultType;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import net.minecraft.tileentity.*;
import net.minecraft.util.math.*;
import net.minecraft.util.math.vector.*;
import net.minecraft.world.World;
import net.minecraft.world.IBlockDisplayReader;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.server.ServerWorld;
import net.minecraftforge.fml.common.ObfuscationReflectionHelper;
import org.lwjgl.BufferUtils;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.util.Random;

/** 1.16.5 call sites. Ownership, lending and frame lifetimes belong to the shared Java 8 runtime. */
public final class LegacyNative {
    private LegacyNative() {}

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target(java.lang.annotation.ElementType.METHOD)
    public @interface Bound {}

    private static boolean bound(Class<?> type) {
        return java.util.Arrays.stream(type.getDeclaredMethods()).anyMatch(method -> method.isAnnotationPresent(Bound.class));
    }
    static void requireTickHooks(Class<?> world, Class<?> server) {
        if (!bound(world) || !bound(server) || !bound(net.minecraft.world.server.ServerTickList.class))
            throw new IllegalStateException("Missing Forge 1.16.5 world or scheduled tick hooks");
    }
    private static final class Renderer {
        static final boolean BOUND = bound(net.minecraft.client.renderer.WorldRenderer.class);
    }
    static String drawFailure() {
        return Renderer.BOUND ? null : "Missing Forge 1.16.5 world render hook";
    }

    private static final ZoneModelBuffer BUFFER = new ZoneModelBuffer(BufferBuilder.class,
        "field_179001_a", "field_227824_l_", "field_179011_q");

    public static boolean emitBlock(BlockRendererDispatcher renderer, BlockState state, BlockPos pos,
                                    IBlockDisplayReader region, MatrixStack pose, IVertexBuilder out, boolean cull,
                                    Random random, net.minecraftforge.client.model.data.IModelData model) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        ZoneModelGeometry layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : BUFFER.start(out, DefaultVertexFormats.BLOCK);
        boolean rendered = renderer.renderModel(state, pos, region, pose, out, cull, random, model);
        if (start >= 0) finish(layout, x,y,z, state, out, start, false);
        return rendered;
    }

    public static boolean emitFluid(BlockRendererDispatcher renderer, BlockPos pos, IBlockDisplayReader region,
                                    IVertexBuilder out, FluidState fluid) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        ZoneModelGeometry layout = ZoneModelGeometry.watch(x,y,z);
        int start = layout == null ? -1 : BUFFER.start(out, DefaultVertexFormats.BLOCK);
        BlockState state = start >= 0 ? region.getBlockState(pos) : null;
        boolean rendered = renderer.renderLiquid(pos, LegacyFluidView.forMeshing(region,pos), out, fluid);
        if (start >= 0) finish(layout, x,y,z, state, out, start, true);
        return rendered;
    }

    private static void finish(ZoneModelGeometry layout, int x, int y, int z, BlockState state, IVertexBuilder out,
                               int start, boolean fluid) {
        RenderType type = net.minecraftforge.client.MinecraftForgeClient.getRenderLayer();
        int layer = type == RenderType.translucent() ? 4 : type == RenderType.tripwire() ? 5
            : type == RenderType.cutout() ? 1 : type == RenderType.cutoutMipped() ? 2 : 0;
        if (fluid) layer = layer >= ZoneModelGeometry.TRANSLUCENT ? 6 : 3;
        BUFFER.finish(layout, x,y,z, state, layer, out,
            DefaultVertexFormats.BLOCK, DefaultVertexFormats.BLOCK.getVertexSize(), start);
    }

    static ServerPlayerEntity player(Object handler) { return ((ServerPlayNetHandler)handler).player; }
    private static final class CloseWindow {
        static final java.lang.reflect.Field ID = com.nobodiiiii.nexus.bridge.NativeField.find(
            "container close",CCloseWindowPacket.class,"containerId","field_149556_a");
    }

    private static boolean forMenu(Object packet, int id, LegacyInteraction.Target open) {
        if (packet instanceof CClickWindowPacket) return ((CClickWindowPacket)packet).getContainerId() == id;
        if (packet instanceof CEnchantItemPacket) return ((CEnchantItemPacket)packet).getContainerId() == id;
        if (packet instanceof CConfirmTransactionPacket) return ((CConfirmTransactionPacket)packet).getContainerId() == id;
        if (packet instanceof CPlaceRecipePacket) return ((CPlaceRecipePacket)packet).getContainerId() == id;
        if (packet instanceof CCreativeInventoryActionPacket) return open.inventory && open.player.abilities.instabuild;
        if (packet instanceof CCloseWindowPacket) {
            try { return CloseWindow.ID != null && CloseWindow.ID.getInt(packet) == id; }
            catch (IllegalAccessException failed) {
                com.nobodiiiii.nexus.bridge.NativeField.warn("container close",failed);
                return false;
            }
        }
        return packet instanceof CCustomPayloadPacket;
    }

    public static void useKey(Object value,boolean down) {
        net.minecraft.client.util.InputMappings.Input key=(net.minecraft.client.util.InputMappings.Input)value;
        net.minecraft.client.settings.KeyBinding.set(key,down);
        if (!down && key.equals(Minecraft.getInstance().options.keyUse.getKey())) ZoneHeldUse.releaseKey();
    }

    public static void turn(Object value,double x,double y) {
        net.minecraft.client.entity.player.ClientPlayerEntity actor=(net.minecraft.client.entity.player.ClientPlayerEntity)value;
        if (!ZoneHeldUse.turn(x,y,()->{
            Minecraft mc=Minecraft.getInstance();
            if (mc.player==actor && mc.screen==null && mc.isWindowActive()) actor.turn(x,y);
        })) actor.turn(x,y);
    }

    public static double wheel(double delta) {
        return delta!=0 && ZoneHeldUse.scroll(0,delta) ? 0 : delta;
    }

    public static Runnable useSend(Runnable write,Object connection) { return LegacyUsePackets.bindSend(write,connection); }
    public static Runnable useTask(Runnable work,Object listener) { return LegacyUsePackets.bindTask(work,listener); }

    public static ActionResultType useAir(PlayerInteractionManager manager,ServerPlayerEntity player,World level,
                                          ItemStack stack,Hand hand) {
        LegacyWorld world=LegacyHooks.integrated();
        LegacyInteraction.Target open=world==null ? null : world.interactions.target();
        if (open==null || open.input==null || !world.interactions.acting() || player!=open.player || level!=world.level)
            return manager.useItem(player,level,stack,hand);
        boolean off=hand==Hand.OFF_HAND;
        if (open.use.split(off)) {
            world.interactions.resume(open,off,com.nobodiiiii.nexus.zone.ZoneUse.Stage.AIR);
            return ActionResultType.PASS;
        }
        ActionResultType result=manager.useItem(player,level,stack,hand);
        if (result.consumesAction()) {
            open.acted=true;
            open.input.stopHands();
        }
        return result;
    }

    public static ActionResultType useOn(PlayerInteractionManager manager,ServerPlayerEntity player,World level,
                                         ItemStack stack,Hand hand,BlockRayTraceResult hit) {
        BlockPos pos=hit.getBlockPos();
        LegacyWorld world=LegacyHooks.integrated();
        LegacyInteraction.Target open=world==null ? null : world.interactions.target();
        if (open==null || open.input==null || !world.interactions.acting() || player!=open.player
                || level!=world.level || !pos.equals(LegacyBlockAccess.position(open.hit.position)))
            return manager.useItemOn(player,level,stack,hand,hit);
        LegacyHeldUse input=open.input;
        boolean off=hand==Hand.OFF_HAND;
        Boolean split=open.use.split(off) ? Boolean.valueOf(off) : null;
        ActionResultType result;
        if (!open.use.capture(off)) {
            java.util.Optional<ActionResultType> used=LegacyActions.useOn(manager,player,level,stack,hand,hit,split,input);
            if (!used.isPresent()) {
                if (!stack.isEmpty() && player.getItemInHand(hand)==stack)
                    world.interactions.resume(open,off,com.nobodiiiii.nexus.zone.ZoneUse.Stage.USE_ON);
                else input.stopHands();
                return ActionResultType.PASS;
            }
            result=used.get();
        } else {
            ZonePlacementLease.Invocation<ActionResultType> call=new ZonePlacementLease.Invocation<>(
                ()->LegacyActions.useOn(manager,player,level,stack,hand,hit,null,input).get(),
                value->value.consumesAction(),world.box.cells::hasWrites);
            try {
                if (!world.interactions.place(open,off,call)) return ActionResultType.FAIL;
                result=call.result;
            } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }
        if (result.consumesAction()) input.stopHands();
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_SERVER.hit();
        open.acted|=result.consumesAction();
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
                && open.player.connection==handler && open.player.connection.connection.isMemoryConnection()) {
            if (Thread.currentThread()==world.thread) return world.interactions.acting();
            CCustomPayloadPacket custom=packet instanceof CCustomPayloadPacket ? (CCustomPayloadPacket)packet : null;
            if (custom!=null) custom.getInternalData().retain();
            Cancellable task=new Cancellable() {
                @Override public void run() {
                    try {
                        if (open.input==input && input.bound() && world.resident()==open.player && open.player.connection==handler)
                            world.interactions.handleUse(open,packet,()->{
                                if (custom!=null) open.player.connection.handleCustomPayload(custom);
                                else ((net.minecraft.network.IPacket<ServerPlayNetHandler>)packet).handle(open.player.connection);
                            });
                    } finally { discard(); }
                }
                @Override public void discard() { if (custom!=null) custom.getInternalData().release(); }
            };
            // Use the same native FIFO as a preceding custom payload's addScheduledTask.
            input.packets.submit(task);
            return false;
        }
        if (packet instanceof CPlayerTryUseItemOnBlockPacket || packet instanceof CPlayerTryUseItemPacket
                || packet instanceof CPlayerDiggingPacket || packet instanceof CHeldItemChangePacket)
            return LegacyHooks.packet(handler,false);
        if (!LegacyHooks.packet(handler,true)) return false;
        if (open == null || open.player != player(handler)) return true;
        net.minecraft.inventory.container.Container menu = open.menu;
        if (menu == null || open.player.containerMenu != menu || !forMenu(packet,menu.containerId,open)) return false;
        // The scheduled packet re-enters here on the server thread after handleMenu revalidation.
        if (Thread.currentThread() == world.thread) return true;
        ServerPlayNetHandler connection = (ServerPlayNetHandler)handler;
        CCustomPayloadPacket payload = packet instanceof CCustomPayloadPacket ? (CCustomPayloadPacket)packet : null;
        // CCustomPayloadPacket.handle releases its own reference when this hook returns.
        // Hold exactly one reference until the scheduled dispatch or stale-packet rejection.
        if (payload != null) payload.getInternalData().retain();
        try {
            world.server.execute(() -> {
                try {
                    if (world.serving() && world.resident() == open.player && open.player.connection == connection)
                        world.interactions.handleMenu(open, menu, () -> {
                            if (payload != null) connection.handleCustomPayload(payload);
                            else ((net.minecraft.network.IPacket<ServerPlayNetHandler>)packet).handle(connection);
                        });
                } finally { if (payload != null) payload.getInternalData().release(); }
            });
        } catch (RuntimeException failed) {
            if (payload != null) payload.getInternalData().release();
            throw failed;
        }
        return false;
    }
    public static ItemStack pickItem(BlockState state,RayTraceResult target,net.minecraft.world.IBlockReader access,
                                     BlockPos pos,PlayerEntity player) {
        Hook.PICK_ITEM.entered();
        LegacyWorld server=LegacyHooks.integrated();
        if (server!=null && server.box!=null && access instanceof World && target instanceof BlockRayTraceResult
                && !state.isAir() && LegacyTerrainAccess.valid(pos) && !LegacyPickItems.localOwner(server.box,pos,(BlockRayTraceResult)target)
                && (access==server.level && server.thread==Thread.currentThread()
                    || access==server.runtime.mc.level && server.runtime.mc.isSameThread())
                && LegacyTerrainAccess.block(access,pos)==state)
            return LegacyPickItems.block((World)access,pos,true,(BlockRayTraceResult)target,player);
        if (target instanceof LegacyRays.MovingHit && state.getBlock()!=LegacyContent.PROXY)
            target=((LegacyRays.MovingHit)target).local;
        return state.getPickBlock(target,access,pos,player);
    }

    static boolean movementCommand(Object packet) {
        switch (((net.minecraft.network.play.client.CEntityActionPacket)packet).getAction()) {
            case PRESS_SHIFT_KEY: case RELEASE_SHIFT_KEY: case START_SPRINTING: case STOP_SPRINTING: return true;
            default: return false;
        }
    }
    static void updateMining(ServerPlayerEntity player) { player.gameMode.tick(); }
    public static PlayerEntity feedback(PlayerEntity player) {
        Hook.FEEDBACK.entered();
        return (PlayerEntity)LegacyHooks.feedbackExclusion(player);
    }
    public static boolean crack(int recipient, int actor, BlockPos pos) {
        return LegacyHooks.excludesCrackRecipient(recipient,actor,pos.getX(),pos.getY(),pos.getZ());
    }
    public static void drawScreen(net.minecraft.client.gui.screen.Screen screen, MatrixStack poses, int x, int y, float partial) {
        LegacyScreenEvents.draw(screen,poses,x,y,partial);
    }
    public static boolean modifier(boolean original, int bit) { return LegacyScreenEvents.modifier(original,bit); }

    public static void updateDisplay(net.minecraft.client.MainWindow window) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null || !runtime.frames.holdDisplay(runtime.mc.getOverlay() != null)) {
            window.updateDisplay();
            if (runtime != null) runtime.frames.swapped();
            return;
        }
        // Keep flipFrame's event and render queues running without swapping the incomplete buffer.
        org.lwjgl.glfw.GLFW.glfwPollEvents();
        com.mojang.blaze3d.systems.RenderSystem.replayQueue();
        net.minecraft.client.renderer.Tessellator.getInstance().getBuilder().clear();
        org.lwjgl.glfw.GLFW.glfwPollEvents();
    }

    public static boolean placeBlock(Object level, BlockPos pos) {
        return LegacyHooks.placeBlock(level,pos.getX(),pos.getY(),pos.getZ());
    }
    public static boolean write(Object origin, BlockPos pos) {
        Object level = origin instanceof Chunk ? ((Chunk)origin).getLevel() : origin;
        return LegacyHooks.mayWrite(level,pos.getX(),pos.getY(),pos.getZ());
    }
    public static void changed(BlockState previous, Chunk chunk, BlockPos pos) {
        if (previous != null) LegacyHooks.changed(chunk.getLevel(),pos.getX(),pos.getY(),pos.getZ());
    }
    private static boolean simulate(Object level, BlockPos pos) {
        return LegacyHooks.simulate(level,pos.getX(),pos.getY(),pos.getZ());
    }
    public static boolean schedule(Object list, BlockPos pos) {
        LegacyWorld world = LegacyHooks.integrated();
        return world == null || list != world.level.getBlockTicks() && list != world.level.getLiquidTicks()
            || write(world.level,pos);
    }
    // Filter both checks before removing due entries so a temporarily paused world keeps its scheduled work.
    public static boolean ticking(net.minecraft.world.chunk.AbstractChunkProvider source, BlockPos pos) {
        LegacyWorld world = LegacyHooks.integrated();
        return source.isTickingChunk(pos) && (world == null || world.level.getChunkSource() != source || simulate(world.level,pos));
    }
    public static void movePlayer(ServerPlayerEntity player,net.minecraft.entity.MoverType type,Vector3d motion) {
        ZoneWorld state=WorldAccess.zoneObserver() ? null : ZoneWorld.of(player.level);
        Object prior=state==null ? null : state.beginActor(player);
        try { player.move(type,motion); }
        finally {
            if (state!=null) state.endActor(prior);
            if (state!=null && prior==null) ZoneWorld.safePoint();
        }
    }

    public static int companionHurt(Object value,Object source,float amount) {
        if (!(value instanceof ServerPlayerEntity)) return -1;
        ServerPlayerEntity player=(ServerPlayerEntity)value;
        if (LegacyHooks.playerActive(player)) return -1;
        ActorLink link=ZoneWorld.companionLink(player.level,player);
        return link==null ? -1 : NativeDamage.forward(link,(net.minecraft.util.DamageSource)source,amount) ? 1 : 0;
    }

    public static void afterEffectHurt(net.minecraft.entity.LivingEntity entity,net.minecraft.util.DamageSource source,float amount) {
        if (entity instanceof ActorReference) return;
        ZoneWorld state=ZoneWorld.of(entity.level);
        if (state==null || !state.hasRemoteAttachment(entity)) return;
        state.effectHurt(entity,source.getDirectEntity(),source.getEntity(),amount,"",source.getMsgId(),NativeDamage.flags(source),null);
    }

    public static void afterCureItem(Object value,Object stack) {
        if (!(value instanceof net.minecraft.entity.LivingEntity)) return;
        ItemStack item=(ItemStack)stack;
        if (item==null || item.isEmpty()) return;
        net.minecraft.entity.LivingEntity entity=(net.minecraft.entity.LivingEntity)value;
        ZoneWorld state=ZoneWorld.of(entity.level);
        if (state==null || !(entity instanceof ActorReference) && !state.hasRemoteAttachment(entity)) return;
        try {
            String unit=LegacyItems.display(LegacyStacks.copy(item,1)).toString();
            state.effectCure(entity,com.nobodiiiii.nexus.actor.ActorCall.CURE_ITEM,unit,item.getCount());
        } catch (java.io.IOException invalid) {
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_UNAVAILABLE.hit();
        }
    }

    public static ServerWorld[] tickingWorlds(ServerWorld[] original,Object server) {
        return ZoneEntry.waiting(server) ? new ServerWorld[0] : original;
    }
    public static void scheduledBlock(BlockState state,ServerWorld world,BlockPos pos,Random random) {
        Hook.BLOCK_TICK.entered();
        if (!simulate(world,pos)) return;
        ZoneWorld scope=ZoneWorld.enterMachine(world);
        try { state.tick(world,pos,random); }
        finally { ZoneWorld.exitMachine(scope); }
    }
    public static void scheduledFluid(FluidState state,World world,BlockPos pos) {
        Hook.BLOCK_TICK.entered();
        if (!simulate(world,pos)) return;
        ZoneWorld scope=ZoneWorld.enterMachine(world);
        try { state.tick(world,pos); }
        finally { ZoneWorld.exitMachine(scope); }
    }
    public static void tile(ITickableTileEntity tick) {
        Hook.TILE_TICK.entered();
        TileEntity tile = (TileEntity)tick;
        if (!simulate(tile.getLevel(),tile.getBlockPos())) return;
        ZoneWorld state = tile instanceof LegacyProxyTile ? null : ZoneWorld.enterMachine(tile.getLevel());
        try { tick.tick(); }
        finally { ZoneWorld.exitMachine(state); }
    }
    public static void randomBlock(BlockState state, ServerWorld level, BlockPos pos, Random random) {
        if (!simulate(level,pos)) return;
        ZoneWorld scope=ZoneWorld.beginRandom(level);
        try { state.randomTick(level,pos,random); }
        finally { if (scope!=null) scope.endRandom(); }
    }
    public static void randomFluid(FluidState state, World level, BlockPos pos, Random random) {
        if (!simulate(level,pos)) return;
        ZoneWorld scope=ZoneWorld.beginRandom(level);
        try { state.randomTick(level,pos,random); }
        finally { if (scope!=null) scope.endRandom(); }
    }
    public static void rain(net.minecraft.block.Block block, World level, BlockPos pos) {
        if (simulate(level,pos)) block.handleRain(level,pos);
    }

    public static void particles(net.minecraft.client.particle.ParticleManager manager,MatrixStack stack,
            net.minecraft.client.renderer.IRenderTypeBuffer.Impl buffers,net.minecraft.client.renderer.LightTexture light,
            ActiveRenderInfo camera,float partial,net.minecraft.client.renderer.culling.ClippingHelper frustum) {
        LegacyRuntime runtime=LegacyRuntime.current;
        LegacyView restore=runtime==null ? null : runtime.frames.particleView();
        try { manager.renderParticles(stack,buffers,light,camera,partial,frustum); }
        finally { if (restore!=null) restore.restore(); }
    }

    static Vec3 particleOrigin(Object value) {
        Vector3d center = ((Particle)value).getBoundingBox().getCenter();
        return new Vec3(center.x,center.y,center.z);
    }
    public static void particle(Particle value, com.mojang.blaze3d.vertex.IVertexBuilder out,
                                ActiveRenderInfo eye, float partial) {
        if (LegacyHooks.drawParticle(value)) value.render(out,eye,partial);
    }
    private static boolean solidLayer;

    public static void markSolidLayer(RenderType type) { solidLayer = type == RenderType.solid(); }

    public static void afterNativeTerrainLayer() {
        if (!solidLayer) return;
        solidLayer = false;
        LegacyHooks.solidTerrain();
    }

    public static void meshPass(java.util.List<?> visible,RenderType layer) {
        LegacyRuntime runtime=LegacyRuntime.current;
        if (layer==RenderType.solid() && runtime!=null) runtime.frames.meshPass(visible.size());
    }

    public static void mesh(ChunkRenderDispatcher.ChunkRender source,ChunkRenderDispatcher.CompiledChunk compiled,
                            RenderType layer) {
        if (layer!=RenderType.solid()) return;
        LegacyRuntime runtime=LegacyRuntime.current;
        if (runtime==null || !runtime.frames.meshRead() || compiled!=ChunkRenderDispatcher.CompiledChunk.UNCOMPILED) return;
        BlockPos origin=source.getOrigin();
        int x=origin.getX()>>4,y=origin.getY()>>4,z=origin.getZ()>>4;
        if (y<0 || y>=16 || !runtime.frames.checkMesh(x,y,z)) return;
        net.minecraft.client.world.ClientWorld level=runtime.mc.level;
        Chunk loaded=level==null ? null : level.getChunkSource().getChunk(x,z,net.minecraft.world.chunk.ChunkStatus.FULL,false);
        if (loaded!=null) {
            ChunkSection section=loaded.getSections()[y];
            if (section==null || section.isEmpty()) return;
        }
        runtime.frames.missingMesh(x,y,z,loaded!=null);
    }

    public static void transparentSection(BlockPos origin,RenderType layer) {
        LegacyRuntime runtime=LegacyRuntime.current;
        if (layer==RenderType.translucent() && runtime!=null && runtime.frames.routingSections())
            runtime.frames.section(origin.getX(),origin.getY(),origin.getZ());
    }

    public static void beforeLayer(RenderType type) {
        if (type == RenderType.solid()) LegacyHooks.terrainProjection();
        if (type == RenderType.translucent()) {
            LegacyHooks.endActors();
            LegacyHooks.translucent();
        }
    }
    public static void afterLayer(RenderType type) {
        if (type == RenderType.cutoutMipped()) LegacyHooks.cutoutTerrain(true);
        if (type == RenderType.cutout()) {
            LegacyHooks.cutoutTerrain(false);
            LegacyHooks.beginActors();
        }
        if (type == RenderType.translucent()) LegacyHooks.afterTranslucent();
    }

    static final class Camera {
        static final Method POSITION = ObfuscationReflectionHelper.findMethod(ActiveRenderInfo.class,
            "func_216775_b",double.class,double.class,double.class);
        static final FloatBuffer BUFFER = BufferUtils.createFloatBuffer(16);
        static float[] values(Matrix4f matrix) {
            BUFFER.clear();
            matrix.store(BUFFER);
            float[] data = new float[16];
            BUFFER.rewind();
            BUFFER.get(data);
            return data;
        }
        static Matrix4f matrix(float[] values) {
            Matrix4f matrix = new Matrix4f(values);
            matrix.transpose();
            return matrix;
        }
    }
    public static void camera(MatrixStack stack, ActiveRenderInfo eye, Matrix4f projection) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null || !LegacyBindings.inOverworld(runtime.mc) || ZoneRenderSession.frames() == null) return;
        try {
            LegacyFrames frames = runtime.frames;
            MatrixStack.Entry pose = stack.last();
            if (!WorldAccess.zoneObserver()) {
                Vector3d pos = eye.getPosition();
                frames.publish(eye.getEntity(),pos.x,pos.y,pos.z,eye.getYRot(),eye.getXRot(),
                    Camera.values(projection),Camera.values(pose.pose()));
                return;
            }
            CameraFramePacket packet = frames.camera();
            if (packet == null || packet.transform == null) return;
            Camera.POSITION.invoke(eye,packet.position.x,packet.position.y,packet.position.z);
            eye.setAnglesInternal(packet.yaw,packet.pitch);
            projection.set(Camera.matrix(packet.transform.projection()));
            pose.pose().set(Camera.matrix(packet.transform.view()));
            pose.normal().load(new Matrix3f(pose.pose()));
            Minecraft.getInstance().gameRenderer.resetProjectionMatrix(projection);
        } catch (ReflectiveOperationException | RuntimeException failure) { runtime.error("zoneCamera",failure); }
    }
}
