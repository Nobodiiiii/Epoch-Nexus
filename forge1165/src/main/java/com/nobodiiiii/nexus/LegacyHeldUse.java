package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.player.ClientPlayerEntity;
import net.minecraft.client.gui.screen.IngameMenuScreen;
import net.minecraft.client.gui.screen.MainMenuScreen;
import net.minecraft.client.gui.screen.inventory.ContainerScreen;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.LivingEntity;
import net.minecraft.network.play.client.*;
import net.minecraft.util.math.BlockRayTraceResult;
import net.minecraft.client.util.InputMappings;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.vector.Vector3d;

/** Native Forge use with the same held bit, ray and play channel as a local click. */
final class LegacyHeldUse extends ZoneHeldUse {
    private static boolean dispatching;
    private final LegacyWorld world;
    private final LegacyInteraction.Target open;
    final LegacyUsePackets packets;
    private final Minecraft mc;
    private ClientPlayerEntity player;
    final ZonePlayerMotion previous;
    private ZonePlayerMotion localMotion;
    private Runnable restoreView;
    private float nativeEyeHeight, appliedEyeHeight;
    private final int mode,selected;
    volatile LegacyPick hit;

    LegacyHeldUse(LegacyWorld world,LegacyInteraction.Target open,long pressSequence,View view) {
        super(open.id,open.epoch,pressSequence);
        this.world=world;
        this.open=open;
        packets=new LegacyUsePackets(world,this,open);
        this.view=view;
        plan(open.use);
        previous=LegacyAvatar.motion(open.player);
        mode=LegacyPlayers.mode(open.player);
        selected=open.player.inventory.selected;
        hit=open.hit;
        mc=world.runtime.mc;
    }

    private static final class Methods {
        static final ZoneUseMethod CLICK=new ZoneUseMethod(Minecraft.class,"startUseItem","func_147121_ag");
        static final ZoneUseMethod UPDATE=new ZoneUseMethod(LivingEntity.class,"updatingUsingItem","func_184608_ct");
        static final boolean BOUND=java.util.Arrays.stream(net.minecraft.network.play.ServerPlayNetHandler.class.getDeclaredMethods())
            .anyMatch(method->method.isAnnotationPresent(ZoneItemUse.Bound.class));
        static final boolean PREDICTION=predictionBound(net.minecraft.client.multiplayer.PlayerController.class);
    }

    void attach() {
        if (!Methods.BOUND || !LegacyActions.ItemHook.BOUND)
            throw new IllegalStateException("Missing native server use listener or item dispatch");
        if (!Methods.PREDICTION) throw new IllegalStateException("Missing native client block or air prediction hook");
        net.minecraft.network.NetworkManager server=open.player.connection.connection;
        if (!server.isMemoryConnection()) throw new IllegalStateException("Expected an integrated play channel");
        packets.bindServer();
        start(server.channel().eventLoop(),()->{
            if (mc.getConnection()==null || !mc.getConnection().getConnection().isMemoryConnection())
                throw new IllegalStateException("Missing local play channel");
            packets.bindClient(mc.getConnection().getConnection());
            return mc.getConnection().getConnection().channel().eventLoop();
        });
    }

    @Override boolean prepared() {
        return mc.player!=null && mc.level!=null && mc.gameMode!=null && mc.screen==null
            && mc.gameMode.getPlayerMode().getId()==mode && mc.player.inventory.selected==selected && !mc.player.isSpectator();
    }

    @Override boolean bound() {
        return world.interactions.target()==open && open.input==this && !open.closing && open.menu==null;
    }
    @Override boolean afterPackets(Runnable work) {
        return world.serving() && world.input(work);
    }
    @Override boolean settleTasks() { return packets.settle(); }
    @Override boolean executingInput() { return packets.executing(); }

    static boolean dispatching() { return dispatching; }
    static boolean isBlockPacket(Object packet) { return packet instanceof CPlayerTryUseItemOnBlockPacket; }
    static boolean isSlotPacket(Object packet) { return packet instanceof CHeldItemChangePacket; }

