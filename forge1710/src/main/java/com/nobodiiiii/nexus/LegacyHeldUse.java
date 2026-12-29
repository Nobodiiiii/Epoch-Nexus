package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityClientPlayerMP;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.client.*;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraftforge.event.ForgeEventFactory;

import java.lang.reflect.Field;

/** Native Forge 1.7.10 use with the same held bit, ray and play channel as a local click. */
final class LegacyHeldUse extends ZoneHeldUse {
    enum Hand { MAIN }
    private static boolean dispatching;
    private volatile Runnable releaseBarrier;
    private final LegacyWorld world;
    private final LegacyInteraction.Target open;
    private final Minecraft mc;
    private EntityClientPlayerMP player;
    final ZonePlayerMotion previous;
    private ZonePlayerMotion localMotion;
    private Vec3 anchor;
    private float yaw,pitch;
    private final int mode,selected;
    volatile LegacyPick hit;

    LegacyHeldUse(LegacyWorld world,LegacyInteraction.Target open,long pressSequence,View view) {
        super(open.id,open.epoch,pressSequence);
        this.world=world;
        this.open=open;
        this.view=view;
        previous=LegacyAvatar.motion(open.player);
        mode=LegacyPlayers.mode(open.player);
        selected=open.player.inventory.currentItem;
        hit=open.hit;
        mc=world.runtime.mc;
    }

    private static final class Methods {
        static final ZoneUseMethod CLICK=new ZoneUseMethod(Minecraft.class,"rightClickMouse","func_147121_ag");
        static final ZoneUseMethod UPDATE_USE=new ZoneUseMethod(EntityPlayer.class,"updateItemUse","func_71010_c",ItemStack.class,int.class);
        static final ZoneUseMethod FINISH_USE=new ZoneUseMethod(EntityPlayer.class,"onItemUseFinish","func_71036_o");
        static final Field ITEM_IN_USE=NativeField.find("item in use",EntityPlayer.class,"itemInUse","field_71074_e");
        static final Field ITEM_IN_USE_COUNT=NativeField.find("item in use count",EntityPlayer.class,"itemInUseCount","field_71072_f");
        static final boolean PREDICTION=predictionBound(net.minecraft.client.multiplayer.PlayerControllerMP.class);
        static final Field RECEIVED=NativeField.find("received packet queue",NetworkManager.class,"receivedPacketsQueue","field_150748_i");
        static final boolean BOUND=java.util.Arrays.stream(net.minecraft.network.NetHandlerPlayServer.class.getDeclaredMethods())
            .anyMatch(method->method.isAnnotationPresent(ZoneItemUse.Bound.class));
    }

    void attach() {
        if (!Methods.BOUND || !LegacyActions.ItemHook.BOUND)
            throw new IllegalStateException("Missing native server use listener or item dispatch");
        if (!Methods.PREDICTION || Methods.RECEIVED==null)
            throw new IllegalStateException("Missing native item prediction or inbound play queue");
        NetworkManager server=open.player.playerNetServerHandler.netManager;
        if (!server.isLocalChannel()) throw new IllegalStateException("Expected an integrated play channel");
        start(server.channel().eventLoop(),()->{
            if (mc.getNetHandler()==null || !mc.getNetHandler().getNetworkManager().isLocalChannel())
                throw new IllegalStateException("Missing local play channel");
            return mc.getNetHandler().getNetworkManager().channel().eventLoop();
        });
    }

    @Override boolean prepared() {
        return mc.thePlayer!=null && mc.theWorld!=null && mc.playerController!=null && mc.currentScreen==null
            && mc.thePlayer.inventory.currentItem==selected;
    }

    @Override boolean bound() {
        return world.interactions.target()==open && open.input==this && !open.closing && open.menu==null;
    }
    // 1.7.10 dispatches non-priority packets on the server from NetworkManager's FIFO.
    // The Netty fence alone cannot establish that the server has consumed them.
    @Override boolean afterPackets(Runnable work) {
        releaseBarrier=work;
        return true;
    }
    void afterNetworkTick(NetworkManager manager) {
        Runnable work=releaseBarrier;
        if (work==null || manager!=open.player.playerNetServerHandler.netManager) return;
        try {
            if (!((java.util.Queue<?>)Methods.RECEIVED.get(manager)).isEmpty()) return;
            releaseBarrier=null;
            work.run();
        } catch (IllegalAccessException failure) { throw new IllegalStateException("Cannot inspect inbound play queue",failure); }
    }

    static boolean dispatching() { return dispatching; }
    static boolean isBlockPacket(Object packet) {
        return packet instanceof C08PacketPlayerBlockPlacement && ((C08PacketPlayerBlockPlacement)packet).func_149568_f()!=255;
    }
    static boolean isSlotPacket(Object packet) { return packet instanceof C09PacketHeldItemChange; }

    @Override void press() {
        player=mc.thePlayer;
        localMotion=LegacyAvatar.motion(player);
        anchor=Vec3.createVectorHelper(player.posX,player.posY,player.posZ);
        yaw=player.rotationYaw;
        pitch=player.rotationPitch;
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
        if (block==null || !mc.gameSettings.keyBindUseItem.getIsKeyPressed() || mc.thePlayer!=player
                || mc.currentScreen!=null || player.isUsingItem()) return;
        MovingObjectPosition last=new MovingObjectPosition(block.x(),block.y(),block.z(),block.face.ordinal(),
            Vec3.createVectorHelper(block.point.x(),block.point.y(),block.point.z()),true);
        mc.objectMouseOver=last;
        dispatching=true;
        try { issue(player,last.hitVec,() -> Methods.CLICK.invoke(mc)); } finally { dispatching=false; }
        com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.BLOCK_USE_CLIENT.hit();
    }

