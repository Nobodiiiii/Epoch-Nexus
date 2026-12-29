package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.network.play.client.*;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;

/** Native Forge use with the same held bit, ray and play channel as a local click. */
final class LegacyHeldUse extends ZoneHeldUse {
    private static boolean dispatching;
    private final LegacyWorld world;
    private final LegacyInteraction.Target open;
    final LegacyUsePackets packets;
    private final Minecraft mc;
    private EntityPlayerSP player;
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
        selected=open.player.inventory.currentItem;
        hit=open.hit;
        mc=world.runtime.mc;
    }

    private static final class Methods {
        static final ZoneUseMethod CLICK=new ZoneUseMethod(Minecraft.class,"rightClickMouse","func_147121_ag");
        static final ZoneUseMethod UPDATE=new ZoneUseMethod(EntityLivingBase.class,"updateActiveHand","func_184608_ct");
        static final boolean BOUND=java.util.Arrays.stream(net.minecraft.network.NetHandlerPlayServer.class.getDeclaredMethods())
            .anyMatch(method->method.isAnnotationPresent(ZoneItemUse.Bound.class));
        static final boolean PREDICTION=predictionBound(net.minecraft.client.multiplayer.PlayerControllerMP.class);
    }

    void attach() {
        if (!Methods.BOUND || !LegacyActions.ItemHook.BOUND)
            throw new IllegalStateException("Missing native server use listener or item dispatch");
        if (!Methods.PREDICTION) throw new IllegalStateException("Missing native client block or air prediction hook");
        net.minecraft.network.NetworkManager server=open.player.connection.netManager;
        if (!server.isLocalChannel()) throw new IllegalStateException("Expected an integrated play channel");
        for (String hook:new String[]{"useSend","queueUse","inlineUse","runTask","pausedTask"})
            if (!com.nobodiiiii.nexus.hooks.LegacyTransformer.injected("LegacyNative."+hook))
                throw new IllegalStateException("Missing native use binding: "+hook);
        packets.bindServer();
        start(server.channel().eventLoop(),()->{
            if (mc.getConnection()==null || !mc.getConnection().getNetworkManager().isLocalChannel())
                throw new IllegalStateException("Missing local play channel");
            packets.bindClient(mc.getConnection().getNetworkManager());
            return mc.getConnection().getNetworkManager().channel().eventLoop();
        });
    }

    @Override boolean prepared() {
        return mc.player!=null && mc.world!=null && mc.playerController!=null && mc.currentScreen==null
            && mc.playerController.getCurrentGameType().getID()==mode && mc.player.inventory.currentItem==selected && !mc.player.isSpectator();
    }

    @Override boolean bound() {
        return world.interactions.target()==open && open.input==this && !open.closing && open.menu==null;
    }
    @Override boolean afterPackets(Runnable work) {
        if (!world.serving() || world.server.isServerStopped()) return false;
        world.server.addScheduledTask(work);
        return true;
    }
    @Override boolean settleTasks() { return packets.settle(); }
    @Override boolean executingInput() { return packets.executing(); }

    static boolean dispatching() { return dispatching; }
    static boolean isBlockPacket(Object packet) { return packet instanceof CPacketPlayerTryUseItemOnBlock; }
    static boolean isSlotPacket(Object packet) { return packet instanceof CPacketHeldItemChange; }

    @Override void press() {
        player=mc.player;
        localMotion=LegacyAvatar.motion(player);
        restoreView=captureView();
        update();
        KeyBinding use=mc.gameSettings.keyBindUseItem;
        int code=use.getKeyCode();
        if (code==0) throw new IllegalStateException("Native use key is unbound");
        KeyBinding.setKeyBindState(code,true);
        KeyBinding.onTick(code);
        if (use.isPressed()) repeat();
    }

    @Override void repeat() {
        LegacyPick block=hit;
        if (block==null || !mc.gameSettings.keyBindUseItem.isKeyDown() || mc.player!=player
                || mc.currentScreen!=null || player.isHandActive()) return;
        // A repeated edge may arrive after the pose update, before the next client tick.
        applyView();
        RayTraceResult last=new RayTraceResult(new Vec3d(block.point.x(),block.point.y(),block.point.z()),
            EnumFacing.byIndex(block.face.ordinal()),LegacyBlockAccess.position(block.position));
        mc.objectMouseOver=last;
        dispatching=true;
        try { issue(player,last.getBlockPos(),() -> packets.send(()->Methods.CLICK.invoke(mc))); } finally { dispatching=false; }
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_CLIENT.hit();
    }

    @Override void release() {
        if (mc.player!=player) return;
        int code=mc.gameSettings.keyBindUseItem.getKeyCode();
        KeyBinding.setKeyBindState(code,false);
        if (hasScreen()) LegacyScreenEvents.releaseUse(mc,code);
        if (player.isHandActive()) mc.playerController.onStoppedUsingItem(player);
    }

    @Override void move(double x,double y) {
        // 1.12 receives upward-positive mouse Y, the shared turn carries positive pitch.
        player.turn((float)x,(float)-y);
        passedTurn();
    }

    @Override void wheel(double x,double y) {
        int before=player.inventory.currentItem;
        if (y!=0) player.inventory.changeCurrentItem(y>0 ? 1 : -1);
        selected(before,player.inventory.currentItem);
    }

    static void motion(EntityPlayer p,ZonePlayerMotion state) {
        p.onGround=state.has(ZonePlayerMotion.ON_GROUND);
        p.setSprinting(state.has(ZonePlayerMotion.SPRINTING));
        p.setSneaking(state.has(ZonePlayerMotion.SHIFT));
        p.capabilities.isFlying=p.capabilities.allowFlying && state.has(ZonePlayerMotion.FLYING);
        p.fallDistance=state.fall;
        p.motionX=state.vx;
        p.motionY=state.vy;
        p.motionZ=state.vz;
    }

    private Runnable captureView() {
        LegacyView prior=new LegacyView(player);
        float head=player.rotationYawHead, previousHead=player.prevRotationYawHead;
        nativeEyeHeight=player.eyeHeight;
        net.minecraft.util.MovementInput keys=player.movementInput;
        boolean up=keys.forwardKeyDown, down=keys.backKeyDown, left=keys.leftKeyDown, right=keys.rightKeyDown;
        boolean jump=keys.jump, sneak=keys.sneak, shift=mc.gameSettings.keyBindSneak.isKeyDown();
        float forward=keys.moveForward, strafe=keys.moveStrafe;
        RayTraceResult cursor=mc.objectMouseOver;
        return () -> {
            player.setPosition(prior.x,prior.y,prior.z);
            prior.restore();
            player.rotationYawHead=head;
            player.prevRotationYawHead=previousHead;
            player.eyeHeight=nativeEyeHeight;
            keys.forwardKeyDown=up; keys.backKeyDown=down; keys.leftKeyDown=left; keys.rightKeyDown=right;
            keys.jump=jump; keys.sneak=sneak; keys.moveForward=forward; keys.moveStrafe=strafe;
            LegacyRuntime.setMovement(mc.gameSettings.keyBindSneak,shift);
            mc.objectMouseOver=cursor;
        };
    }

    private void applyView() {
        if (mc.player!=player || mc.world==null) throw new IllegalStateException("Borrowed client player changed");
        View state=view;
        com.nobodiiiii.nexus.zone.ZoneUse.Ray ray=state.ray();
        player.setPosition(ray.origin().x(),ray.origin().y(),ray.origin().z());
        player.prevPosX=player.lastTickPosX=player.posX;
        player.prevPosY=player.lastTickPosY=player.posY;
        player.prevPosZ=player.lastTickPosZ=player.posZ;
        player.rotationYaw=player.prevRotationYaw=player.rotationYawHead=player.prevRotationYawHead=ray.yaw();
        player.rotationPitch=player.prevRotationPitch=ray.pitch();
        motion(player,state.motion());
        int keys=state.movement();
        player.movementInput.forwardKeyDown=(keys&1)!=0;
        player.movementInput.backKeyDown=(keys&2)!=0;
        player.movementInput.leftKeyDown=(keys&4)!=0;
        player.movementInput.rightKeyDown=(keys&8)!=0;
        player.movementInput.moveForward=(keys&1)!=0 ? 1 : (keys&2)!=0 ? -1 : 0;
        player.movementInput.moveStrafe=(keys&4)!=0 ? 1 : (keys&8)!=0 ? -1 : 0;
        player.movementInput.jump=(keys&16)!=0;
        player.movementInput.sneak=state.secondary();
        LegacyRuntime.setMovement(mc.gameSettings.keyBindSneak,state.secondary());
        // Forge's eyeHeight is the base. Account for the actual native adjustment after setting sneak.
        player.eyeHeight=nativeEyeHeight;
        player.eyeHeight+=(float)(ray.eye().y()-ray.origin().y()-player.getEyeHeight());
        appliedEyeHeight=player.eyeHeight;
        // Some native poses use a fixed eye offset independent of the base field.
        if (Math.abs(player.posY+player.getEyeHeight()-ray.eye().y())>1.0e-6) {
            player.setPosition(player.posX,ray.eye().y()-player.getEyeHeight(),player.posZ);
            player.prevPosY=player.lastTickPosY=player.posY;
        }
    }

    @Override void update() {
        applyView();
        // The observer's EntityPlayerSP.onUpdate is fenced. Advance the active hand only.
        if (player.isHandActive() && !LegacyHooks.clientActive()) Methods.UPDATE.invoke(player);
    }

    @Override boolean hasScreen() {
        return mc.currentScreen!=null && !(mc.currentScreen instanceof GuiContainer)
            && !(mc.currentScreen instanceof GuiIngameMenu || mc.currentScreen instanceof GuiMainMenu || mc.currentScreen instanceof LegacyPanel);
    }

    @Override void clear() {
        if (mc.player!=player || player==null) return;
        LegacyRuntime.setMovement(mc.gameSettings.keyBindUseItem,false);
        LegacyRuntime.setMovement(mc.gameSettings.keyBindSneak,false);
        if (player.isHandActive()) player.resetActiveHand();
        if (player.eyeHeight==appliedEyeHeight) player.eyeHeight=nativeEyeHeight;
        if (localMotion!=null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) {
            motion(player,localMotion);
            restoreView.run();
        }
    }

    void tickItem() { if (open.player.isHandActive()) Methods.UPDATE.invoke(open.player); }

    boolean accepts(Object packet) {
        if (!admitted()) return false;
        if (packet instanceof CPacketPlayerTryUseItemOnBlock) {
            CPacketPlayerTryUseItemOnBlock on=(CPacketPlayerTryUseItemOnBlock)packet;
            LegacyPick block=hit;
            return block!=null && LegacyBlockAccess.position(block.position).equals(on.getPos())
                && on.getDirection().getIndex()==block.face.ordinal()
                && Math.abs(on.getFacingX()-block.u())<.001 && Math.abs(on.getFacingY()-block.v())<.001
                && Math.abs(on.getFacingZ()-block.w())<.001;
        }
        return packet instanceof CPacketPlayerTryUseItem || packet instanceof CPacketCustomPayload
            || packet instanceof CPacketHeldItemChange && selected(((CPacketHeldItemChange)packet).getSlotId())
            || packet instanceof CPacketPlayerDigging && ((CPacketPlayerDigging)packet).getAction()==CPacketPlayerDigging.Action.RELEASE_USE_ITEM;
    }

    boolean consume(Object packet) {
        if (packet instanceof CPacketPlayerTryUseItemOnBlock)
            return consumeHand(((CPacketPlayerTryUseItemOnBlock)packet).getHand(),true);
        if (packet instanceof CPacketPlayerTryUseItem)
            return consumeHand(((CPacketPlayerTryUseItem)packet).getHand(),false);
        return true;
    }
}