    @Override void press() {
        player=mc.player;
        localMotion=LegacyAvatar.motion(player);
        restoreView=captureView();
        update();
        KeyBinding use=mc.options.keyUse;
        if (use.isUnbound()) throw new IllegalStateException("Native use key is unbound");
        InputMappings.Input key=use.getKey();
        KeyBinding.set(key,true);
        KeyBinding.click(key);
        if (use.consumeClick()) repeat();
    }

    @Override void repeat() {
        LegacyPick block=hit;
        if (block==null || !mc.options.keyUse.isDown() || mc.player!=player
                || mc.screen!=null || player.isUsingItem()) return;
        // A repeated edge may arrive after the pose update, before the next client tick.
        applyView();
        BlockRayTraceResult last=LegacyActions.ray(block);
        mc.hitResult=last;
        dispatching=true;
        try { issue(player,last,() -> packets.send(()->Methods.CLICK.invoke(mc))); } finally { dispatching=false; }
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_CLIENT.hit();
    }

    @Override void release() {
        if (mc.player!=player) return;
        InputMappings.Input key=mc.options.keyUse.getKey();
        KeyBinding.set(key,false);
        if (hasScreen()) LegacyScreenEvents.releaseUse(mc,key);
        if (player.isUsingItem() && mc.gameMode!=null) mc.gameMode.releaseUsingItem(player);
    }

    @Override void move(double x,double y) {
        player.turn(x,y);
        passedTurn();
    }

    @Override void wheel(double x,double y) {
        int before=player.inventory.selected;
        if (y!=0) player.inventory.swapPaint(y);
        selected(before,player.inventory.selected);
    }

    static void motion(PlayerEntity p,ZonePlayerMotion state) {
        p.setOnGround(state.has(ZonePlayerMotion.ON_GROUND));
        p.setSprinting(state.has(ZonePlayerMotion.SPRINTING));
        p.setShiftKeyDown(state.has(ZonePlayerMotion.SHIFT));
        p.abilities.flying=p.abilities.mayfly && state.has(ZonePlayerMotion.FLYING);
        p.fallDistance=state.fall;
        p.setDeltaMovement(state.vx,state.vy,state.vz);
    }

    static final class Eye {
        static final java.lang.reflect.Field HEIGHT=com.nobodiiiii.nexus.bridge.NativeField.find("native eye height",
            net.minecraft.entity.Entity.class,"eyeHeight","field_213326_aJ");
        static void set(ClientPlayerEntity player,float height) {
            try { HEIGHT.setFloat(player,height); }
            catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot apply native eye height",failure); }
        }
    }
    private Runnable captureView() {
        LegacyView prior=new LegacyView(player);
        Vector3d position=player.position();
        float head=player.yHeadRot, previousHead=player.yHeadRotO;
        nativeEyeHeight=player.getEyeHeight();
        net.minecraft.util.MovementInput keys=player.input;
        boolean up=keys.up, down=keys.down, left=keys.left, right=keys.right;
        boolean jump=keys.jumping, sneak=keys.shiftKeyDown, shift=mc.options.keyShift.isDown();
        float forward=keys.forwardImpulse, strafe=keys.leftImpulse;
        RayTraceResult cursor=mc.hitResult;
        return () -> {
            player.setPos(position.x,position.y,position.z);
            prior.restore();
            player.yHeadRot=head;
            player.yHeadRotO=previousHead;
            Eye.set(player,nativeEyeHeight);
            keys.up=up; keys.down=down; keys.left=left; keys.right=right;
            keys.jumping=jump; keys.shiftKeyDown=sneak; keys.forwardImpulse=forward; keys.leftImpulse=strafe;
            LegacyRuntime.setMovement(mc.options.keyShift,shift);
            mc.hitResult=cursor;
        };
    }

