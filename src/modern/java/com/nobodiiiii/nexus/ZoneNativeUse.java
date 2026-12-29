package com.nobodiiiii.nexus;

import com.mojang.blaze3d.platform.InputConstants;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl.SafePoint.Cancellable;
import com.nobodiiiii.nexus.zone.ZonePlayerMotion;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.BlockHitResult;

import static org.lwjgl.glfw.GLFW.*;

/** Dispatch the original use on the native client of the verified block. No operating
 * system events are posted and the background window never owns the OS cursor. */
public final class ZoneNativeUse extends ZoneHeldUse {
    private static final class Methods {
        static final boolean LISTENER=ZoneTicketManager.hasFence(
            net.minecraft.server.network.ServerGamePacketListenerImpl.class,ZoneItemUse.Bound.class);
        static final boolean PREDICTION=predictionBound(net.minecraft.client.multiplayer.MultiPlayerGameMode.class);
        static final ZoneUseMethod USE=new ZoneUseMethod(Minecraft.class,"startUseItem","m_91277_");
        static final ZoneUseMethod BUTTON=new ZoneUseMethod(MouseHandler.class,"onPress","m_91530_",
            long.class,int.class,int.class,int.class);
        static final ZoneUseMethod KEY=new ZoneUseMethod(KeyboardHandler.class,"keyPress","m_90893_",
            long.class,int.class,int.class,int.class,int.class);
        static final ZoneUseMethod SCROLL=new ZoneUseMethod(MouseHandler.class,"onScroll","m_91526_",long.class,double.class,double.class);
        static final ZoneUseMethod TURN=new ZoneUseMethod(MouseHandler.class,"turnPlayer","m_91523_",
            ModernPlatform.HORIZONTAL_SCROLL ? new Class<?>[]{double.class} : new Class<?>[0]);
    }

    private static ZoneNativeUse driving;
    private final ZoneCrossInteraction.Target open;
    private final net.minecraft.network.Connection serverConnection;
    private final ZoneCrossInteraction.MenuAdmission origin;
    private final java.util.Set<Cancellable> pending=new java.util.LinkedHashSet<>();
    private boolean sealed,executing;
    private final Minecraft mc;
    private LocalPlayer player;
    final ZonePlayerMotion previous;
    private ZonePlayerMotion localMotion;
    private Runnable restoreView;
    private float nativeEyeHeight, appliedEyeHeight;
    private final net.minecraft.world.level.GameType mode;
    private final int selected;
    private java.util.function.Predicate<net.minecraft.world.entity.player.Player> reachReady;
    private InputConstants.Key key;
    private double dx,dy;
    private boolean turning;
    volatile BlockHitResult hit;

    ZoneNativeUse(ZoneCrossInteraction.Target open,long pressSequence,View view,BlockHitResult block) {
        super(open.id,open.epoch,pressSequence);
        this.open=open;
        serverConnection=ModernPlatform.connection(open.player);
        origin=new ZoneCrossInteraction.MenuAdmission(id,null,this);
        this.view=view;
        plan(open.use);
        previous=ZonePlayerKinematics.capture(open.player);
        mode=open.player.gameMode.getGameModeForPlayer();
        selected=open.player.getInventory().selected;
        hit=block;
        mc=Minecraft.getInstance();
    }

    void attach() {
        if (!ZoneTicketManager.hasFence(net.minecraft.network.Connection.class,ZoneServerWake.UseWriteFence.class))
            throw new IllegalStateException("Missing native use write binding");
        if (!Methods.LISTENER) throw new IllegalStateException("Missing native server use listener");
        if (!Methods.PREDICTION) throw new IllegalStateException("Missing native client block or air prediction hook");
        var server=ModernPlatform.connection(open.player);
        if (!server.isMemoryConnection()) throw new IllegalStateException("Expected an integrated play channel");
        ModernPlatform.bindMenuReceiver(server);
        reachReady=ModernPlatform.prepareReach(open.player);
        start(server.channel().eventLoop(),()->{
            var local=mc.getConnection();
            if (local==null || !local.getConnection().isMemoryConnection()) throw new IllegalStateException("Missing local play channel");
            return local.getConnection().channel().eventLoop();
        });
    }

    @Override boolean prepared() {
        return mc.player!=null && mc.level!=null && mc.gameMode!=null && mc.screen==null && mc.getOverlay()==null
            && mc.gameMode.getPlayerMode()==mode && mc.player.getInventory().selected==selected && !mc.player.isSpectator()
            && reachReady.test(mc.player);
    }

    @Override boolean bound() { return ZoneCrossInteraction.bound(open,this); }
    @Override boolean afterPackets(Runnable work) { return ZoneServerWake.submit(open.player.getServer(),work); }

