package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.ZoneLoanSource.Settlement;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.ProxyFlagsExtractor;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZoneHandoffControl;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneDigInput;
import com.nobodiiiii.nexus.zone.ZonePlayGate;
import com.nobodiiiii.nexus.zone.ZoneUse;
import com.nobodiiiii.nexus.zone.ZoneUse.Plan;
import com.nobodiiiii.nexus.zone.ZoneUse.Route;
import com.nobodiiiii.nexus.zone.ZoneUse.Stage;
import com.nobodiiiii.nexus.ZoneItemUse.Outcome;
import com.nobodiiiii.nexus.ZoneInteractionSpace.PoseScope;
import com.nobodiiiii.nexus.ZoneInteractionSpace.Ray;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Dispatches a single native interaction under a bounded loan of the owner's inventory. */
public final class ZoneCrossInteraction {
    private record Placement(BlockHitResult hit, InteractionHand hand, long revision, int supportFlags) {
        ZoneUse.Placement wire() {
            return new ZoneUse.Placement(hit.getBlockPos().asLong(),
                ZoneUse.Face.valueOf(hit.getDirection().name()), hand == InteractionHand.OFF_HAND,
                point(hit.getLocation()), revision, supportFlags);
        }

        static Placement read(ZoneUse.Placement plan) {
            return new Placement(new BlockHitResult(vector(plan.hit()), Direction.valueOf(plan.face().name()),
                BlockPos.of(plan.support()), false),
                plan.offhand() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND, plan.revision(), plan.supportFlags());
        }
    }

    record ProxyUi(ZonePlayGate.Id id, int menu, ZonePlayGate.Menu presentation, MenuAdmission admission) {}
    record InventoryView(UUID id, GameType mode) {}

    private static final class Source extends ZoneLoanSource<ServerPlayer> {
        final ServerLevel level;
        Source(ServerPlayer player,UUID id,long epoch,ZoneInventoryLoan loan,ZoneUse.Point view,
               JsonObject request,long tick,ZoneInteractionFrame frame) {
            super(player,id,epoch,loan,view,request,tick,frame);
            level=ForgeBindings.level(player);
        }
    }

    static final class Target extends ZoneLoanTarget<AbstractContainerMenu> {
        final ServerPlayer player;
        final ServerLevel level;
        final GameType previous;
        HitResult hit;
        @Override boolean here() { return player.getCommandSenderWorld()==level; }
        PoseScope enter() { return here() ? ZoneInteractionSpace.enter(player,frame) : null; }
        volatile ZoneNativeUse input;
        ZoneInteractionLook.Observer observer;
        final double reach;
        volatile InventoryView inventoryView;
        volatile long closeDeadline;
        @Override boolean inventoryScreen() { return hit == null; }
        void bindMenu(AbstractContainerMenu nativeMenu) {
            if (input==null || input.settleTasks()) endInput();
            ModernPlatform.bindMenuReceiver(ModernPlatform.connection(player));
            var admission = new MenuAdmission(id, nativeMenu);
            if (!presentation.expect(nativeMenu.containerId, admission)) return;
            setMenu(nativeMenu);
            proxyUi = new ProxyUi(ZoneInputRouter.transaction(id, epoch), nativeMenu.containerId, presentation, admission);
        }
        void endInput() {
            var use=input;
            input=null;
            if (use!=null) {
                use.close();
                if (here()) ZonePlayerKinematics.restore(player,use.previous);
            }
        }
        boolean inventoryDirty;
        BlockHitResult mining;
        long until;

        Target(ServerPlayer player, UUID id, long epoch, ZoneInventoryLoan loan, HitResult hit, double reach, ZoneInteractionFrame frame) {
            super(id, epoch, loan, frame);
            this.player = player;
            this.level = ForgeBindings.level(player);
            this.hit = hit;
            this.reach = reach;
            previous = player.gameMode.getGameModeForPlayer();
        }
    }

    private static volatile Source source;
    private static volatile Target target;
    private static volatile Target returnedItem;
    private static volatile ProxyUi proxyUi;
    private static volatile Settlement settled;
    private static volatile boolean clickPending;
    private static final ZoneDigInput dig = new ZoneDigInput();
    private static long sentUses, openedMenus, returnedLoans;
    private static final ThreadLocal<Target> action = new ThreadLocal<>();
    // Feedback alone must never expand the proxy's gameplay permissions during native ticks.
    private static final ThreadLocal<Target> feedbackTick = new ThreadLocal<>();

    private static boolean cursorAndCraftingEmpty(ServerPlayer player) {
        return player.inventoryMenu.getCarried().isEmpty() && player.inventoryMenu.getCraftSlots().isEmpty();
    }

    static void openInventory(Minecraft client) {
        if (!Features.LEGACY_INVENTORY) return;
        var config = config();
        if (config == null || !ZoneLocalSession.presentation().presentationReady() || config.owner() != side() || !ZoneLocalSession.interactions()
            || source != null || clickPending || client.screen != null || ZoneNativeInput.pending()) {
            Count.BLOCK_INPUT_INVALID.hit();
            return;
        }
        var id = UUID.randomUUID();
        var identity = ZoneInputRouter.transaction(id, config.epoch());
        if (!ZoneInputRouter.opening(identity)) {
            Count.BLOCK_INPUT_BUSY.hit();
            return;
        }
        var edge = ZoneInputRouter.nextEdge();
        var server = client.getSingleplayerServer();
        clickPending = true;
        if (ZoneServerWake.submit(server, () -> {
            try {
                var player = Nexus.instance.player(server);
                if (source != null || target != null || !current(config.epoch(), side())
                    || ZoneObserverSession.packetEpoch(player) != config.epoch() || player.isSpectator()
                    || player.containerMenu != player.inventoryMenu || !cursorAndCraftingEmpty(player)) {
                    Count.BLOCK_INPUT_INVALID.hit();
                    return;
                }
                var request = ZoneUse.inventory(config.epoch(), player.gameMode.getGameModeForPlayer().getId(), edge);
                lend(player, (ServerLevel) player.getCommandSenderWorld(), id, config.epoch(), edge, request);
            } catch (Exception failed) { error(failed); }
            finally {
                clickPending = false;
                if (source == null) client.execute(() -> ZoneInputRouter.returned(identity, 0));
            }
        })) return;
        clickPending = false;
        Count.BLOCK_INPUT_BUSY.hit();
        ZoneInputRouter.returned(identity, 0);
    }

    public static InteractionHand[] hands(InteractionHand[] all) { return ZoneHeldUse.hands(all); }

    public static boolean click(Minecraft client, InteractionHand hand) {
        if (ZoneNativeUse.dispatching()) return true;
        if (hand==InteractionHand.MAIN_HAND && ZoneHeldUse.repeatKey()) return false;
        // Local PASS reaches the second hand in this same vanilla invocation.
        if (!click(client, false, hand)) return false;
        // A local fallback must never execute on a projected block or foreign actor.
        if (!ZoneCursorTarget.rejectHit(client)) return true;
        Count.BLOCK_USE_DENIED.hit();
        return false;
    }

    public static boolean click(Minecraft client, boolean attack) {
        return click(client,attack,InteractionHand.MAIN_HAND);
    }

    private static boolean click(Minecraft client, boolean attack, InteractionHand first) {
        if (ZoneInputRouter.blocked()) return false;
        if (!attack && ZoneTunerClient.eligible(client)) return false;
        var edge = ZoneInputRouter.consumeEdge(attack);
        if (client.player == null || client.screen != null) return true;
        if (!attack && config() == null && ZoneInventorySwitch.direct(client)) return false;
        return click(client, attack, edge, false, first);
    }

    static void resumePlacement(Minecraft client) { click(client, false, ZoneInputRouter.nextEdge(), false, InteractionHand.MAIN_HAND); }

    private static boolean click(Minecraft client, boolean attack, ZonePlayGate.Edge edge, boolean repeat, InteractionHand first) {
        var config = config();
        if (config == null || config.owner() != side() || !ZoneTicketManager.controlsClient(client.getSingleplayerServer())) return true;
        if (source != null || clickPending) {
            Count.BLOCK_PICK_BUSY.hit();
            return false;
        }
        if (ZoneNativeInput.pending() || ZoneNativeInput.playerEpoch() != config.epoch()) return true;
        var player = client.player;
        var aim = ZoneInteractionLook.capture(player);
        var eye = player.getEyePosition();
        var look = aim.ray();
        double local = localDistance(client, eye);
        var selected = client.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
            ? block.getBlockPos().immutable() : null;
        if (client.hitResult instanceof ModernTerrain.ProjectedHit projected
                && (projected.layout!=config.layoutRevision() || ZoneTicketManager.clientOwns(client.getSingleplayerServer(),selected))) {
            Count.BLOCK_PICK_STALE.hit();
            return false;
        }
        UUID plot = client.hitResult instanceof MovingPlots.SpaceHit hit ? hit.space
            : selected==null ? null : MovingPlots.id(client.level,new net.minecraft.world.level.ChunkPos(selected));
        double entityReach = ZoneNativeInteraction.entityReach(player);
        double limit = plot == null ? local : eye.distanceTo(MovingPlots.physical(client.level, client.hitResult));
        Integer actor = ZoneWorld.aim(point(eye),point(look),Math.min(limit,entityReach));
        if (repeat && actor != null) return true;
        if (!ZoneInteractionRules.canAim(attack, actor != null, plot != null, repeat))
            return actor == null && !ZoneCursorTarget.rejectHit(client) && aim.useLocally(player, attack);
        boolean remote = !attack && ZoneInventorySwitch.remoteSelected();
        boolean item = Features.BLOCK_USE && Features.ITEM_RESUME && actor == null && !attack;
        boolean candidate = item && client.hitResult instanceof BlockHitResult clicked
            && clicked.getType() == HitResult.Type.BLOCK && placementHand(player, remote, first) != null;
        if (actor==null && client.hitResult instanceof MovingPlots.SpaceHit moving && moving.materialHere) {
            if (!ZoneTicketManager.clientOwns(client.getSingleplayerServer(),selected)
                    || !ZoneInteractionSpace.boundCell(client.getSingleplayerServer().overworld(),selected,moving.space)) {
                Count.BLOCK_PICK_STALE.hit();
                return false;
            }
            // A locally owned support in a remote grid is still a native block.
            // A captured item write next to it needs the space provider's grant.
            if (!item || !candidate && blockHand(player,first)==null) return aim.useLocally(player,attack);
            candidate=true;
        }
        if (!config.bounds().isBlockBox() && candidate && client.hitResult instanceof BlockHitResult hit
            && ZoneTicketManager.clientOwns(client.getSingleplayerServer(), hit.getBlockPos())
            && ZoneTicketManager.clientOwns(client.getSingleplayerServer(), hit.getBlockPos().relative(hit.getDirection()))) {
            ZoneInventorySwitch.legacyLayout(client);
            return false;
        }
        boolean placing = candidate && config.bounds().isBlockBox();
        if (!ZoneLocalSession.interactions()) {
            if (placing) Count.BLOCK_USE_REFUSED.hit();
            return !placing && aim.useLocally(player, attack);
        }
        double reach = Math.max(ZoneNativeInteraction.blockReach(player), entityReach);
        boolean placement = item && config.bounds().isBlockBox() && client.hitResult instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK && crossesPlacement(player, first, hit, pos -> ZoneTicketManager.clientOwns(client.getSingleplayerServer(), pos)) != null;
        if (actor == null && !placing && !placement && (plot == null ? !reachesPeer(config, eye, look, reach, local)
                : !ZoneCursorTarget.rejectHit(client))) return aim.useLocally(player, attack);
        if (edge == null) return false;
        if (!ZoneRenderCapture.permits(pick(client, actor))) return false;
        // Crossing a foreign volume on the way to a nearer owned surface is
        // not a peer hit. Keep the matched native target and the vanilla packet.
        if (actor == null && !placing && !placement && selected != null && config.bounds().isBlockBox()
                && !ZoneCursorTarget.rejectHit(client)) return aim.useLocally(player, attack);
        return submitPick(client,config,edge,aim,attack,placing,remote,actor,repeat,plot,selected,first,null);
    }