    private void applyView() {
        if (mc.player!=player || mc.level==null) throw new IllegalStateException("Borrowed client player changed");
        View state=view;
        com.nobodiiiii.nexus.zone.ZoneUse.Ray ray=state.ray();
        player.setPos(ray.origin().x(),ray.origin().y(),ray.origin().z());
        player.xo=player.xOld=player.getX();
        player.yo=player.yOld=player.getY();
        player.zo=player.zOld=player.getZ();
        player.yRot=player.yRotO=player.yHeadRot=player.yHeadRotO=ray.yaw();
        player.xRot=player.xRotO=ray.pitch();
        motion(player,state.motion());
        int keys=state.movement();
        player.input.up=(keys&1)!=0;
        player.input.down=(keys&2)!=0;
        player.input.left=(keys&4)!=0;
        player.input.right=(keys&8)!=0;
        player.input.forwardImpulse=(keys&1)!=0 ? 1 : (keys&2)!=0 ? -1 : 0;
        player.input.leftImpulse=(keys&4)!=0 ? 1 : (keys&8)!=0 ? -1 : 0;
        player.input.jumping=(keys&16)!=0;
        player.input.shiftKeyDown=state.secondary();
        LegacyRuntime.setMovement(mc.options.keyShift,state.secondary());
        appliedEyeHeight=(float)(ray.eye().y()-ray.origin().y());
        Eye.set(player,appliedEyeHeight);
    }

    @Override void update() {
        applyView();
        // The observer's ClientPlayerEntity.tick is fenced. Advance the active hand only.
        if (player.isUsingItem() && !LegacyHooks.clientActive()) Methods.UPDATE.invoke(player);
    }

    @Override boolean hasScreen() {
        return mc.screen!=null && !(mc.screen instanceof ContainerScreen)
            && !(mc.screen instanceof IngameMenuScreen || mc.screen instanceof MainMenuScreen || mc.screen instanceof LegacyPanel);
    }

    @Override void clear() {
        if (mc.player!=player || player==null) return;
        LegacyRuntime.setMovement(mc.options.keyUse,false);
        LegacyRuntime.setMovement(mc.options.keyShift,false);
        if (player.isUsingItem()) player.stopUsingItem();
        if (player.getEyeHeight()==appliedEyeHeight) Eye.set(player,nativeEyeHeight);
        if (localMotion!=null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) {
            motion(player,localMotion);
            restoreView.run();
        }
    }

    void tickItem() { if (open.player.isUsingItem()) Methods.UPDATE.invoke(open.player); }

    boolean accepts(Object packet) {
        if (!admitted()) return false;
        if (packet instanceof CPlayerTryUseItemOnBlockPacket) {
            BlockRayTraceResult result=((CPlayerTryUseItemOnBlockPacket)packet).getHitResult();
            LegacyPick block=hit;
            return block!=null && result.getBlockPos().asLong()==block.position
                && result.getDirection().ordinal()==block.face.ordinal()
                && Math.abs(result.getLocation().x-block.point.x())<.001
                && Math.abs(result.getLocation().y-block.point.y())<.001
                && Math.abs(result.getLocation().z-block.point.z())<.001;
        }
        return packet instanceof CPlayerTryUseItemPacket || packet instanceof CCustomPayloadPacket
            || packet instanceof CHeldItemChangePacket && selected(((CHeldItemChangePacket)packet).getSlot())
            || packet instanceof CPlayerDiggingPacket && ((CPlayerDiggingPacket)packet).getAction()==CPlayerDiggingPacket.Action.RELEASE_USE_ITEM;
    }

    boolean consume(Object packet) {
        if (packet instanceof CPlayerTryUseItemOnBlockPacket)
            return consumeHand(((CPlayerTryUseItemOnBlockPacket)packet).getHand(),true);
        if (packet instanceof CPlayerTryUseItemPacket)
            return consumeHand(((CPlayerTryUseItemPacket)packet).getHand(),false);
        return true;
    }
}