    @Override void release() {
        if (mc.thePlayer!=player) return;
        int code=mc.gameSettings.keyBindUseItem.getKeyCode();
        KeyBinding.setKeyBindState(code,false);
        if (hasScreen()) LegacyScreenEvents.releaseUse(mc,code);
        if (player.isUsingItem()) mc.playerController.onStoppedUsingItem(player);
    }

    @Override void move(double x,double y) {
        // 1.7.10 receives upward-positive mouse Y, the shared turn carries positive pitch.
        player.setAngles((float)x,(float)-y);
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

    @Override void update() {
        if (mc.thePlayer!=player || mc.theWorld==null) throw new IllegalStateException("Borrowed client player changed");
        View state=view;
        com.nobodiiiii.nexus.zone.ZoneUse.Ray ray=state.ray();
        player.setPosition(ray.origin().x(),ray.origin().y()+player.yOffset,ray.origin().z());
        player.rotationYaw=player.rotationYawHead=ray.yaw();
        player.rotationPitch=ray.pitch();
        motion(player,state.motion());
        int keys=state.movement();
        player.movementInput.moveForward=(keys&1)!=0 ? 1 : (keys&2)!=0 ? -1 : 0;
        player.movementInput.moveStrafe=(keys&4)!=0 ? 1 : (keys&8)!=0 ? -1 : 0;
        player.movementInput.jump=(keys&16)!=0;
        player.movementInput.sneak=state.secondary();
        LegacyRuntime.setMovement(mc.gameSettings.keyBindSneak,state.secondary());
        // The observer's EntityClientPlayerMP.onUpdate is fenced. Advance item-in-use only.
        if (player.isUsingItem() && !LegacyHooks.clientActive()) tickItemUse(player);
    }

    @Override boolean hasScreen() {
        return mc.currentScreen!=null && !(mc.currentScreen instanceof GuiContainer)
            && !(mc.currentScreen instanceof GuiIngameMenu || mc.currentScreen instanceof GuiMainMenu || mc.currentScreen instanceof LegacyPanel);
    }

    @Override void clear() {
        if (mc.thePlayer!=player || player==null) return;
        LegacyRuntime.setMovement(mc.gameSettings.keyBindUseItem,false);
        LegacyRuntime.setMovement(mc.gameSettings.keyBindSneak,false);
        if (player.isUsingItem()) player.clearItemInUse();
        if (localMotion!=null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) {
            player.setPositionAndRotation(anchor.xCoord,anchor.yCoord,anchor.zCoord,yaw,pitch);
            player.rotationYawHead=yaw;
            motion(player,localMotion);
        }
    }

    void tickItem() { if (open.player.isUsingItem()) tickItemUse(open.player); }

    private static void tickItemUse(EntityPlayer p) {
        if (Methods.ITEM_IN_USE==null || Methods.ITEM_IN_USE_COUNT==null) return;
        try {
            ItemStack inUse=(ItemStack)Methods.ITEM_IN_USE.get(p);
            if (inUse==null) return;
            ItemStack held=p.inventory.getCurrentItem();
            if (held==inUse) {
                int count=Methods.ITEM_IN_USE_COUNT.getInt(p);
                count=ForgeEventFactory.onItemUseTick(p,inUse,count);
                Methods.ITEM_IN_USE_COUNT.setInt(p,count);
                if (count<=0) {
                    Methods.FINISH_USE.invoke(p);
                    return;
                }
                inUse.getItem().onUsingTick(inUse,p,count);
                if (count<=25 && count%4==0) Methods.UPDATE_USE.invoke(p,inUse,5);
                count--;
                Methods.ITEM_IN_USE_COUNT.setInt(p,count);
                if (count==0 && !p.worldObj.isRemote) Methods.FINISH_USE.invoke(p);
            } else {
                p.clearItemInUse();
            }
        } catch (IllegalAccessException failed) {
            NativeField.warn("item in use",failed);
        }
    }

    boolean accepts(Object packet) {
        if (!admitted()) return false;
        if (packet instanceof C08PacketPlayerBlockPlacement) {
            C08PacketPlayerBlockPlacement on=(C08PacketPlayerBlockPlacement)packet;
            if (on.func_149568_f()==255) return true;
            LegacyPick block=hit;
            // C08PacketPlayerBlockPlacement quantizes hit offsets to 1/16 increments on the wire.
            return block!=null && block.x()==on.func_149576_c() && block.y()==on.func_149571_d()
                && block.z()==on.func_149570_e() && on.func_149568_f()==block.face.ordinal()
                && Math.abs(on.func_149573_h()-block.u())<.07 && Math.abs(on.func_149569_i()-block.v())<.07
                && Math.abs(on.func_149575_j()-block.w())<.07;
        }
        return packet instanceof C17PacketCustomPayload
            || packet instanceof C09PacketHeldItemChange && selected(((C09PacketHeldItemChange)packet).func_149614_c())
            || packet instanceof C07PacketPlayerDigging && ((C07PacketPlayerDigging)packet).func_149506_g()==5;
    }

    boolean consume(Object packet) {
        if (packet instanceof C08PacketPlayerBlockPlacement)
            return consumeHand(Hand.MAIN,((C08PacketPlayerBlockPlacement)packet).func_149568_f()!=255);
        return true;
    }
}