    /** Keep the clicked coordinates immutable across the client/server thread boundary. */
    private static boolean submitPick(Minecraft client, ZoneSessionState.State config, ZonePlayGate.Edge edge,
                                      ZoneInteractionLook aim, boolean attack, boolean placing, boolean remote,
                                      Integer actor, boolean repeat, UUID plot, BlockPos selected, InteractionHand first, ZoneUse.Placement expected) {
        var player=client.player;
        var id = UUID.randomUUID();
        var identity = ZoneInputRouter.transaction(id, config.epoch());
        // No screen owns the cursor until one actually opens.
        if (!attack && !ZoneInputRouter.opening(identity, true)) {
            Count.BLOCK_INPUT_BUSY.hit();
            return false;
        }
        if (Features.BLOCK_USE && !attack && actor==null) ZoneHeldUse.begin(id,config.epoch(),edge.sequence(),client.options.keyUse.isDown(),ZoneInputRouter.useKeys(client));
        var server = client.getSingleplayerServer();
        // Keep only the immutable hit data. A later client pick can already
        // refer to the next frame when this input reaches the server thread.
        BlockHitResult cursor;
        if (plot==null && actor==null && !attack && selected!=null
                && client.hitResult instanceof BlockHitResult hit && hit.getType()==HitResult.Type.BLOCK
                && selected.equals(hit.getBlockPos()) && !ZoneTicketManager.clientOwns(server,selected)) {
            cursor=hit instanceof ModernTerrain.ProjectedHit ? hit
                : new BlockHitResult(hit.getLocation(),hit.getDirection(),selected,hit.isInside());
        } else cursor=null;
        clickPending = true;
        long queued = System.nanoTime();
        ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_QUEUED, id, config.epoch(), "Queue", 0);
        if (ZoneServerWake.submit(server, () -> {
            ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_STARTED, id, config.epoch(), "Queue", queued);
            try { begin(Nexus.instance.player(server), config, id, edge, aim, attack, placing, remote, actor, repeat,
                actor == null ? plot : null, selected,first,expected,cursor); }
            catch (Exception failed) { error(failed); }
            finally {
                clickPending = false;
                if (!attack && source == null) client.execute(() -> ZoneInputRouter.returned(identity, 0));
                if (attack && source == null) client.execute(() -> dig.finished(id,ZoneDigInput.Result.END));
            }
        })) {
            if (Features.BLOCK_MINE && attack && actor == null) dig.start(id,config.epoch(),player.getInventory().selected);
            if (attack) player.swing(InteractionHand.MAIN_HAND,true);
            return false;
        }
        clickPending = false;
        Count.BLOCK_INPUT_BUSY.hit();
        if (!attack) ZoneInputRouter.returned(identity, 0);
        return false;
    }

    /** Vanilla dispatches this hook during input handling. Advance the
     * post-break delay only once per client tick, even with remapped keys. */
    public static boolean continueAttack(boolean down) {
        if (!down) cancelDig();
        return !ZoneInputRouter.blocked() && !dig.active() && !clickPending && source == null;
    }

    static void cancelDig() {
        if (!dig.active()) return;
        var id = dig.action();
        if (dig.tick(false,-1,-1) != ZoneDigInput.Step.RELEASE) return;
        ZoneServerWake.submit(Minecraft.getInstance().getSingleplayerServer(), () -> {
            var open = source;
            if (open != null && open.id.equals(id)) open.releaseDig();
        });
    }

    static void tickDigInput() {
        if (!dig.active()) return;
        var client = Minecraft.getInstance();
        var view = config();
        if (view == null || !current(view.epoch(),side()) || !ZoneInputRouter.playFocused(client)
                || ZoneInputRouter.blocked() || !client.options.keyAttack.isDown()) {
            cancelDig();
            return;
        }
        var player = client.player;
        var id = dig.action();
        var step = dig.tick(true,view.epoch(),player.getInventory().selected);
        if (step == ZoneDigInput.Step.REPICK) {
            click(client,true,ZoneInputRouter.nextEdge(),true,InteractionHand.MAIN_HAND);
            return;
        }
        if (step != ZoneDigInput.Step.HOLD && step != ZoneDigInput.Step.RELEASE) return;
        if (step == ZoneDigInput.Step.HOLD && !dig.offer(player.getYRot(),player.getXRot())) return;
        if (!ZoneServerWake.submit(client.getSingleplayerServer(), () -> {
            var sample = dig.take(id);
            var open = source;
            if (open == null || !open.id.equals(id) || !open.digging()) return;
            if (step == ZoneDigInput.Step.RELEASE || open.player.getCommandSenderWorld()!=open.level || !current(open.epoch,side())) {
                open.releaseDig();
                return;
            }
            if (sample != null) refreshDig(open,sample);
        })) dig.take(id);
    }

    private static void refreshDig(ZoneLoanSource<ServerPlayer> open, ZoneDigInput.Aim sample) {
        try {
            var aim = new ZoneInteractionLook(sample.yaw(),sample.pitch());
            var hold = ZoneInteractionSpace.hold(open,(ServerLevel)open.player.getCommandSenderWorld(),aim);
            if (hold == null) open.releaseDig();
            else ZoneLocalSession.sendInteraction(open.id,hold);
        } catch (RuntimeException invalid) {
            open.releaseDig();
            error(invalid);
        }
    }

    private static void sendUsePose(ZoneLoanSource<ServerPlayer> open,ServerLevel level) {
        var player=open.player;
        if (!current(open.epoch,side()) || player.getCommandSenderWorld()!=level) return;
        ZoneInteractionSpace.sendUsePose(open,level,ZoneHeldUse.takeRepeat(open.id));
    }

    private static void updateUse(Target open,JsonObject data) {
        var input=open.input;
        var player=open.player;
        var level=(ServerLevel)player.getCommandSenderWorld();
        var state=config();
        var ray=ZoneUse.Ray.read(data);
        var original=input.view.ray();
        if (state==null || !ray.sameReach(original)) return;
        var at=open.frame.origin(data,ray);
        if (!ZoneInteractionFrame.remoteOrigin(state.bounds(),at,side()==1)) { open.closing=true; return; }
        var block=(BlockHitResult)open.hit;
        if (!ZoneInteractionSpace.updatePose(open.frame,level,block.getBlockPos(),at,ray)) {
            open.closing=true;
            return;
        }
        var view=input.renew(ray,data);
        player.absMoveTo(at.x(),at.y(),at.z(),ray.yaw(),ray.pitch());
        ZoneInteractionLook.syncPlacementView(player);
        ZonePlayerKinematics.restore(player,view.motion());
        if (open.resuming() || !input.repeatReady(data,open.use.revision,player.isUsingItem())) return;
        var next=ZoneInteractionSpace.repeat(open.frame,level,player,ray);
        if (next==null || !ZoneTicketManager.ownsPosition(level,next.getBlockPos())) return;
        var box=BlockBoxWorldStore.session(level);
        if (box!=null && box.manifest().layoutRevision()!=open.use.revision) {
            open.closing=true;
            return;
        }
        open.hit=next;
        input.hit=next;
        input.dispatchRepeat();
    }

    private static boolean sameBlock(Target active, ServerLevel level, ZoneUse.Ray ray) {
        var basis = config();
        if (basis==null || !ray.sameReach(active.digRay)
                || !ZoneInteractionFrame.remoteOrigin(basis.bounds(),active.frame.feet(ray),side()==1)) return false;
        var picked = ZoneInteractionSpace.pickRemote(level,active.player,ZoneInteractionSpace.ray(ray));
        return picked instanceof BlockHitResult block && block.getBlockPos().equals(active.mining.getBlockPos());
    }

    private static void updateDig(Target active, JsonObject data) throws Exception {
        try (var ignored=active.enter()) { updateDigAtPose(active,data); }
    }

    private static void updateDigAtPose(Target active, JsonObject data) throws Exception {
        if (active.mining == null || active.closing) return;
        var level = (ServerLevel)active.player.getCommandSenderWorld();
        if (data.get("down").getAsBoolean()) {
            var ray = ZoneUse.Ray.read(data);
            active.frame.physicalOrigin=active.frame.origin(data,ray);
            ray=ZoneInteractionSpace.incoming(active.frame,level,active.player,ray,active.mining.getBlockPos(),false);
            if (ray!=null && sameBlock(active,level,ray)) {
                active.digRay = ray;
                if (active.frame.moving()) active.frame.pose=ray;
                active.player.setPos(vector(ray.origin()));
                active.player.setYRot(ray.yaw());
                active.player.setXRot(ray.pitch());
                ZoneInteractionLook.syncPlacementView(active.player);
                active.until = System.nanoTime() + 500_000_000L;
                return;
            }
            active.retarget = true;
        }
        finish(active,level);
    }

    static ZoneFramePairs.Pick pick(Minecraft client) {
        var player = client.player;
        if (player == null || client.level == null) return ZoneFramePairs.Pick.MISS;
        if (!Features.ENTITY) return pick(client, null);
        var eye = player.getEyePosition();
        var look = ZoneInteractionLook.capture(player).ray();
        double limit = client.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
            && (block instanceof MovingPlots.SpaceHit || MovingPlots.id(client.level, new net.minecraft.world.level.ChunkPos(block.getBlockPos())) != null)
            ? eye.distanceTo(MovingPlots.physical(client.level, block)) : localDistance(client, eye);
        return pick(client, ZoneWorld.aim(point(eye), point(look), Math.min(limit, ZoneNativeInteraction.entityReach(player))));
    }

    private static ZoneFramePairs.Pick pick(Minecraft client, Integer actor) {
        if (actor != null) return ZoneFramePairs.Pick.actor(actor);
        if (client.hitResult instanceof EntityHitResult entity) return ZoneFramePairs.Pick.entity(entity.getEntity().getId());
        if (client.hitResult instanceof ModernTerrain.ProjectedHit hit)
            return ZoneFramePairs.Pick.projection(hit.getBlockPos().asLong(),hit.getDirection().ordinal());
        if (client.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK)
            return ZoneFramePairs.Pick.block(hit.getBlockPos().asLong(), hit.getDirection().ordinal());
        return ZoneFramePairs.Pick.MISS;
    }

    private static double localDistance(Minecraft client, Vec3 eye) {
        var server = client.getSingleplayerServer();
        var hit = client.hitResult;
        if (hit instanceof EntityHitResult entity && (ZoneWorld.roaming(entity.getEntity().getId())
            || ZoneTicketManager.clientOwns(server, entity.getEntity().getRootVehicle().blockPosition()))
            || hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK && ZoneTicketManager.clientOwns(server, block.getBlockPos()))
            return eye.distanceTo(MovingPlots.physical(client.level, hit));
        return Double.POSITIVE_INFINITY;
    }

    static void hint(Minecraft client) {
        if (ZoneLocalSession.interactions() && client.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && client.player != null && config() != null && config().owner() == side() && ZoneCursorTarget.rejectHit(client)
            && client.player.getEyePosition().distanceTo(MovingPlots.physical(client.level, hit)) <= ZoneNativeInteraction.blockReach(client.player)) {
            Nexus.bridge().diagnostics.put("zoneCrosshairPeer", hit.getBlockPos().toShortString());
        } else Nexus.bridge().diagnostics.remove("zoneCrosshairPeer");
    }

    static ZoneUse.Ray localRay(MovingPlots.Pose pose, Vec3 eye, Vec3 look, double eyeHeight,
                                double blockReach, double entityReach, double blocker) {
        return ZoneInteractionSpace.localRay(pose,eye,look,eyeHeight,blockReach,entityReach,blocker);
    }

    private static void begin(ServerPlayer player, ZoneSessionState.State config, UUID id, ZonePlayGate.Edge edge, ZoneInteractionLook aim,
                              boolean attack, boolean candidate, boolean remote, Integer actor, boolean repeat, UUID plot,
                              BlockPos selectedCell,InteractionHand first,ZoneUse.Placement expected,BlockHitResult cursor) throws Exception {
        if (player == null || source != null || target != null || !current(config.epoch(), side())
            || ZoneObserverSession.packetEpoch(player) != config.epoch() || player.containerMenu != player.inventoryMenu
            || !player.inventoryMenu.getCarried().isEmpty() || player.isSpectator() || player.isPassenger() && plot == null) {
            Count.BLOCK_INPUT_INVALID.hit();
            return;
        }
        var level = (ServerLevel) player.getCommandSenderWorld();
        boolean box = config.bounds().isBlockBox();
        if (box ? !ZoneTicketManager.hasBox(level)
            : !ZoneTicketManager.hasZone(level) || !ZoneTicketManager.ownsPosition(level, player.blockPosition())) {
            Count.BLOCK_INPUT_INVALID.hit();
            return;
        }
        if (!ZoneLoanSource.mayOffer(true,ZoneLocalSession.saving())) return;
        var pick = ZoneInteractionSpace.clip(level,player,aim,plot,selectedCell,cursor,box,Features.BLOCK_USE && actor==null && !attack,
            plot!=null && (expected!=null || !player.getMainHandItem().isEmpty() || !player.getOffhandItem().isEmpty()));
        if (pick == null) { Count.BLOCK_PICK_STALE.hit(); return; }
        var frame = pick.frame();
        var ray = pick.input();
        if (actor != null && !actor.equals(ZoneWorld.aim(ray.eye(),ray.look(),Math.min(ray.blocker(),ray.entityReach())))) {
            Count.BLOCK_PICK_CHANGED.hit();
            return;
        }
        var support=pick.support();
        long revision=box ? BlockBoxWorldStore.session(level).manifest().layoutRevision() : config.layoutRevision();
        if (expected!=null && (revision!=expected.revision() || support!=null && !matches(support,expected))) {
            Count.BLOCK_PICK_STALE.hit();
            return;
        }
        var plan = support==null ? Plan.block(null,Route.NATIVE,Route.NATIVE)
            : plan(player,level,pick,candidate,remote,first);
        if (plan==null || !frame.moving() && actor==null && plan.target()==null
                && !reachesPeer(config,vector(ray.eye()),vector(ray.look()),ray.limit(),ray.blocker())) return;

        var request = plan.request(ray,config.epoch(),player.gameMode.getGameModeForPlayer().getId(),
            edge,attack,player.isSecondaryUseActive());
        request.addProperty("offhand",first==InteractionHand.OFF_HAND);
        if (!attack && actor==null && support==null) {
            request.addProperty("layout",revision);
        }
        if (expected!=null) request.add("expected",expected.json());
        if (actor != null) request.addProperty("roamingId",actor);
        frame.write(request,point(player.position()));
        if (repeat) request.addProperty("blockOnly",true);
        if (Features.BLOCK_USE && !attack && actor==null && plan.block()) {
            ZoneHeldUse.request(id,request,ZonePlayerKinematics.capture(player));
        }
        lend(player, level, id, config.epoch(), edge, request, frame);
    }

    private static boolean matches(BlockHitResult hit,ZoneUse.Placement expected) {
        return hit.getBlockPos().asLong()==expected.support() && hit.getDirection().ordinal()==expected.face().ordinal();
    }

    private static Plan plan(ServerPlayer player, ServerLevel level, ZoneInteractionSpace.Pick pick,
                             boolean candidate, boolean remote, InteractionHand first) {
        var frame=pick.frame();
        var box=BlockBoxWorldStore.session(level);
        var hit=pick.support();
        var support=hit.getBlockPos();
        if (!ZoneInteractionSpace.owns(frame,box,support)) {
            var target=new Placement(hit,first,box.manifest().layoutRevision(),0).wire();
            return Plan.block(target,route(player,InteractionHand.MAIN_HAND,remote,hit,box,frame),
                route(player,InteractionHand.OFF_HAND,remote,hit,box,frame));
        }
        if (!Features.ITEM_RESUME) return null;
        var hand=candidate || frame.physical ? placementHand(player,remote,first) : null;
        boolean owner=frame.physical && hand==null;
        if (owner) hand=blockHand(player,first);
        if (!frame.physical) {
            if (!(pick.obstruction() instanceof BlockHitResult own) || !own.getBlockPos().equals(support)
                    || own.getDirection()!=hit.getDirection()) return null;
            var crossing=crossesPlacement(player,first,hit,box::owns);
            if (hand==null || crossing==InteractionHand.MAIN_HAND) hand=crossing;
        }
        if (hand==null && first!=InteractionHand.OFF_HAND && !pick.resolvedLocal()) return null;
        if (!level.mayInteract(player,support)) return null;
        ZoneUse.Start start;
        // No client ran this hand loop, including a PASS falling through to useItem.
        try (var ignored=ZoneInteractionSpace.enter(player,frame); var feedback=ZoneItemUse.continuation(player)) {
            start=ZoneItemUse.start(useHands(player,level,hit,first,hand),owner);
            if (start==null || player.containerMenu!=player.inventoryMenu
                    || player.isUsingItem() || !ZoneInteractionSpace.owns(frame,box,support)) return null;
        }
        int flags=ProxyFlagsExtractor.extract(level,support,box.manifest().bounds()).pack() & 511;
        return Plan.item(new Placement(hit,hand,box.manifest().layoutRevision(),flags).wire(),start);
    }

    private static Route route(ServerPlayer player,InteractionHand hand,boolean remote,BlockHitResult hit,
                               BlockBoxWorldStore.Session box,ZoneInteractionFrame frame) {
        var stack=player.getItemInHand(hand);
        return ZoneItemUse.route(placementItem(stack,remote),
            ZoneTicketManager.localBoxPlacement(player,hand,hit,box::owns)
                || frame.physical && stack.getItem() instanceof BlockItem);
    }

    private static void lend(ServerPlayer player, ServerLevel level, UUID id, long epoch, ZonePlayGate.Edge edge,
                             JsonObject request) throws Exception {
        lend(player,level,id,epoch,edge,request,ZoneInteractionFrame.world());
    }

    private static void lend(ServerPlayer player, ServerLevel level, UUID id, long epoch, ZonePlayGate.Edge edge,
                             JsonObject request, ZoneInteractionFrame frame) throws Exception {
        var box=BlockBoxWorldStore.session(level);
        if (!ZoneLoanSource.mayOffer(current(epoch,side()) && (box==null || box.live()),box!=null && box.saving())) return;
        var loan = loan(player, id, epoch);
        if (box!=null) ZoneLoanSource.prepare(loan,request);
        boolean attack = request.has("attack") && request.get("attack").getAsBoolean();
        // onStopUsing can modify the stack. Finish it under the original write
        // authority before taking the one snapshot that may be claimed.
        if (player.isUsingItem()) player.stopUsingItem();
        if (!ZoneLoanSource.offer(loan,ModernInventory.capture(player),edge,attack ? NativeAttack.CLOCK.elapsed(player) : -1)) return;
        var view = frame.moving() ? ZoneUse.Ray.read(request).eye() : point(player.getEyePosition());
        source = new Source(player, id, epoch, loan, view, request, level.getGameTime(), frame);
        ModernInventory.clear(player);
        // The packet fence prevents use of the old stacks while lent. Keep the last rendered hotbar until settlement.
        try { ZonePlayerCheckpoint.offered(level, player, loan); }
        catch (Exception failed) {
            // The sender still has to take custody of the returned inventory.
            loan.cancel();
            throw failed;
        }
        source.offer();
        Nexus.bridge().diagnostics.put("zoneCrossUseCount", ++sentUses);
        Nexus.bridge().diagnostics.put("zoneInventoryLoan", "OFFERED");
    }

    static void announceSettlement() {
        var state = settled;
        if (state != null && current(state.epoch, side())) state.announce();
    }

    static void receiveReturned(ZoneHandoffControl.Message message) {
        long epoch = message.body().get("epoch").getAsLong();
        int menu = message.body().get("menu").getAsInt();
        if (message.body().has("ack") && message.body().get("ack").getAsBoolean()) {
            var state = settled;
            if (state != null && state.matches(message.crossing(), epoch, menu)) settled = null;
            return;
        }
        var id = ZoneInputRouter.transaction(message.crossing(), epoch);
        Minecraft.getInstance().execute(() -> {
            ZoneInputRouter.returned(id, menu);
            Settlement.ack(message.crossing(), epoch, menu);
        });
    }

    static void receive(ZoneHandoffControl.Message message) {
        var server = ModernPlatform.server();
        if (!ZoneServerWake.submit(server, () -> {
            try {
                var data = message.body();
                long epoch = data.get("epoch").getAsLong();
                var id = message.crossing();
                String kind = data.get("kind").getAsString();
                if (kind.equals("actionResult")) {
                    var pending = source;
                    if (pending != null && pending.matches(id,epoch))
                        settle(pending.level,true);
                    return;
                }
                if (kind.equals("useLayout")) {
                    var outgoing=source;
                    var box=BlockBoxWorldStore.session(server.overworld());
                    if (outgoing!=null && box!=null && current(epoch,side())
                            && outgoing.refreshLayout(id,epoch,data,box.singleBlocks()::release,()->box.manifest().layoutRevision()))
                        publishLayout(box);
                    return;
                }
                if (kind.equals("reserveCell")) {
                    var outgoing = source;
                    var box = BlockBoxWorldStore.session(server.overworld());
                    var returned = returnedItem;
                    if (matches(returned, id, epoch)) {
                        var entry = returned.loan.read();
                        long revision = data.get("revision").getAsLong();
                        boolean valid = box != null && entry != null && entry.resumeItem()
                            && current(epoch, 1 - side()) && returned.player == Nexus.instance.player(server)
                            && returned.use.resume.equals(entry.continuation()) && returned.use.resume.hit().revision()==revision;
                        ZoneLocalSession.sendInteraction(id, ZonePlacementLease.decision(message, at -> {
                            if (!valid || !ZoneInteractionSpace.reserve(returned.frame,box,id,returned.player,
                                    hitPosition(returned.hit),at,revision,true,data)) return false;
                            Count.BLOCK_ITEM_RESERVED.hit();
                            return true;
                        }));
                        return;
                    }
                    ZonePlacementLease.answer(message, outgoing, at -> {
                        if (box==null || !current(epoch,side()) || outgoing.player!=Nexus.instance.player(server)
                                || outgoing.player.isSpectator()) return false;
                        var support=BlockPos.of(outgoing.request.getAsJsonObject("placement").get("support").getAsLong());
                        return ZoneInteractionSpace.reserve(outgoing.frame,box,id,outgoing.player,support,at,
                            data.get("revision").getAsLong(),false,data);
                    });
                    return;
                }
                if (kind.equals("dropFound") || kind.equals("dropProbe") || kind.equals("pickup")) {
                    pickupMessage(Nexus.instance.player(server), id, epoch, data, kind);
                    return;
                }
                if (!current(epoch, 1 - side())) return;
                switch (data.get("kind").getAsString()) {
                    case "use" -> accept(Nexus.instance.player(server), id, epoch, data);
                    case "inventory" -> acceptInventory(Nexus.instance.player(server), id, epoch, data);
                    case "cancel" -> {
                        if (matches(target,id,epoch)) finish(target,target.level);
                    }
                    case "usePose" -> {
                        var open=target;
                        if (!matches(open,id,epoch) || !open.here() || open.input==null || open.closing) return;
                        updateUse(open,data);
                    }
                    case "hold" -> {
                        if (matches(target,id,epoch) && target.here()) updateDig(target,data);
                    }
                    default -> throw new IllegalArgumentException("Unknown zone interaction request");
                }
            } catch (Exception failed) { error(failed); }
        })) Nexus.bridge().diagnostics.put("zoneInteractionError", "交互安全点队列已满");
    }

    private static boolean accepts(ServerPlayer player, long epoch, int mode) {
        if (player == null || source != null || target != null || clickPending || !ZoneObserverSession.observes(player)
            || player.containerMenu != player.inventoryMenu || config() == null) return false;
        var level = (ServerLevel) player.getCommandSenderWorld();
        var box = BlockBoxWorldStore.session(level);
        return ZoneLocalSession.acceptsAction(epoch, mode, box != null && !box.archived()
            ? box.live() : ZoneTicketManager.hasZone(level));
    }

    private static void acceptInventory(ServerPlayer player, UUID id, long epoch, JsonObject data) throws Exception {
        if (!Features.LEGACY_INVENTORY) return;
        int requestedMode = data.get("mode").getAsInt();
        if (!accepts(player, epoch, requestedMode) || !ZoneLocalSession.presentation().presentationReady()) return;
        var mode = GameType.byId(requestedMode);
        var loan = loan(player, id, epoch);
        var entry = loan.claimInventory(ZoneUse.edge(data));
        if (entry == null) return;
        var level = (ServerLevel) player.getCommandSenderWorld();
        var proxy = new Target(player, id, epoch, loan, null, 0, ZoneInteractionFrame.world());
        target = proxy;
        try {
            ModernInventory.load(player, level, entry.inventory());
            proxy.loanLoaded = true;
            if (!switchMode(player, mode)) return;
            syncInventory(player);
            proxy.bindMenu(player.inventoryMenu);
            proxy.inventoryView = new InventoryView(id, mode);
        } finally {
            if (proxy.inventoryView == null) finish(proxy, level);
        }
    }

    static InventoryView inventoryView() {
        var open = target;
        return open == null || open.closing ? null : open.inventoryView;
    }

    static boolean inventoryProxy() { return inventoryView() != null; }

    static void returnInventory() {
        var open = target;
        if (open != null && open.inventoryScreen() && !open.closing) open.reopenLocal = true;
    }

    static void inventoryClosed(UUID id) {
        var open = target;
        // The play connection orders the final slot updates before Close. Only fall back if the screen sent no Close.
        if (open != null && open.id.equals(id) && open.inventoryScreen() && open.closeDeadline == 0)
            open.closeDeadline = System.nanoTime() + 500_000_000L;
    }

    private static boolean matches(Target current, UUID id, long epoch) {
        return current != null && current.id.equals(id) && current.epoch == epoch;
    }

    private static void accept(ServerPlayer player, UUID id, long epoch, JsonObject data) throws Exception {
        if (returnedItem != null) {
            releaseReturnedItem(returnedItem.level, false);
            if (returnedItem != null) return;
        }
        int requestedMode = data.get("mode").getAsInt();
        if (!accepts(player, epoch, requestedMode)) return;
        var level = (ServerLevel) player.getCommandSenderWorld();
        var basis = config();
        if (basis == null || !(basis.bounds().isBlockBox() ? ZoneTicketManager.hasBox(level) : ZoneTicketManager.hasZone(level))) return;
        var input = ZoneUse.Ray.read(data);
        var physicalInput=input;
        var plan=Plan.read(data);
        if (plan.target()!=null && (!basis.bounds().isBlockBox() || data.get("attack").getAsBoolean())) return;
        var placement=plan.target()==null ? null : Placement.read(plan.target());
        var frame=ZoneInteractionFrame.read(data);
        var physical=frame.origin(data,input);
        if (!ZoneInteractionFrame.remoteOrigin(basis.bounds(),physical,side()==1)) return;
        input=ZoneInteractionSpace.incoming(frame,level,player,input,frame.cell==null ? null : BlockPos.of(frame.cell),
            !plan.block());
        if (input==null) {
            Count.BLOCK_PICK_STALE.hit();
            var stale=loan(player,id,epoch);
            ZoneLoanSource.prepare(stale,data);
            if (stale.cancel()!=null) ZoneLoanSource.completed(id,epoch);
            return;
        }
        var eye = vector(input.eye());
        var aim = new ZoneInteractionLook(input.yaw(), input.pitch());
        var look = aim.ray();
        var origin = vector(input.origin());
        double blockReach = input.blockReach(), entityReach = input.entityReach(), blocker = input.blocker();
        if (vector(input.look()).distanceToSqr(look) > .000001) return;
        GameType mode = GameType.byId(requestedMode);
        var loan = loan(player, id, epoch);
        if (basis.bounds().isBlockBox()) ZoneLoanSource.prepare(loan,data);
        var ray = new Ray(eye, look, blockReach, entityReach, blocker);
        var hit = placement == null ? ZoneInteractionSpace.pickRemote(level, player, ray)
            : acceptPlacement(level, player, ray, placement,frame.id,data);
        if (placement!=null && hit instanceof EntityHitResult) {
            Count.BLOCK_PICK_ENTITY_FIRST.hit();
            plan=Plan.block(null,Route.NATIVE,Route.NATIVE);
        } else if (placement!=null && plan.block() && hit instanceof BlockHitResult nativeHit)
            plan=Plan.block(new Placement(nativeHit,placement.hand,placement.revision,0).wire(),plan.main(),plan.off());
        if (data.has("expected") && (!(hit instanceof BlockHitResult block)
                || !matches(block,ZoneUse.Placement.read(data.getAsJsonObject("expected"))))) hit=null;
        if (hit instanceof BlockHitResult block && data.has("layout") && placement==null) {
            long revision=data.get("layout").getAsLong();
            long actual=basis.bounds().isBlockBox() ? BlockBoxWorldStore.session(level).manifest().layoutRevision() : basis.layoutRevision();
            if (actual!=revision) hit=null;
            var first=data.get("offhand").getAsBoolean() ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            plan=Plan.block(new Placement(block,first,revision,0).wire(),Route.NATIVE,Route.NATIVE);
        }
        if (data.has("blockOnly") && hit instanceof EntityHitResult) hit = null;
        if (!ZoneInteractionRules.enabled(data.get("attack").getAsBoolean(), hit instanceof EntityHitResult, frame.moving())
                || !plan.block() && !Features.ITEM_RESUME) hit = null;
        if (!ZoneInteractionSpace.matches(frame,level,hit)) hit=null;
        // A stale aim hint must never turn into a click on a different actor or on a block behind it.
        if (data.has("roamingId") && (!(hit instanceof EntityHitResult selected)
            || selected.getEntity().getId() != data.get("roamingId").getAsInt() || !ModernTerrain.nativeMob(selected.getEntity()))) hit = null;
        if (hit == null) {
            Count.BLOCK_PICK_REJECTED.hit();
            if (loan.cancel()!=null) ZoneLoanSource.completed(id,epoch);
            return;
        }
        var edge = ZoneUse.edge(data);
        var entry = loan.claim(edge);
        if (entry == null) return;
        var proxy = new Target(player, id, epoch, loan, hit, hit instanceof EntityHitResult ? entityReach : blockReach, frame);
        frame.physicalOrigin=physical;
        if (frame.moving()) frame.pose=input;
        if (data.get("attack").getAsBoolean() && hit instanceof BlockHitResult) proxy.digRay = input;
        target = proxy;
        try {
            ModernInventory.load(player, level, entry.inventory());
            proxy.loanLoaded = true;
            proxy.use=new ZoneItemUse.Dispatch(plan,
                sealed(player.getMainHandItem()),sealed(player.getOffhandItem()));
            if (!switchMode(player, mode)) return;
            boolean nativeUse=data.has("nativeUse") && !data.get("attack").getAsBoolean()
                && hit instanceof BlockHitResult && plan.block();
            if (!frame.moving() || nativeUse && frame.physical) {
                proxy.observer=ZoneInteractionLook.Observer.capture(player);
                if (nativeUse) {
                    var p=physicalInput.origin();
                    player.absMoveTo(p.x(),p.y(),p.z(),physicalInput.yaw(),physicalInput.pitch());
                    ZoneInteractionLook.syncPlacementView(player);
                } else aim.placeRemote(player, origin);
            }
            player.setShiftKeyDown(data.has("secondary") && data.get("secondary").getAsBoolean());
            syncInventory(player);
            if (nativeUse) {
                var view=ZoneHeldUse.View.read(physicalInput,data);
                proxy.input=new ZoneNativeUse(proxy,edge.sequence(),view,(BlockHitResult)hit);
                try {
                    ZonePlayerKinematics.restore(player,view.motion());
                    proxy.input.attach();
                } catch (RuntimeException | LinkageError failure) {
                    proxy.endInput();
                    throw new IllegalStateException("Cannot bind the borrowed native use",failure);
                }
                return;
            }
            action.set(proxy);
            long started = System.nanoTime();
            try (var ignored=proxy.enter()) {
                proxy.acted = interact(proxy, level, data.get("attack").getAsBoolean(), entry.attackTicks(),data.get("offhand").getAsBoolean());
            }
            if (hit instanceof EntityHitResult && !data.get("attack").getAsBoolean())
                (proxy.acted ? Count.ACTOR_USE_CONSUMED : Count.ACTOR_USE_UNCONSUMED).hit();
            ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_APPLIED,
                id,epoch,"NativeAction",started);
            if (player.containerMenu != player.inventoryMenu) {
                proxy.bindMenu(player.containerMenu);
                Nexus.bridge().diagnostics.put("zoneCrossMenuOpens", ++openedMenus);
                Nexus.bridge().diagnostics.put("zoneCrossMenu", proxy.menu.containerId);
            }
            Nexus.bridge().diagnostics.put("zoneLastCrossInteraction", id.toString());
        } finally {
            action.remove();
            if (proxy.menu == null && proxy.mining == null && proxy.input==null) finish(proxy, level);
        }
    }

    static PoseScope menuPose(Player player) {
        var open=target;
        return open!=null && open.player==player && player.containerMenu!=player.inventoryMenu ? open.enter() : null;
    }

    private static boolean interact(Target proxy, ServerLevel level, boolean attack, int attackTicks,boolean offhand) throws IOException {
        var player = proxy.player;
        if (proxy.hit instanceof EntityHitResult entity) {
            var target = entity.getEntity();
            if (attack) {
                proxy.attackSpent = NativeAttack.hit(player,target,attackTicks);
                return true;
            }
            for (var hand : InteractionHand.values()) {
                if (offhand && hand==InteractionHand.MAIN_HAND) continue;
                var stack = player.getItemInHand(hand);
                if (!ForgeWorldAdapter.itemEnabled(stack,level)) return false;
                var offset = entity.getLocation().subtract(target.position());
                var result = ModernPlatform.interact(player, target, offset, hand);
                if (result == null) result = target.interactAt(player, offset, hand);
                if (!result.consumesAction()) result = player.interactOn(target, hand);
                if (consumed(player, hand, result)) return true;
                if (player.containerMenu != player.inventoryMenu) return false;
                if (!stack.isEmpty() && consumed(player, hand, player.gameMode.useItem(player, level, stack, hand))) return true;
            }
            return false;
        }
        var block = (BlockHitResult) proxy.hit;
        if (!level.mayInteract(player, block.getBlockPos())) return false;
        if (!proxy.use.plan.block()) {
            var plan=Placement.read(proxy.use.plan.target());
            var stack=player.getItemInHand(plan.hand);
            if (stack.isEmpty()) return false;
            if (proxy.use.returnItem(sealed(stack))) return false;
            var outcome=proxy.use.plan.start()==ZoneUse.Start.AIR ? air(player,level,plan.hand)
                : projectedItem(BlockBoxWorldStore.session(level),player,proxy.id,proxy.epoch,proxy.frame,plan,plan.supportFlags);
            proxy.use.completed(outcome);
            if (outcome==Outcome.REJECTED) proxy.loanLoaded=false;
            return outcome==Outcome.CONSUMED;
        }
        if (attack) {
            var state = level.getBlockState(block.getBlockPos());
            ZoneNativeInteraction.breakAction(player, level, block, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK);
            if (!player.isCreative() && ZoneNativeMining.stage(player,block.getBlockPos()) >= 0
                    && level.getBlockState(block.getBlockPos()) == state) {
                proxy.mining = block;
                proxy.until = System.nanoTime() + 500_000_000L;
            }
            return true;
        }
        return useHands(player,level,block,offhand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND,null)==Outcome.CONSUMED;
    }

    private static boolean capture(BlockBoxWorldStore.Session box, ServerPlayer player, UUID id, long epoch,
                                   ZoneInteractionFrame frame, Placement plan, int flags,
                                   java.util.function.BooleanSupplier call) throws IOException {
        return box.singleBlocks().place(player,plan.hit.getBlockPos(),plan.revision,flags,frame.id,
            new ZonePlacementLease(id,epoch,plan.revision,box.singleBlocks()::observed),call);
    }

    private static final class ItemHook {
        static final boolean BOUND = ZoneTicketManager.hasFence(ServerPlayerGameMode.class, ZoneItemUse.Bound.class);
    }

    private static boolean consumed(ServerPlayer player, InteractionHand hand, InteractionResult result) {
        if (!result.consumesAction()) return false;
        if (result.shouldSwing()) player.swing(hand, true);
        return true;
    }

    private static java.util.Optional<InteractionResult> useOn(ServerPlayerGameMode mode, ServerPlayer player,
            ServerLevel level, ItemStack stack, InteractionHand hand, BlockHitResult hit,
            InteractionHand split, ZoneNativeUse input) {
        return ZoneItemUse.dispatch(player,stack,hand,hit,hand==split,ItemHook.BOUND,input,
            () -> mode.useItemOn(player,level,stack,hand,hit));
    }

    private static Outcome useHands(ServerPlayer player, ServerLevel level, BlockHitResult hit,
                                    InteractionHand first,InteractionHand split) {
        for (var hand : InteractionHand.values()) {
            if (hand.ordinal()<first.ordinal()) continue;
            var stack = player.getItemInHand(hand);
            if (!ForgeWorldAdapter.itemEnabled(stack,level)) return Outcome.STOP;
            var used = useOn(player.gameMode,player,level,stack,hand,hit,split,null);
            if (used.isEmpty()) return !stack.isEmpty() && player.getItemInHand(hand)==stack ? Outcome.ITEM : Outcome.STOP;
            var result = used.get();
            if (consumed(player, hand, result)) return Outcome.CONSUMED;
            if (result == InteractionResult.FAIL || player.containerMenu != player.inventoryMenu || player.isUsingItem()) return Outcome.STOP;
            if (hand==split && !stack.isEmpty() && sealed(stack)) return Outcome.AIR;
            if (!stack.isEmpty() && consumed(player, hand, player.gameMode.useItem(player, level, stack, hand))) return Outcome.CONSUMED;
        }
        return Outcome.STOP;
    }

    static boolean useBlockOnProjection(ServerPlayer player, InteractionHand hand, BlockHitResult hit) {
        return finishItem(player,hand,hit)==Outcome.CONSUMED;
    }

    private static Outcome finishItem(ServerPlayer player, InteractionHand hand, BlockHitResult hit) {
        var stack=player.getItemInHand(hand);
        if (stack.isEmpty() || sealed(stack)
                || !ForgeWorldAdapter.itemEnabled(stack,player.getCommandSenderWorld())) return Outcome.STOP;
        try (var ignored=ZoneItemUse.continuation(player)) {
            var original=stack.copy();
            var result=stack.useOn(new UseOnContext(player,hand,hit));
            if (player.gameMode.isCreative()) stack.setCount(original.getCount());
            if (!result.consumesAction()) return result==InteractionResult.FAIL ? Outcome.STOP : Outcome.PASS;
            net.minecraft.advancements.CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(player,hit.getBlockPos(),original);
            consumed(player,hand,result);
            return Outcome.CONSUMED;
        }
    }

    private static Outcome air(ServerPlayer player,ServerLevel level,InteractionHand hand) {
        if (player.containerMenu!=player.inventoryMenu || player.isUsingItem()) return Outcome.STOP;
        var stack=player.getItemInHand(hand);
        if (stack.isEmpty()) return Outcome.PASS;
        if (sealed(stack) || !ForgeWorldAdapter.itemEnabled(stack,level)) return Outcome.STOP;
        try (var ignored=ZoneItemUse.continuation(player)) {
            return consumed(player,hand,player.gameMode.useItem(player,level,stack,hand)) ? Outcome.CONSUMED : Outcome.PASS;
        }
    }

    private static Outcome projectedItem(BlockBoxWorldStore.Session box,ServerPlayer player,UUID id,long epoch,
                                         ZoneInteractionFrame frame,Placement plan,int flags) throws IOException {
        var call=new ZonePlacementLease.Invocation<>(()->finishItem(player,plan.hand,plan.hit),
            result->result==Outcome.CONSUMED,box.singleBlocks()::hasWrites);
        if (call.rejected(capture(box,player,id,epoch,frame,plan,flags,call))) return Outcome.REJECTED;
        return call.result==Outcome.PASS ? air(player,box.level(),plan.hand) : call.result;
    }

    private static boolean sealed(ItemStack stack) { return stack.getItem() instanceof StoredItem; }

    static boolean placementItem(ItemStack stack, boolean remote) {
        return !stack.isEmpty() && ZoneInteractionRules.placementItem(
            sealed(stack), remote, stack.getItem() instanceof BlockItem);
    }

    static InteractionHand placementHand(net.minecraft.world.entity.player.Player player, boolean remote) {
        return placementHand(player,remote,InteractionHand.MAIN_HAND);
    }

    private static InteractionHand placementHand(Player player,boolean remote,InteractionHand first) {
        for (var hand : InteractionHand.values()) {
            if (hand.ordinal()<first.ordinal()) continue;
            var stack = player.getItemInHand(hand);
            if (stack.isEmpty()) continue;
            if (placementItem(stack, remote)) return hand;
        }
        return null;
    }

    private static InteractionHand blockHand(Player player,InteractionHand first) {
        for (var hand:InteractionHand.values())
            if (hand.ordinal()>=first.ordinal() && player.getItemInHand(hand).getItem() instanceof BlockItem) return hand;
        return null;
    }

    private static InteractionHand crossesPlacement(Player player, InteractionHand first, BlockHitResult hit,
                                               java.util.function.Predicate<BlockPos> owns) {
        if (!owns.test(hit.getBlockPos())) return null;
        for (var hand : InteractionHand.values()) {
            if (hand.ordinal()<first.ordinal()) continue;
            var stack = player.getItemInHand(hand);
            if (!(stack.getItem() instanceof BlockItem) && !sealed(stack)) continue;
            var at = sealed(stack) ? hit.getBlockPos().relative(hit.getDirection())
                : ZoneTicketManager.placementCell(player, hand, hit);
            if (ZoneInteractionRules.placeOnPeer(true, owns.test(at), hit.getBlockPos().relative(hit.getDirection()).equals(at)))
                return hand;
        }
        return null;
    }

    private static HitResult acceptPlacement(ServerLevel level, ServerPlayer player, Ray ray, Placement placement,
                                             UUID space, JsonObject request) {
        var support = placement.hit.getBlockPos();
        // An ordinary remote block is re-picked on the native owner. Only
        // that pick supplies a face/point. The sender's proxy is not a ray test.
        var session = BlockBoxWorldStore.session(level);
        if (session==null) return null;
        if (space==null && placement.supportFlags==0) {
            var nativeHit=ZoneInteractionSpace.pickRemote(level,player,ray);
            boolean accepted = nativeHit instanceof EntityHitResult entity
                ? ZoneUse.entityBeforeSupport(request,ray.eye().distanceTo(entity.getLocation()),ray.entityReach(),
                    ray.eye().distanceTo(placement.hit.getLocation()))
                : nativeHit instanceof BlockHitResult block && block.getBlockPos().equals(support);
            if (!accepted) {
                (nativeHit==null ? Count.BLOCK_PICK_MISS : Count.BLOCK_PICK_CHANGED).hit();
                return null;
            }
            if (session.singleBlocks().accepts(support,placement.revision,0,null)) return nativeHit;
            Count.BLOCK_PICK_STALE.hit();
            return null;
        }
        var to = placement.hit.getLocation().subtract(ray.eye());
        double distance = to.length();
        if (ray.blockReach() <= 0 || distance > ray.blockReach() || distance > ray.blocker() + .001 || to.dot(ray.look()) < distance - .001) return null;
        if (!session.singleBlocks().accepts(support,placement.revision,placement.supportFlags,space)) return null;
        var obstruction = ZoneInteractionSpace.pickRemote(level, player, ray);
        if (placement.supportFlags != 0)
            return obstruction == null && Math.abs(distance - ray.blocker()) <= .001 ? placement.hit : null;
        return obstruction instanceof BlockHitResult own && own.getBlockPos().equals(support)
            && own.getDirection() == placement.hit.getDirection() ? own : null;
    }

    private static boolean reachesPeer(ZoneSessionState.State config, Vec3 eye, Vec3 look, double reach, double local) {
        return config.bounds().isBlockBox()
            ? ZoneInteractionRules.reachesPeer(config.bounds(), side() == 1, eye.x, eye.y, eye.z, look.x, look.y, look.z, reach, local)
            : ZoneInteractionRules.reachesPeer(config.bounds(), eye.x, eye.z, look.x, look.z, reach, local);
    }

    private static final ThreadLocal<ItemEntity> pickingUp = new ThreadLocal<>();

    private static boolean canCollect(ServerPlayer player, long epoch) {
        return Features.DROPS_PICKUP && player != null && source == null && target == null && !clickPending && current(epoch, side())
            && ZoneObserverSession.packetEpoch(player) == epoch && player.isAlive() && !player.isSpectator()
            && !player.isUsingItem() && !player.isPassenger() && player.containerMenu == player.inventoryMenu
            && cursorAndCraftingEmpty(player);
    }

    private static void pickupMessage(ServerPlayer player, UUID id, long epoch, JsonObject data, String kind) throws Exception {
        if (!Features.DROPS_PICKUP) return;
        if (player == null || !ZoneLocalSession.interactions() || !(player.getCommandSenderWorld() instanceof ServerLevel level)
            || source != null || target != null || player.containerMenu != player.inventoryMenu) return;
        var drops = ModernDrops.current(level);
        if (drops == null) return;
        if (kind.equals("dropFound")) {
            if (!canCollect(player, epoch)) return;
            var at = MovingPlots.pickupPosition(level,config().bounds(),player.position());
            var request = drops.offer(id, epoch, point(at), player.gameMode.getGameModeForPlayer().getId());
            if (request != null) lend(player, level, id, epoch, null, request);
            return;
        }
        if (!current(epoch, 1-side()) || !ZoneObserverSession.observes(player)) return;
        var at = ZoneUse.Point.read(data, "");
        var bounds = config().bounds();
        if (!bounds.isBlockBox() && com.nobodiiiii.nexus.runtime.DropLedger.owns(bounds.playerSpace(), side() == 1, at)
            || !bounds.nearDrops(side() == 1,at.x(),at.y(),at.z())) return;
        if (kind.equals("dropProbe")) {
            var near = player.getBoundingBox().move(vector(at).subtract(player.position())).inflate(1, .5, 1);
            if (!drops.nearby(near).isEmpty()) drops.invite(id, epoch, at);
            return;
        }
        int mode = data.get("mode").getAsInt();
        if (mode < 0 || mode > 2 || !drops.accepts(id, epoch, at)) return;
        var loan = loan(player, id, epoch);
        var previous = player.gameMode.getGameModeForPlayer();
        var origin = player.position();
        player.setPos(at.x(), at.y(), at.z());
        try {
            var eligible = drops.nearby(player.getBoundingBox().inflate(1, .5, 1));
            drops.pickup(loan, eligible, new ZoneDrops.Touch<ItemEntity>() {
                private boolean ready;
                public void load(ZoneInventoryLoan.Inventory inventory) throws Exception {
                    ModernInventory.load(player, level, inventory);
                    ready = switchMode(player, GameType.byId(mode));
                }
                public void touch(ItemEntity entity) {
                    if (!ready) return;
                    pickingUp.set(entity);
                    try { entity.playerTouch(player); }
                    finally { pickingUp.remove(); }
                }
                public ZoneInventoryLoan.Inventory result() { return ModernInventory.capture(player); }
            });
        } finally {
            ModernInventory.clear(player);
            switchMode(player, previous);
            player.setPos(origin.x, origin.y, origin.z);
            syncInventory(player);
        }
    }

    static boolean pickingUp(ServerPlayer player, Entity entity) {
        return entity == pickingUp.get() && ZoneObserverSession.observes(player);
    }

    static boolean pickupDuringUse(ServerPlayer player,ItemEntity item,ServerLevel level) {
        var open=action.get();
        if (open==null || open!=target || !borrowing(open,player) || open.level!=level || open.input==null
                || !level.getServer().isSameThread() || !open.input.executingInput()
                || !current(open.epoch,1-side()) || !useBound(open,level)
                || !item.isAlive() || level.getEntity(item.getId())!=item) return false;
        try { return open.holdsInventory(); }
        catch (IOException failure) { error(failure); return false; }
    }

    static void tick(ServerLevel level) {
        try {
            var lending=source;
            if (lending!=null && lending.level==level && lending.nativeUse() && ZoneHeldUse.needsPose(lending.id)) sendUsePose(lending,level);
            releaseReturnedItem(level, false);
            var config = config();
            if (config != null && !level.players().isEmpty() && canCollect(level.players().get(0), config.epoch())) {
                var drops = ModernDrops.current(level);
                if (drops != null) drops.probe(config, point(MovingPlots.pickupPosition(level,config.bounds(),level.players().get(0).position())));
            }
            var incoming = target;
            if (incoming!=null && incoming.level==level && !incoming.here()) finish(incoming,level);
            else if (incoming != null && incoming.level == level) {
                var player = incoming.player;
                if (incoming.menu!=null && incoming.input!=null && incoming.input.settleTasks()) incoming.endInput();
                if (!incoming.inventoryScreen() && !incoming.closing && (incoming.menu != null || incoming.input!=null)
                    && player.containerMenu != incoming.menu && player.containerMenu != player.inventoryMenu)
                    incoming.bindMenu(player.containerMenu);
                // A held input needs only its ownership and lifetime checked here.
                // Moving the observer to storage and back would reindex it twice per tick.
                try (var ignored=incoming.input==null ? incoming.enter() : null) {
                    if (incoming.closing || incoming.finishRequested || incoming.presentation.rejected()
                        || !current(incoming.epoch, 1 - side()) || !ZoneLocalSession.handoffAvailable()
                        || incoming.closeDeadline != 0 && System.nanoTime() >= incoming.closeDeadline
                        || (incoming.menu!=null || incoming.input!=null && incoming.input.showing()) && incoming.presentationExpired(System.nanoTime())
                        || incoming.input!=null && (incoming.input.finished() || incoming.resuming() || !useBound(incoming,level))
                        || incoming.input==null && !inRange(incoming, level)
                        || incoming.menu != null && (incoming.menu != player.containerMenu || !incoming.menu.stillValid(player))) {
                        finish(incoming, level);
                    } else if (incoming.inventoryDirty && player.containerMenu == player.inventoryMenu
                            && cursorAndCraftingEmpty(player)) {
                        incoming.loan.checkpointInventory(ModernInventory.capture(player));
                        incoming.inventoryDirty = false;
                    } else if (incoming.mining != null) {
                        int stage = ZoneNativeMining.stage(player,incoming.mining.getBlockPos());
                        boolean abort = stage < 0 || System.nanoTime() >= incoming.until;
                        if (!abort && stage < 10) return;
                        if (!abort && !sameBlock(incoming,level,incoming.digRay)) abort = true;
                        action.set(incoming);
                        try { ZoneNativeInteraction.breakAction(player, level, incoming.mining,
                            abort ? ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                                : ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK); }
                        finally { action.remove(); }
                        incoming.mining = null;
                        finish(incoming, level);
                    }
                }
            }
            settle(level,false);
        } catch (Exception failed) { error(failed); }
    }

    private static void settle(ServerLevel level, boolean notified) throws Exception {
        var outgoing = source;
        if (outgoing != null && outgoing.level == level) {
            boolean valid = outgoing.player.getCommandSenderWorld()==level && current(outgoing.epoch, side());
            var eye = valid ? ZoneInteractionSpace.currentEye(outgoing,level) : null;
            valid &= eye!=null;
            var entry = outgoing.poll(valid, eye,notified);
            if (entry != null) {
                int recovered = outgoing.attackRecovery(entry,level.getGameTime());
                if (!outgoing.applied()) {
                    var box = BlockBoxWorldStore.session(level);
                    if (box != null) {
                        if (outgoing.request == null && box.inventoryOnly()) com.nobodiiiii.nexus.box.BoxMigration.refresh(box);
                        box.singleBlocks().release(outgoing.id);
                        if (outgoing.placement()) publishLayout(box);
                    }
                    // Keep the returned receipt current through the native placement.
                    // A failed settlement must not reload the old stack or use it twice.
                    if (!outgoing.itemResumed) {
                        ModernInventory.load(outgoing.player, level, entry.inventory());
                        if (valid && (box==null ? ZoneTicketManager.hasZone(level) : box.live()) && outgoing.canResumeItem(entry)) {
                            outgoing.itemResumed = true;
                            outgoing.nextHand=resumeItem(outgoing,box,entry);
                        }
                    }
                    ZonePlayerCheckpoint.returned(level, outgoing);
                    if (recovered >= 0) NativeAttack.CLOCK.recover(outgoing.player,recovered);
                    syncInventory(outgoing.player);
                }
                outgoing.settle(entry);
                source = null;
                Nexus.bridge().diagnostics.put("zoneInventoryLoan", "RETURNED");
                Nexus.bridge().diagnostics.put("zoneCrossInventoryReturns", ++returnedLoans);
                if (outgoing.pickup()) return;
                settled = new Settlement(outgoing.id, outgoing.epoch, entry.menu());
                var identity = ZoneInputRouter.transaction(outgoing.id, outgoing.epoch);
                int menu = entry.menu();
                boolean inventory = outgoing.inventory();
                boolean back = entry.reopenLocal(), acted = entry.acted();
                Minecraft.getInstance().execute(() -> {
                    dig.finished(outgoing.id,entry.digResult());
                    if (recovered >= 0 && current(outgoing.epoch,side()))
                        NativeAttack.CLOCK.recover(Minecraft.getInstance().player,recovered);
                    ZoneInputRouter.returned(identity, menu);
                    if (inventory) ZoneInventorySwitch.returned(identity, back, acted);
                    if (outgoing.nextHand) nextHand(outgoing,entry);
                });
            }
        }
    }

    private static void publishLayout(BlockBoxWorldStore.Session box) {
        var host=ZoneLocalSession.main();
        if (!box.special() && host!=null) host.nativeLayout(box.manifest());
    }

    private static boolean resumeItem(ZoneLoanSource<ServerPlayer> outgoing, BlockBoxWorldStore.Session box,
                                      ZoneInventoryLoan.Entry entry) throws Exception {
        var owner=outgoing.player;
        var resume=entry.continuation();
        var plan=Placement.read(resume.hit());
        var frame=outgoing.frame;
        boolean local=!Plan.read(outgoing.request).block();
        if (owner.containerMenu!=owner.inventoryMenu || owner.isUsingItem() || owner.isSpectator()) return false;
        if (box==null) {
            // A streamed column already has a read mirror. It never grants
            // single-cell authority, and all native writes keep their column fence.
            var level=(ServerLevel)owner.getCommandSenderWorld();
            var at=plan.hit.getBlockPos();
            if (local || config().layoutRevision()!=plan.revision || !ZoneTicketManager.remoteMechanicCell(level,at)
                    || !level.hasChunkAt(at)) return false;
            var used=resume.stage()==Stage.AIR ? Outcome.PASS : finishItem(owner,plan.hand,plan.hit);
            return used==Outcome.PASS && air(owner,level,plan.hand)==Outcome.PASS && plan.hand==InteractionHand.MAIN_HAND
                && owner.containerMenu==owner.inventoryMenu && !owner.isUsingItem();
        }
        if (box.manifest().layoutRevision()!=plan.revision || frame.physical && frame.pose==null
                || ZoneInteractionSpace.ownsSupport(frame,box,plan.hit.getBlockPos())!=local) return false;
        Outcome outcome;
        try (var ignored=ZoneInteractionSpace.enter(owner,frame)) {
            switch (resume.stage()) {
                case NEXT_HAND -> outcome=Outcome.PASS;
                case AIR -> outcome=air(owner,box.level(),plan.hand);
                case USE_ON -> {
                    if (!local && plan.supportFlags==0) return false;
                    Count.BLOCK_ITEM_RESUMED.hit();
                    outcome=Outcome.REJECTED;
                    try {
                        outcome=projectedItem(box,owner,outgoing.id,outgoing.epoch,frame,plan,local ? 0 : plan.supportFlags);
                    } finally {
                        if (outcome==Outcome.REJECTED) {
                            ModernInventory.load(owner,box.level(),entry.inventory());
                            Count.BLOCK_ITEM_REJECTED.hit();
                        }
                    }
                    publishLayout(box);
                }
                default -> throw new IllegalStateException();
            }
        }
        return outcome==Outcome.PASS && plan.hand==InteractionHand.MAIN_HAND && owner.containerMenu==owner.inventoryMenu
            && !owner.isUsingItem() && box.manifest().layoutRevision()==plan.revision;
    }

    // Continue the same edge only after the old receipt has settled. Revalidate
    // the support and its revision on the integrated server before lending again.
    private static void nextHand(ZoneLoanSource<ServerPlayer> outgoing,ZoneInventoryLoan.Entry entry) {
        var client=Minecraft.getInstance();
        var config=config();
        if (config==null || !current(outgoing.epoch,side()) || !ZoneInputRouter.playFocused(client)
                || ZoneInputRouter.blocked() || !ZoneLocalSession.interactions()) return;
        var expected=entry.continuation().hit();
        var selected=BlockPos.of(expected.support());
        var hand=InteractionHand.OFF_HAND;
        boolean remote=ZoneInventorySwitch.remoteSelected();
        boolean candidate=placementItem(client.player.getItemInHand(hand),remote);
        submitPick(client,config,entry.edge(),ZoneInteractionLook.capture(client.player),false,candidate,remote,null,false,
            outgoing.frame.id,selected,hand,expected);
    }

    /** Only the still-current returned receipt can request actual snapshot positions.
     * The same ledger releases them when the item owner settles that receipt. */
    private static void releaseReturnedItem(ServerLevel level, boolean closing) throws IOException {
        var open = returnedItem;
        if (open == null || open.level != level) return;
        if (!closing && current(open.epoch, 1 - side()) && open.loan.read() != null) return;
        var box = BlockBoxWorldStore.session(level);
        if (open.frame.reserving && box != null) {
            box.singleBlocks().release(open.id);
            Count.BLOCK_ITEM_RELEASED.hit();
            publishLayout(box);
        }
        returnedItem = null;
    }

    private static void finish(Target open, ServerLevel level) throws Exception {
        if (open.input!=null && !open.input.settleTasks()) { open.finishRequested=true; return; }
        try (var ignored=open.enter()) {
            finishAtPose(open,level);
        } finally {
            if (open.observer!=null && open.here()) {
                var saved=open.observer;
                open.observer=null;
                saved.look().placeRemote(open.player,saved.position());
                open.player.setYHeadRot(saved.head());
            }
        }
    }

    private static void finishAtPose(Target open, ServerLevel level) throws Exception {
        open.closing = true;
        open.bindViewer(null);
        open.endInput();
        var player = open.player;
        if (player.isUsingItem()) player.stopUsingItem();
        if (open.mining != null && open.here()) {
            action.set(open);
            try { ZoneNativeInteraction.breakAction(player, level, open.mining, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK); }
            finally { action.remove(); }
            open.mining = null;
        }
        if (player.containerMenu != player.inventoryMenu) withDropOrigin(open, player::closeContainer);
        // Closing a submenu can change the cursor. Read the inventory menu again after the native close.
        if (open.inventoryScreen() && !cursorAndCraftingEmpty(player)) player.closeContainer();
        // The native save barrier already checkpoints both worlds together.
        // A single block edit must not synchronously flush the entire dimension.
        if (!open.inventoryScreen() && open.acted && (open.menu != null || BlockBoxWorldStore.session(level) == null))
            StreamingWorld.flushInteraction(level, hitPosition(open.hit));
        var resume = open.finishReturn(() -> level.isEmptyBlock(hitPosition(open.hit)), () -> ModernInventory.capture(player));
        if (resume!=null && resume.stage()==Stage.USE_ON && open.loan.liveAction()) returnedItem=open;
        ModernInventory.clear(player);
        player.setShiftKeyDown(false);
        switchMode(player, open.previous);
        syncInventory(player);
        target = null;
        proxyUi = null;
        ZoneLoanSource.completed(open.id,open.epoch);
        Nexus.bridge().diagnostics.remove("zoneCrossMenu");
    }

    static void recover(ServerPlayer player, long epoch, UUID id, long loanEpoch) throws IOException {
        if (source != null) throw new IOException("Another inventory loan is still held");
        source = new Source(player, id, epoch, loan(player, id, loanEpoch), point(player.getEyePosition()), null,
            -1, ZoneInteractionFrame.world());
    }

    static void stopping(ServerLevel level) {
        try {
            var open = target;
            if (open != null && open.level == level) finish(open, level);
            releaseReturnedItem(level, true);
            var pending = source;
            if (pending != null && pending.level == level) {
                pending.loan.cancel();
                pending.cancel();
                settle(level,true);
            }
        } catch (Exception failed) { error(failed); }
    }

    static void closeForBox(ServerLevel level) throws Exception {
        var open = target;
        if (open != null && open.level == level) {
            finish(open, level);
            if (target==open) throw new IOException("原生操作尚未返回，背包仍在借用");
        }
        releaseReturnedItem(level, true);
        var outgoing = source;
        if (outgoing != null && outgoing.level == level) {
            var canceled = outgoing.loan.cancel();
            outgoing.cancel();
            settle(level,true);
            if (source != null) throw new IOException(canceled == null ? "对侧仍持有远程菜单库存" : "远程库存归还尚未持久化");
        }
    }

    static boolean outstanding(net.minecraft.server.MinecraftServer server) {
        var pending = source;
        var incoming = target;
        var returned = returnedItem;
        return pending != null && pending.player.getServer() == server
            || incoming != null && incoming.player.getServer() == server
            || returned != null && returned.player.getServer() == server;
    }

    static void stopped(net.minecraft.server.MinecraftServer server) {
        if (returnedItem != null && returnedItem.player.getServer() == server) returnedItem = null;
        if (source != null && source.player.getServer() == server) source = null;
        var open = target;
        if (open != null && open.player.getServer() == server) {
            open.bindViewer(null);
            open.endInput();
            try { open.loan.close(); }
            catch (IOException failed) { error(failed); }
            target = null;
            proxyUi = null;
        }
    }

    static boolean lends(ServerPlayer player) { var open = source; return open != null && open.player == player; }
    static boolean blocksPacket(ServerPlayer player, boolean movement) {
        var open = source;
        return open != null && open.player == player && !(movement && open.mobile());
    }
    static boolean proxy(ServerPlayer player) { var open = target; return open != null && open.player == player; }
    private static boolean borrowing(Target open, ServerPlayer player) {
        return open != null && open.player == player && open.here() && !open.closing && ZoneObserverSession.observes(player);
    }
    static boolean borrowedMining(ServerPlayer player) {
        var open = target;
        return borrowing(open, player) && open.mining != null;
    }
    static boolean borrowedMenu(ServerPlayer player) {
        var open = target;
        return borrowing(open, player) && open.menu != null && open.menu == player.containerMenu;
    }
    static Target menuLoan(ServerLevel level,long epoch) {
        var open=target;
        return open!=null && open.epoch==epoch && open.level==level && !open.inventoryScreen()
            && open.menu!=open.player.inventoryMenu && borrowedMenu(open.player) ? open : null;
    }
    static boolean inSpace(Entity entity,UUID id) { return ZoneInteractionSpace.inSpace(entity,id); }
    static boolean proxyScreen() { var open = target; return open != null && !open.closing; }
    static boolean bound(Target open,ZoneNativeUse use) {
        return target==open && open.input==use && !open.closing && open.menu==null;
    }
    static ProxyUi proxyUi(boolean clientScreen) {
        var open=target;
        var input=open==null ? null : open.input;
        if (clientScreen && input!=null && bound(open,input)) {
            if (!input.showing()) {
                if (!open.presentation.expect(0, null)) return null;
                input.shown();
            }
            return new ProxyUi(ZoneInputRouter.transaction(open.id,open.epoch),0,open.presentation,null);
        }
        return proxyUi;
    }

    private static Target feedbackAction() {
        var open = action.get();
        return open != null ? open : feedbackTick.get();
    }

    /** Only readmit feedback absent from the actor's local prediction. */
    public static Player feedbackExclusion(Player excluded, Packet<?> packet) {
        Hook.FEEDBACK.entered();
        if (!(excluded instanceof ServerPlayer player)) return excluded;
        if (!(Features.FEEDBACK_EVENT && packet instanceof ClientboundLevelEventPacket
                || Features.FEEDBACK_SOUND && (packet instanceof ClientboundSoundPacket
                || packet instanceof ClientboundSoundEntityPacket))) return excluded;
        var open = feedbackAction();
        if (!ZoneItemUse.needsFeedback(player, open != null && open.input == null ? open.player : null)) return excluded;
        var prediction = ZoneItemUse.prediction(player);
        if (prediction != null && packet instanceof ClientboundSoundPacket sound && prediction.predicted(sound.getSource(),
                ForgeWorldAdapter.soundId(sound), sound.getX(), sound.getY(), sound.getZ())) return excluded;
        Count.BLOCK_FEEDBACK_ADMITTED.hit();
        return null;
    }

    private static final class UseTick {
        static final ZoneUseMethod UPDATE=new ZoneUseMethod(net.minecraft.world.entity.LivingEntity.class,
            "updatingUsingItem","m_21329_");
    }

    /** Preserve the same feedback scope for native survival progress between the input edges. */
    public static Runnable beginFeedbackTick(ServerPlayer player) {
        var open = target;
        if (open!=null && open.player==player && !open.here()) return null;
        if (open!=null && open.input!=null && open.player==player && !open.closing && player.isUsingItem()
                && action.get()==null && ZoneObserverSession.observes(player)) {
            // ServerPlayer.doTick is fenced for observers. Advance only the borrowed hand.
            action.set(open);
            try (var ignored=open.enter()) { UseTick.UPDATE.invoke(player); }
            finally { action.remove(); }
        }
        if (open == null || open.player != player || open.mining == null || open.closing || action.get() != null)
            return null;
        feedbackTick.set(open);
        PoseScope pose;
        try { pose = open.enter(); }
        catch (Throwable failure) {
            feedbackTick.remove();
            throw failure;
        }
        return () -> {
            try { if (pose != null) pose.close(); }
            finally { feedbackTick.remove(); }
        };
    }

    public static boolean excludesCrackRecipient(int recipientId, int actorId, ServerLevel level, BlockPos pos) {
        if (recipientId != actorId) return false;
        if (!Features.FEEDBACK_CRACK) return true;
        var open = feedbackAction();
        return open == null || open.player.getId() != actorId || open.player.getCommandSenderWorld() != level
            || !(open.hit instanceof BlockHitResult hit) || !hit.getBlockPos().equals(pos);
    }

    static boolean action(ServerPlayer player) { var open = action.get(); return open != null && open.player == player; }
    static boolean placing(ServerPlayer player, InteractionHand hand, BlockPos support) {
        var open = action.get();
        return open!=null && open.player==player && open.use!=null
            && (open.use.capture(hand==InteractionHand.OFF_HAND) || open.use.split(hand==InteractionHand.OFF_HAND))
            && open.hit instanceof BlockHitResult block && block.getBlockPos().equals(support);
    }
    static boolean action(ServerPlayer player, BlockPos pos) {
        var open = action.get();
        return open != null && open.player == player && open.hit instanceof BlockHitResult block && block.getBlockPos().equals(pos);
    }
    static boolean action(Entity player, Entity victim) {
        var open = action.get();
        return open != null && open.player == player && open.hit instanceof EntityHitResult entity && entity.getEntity() == victim;
    }

    record MenuAdmission(UUID loan, AbstractContainerMenu menu, ZoneNativeUse issued) {
        MenuAdmission(UUID loan,AbstractContainerMenu menu) { this(loan,menu,null); }
        boolean current(MenuAdmission now) { return now != null && loan.equals(now.loan) && menu == now.menu; }
    }

    private static boolean usePacket(ZoneNativeUse use,Packet<?> packet) {
        if (!use.admitted()) return false;
        if (packet instanceof ServerboundUseItemOnPacket on) {
            var actual=on.getHitResult();
            var approved=use.hit;
            return approved!=null && actual.getBlockPos().equals(approved.getBlockPos())
                && actual.getDirection()==approved.getDirection()
                && actual.getLocation().distanceToSqr(approved.getLocation())<.000001;
        }
        return packet instanceof ServerboundUseItemPacket || ModernPlatform.custom(packet)
            || packet instanceof ServerboundSetCarriedItemPacket slot && use.selected(slot.getSlot())
            || packet instanceof ServerboundPlayerActionPacket release
                && release.getAction()==ServerboundPlayerActionPacket.Action.RELEASE_USE_ITEM;
    }

    static MenuAdmission menuAdmission(ServerPlayer player, Packet<?> packet) {
        return menuAdmission(player, packet, null);
    }

    private static MenuAdmission menuAdmission(ServerPlayer player, Packet<?> packet, MenuAdmission sent) {
        var open = target;
        if (!borrowing(open, player) || !current(open.epoch, 1 - side())) return null;
        var use=open.input;
        if (use!=null && player.containerMenu==player.inventoryMenu && ModernPlatform.connection(player).isMemoryConnection()
                && usePacket(use,packet)) return new MenuAdmission(open.id,null);
        if (open.menu==null || player.containerMenu!=open.menu) return null;
        int id = open.menu.containerId;
        var view = proxyUi;
        if (view == null || view.admission == null || view.admission.menu != open.menu || !view.admission.loan.equals(open.id)
                || sent != null && sent != view.admission) return null;
        // Native callbacks can also send outside input dispatch (slot sync, automatic
        // close). Keep their native window and inventory constraints in both paths.
        boolean admitted;
        if (packet instanceof ServerboundContainerClickPacket click) admitted = click.getContainerId() == id;
        else if (packet instanceof ServerboundContainerClosePacket close) admitted = close.getContainerId() == id;
        else if (packet instanceof ServerboundContainerButtonClickPacket button) admitted = ModernPlatform.menu(button) == id;
        else if (packet instanceof ServerboundPlaceRecipePacket recipe) admitted = recipe.getContainerId() == id;
        else if (packet instanceof ServerboundSetCreativeModeSlotPacket) admitted = open.inventoryScreen() && player.isCreative();
        else if (packet instanceof ServerboundSetCarriedItemPacket) admitted = open.inventoryScreen();
        else admitted = (sent != null || ModernPlatform.custom(packet)) && ModernPlatform.connection(player).isMemoryConnection()
            || packet instanceof ServerboundRenameItemPacket || packet instanceof ServerboundSelectTradePacket;
        return admitted ? view.admission : null;
    }

    static void handleMenu(ServerPlayer player, MenuAdmission ticket, Packet<?> packet, Runnable nativeDispatch) {
        var open = target;
        if (ticket.issued()!=null && (open==null || open.input!=ticket.issued() || !ticket.issued().executingInput())) return;
        if (open == null || !ticket.current(menuAdmission(player, packet, ticket))) return;
        if (ticket.menu==null) dispatchUse(open,player,packet,nativeDispatch);
        else try (var ignored=open.enter()) { dispatchMenu(open,player,ticket,packet,nativeDispatch); }
    }

    private static void dispatchUse(Target open,ServerPlayer player,Packet<?> packet,Runnable dispatch) {
        var use=open.input;
        var level=(ServerLevel)player.getCommandSenderWorld();
        if (use==null || open.resuming() || !useBound(open,level) || !ZoneObserverSession.observes(player)) return;
        if (packet instanceof ServerboundUseItemOnPacket on && !use.consumeHand(on.getHand(),true)
                || packet instanceof ServerboundUseItemPacket item && !use.consumeHand(item.getHand(),false)) return;
        // Client extensions on the spatial host use the actual player and the
        // native play connection. Only a storage hit needs the scoped plot pose.
        try (var ignored=ZoneInteractionSpace.packetPose(player,open.frame,packet)) {
            if (packet instanceof ServerboundUseItemOnPacket && !inRange(open,level)) return;
            action.set(open);
            try { dispatch.run(); Count.BLOCK_USE_PACKET.hit(); }
            finally { action.remove(); }
            if (packet instanceof ServerboundSetCarriedItemPacket) open.closing=true;
            if (player.containerMenu!=player.inventoryMenu) {
                open.bindMenu(player.containerMenu);
                Nexus.bridge().diagnostics.put("zoneCrossMenuOpens",++openedMenus);
                Nexus.bridge().diagnostics.put("zoneCrossMenu",open.menu.containerId);
            }
        }
    }

    /** Only a native air packet can request air fallback when an event or
     * cooldown skipped the block's item hook. Keep listener validation intact. */
    public static InteractionResult nativeAir(ServerPlayerGameMode mode,ServerPlayer player,
            net.minecraft.world.level.Level world,ItemStack stack,InteractionHand hand) {
        var open=action.get();
        if (open==null || open.input==null || open.player!=player || !(world instanceof ServerLevel level))
            return mode.useItem(player,world,stack,hand);
        if (open.use.split(hand==InteractionHand.OFF_HAND)) {
            resume(open,level,hand,(BlockHitResult)open.hit,Stage.AIR);
            return InteractionResult.PASS;
        }
        var result=mode.useItem(player,world,stack,hand);
        if (result.consumesAction()) {
            open.acted=true;
            open.input.stopHands();
        }
        return result;
    }

    /** Preserve the original listener's validation, sequence acknowledgement,
     * native return value and update packets. Only a real item invocation can
     * ask for a continuation or reserve a new cell. */
    public static InteractionResult nativeUseOn(ServerPlayerGameMode mode,ServerPlayer player,
            net.minecraft.world.level.Level world,ItemStack stack,
            InteractionHand hand,BlockHitResult hit) {
        var open=action.get();
        if (open==null || open.input==null || open.player!=player || !(world instanceof ServerLevel level)
                || !hit.getBlockPos().equals(hitPosition(open.hit))) return mode.useItemOn(player,world,stack,hand,hit);
        var input=open.input;
        boolean off=hand==InteractionHand.OFF_HAND;
        var split=open.use.split(off) ? hand : null;
        InteractionResult result;
        if (!open.use.capture(off)) {
            var used=useOn(mode,player,level,stack,hand,hit,split,input);
            if (used.isEmpty()) {
                if (!stack.isEmpty() && player.getItemInHand(hand)==stack) resume(open,level,hand,hit,Stage.USE_ON);
                else input.stopHands();
                return InteractionResult.PASS;
            }
            result=used.get();
        } else {
            var box=BlockBoxWorldStore.session(level);
            var plan=new Placement(hit,hand,open.use.revision,0);
            var before=ModernInventory.capture(player);
            var call=new ZonePlacementLease.Invocation<>(()->useOn(mode,player,level,stack,hand,hit,null,input).orElseThrow(),
                InteractionResult::consumesAction,box.singleBlocks()::hasWrites);
            try {
                if (call.rejected(capture(box,player,open.id,open.epoch,open.frame,plan,0,call))) {
                    open.closing=true;
                    ModernInventory.load(player,level,before);
                    syncInventory(player);
                    return InteractionResult.FAIL;
                }
                if (!open.use.advance(input,box.manifest().layoutRevision())) open.closing=true;
                result=call.result;
            } catch (Exception failure) {
                open.closing=true;
                throw new IllegalStateException("Native placement transaction failed",failure);
            }
        }
        if (result.consumesAction() || result==InteractionResult.FAIL) input.stopHands();
        Count.BLOCK_USE_SERVER.hit();
        open.acted|=result.consumesAction();
        return result;
    }

    private static void resume(Target open,ServerLevel level,InteractionHand hand,BlockHitResult hit,Stage stage) {
        open.input.stopHands();
        if (!Features.ITEM_RESUME) return;
        var box=BlockBoxWorldStore.session(level);
        if (open.player.containerMenu!=open.player.inventoryMenu || open.player.isUsingItem()
                || open.use.revision<0 || box!=null && box.manifest().layoutRevision()!=open.use.revision) return;
        int flags=box!=null && stage==Stage.USE_ON ? ProxyFlagsExtractor.extract(level,hit.getBlockPos(),box.manifest().bounds()).pack() & 511 : 0;
        open.use.resume=new ZoneUse.Resume(stage,new Placement(hit,hand,open.use.revision,flags).wire());
    }

    private static boolean useBound(Target open,ServerLevel level) {
        var pos=hitPosition(open.hit);
        return ZoneTicketManager.ownsPosition(level,pos) && ZoneInteractionSpace.stillValid(open.frame,level,pos);
    }

    private static void dispatchMenu(Target open,ServerPlayer player,MenuAdmission ticket,Packet<?> packet,Runnable nativeDispatch) {
        var admitted = ticket.menu;
        var level = (ServerLevel) player.getCommandSenderWorld();
        if (!inRange(open, level) || !admitted.stillValid(player)) {
            open.closing = true;
            return;
        }
        if (open.inventoryScreen()) {
            nativeDispatch.run();
            if (packet instanceof ServerboundContainerClosePacket) open.closing = true;
            else open.inventoryDirty = true;
        } else withDropOrigin(open, nativeDispatch);
        if (player.containerMenu != player.inventoryMenu && player.containerMenu != admitted) {
            open.bindMenu(player.containerMenu);
        } else if (player.containerMenu == player.inventoryMenu) open.bindViewer(null);
    }

    private static boolean inRange(Target open, ServerLevel level) {
        if (!open.here() || open.level!=level) return false;
        if (open.inventoryScreen()) return true;
        if (!ZoneInteractionSpace.stillValid(open.frame,level,hitPosition(open.hit))) return false;
        var hit = open.hit;
        var eye = open.player.getEyePosition();
        if (hit instanceof EntityHitResult actor) {
            var entity = actor.getEntity();
            if (!entity.isAlive() || level.getEntity(entity.getId()) != entity || !ZoneObserverSession.permitsSimulation(entity)
                || !ModernTerrain.nativeMob(entity) && !ZoneTicketManager.ownsPosition(level, entity.getRootVehicle().blockPosition()))
                return false;
            var b = entity.getBoundingBox().inflate(entity.getPickRadius());
            return ZoneInteractionRules.inReach(eye.x, eye.y, eye.z, open.reach,
                b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ);
        }
        return ZoneTicketManager.ownsPosition(level, hitPosition(hit)) && eye.distanceTo(hit.getLocation()) <= open.reach + .001;
    }

    private static void withDropOrigin(Target open, Runnable action) {
        if (open.inventoryScreen() || !open.here()) { action.run(); return; }
        // A full bag or the native throw action can eject items. Spawn them in the container's own scope.
        var origin = open.player.position();
        var at = Vec3.atBottomCenterOf(hitPosition(open.hit));
        open.player.setPos(at.x, at.y, at.z);
        try { action.run(); }
        finally { if (open.here()) open.player.setPos(origin.x, origin.y, origin.z); }
    }

    private static boolean current(long epoch, int owner) {
        var config = config();
        return config != null && config.epoch() == epoch && config.owner() == owner;
    }

    static ZoneSessionState.State config() {
        var session = ZoneLocalSession.state();
        return session == null ? null : session.current();
    }

    private static int side() { return AutoRuntime.managed() ? 1 : 0; }

    private static BlockPos hitPosition(HitResult hit) {
        return hit instanceof BlockHitResult block ? block.getBlockPos() : ((EntityHitResult) hit).getEntity().blockPosition();
    }

    private static ZoneUse.Point point(Vec3 value) { return new ZoneUse.Point(value.x, value.y, value.z); }
    private static Vec3 vector(ZoneUse.Point value) { return new Vec3(value.x(), value.y(), value.z()); }

    private static ZoneInventoryLoan loan(ServerPlayer player, UUID id, long epoch) throws IOException {
        return new ZoneInventoryLoan(Path.of(System.getProperty("nexus.ipcAuthority")), id, ZoneObserverSession.relayPlayerId(player), epoch);
    }

    // Native mode changes may be cancelled or redirected. The return flag also
    // reports false when the requested mode was already active.
    private static boolean switchMode(ServerPlayer player, GameType mode) {
        player.setGameMode(mode);
        var actual = player.gameMode.getGameModeForPlayer();
        ModernPlatform.refreshReach(player);
        if (actual == mode) return true;
        error(new IOException("Native player mode mismatch: requested " + mode + ", got " + actual));
        return false;
    }

    private static void syncInventory(ServerPlayer player) {
        player.inventoryMenu.broadcastFullState();
        player.connection.send(new ClientboundSetCarriedItemPacket(player.getInventory().selected));
    }

    private static void error(Exception failure) { Nexus.bridge().diagnostics.put("zoneInteractionError", failure.toString()); }

    private ZoneCrossInteraction() {}
}