    // Both loaders' standard enqueueWork runs inline once the play packet is on the server thread.
    @Override boolean executingInput() {
        return taskOwner() && sameSession() && bound() && serverConnection==ModernPlatform.connection(open.player)
            && serverConnection.isConnected();
    }
    boolean submit(Cancellable packet) {
        synchronized (pending) {
            if (sealed) return false;
            pending.add(packet);
        }
        // Shutdown can discard under the safe-point queue lock. Never enqueue under our own lock.
        boolean submitted=ZoneServerWake.submit(open.level.getServer(),new Cancellable() {
            @Override public void run() {
                synchronized (pending) { if (!pending.remove(packet)) return; }
                execute(packet);
            }
            @Override public void discard() {
                synchronized (pending) { if (!pending.remove(packet)) return; }
                packet.discard();
            }
        });
        if (submitted) return true;
        // A concurrent settlement may already have claimed the packet.
        synchronized (pending) { return !pending.remove(packet); }
    }
    private void execute(Cancellable packet) {
        var parent=taskScope(this);
        boolean outer=executing;
        executing=true;
        try {
            if (executingInput()) packet.run();
            else packet.discard();
        } finally { executing=outer; taskScope(parent); }
    }
    @Override boolean settleTasks() {
        if (executing) return false;
        synchronized (pending) { sealed=true; }
        while (true) {
            Cancellable packet;
            synchronized (pending) {
                if (pending.isEmpty()) return true;
                packet=pending.iterator().next();
                pending.remove(packet);
            }
            ModernTerrain.runTask(()->execute(packet));
        }
    }

    static boolean dispatching() { return driving!=null; }
    static void deniedPrediction(net.minecraft.world.entity.player.Player actor, net.minecraft.world.InteractionHand hand,
                                 BlockHitResult hit) {
        var use=driving;
        if (use!=null && use.player==actor && use.mc.hitResult==hit) use.deniedPrediction(hand.ordinal());
    }

    static boolean invokingTurn() { return driving!=null && driving.turning; }

    private void drive(Runnable call) {
        var prior=driving;
        driving=this;
        try { call.run(); } finally { driving=prior; }
    }

    private void key(int action) {
        long window=mc.getWindow().getWindow();
        int code=key.getValue();
        int mods=view.modifiers();
        if (key.getType()==InputConstants.Type.MOUSE)
            Methods.BUTTON.invoke(mc.mouseHandler,window,code,action,mods);
        else {
            boolean scan=key.getType()==InputConstants.Type.SCANCODE;
            Methods.KEY.invoke(mc.keyboardHandler,window,scan ? GLFW_KEY_UNKNOWN : code,
                scan ? code : glfwGetKeyScancode(code),action,mods);
        }
    }

    @Override void press() {
        player=mc.player;
        restoreView=captureView();
        localMotion=ZonePlayerKinematics.capture(player);
        key=mc.options.keyUse.getKey();
        if (mc.options.keyUse.isUnbound()) throw new IllegalStateException("Native use key is unbound");
        update();
        mc.hitResult=hit;
        drive(()->{
            key(GLFW_PRESS);
            // The loader can consume the binding before vanilla ever sees a click.
            if (mc.options.keyUse.consumeClick()) dispatch();
        });
    }

    private void dispatch() {
        var current=hit;
        if (current==null || mc.player!=player || mc.screen!=null || player.isUsingItem()) return;
        mc.hitResult=current;
        issue(player,current,() -> ZoneServerWake.menuInput(player.connection.getConnection(),origin,()->Methods.USE.invoke(mc)));
        Count.BLOCK_USE_CLIENT.hit();
    }

    @Override void repeat() {
        if (mc.options.keyUse.isDown()) {
            update();
            drive(this::dispatch);
        }
    }

    @Override void release() {
        if (key==null || mc.player!=player) return;
        drive(()->{
            if (mc.screen==null) key(GLFW_RELEASE);
            else if (hasScreen()) ZoneRemoteUi.releaseUse(mc, key);
            ZoneHeldKeys.clearBinding(mc.options.keyUse);
            if (player.isUsingItem() && mc.gameMode!=null) mc.gameMode.releaseUsingItem(player);
        });
    }

    @Override boolean hasScreen() {
        return mc.screen!=null && !(mc.screen instanceof AbstractContainerScreen<?>) && ZoneRemoteUi.eligible(mc);
    }

    static final class Eye {
        static final java.lang.reflect.Field HEIGHT=ZoneNativeMining.field(net.minecraft.world.entity.Entity.class,"eyeHeight","f_19816_");
        static void set(LocalPlayer player,float value) {
            try { HEIGHT.setFloat(player,value); }
            catch (IllegalAccessException failure) { throw new IllegalStateException("无法应用借用视线高度",failure); }
        }
    }

    private Runnable captureView() {
        var anchor=player.position();
        var look=ZoneInteractionLook.capture(player);
        double xo=player.xo, yo=player.yo, zo=player.zo, xOld=player.xOld, yOld=player.yOld, zOld=player.zOld;
        float yaw=player.yRotO, pitch=player.xRotO, head=player.getYHeadRot(), priorHead=player.yHeadRotO;
        nativeEyeHeight=player.getEyeHeight();
        var keys=player.input;
        boolean up=keys.up, down=keys.down, left=keys.left, right=keys.right, jump=keys.jumping, sneak=keys.shiftKeyDown;
        boolean crouching=player.isCrouching(), shift=mc.options.keyShift.isDown();
        float forward=keys.forwardImpulse, strafe=keys.leftImpulse;
        var cursor=mc.hitResult;
        return () -> {
            player.absMoveTo(anchor.x,anchor.y,anchor.z,look.yaw(),look.pitch());
            player.xo=xo; player.yo=yo; player.zo=zo;
            player.xOld=xOld; player.yOld=yOld; player.zOld=zOld;
            player.yRotO=yaw; player.xRotO=pitch;
            player.setYHeadRot(head); player.yHeadRotO=priorHead;
            keys.up=up; keys.down=down; keys.left=left; keys.right=right;
            keys.jumping=jump; keys.shiftKeyDown=sneak; keys.forwardImpulse=forward; keys.leftImpulse=strafe;
            ZoneHeldKeys.setDown(mc.options.keyShift,shift);
            ZonePlayerKinematics.crouching(player,crouching);
            Eye.set(player,nativeEyeHeight);
            mc.hitResult=cursor;
        };
    }

    @Override void update() {
        if (mc.player!=player || mc.level==null) throw new IllegalStateException("Borrowed client player changed");
        var state=view;
        var ray=state.ray();
        var p=ray.origin();
        ZonePlayerKinematics.restore(player,state.motion());
        ZonePlayerKinematics.crouching(player,player.getPose()==net.minecraft.world.entity.Pose.CROUCHING);
        player.absMoveTo(p.x(),p.y(),p.z(),ray.yaw(),ray.pitch());
        player.xo=player.xOld=p.x();
        player.yo=player.yOld=p.y();
        player.zo=player.zOld=p.z();
        player.setYHeadRot(ray.yaw());
        player.yHeadRotO=player.yRotO=ray.yaw();
        player.xRotO=ray.pitch();
        appliedEyeHeight=(float)(ray.eye().y()-p.y());
        Eye.set(player,appliedEyeHeight);
        var input=player.input;
        int keys=state.movement();
        input.up=(keys&1)!=0;
        input.down=(keys&2)!=0;
        input.left=(keys&4)!=0;
        input.right=(keys&8)!=0;
        input.forwardImpulse=(input.up ? 1 : 0)-(input.down ? 1 : 0);
        input.leftImpulse=(input.left ? 1 : 0)-(input.right ? 1 : 0);
        input.jumping=(keys&16)!=0;
        input.shiftKeyDown=state.secondary();
        ZoneHeldKeys.setDown(mc.options.keyShift,state.secondary());
    }

    @Override void move(double x,double y) {
        dx=x;
        dy=y;
        turning=true;
        try {
            drive(()->{
                if (ModernPlatform.HORIZONTAL_SCROLL) Methods.TURN.invoke(mc.mouseHandler,0.0);
                else Methods.TURN.invoke(mc.mouseHandler);
            });
        } finally { turning=false; }
    }
    @Override void wheel(double x,double y) {
        int before=player.getInventory().selected;
        drive(()->Methods.SCROLL.invoke(mc.mouseHandler,mc.getWindow().getWindow(),x,y));
        selected(before,player.getInventory().selected);
    }

    // Preserve the native turn instruction and its locals so loader hooks may
    // consume the motion. Deltas have already passed the controller's filters.
    public static boolean focus(boolean local) { return local || invokingTurn(); }
    public static double axis(double original,int axis) {
        return !invokingTurn() ? original : axis==0 ? driving.dx : driving.dy;
    }
    public static int inversion(int original) { return invokingTurn() ? 1 : original; }
    public static boolean localTurn(LocalPlayer player,double x,double y) {
        return invokingTurn() || !ZoneHeldUse.turn(x,y,()->{
            var client=Minecraft.getInstance();
            if (client.player==player && ZoneInputRouter.playFocused(client)) player.turn(x,y);
        });
    }
    public static void passed() { if (invokingTurn()) driving.passedTurn(); }

    @Override void clear() {
        if (mc.player!=player || player==null) return;
        ZoneHeldKeys.clearBinding(mc.options.keyUse);
        ZoneHeldKeys.clearBinding(mc.options.keyShift);
        ZoneMouseBaseline.clearButtons(mc.mouseHandler);
        if (player.isUsingItem()) player.stopUsingItem();
        if (player.getEyeHeight()==appliedEyeHeight) Eye.set(player,nativeEyeHeight);
        if (localMotion!=null && com.nobodiiiii.nexus.bridge.WorldAccess.zoneObserver()) {
            if (showing()) ZoneRemoteUi.discardUseScreen(mc,id);
            ZonePlayerKinematics.restore(player,localMotion);
            restoreView.run();
        }
    }
}
