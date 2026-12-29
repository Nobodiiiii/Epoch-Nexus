package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.LegacyInteractionSpace.Pose;
import com.nobodiiiii.nexus.ZoneItemUse.Outcome;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.ZonePlayGate.Edge;
import com.nobodiiiii.nexus.zone.ZoneDigInput;
import com.nobodiiiii.nexus.zone.ZoneInteractionRules;
import com.nobodiiiii.nexus.zone.ZoneUse;
import com.nobodiiiii.nexus.zone.ZoneUse.*;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.UUID;

/** Native interaction on the owning server with a bounded, durable inventory loan. */
final class LegacyInteraction {
    private final LegacyWorld world;
    private volatile ZoneLoanSource<EntityPlayerMP> source;
    private volatile Target target;
    private volatile Target returnedItem;
    private final LegacyInteractionSpace space;
    private ZoneLoanSource.Settlement settled;
    private volatile boolean pending;
    private final ZoneDigInput dig = new ZoneDigInput();
    private boolean action, miningFeedback;

    static final class Target extends ZoneLoanTarget<Container> {
        final EntityPlayerMP player;
        final net.minecraft.world.World level;
        final int previousMode;
        LegacyPick hit;
        final boolean inventory;
        final double reach;
        volatile LegacyHeldUse input;
        boolean mining;
        long until;
        ZoneInventoryLoan.Inventory checked;

        Target(UUID id, long epoch, ZoneInventoryLoan loan, EntityPlayerMP p, LegacyPick hit, Ray ray, ZoneInteractionFrame frame) {
            super(id, epoch, loan, frame);
            this.player = p;
            this.level = LegacyBindings.world(p);
            this.hit = hit;
            previousMode = LegacyPlayers.mode(p);
            inventory = hit == null;
            reach = inventory ? 0 : hit.entity == null ? ray.blockReach() : ray.entityReach();
        }
        @Override boolean here() { return LegacyBindings.world(player) == level; }
        @Override boolean inventoryScreen() { return inventory; }
        void endInput() {
            LegacyHeldUse use=input;
            input=null;
            if (use!=null) {
                use.close();
                if (here()) LegacyHeldUse.motion(player,use.previous);
            }
        }
        void bindMenu(Container next) {
            if (input==null || input.settleTasks()) endInput();
            if (presentation.expect(next.windowId, next)) setMenu(next);
        }
    }

    LegacyInteraction(LegacyWorld world) {
        this.world = world;
        space = new LegacyInteractionSpace(world);
    }

    static boolean inSpace(Object actor,UUID id) {
        LegacyWorld world=LegacyHooks.integrated();
        return world!=null && world.interactions.space.inSpace(actor,id);
    }

    private Pose pose(Target open) { return open.here() ? space.enter(open.player,open.frame) : null; }

    boolean busy() { return source != null || target != null || returnedItem != null || pending; }
    boolean acting() { return Thread.currentThread() == world.thread && action; }
    boolean lending() { return source != null; }
    boolean holds(Object player) {
        ZoneLoanSource<?> outgoing = source;
        Target incoming = target;
        return outgoing != null && outgoing.player == player || incoming != null && incoming.player == player;
    }
    boolean permitsMovement() {
        ZoneLoanSource<?> loan = source;
        return loan == null || loan.mobile();
    }
    private boolean feedbackScope() { return Thread.currentThread() == world.thread && (action || miningFeedback); }
    boolean feedbackActor(Object player) {
        Target open=target;
        return ZoneItemUse.needsFeedback(player, feedbackScope() && open!=null && open.input==null ? open.player : null);
    }
    boolean feedbackCrack(int actorId, int x, int y, int z) {
        Target open = target;
        return feedbackScope() && open != null && open.player.getEntityId() == actorId && open.hit != null
            && open.hit.entity == null && open.hit.x() == x && open.hit.y() == y && open.hit.z() == z;
    }
    void tickMenu(Target open) {
        try (Pose ignored=pose(open)) { open.menu.detectAndSendChanges(); }
    }
    void tickMining(Target open) {
        boolean prior = miningFeedback;
        miningFeedback = true;
        try (Pose ignored=pose(open)) { LegacyNative.updateMining(open.player); }
        finally { miningFeedback = prior; }
    }
    Target target() { return target; }
    boolean borrowedMenu(EntityPlayerMP player) {
        Target open = target;
        return open != null && !open.closing && open.menu != null && player == open.player
            && open.here() && player.openContainer == open.menu;
    }
    boolean expects(UUID id) { ZoneLoanSource<?> pending = source; return pending != null && pending.id.equals(id); }

    private ZoneInventoryLoan loan(UUID id, long epoch) throws IOException {
        return new ZoneInventoryLoan(Paths.get(System.getProperty("nexus.ipcAuthority")), id, world.player.identity(), epoch);
    }

    private void load(EntityPlayerMP p, ZoneInventoryLoan.Inventory saved) throws IOException {
        LegacyItems.Prepared projected = new LegacyItems.Prepared(p.inventory.getSizeInventory(), saved.items());
        LegacyItems.Prepared ender = new LegacyItems.Prepared(p.getInventoryEnderChest(), saved.ender());
        projected.install(p.inventory);
        ender.install(p.getInventoryEnderChest());
        world.player.offhand(projected.offhand);
        p.inventory.currentItem = saved.selected();
    }

    private void clear(EntityPlayerMP p) {
        for (int i = 0; i < p.inventory.getSizeInventory(); i++) p.inventory.setInventorySlotContents(i, LegacyStacks.EMPTY);
        p.inventory.markDirty();
        IInventory ender = p.getInventoryEnderChest();
        for (int i = 0; i < ender.getSizeInventory(); i++) ender.setInventorySlotContents(i, LegacyStacks.EMPTY);
        ender.markDirty();
        world.player.offhand(null);
    }

    static Point origin(EntityPlayer p) { return new Point(p.posX, LegacyPlayers.feet(p), p.posZ); }
    static Point eye(EntityPlayer p) { return new Point(p.posX, p.posY + LegacyBindings.eyeOffset(p), p.posZ); }

    static ZoneSessionState.State config() {
        ZoneSessionState session = ZoneLocalSession.state();
        return session == null ? null : session.current();
    }

    private boolean current(long epoch, boolean local) {
        ZoneSessionState.State view = config();
        return view != null && view.epoch() == epoch && (view.owner() == (world.guest ? 1 : 0)) == local;
    }

    static boolean placementItem(ItemStack stack) {
        return !LegacyStacks.empty(stack) && (stack.getItem() instanceof ItemBlock || stack.getItem() == LegacyContent.STORED);
    }

    static boolean offhand(EntityPlayer player) {
        return LegacyStacks.empty(LegacyActions.item(player, false)) && !LegacyStacks.empty(LegacyActions.item(player, true));
    }

    static Boolean remoteHand(EntityPlayer player, boolean remote) {
        if (LegacyInput.remoteBlock(LegacyActions.item(player,false),remote)) return false;
        if (LegacyInput.remoteBlock(LegacyActions.item(player,true),remote)) return true;
        return null;
    }

    /** Copy only the physical edge and view. The integrated server re-picks the native surface. */
    boolean request(boolean inventory, boolean attack, boolean remote, Edge edge, EntityPlayer player, Integer actor) {
        return request(inventory,attack,remote,edge,player,actor,false);
    }

    boolean request(boolean inventory, boolean attack, boolean remote, Edge edge, EntityPlayer player, Integer actor,
                    boolean repeat) {
        return request(inventory,attack,remote,edge,player,actor,repeat,null);
    }

    private boolean request(boolean inventory,boolean attack,boolean remote,Edge edge,EntityPlayer player,Integer actor,
                            boolean repeat,Placement expected) {
        ZoneSessionState.State view = config();
        if (view == null || !ZoneLocalSession.interactions() || !current(view.epoch(), true)
            || inventory && (!Features.LEGACY_INVENTORY || !ZoneLocalSession.presentation().presentationReady())
            || busy() || world.player.frozen() || player == null) {
            Count.BLOCK_INPUT_INVALID.hit();
            return false;
        }
        pending = true;
        float yaw = player.rotationYaw, pitch = player.rotationPitch;
        LegacyPick selected=inventory || actor!=null ? null : LegacyActions.client(world.runtime.mc);
        UUID id = UUID.randomUUID();
        boolean use=Features.BLOCK_USE && !inventory && !attack && actor==null;
        if (use) ZoneHeldUse.begin(id,view.epoch(),edge.sequence(),LegacyActions.useHeld(world.runtime.mc),LegacyInput.useKeys(world.runtime.mc));
        long queued = System.nanoTime();
        ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_QUEUED, id, view.epoch(), "Queue", 0);
        if (world.input(() -> {
            ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_STARTED, id, view.epoch(), "Queue", queued);
            try { begin(id, view.epoch(), edge, inventory, attack, remote, yaw, pitch, actor, repeat,selected,expected); }
            catch (Exception failed) { world.runtime.error("zoneInteractionError", failed); }
            finally {
                pending = false;
                if (use && source==null) world.runtime.execute(()->ZoneHeldUse.returned(id));
                if (attack && source == null) world.runtime.execute(() -> dig.finished(id,ZoneDigInput.Result.END));
            }
        })) {
            if (Features.BLOCK_MINE && attack && actor == null) dig.start(id,view.epoch(),player.inventory.currentItem);
            return true;
        }
        pending = false;
        Count.BLOCK_INPUT_BUSY.hit();
        if (use) ZoneHeldUse.returned(id);
        return false;
    }

    private void begin(UUID id, long epoch, Edge edge, boolean inventory, boolean attack, boolean remote,
                       float yaw, float pitch, Integer actor, boolean repeat,LegacyPick selected,Placement expected) throws Exception {
        EntityPlayerMP p = world.resident();
        LegacyBox box = world.box;
        ZoneInteractionFrame frame=LegacyInteractionSpace.selected(selected);
        if (p == null || box == null || !box.live() || source != null || target != null || !current(epoch, true)
            || world.player.epoch() != epoch || world.player.frozen() || p.openContainer != p.inventoryContainer
            || !LegacyStacks.empty(p.inventory.getItemStack()) || p.isRiding() && !frame.moving() || LegacyPlayers.mode(p) == 3) {
            Count.BLOCK_INPUT_INVALID.hit();
            return;
        }
        if (!ZoneLoanSource.mayOffer(true,box.saving())) return;
        JsonObject request;
        if (inventory) request = ZoneUse.inventory(epoch, LegacyPlayers.mode(p), edge);
        else {
            Point at = origin(p), eye = eye(p), look = ZoneUse.direction(yaw,pitch);
            double reach = LegacyActions.reach(p);
            double entities = p.capabilities.isCreativeMode ? Math.min(6,reach+1) : Math.min(3,reach);
            if (!(reach > 0 || entities > 0)) return;
            Ray open = new Ray(at, eye, look, yaw, pitch, reach, entities, 7);
            LegacyPick obstruction = LegacyPick.pick(box, p, open);
            double local = obstruction == null ? open.limit() + 1 : obstruction.point.distance(eye);
            Ray ray = new Ray(at, eye, look, yaw, pitch, reach, entities, local);
            if (actor != null && !actor.equals(ZoneWorld.aim(eye,look,Math.min(local,entities)))) {
                Count.BLOCK_PICK_CHANGED.hit();
                return;
            }
            Plan plan=Features.BLOCK_USE && actor==null && !attack ? plan(p,frame,ray,obstruction,remote,expected,selected)
                : Plan.block(null,Route.NATIVE,Route.NATIVE);
            if (plan==null || !frame.moving() && actor==null && plan.target()==null && !ray.reaches(box.manifest().bounds(),world.guest)
                    && !LegacyPick.crosses(box,eye,eye.along(look,Math.min(local,ray.limit())))) return;
            request=plan.request(ray,epoch,LegacyPlayers.mode(p),edge,attack,p.isSneaking());
            request.addProperty("offhand",expected!=null);
            if (actor==null && !attack && plan.target()==null) {
                request.addProperty("layout",box.manifest().layoutRevision());
            }
            if (expected!=null) request.add("expected",expected.json());
            frame.write(request,at);
            if (repeat) request.addProperty("blockOnly",true);
            if (Features.BLOCK_USE && !attack && actor==null && plan.block()) {
                ZoneHeldUse.request(id,request,LegacyAvatar.motion(p));
            }
            if (actor!=null) request.addProperty("roamingId",actor);
        }
        lend(p, id, epoch, edge, request,frame);
    }

    private void lend(EntityPlayerMP p, UUID id, long epoch, Edge edge, JsonObject request) throws Exception {
        lend(p,id,epoch,edge,request,ZoneInteractionFrame.world());
    }

    private void lend(EntityPlayerMP p, UUID id, long epoch, Edge edge, JsonObject request, ZoneInteractionFrame frame) throws Exception {
        LegacyBox box = world.box;
        try {
            if (!ZoneLoanSource.mayOffer(current(epoch,true) && box.live(),box.saving())) return;
            ZoneInventoryLoan loan = loan(id, epoch);
            ZoneLoanSource.prepare(loan,request);
            boolean attack = request.has("attack") && request.get("attack").getAsBoolean();
            LegacyPlayers.endUse(p);
            if (!ZoneLoanSource.offer(loan,world.player.inventory(p),edge,attack ? NativeAttack.CLOCK.elapsed(p) : -1)) return;
            source = new ZoneLoanSource<>(p,id,epoch,loan,eye(p),request,box.gameTime(),frame);
            clear(p);
            try { world.player.offered(loan); }
            catch (Exception failed) { loan.cancel(); throw failed; }
            source.offer();
            world.runtime.bridge().diagnostics.put("zoneInventoryLoan", "OFFERED");
        } finally {
            if (source == null) box.cells.release(id);
        }
    }

    static Boolean blockHand(EntityPlayer p) {
        for (int i=0;i<2;i++) {
            ItemStack stack=LegacyActions.item(p,i==1);
            if (!LegacyStacks.empty(stack) && stack.getItem() instanceof ItemBlock) return i==1;
        }
        return null;
    }

    static Boolean crossingHand(EntityPlayer p, LegacyBox box, LegacyPick hit) {
        return crossingHand(p,box,hit,false);
    }

    private static Boolean crossingHand(EntityPlayer p,LegacyBox box,LegacyPick hit,boolean off) {
        if (!box.owns(hit.position)) return null;
        for (int hand = off ? 1 : 0; hand < 2; hand++) {
            ItemStack stack = LegacyActions.item(p,hand == 1);
            if (!placementItem(stack)) continue;
            long destination = LegacyActions.placementCell(p,hit,stack);
            if (ZoneInteractionRules.placeOnPeer(true,box.owns(destination),destination == hit.face.offset(hit.position)))
                return hand == 1;
        }
        return null;
    }

    private Plan plan(EntityPlayerMP p,ZoneInteractionFrame frame,Ray ray,LegacyPick obstruction,
                      boolean remote,Placement expected,LegacyPick selected) {
        LegacyBox box=world.box;
        boolean off=expected!=null;
        boolean peer=!frame.moving() && selected!=null && selected.entity==null && !box.owns(selected.position);
        if (peer && !ray.reachesCell(selected.x(),selected.y(),selected.z())) {
            Count.BLOCK_PICK_STALE.hit();
            return null;
        }
        boolean projected=selected!=null && selected.projectedLayout>=0;
        if (projected) {
            if (!peer || selected.projectedLayout!=box.manifest().layoutRevision()) {
                Count.BLOCK_PICK_STALE.hit();
                return null;
            }
            selected=ZoneInteractionFrame.resolveProjection(p,world.level,ray,box::owns,obstruction,
                result -> new LegacyPick(result.cell(),new Point(result.local().x(),result.local().y(),result.local().z()),result.face()));
            if (selected==null) {
                Count.BLOCK_PICK_MISS.hit();
                return null;
            }
            peer=selected!=obstruction;
        }
        LegacyPick hit=frame.moving() ? space.clip(frame,p,ray) : peer ? selected : obstruction;
        if (hit!=null && hit.entity!=null) return null;
        if (!frame.moving() && selected!=null && selected.entity==null
                && (hit==null || hit.position!=selected.position)) {
            (hit==null ? Count.BLOCK_PICK_MISS : Count.BLOCK_PICK_CHANGED).hit();
            return null;
        }
        long revision=box.manifest().layoutRevision();
        if (off && (revision!=expected.revision() || hit!=null && (hit.position!=expected.support() || hit.face!=expected.face()))) {
            Count.BLOCK_PICK_STALE.hit();
            return null;
        }
        if (hit==null || !peer && !frame.moving() && !ray.aimsAt(hit.point))
            return frame.moving() ? null : Plan.block(null,Route.NATIVE,Route.NATIVE);
        if (!space.owns(frame,hit.position)) {
            Placement target=new Placement(hit.position,hit.face,off,hit.point,revision,0);
            return Plan.block(target,route(p,false,remote,hit,frame),route(p,true,remote,hit,frame));
        }
        if (!Features.ITEM_RESUME || !LegacyActions.mayEdit(p,world.level,hit.position)) return null;
        Boolean hand=remoteHand(p,remote);
        if (off) hand=LegacyInput.remoteBlock(LegacyActions.item(p,true),remote) ? Boolean.TRUE : null;
        boolean owner=frame.moving() && hand==null;
        if (frame.moving()) {
            if (!space.material(frame,hit.position)) return null;
            if (owner) hand=off ? Boolean.TRUE : blockHand(p);
        } else {
            Boolean crossing=crossingHand(p,box,hit,off);
            if (hand==null || Boolean.FALSE.equals(crossing)) hand=crossing;
        }
        if (hand==null && !off && !projected) return null;
        Start start;
        // Include processRightClick after the support returns PASS.
        try (Pose ignored=space.enter(p,frame); ZoneItemUse feedback=ZoneItemUse.continuation(p)) {
            start=ZoneItemUse.start(LegacyActions.useHands(p,world.level,hit,off,hand),owner);
            if (start==null || p.openContainer!=p.inventoryContainer || LegacyPlayers.using(p)
                    || frame.moving() && !space.material(frame,hit.position) || !space.owns(frame,hit.position)) return null;
        }
        int flags=box.read(true,hit.x(),hit.y(),hit.z()) & 511;
        return Plan.item(new Placement(hit.position,hit.face,hand,hit.point,box.manifest().layoutRevision(),flags),start);
    }

    private Route route(EntityPlayerMP player,boolean off,boolean remote,LegacyPick hit,ZoneInteractionFrame frame) {
        ItemStack stack=LegacyActions.item(player,off);
        return ZoneItemUse.route(LegacyInput.remoteBlock(stack,remote),stack.getItem() instanceof ItemBlock
            && (frame.moving() || world.box.owns(LegacyActions.placementCell(player,hit,stack))));
    }

    boolean holding() { return dig.active(); }

    /** Called once per client tick. Release can also arrive between ticks. */
    boolean hold(boolean down) {
        if (!dig.active()) return false;
        EntityPlayer player = LegacyBindings.clientPlayer(world.runtime.mc);
        ZoneSessionState.State view = config();
        UUID id = dig.action();
        ZoneDigInput.Step step = dig.tick(down && player != null && view != null && current(view.epoch(),true),
            view == null ? -1 : view.epoch(), player == null ? -1 : player.inventory.currentItem);
        if (step == ZoneDigInput.Step.REPICK) return true;
        if (step == ZoneDigInput.Step.RELEASE) {
            world.input(() -> {
                ZoneLoanSource<?> open = source;
                if (open != null && open.id.equals(id)) open.releaseDig();
            });
        } else if (step == ZoneDigInput.Step.HOLD && dig.offer(player.rotationYaw,player.rotationPitch)) {
            if (!world.input(() -> {
                ZoneDigInput.Aim aim = dig.take(id);
                if (aim != null) refreshDig(id,aim.yaw(),aim.pitch());
            })) dig.take(id);
        }
        return false;
    }

    private void refreshDig(UUID id, float yaw, float pitch) {
        ZoneLoanSource<EntityPlayerMP> open = source;
        if (open == null || !open.id.equals(id) || !open.digging() || !current(open.epoch,true)
                || LegacyBindings.world(open.player) != world.level) return;
        Ray ray = space.live(open,yaw,pitch,true,false);
        ZoneLocalSession.sendInteraction(id,open.frame.heartbeat(ray,open.epoch,origin(open.player)));
    }

    private boolean sameBlock(Target active, Ray ray) {
        if (!space.stillValid(active.frame,active.hit.position)) return false;
        if (!ray.sameReach(active.digRay))
            return false;
        LegacyPick pick = LegacyPick.pickRemote(world.box,active.player,ray);
        return pick != null && pick.entity == null && pick.position == active.hit.position;
    }

    private void updateDig(Target active, JsonObject data) throws Exception {
        if (!active.mining || active.closing || !active.here()) return;
        try (Pose ignored=pose(active)) {
            updateDigAtPose(active,data);
        }
    }

    private void updateDigAtPose(Target active,JsonObject data) throws Exception {
        if (data.get("down").getAsBoolean()) {
            Ray ray = Ray.read(data);
            active.frame.physicalOrigin=active.frame.origin(data,ray);
            if (sameBlock(active,ray)) {
                active.digRay = ray;
                active.frame.pose=ray;
                Point p = ray.origin();
                active.player.setPosition(p.x(),p.y(),p.z());
                active.player.rotationYaw = active.player.rotationYawHead = ray.yaw();
                active.player.rotationPitch = ray.pitch();
                active.until = System.nanoTime() + 500_000_000L;
                return;
            }
            active.retarget = true;
        }
        finish(active);
    }

    void receive(ZoneHandoffControl.Message message, boolean returned) {
        try {
            JsonObject data = message.body();
            UUID id = message.crossing();
            long epoch = data.get("epoch").getAsLong();
            if (returned) {
                int menu = data.get("menu").getAsInt();
                if (data.has("ack") && data.get("ack").getAsBoolean()) {
                    if (settled != null && settled.matches(id,epoch,menu)) settled = null;
                } else ZoneLoanSource.Settlement.ack(id,epoch,menu);
                return;
            }
            String kind = data.get("kind").getAsString();
            if ("actionResult".equals(kind)) {
                if (source != null && source.matches(id, epoch)) settle(true);
                return;
            }
            if ("useLayout".equals(kind)) {
                if (source!=null && world.box!=null && current(epoch,true)
                        && source.refreshLayout(id,epoch,data,world.box.cells::release,()->world.box.manifest().layoutRevision()))
                    world.publishLayout();
                return;
            }
            if ("reserveCell".equals(kind)) {
                long revision=data.get("revision").getAsLong();
                Target open=returnedItem;
                if (open!=null && open.id.equals(id) && open.epoch==epoch) {
                    ZoneInventoryLoan.Entry entry=open.loan.read();
                    boolean valid=world.box!=null && entry!=null && entry.resumeItem() && current(epoch,false)
                        && open.player==world.resident() && open.use.resume.equals(entry.continuation()) && open.use.resume.hit().revision()==revision;
                    ZoneLocalSession.sendInteraction(id,ZonePlacementLease.decision(message,at->{
                        if (!valid || !space.reserve(open.frame,id,open.player,at,revision,true,data)) return false;
                        Count.BLOCK_ITEM_RESERVED.hit();
                        return true;
                    }));
                } else {
                    ZoneLoanSource<EntityPlayerMP> outgoing=source;
                    ZonePlacementLease.answer(message,outgoing,at->{
                        if (world.box==null || !current(epoch,true) || outgoing.player!=world.resident()
                                || LegacyPlayers.mode(outgoing.player)==3) return false;
                        return space.reserve(outgoing.frame,id,outgoing.player,at,revision,false,data);
                    });
                }
                return;
            }
            if ("usePose".equals(kind)) {
                Target open=target;
                if (open==null || open.input==null || open.closing || !open.here() || !open.id.equals(id)
                        || epoch!=open.epoch || !current(epoch,false)) return;
                updateUse(open,data);
                return;
            }
            if ("dropProbe".equals(kind) || "dropFound".equals(kind) || "pickup".equals(kind)) {
                pickupMessage(id,epoch,data,kind);
                return;
            }
            if (!current(epoch,false) || world.box == null || !WorldAccess.zoneObserver()) return;
            if ("inventory".equals(kind) || "use".equals(kind)) accept(id,epoch,data,"inventory".equals(kind));
            else if (target != null && target.id.equals(id) && target.epoch == epoch) {
                if ("cancel".equals(kind)) finish(target);
                else if ("hold".equals(kind)) updateDig(target,data);
            }
        } catch (Exception failed) { world.runtime.error("zoneInteractionError", failed); }
    }

    private LegacyPick placementHit(Ray ray, Placement plan, LegacyPick nativeHit, UUID space, JsonObject request) {
        LegacyBox box = world.box;
        long support = plan.support();
        if (space==null && plan.supportFlags()==0) {
            // The local native pick already checked reach, blockers and the
            // actual face. A proxy face cannot disqualify the same support.
            boolean accepted = nativeHit!=null && (nativeHit.entity==null ? nativeHit.position==support
                : ZoneUse.entityBeforeSupport(request,ray.eye().distance(nativeHit.point),ray.entityReach(),ray.eye().distance(plan.hit())));
            if (!accepted) {
                (nativeHit==null ? Count.BLOCK_PICK_MISS : Count.BLOCK_PICK_CHANGED).hit();
                return null;
            }
            if (box.cells.accepts(support,plan.revision(),0,null)) return nativeHit;
            Count.BLOCK_PICK_STALE.hit();
            return null;
        }
        if (!ray.aimsAt(plan.hit()) || !box.cells.accepts(support,plan.revision(),plan.supportFlags(),space)) return null;
        if (plan.supportFlags() == 0)
            return nativeHit != null && nativeHit.entity == null && nativeHit.position == support
                && nativeHit.face == plan.face() ? nativeHit : null;
        if (nativeHit != null || Math.abs(ray.eye().distance(plan.hit()) - ray.blocker()) > .001) return null;
        return new LegacyPick(support,plan.hit(),plan.face().ordinal());
    }

    private void accept(UUID id, long epoch, JsonObject data, boolean inventory) throws Exception {
        EntityPlayerMP p = world.resident();
        releaseReturned(false);
        ZoneSessionState.State config = config();
        int mode = data.get("mode").getAsInt();
        if (busy() || p == null || p.openContainer != p.inventoryContainer || world.player.owns()
                || config == null || !ZoneLocalSession.acceptsAction(epoch, mode, world.box.live())
                || inventory && (!Features.LEGACY_INVENTORY || !ZoneLocalSession.presentation().presentationReady())) return;
        ZoneInventoryLoan loan = loan(id,epoch);
        Ray ray = null;
        Plan dispatch=inventory ? null : Plan.read(data);
        Placement plan=inventory ? null : dispatch.target();
        LegacyPick hit = null;
        boolean attack = false;
        ZoneInteractionFrame frame=ZoneInteractionFrame.read(data);
        Point physical=null;
        if (frame.moving() && (inventory || frame.physical)) return;
        if (!inventory) {
            ray = Ray.read(data);
            physical=frame.origin(data,ray);
            attack = data.get("attack").getAsBoolean();
            if (attack && plan!=null) return;
            hit = LegacyPick.pickRemote(world.box,p,ray);
            if (data.has("blockOnly") && hit != null && hit.entity != null) hit = null;
            if (plan != null) hit = placementHit(ray,plan,hit,frame.id,data);
            if (hit!=null && plan!=null && hit.entity!=null) {
                Count.BLOCK_PICK_ENTITY_FIRST.hit();
                dispatch=Plan.block(null,Route.NATIVE,Route.NATIVE);
                plan=null;
            } else if (hit!=null && plan!=null && dispatch.block())
                dispatch=Plan.block(new Placement(hit.position,hit.face,plan.offhand(),hit.point,plan.revision(),0),
                    dispatch.main(),dispatch.off());
            if (data.has("expected")) {
                Placement expected=Placement.read(data.getAsJsonObject("expected"));
                if (hit==null || hit.entity!=null || hit.position!=expected.support() || hit.face!=expected.face()) hit=null;
            }
            if (hit!=null && hit.entity==null && data.has("layout") && plan==null) {
                long revision=data.get("layout").getAsLong();
                dispatch=Plan.block(new Placement(hit.position,hit.face,data.get("offhand").getAsBoolean(),
                    hit.point,revision,0),Route.NATIVE,Route.NATIVE);
                if (world.box.manifest().layoutRevision()!=revision) hit=null;
            }
            if (hit != null && (!ZoneInteractionRules.enabled(attack, hit.entity != null, frame.moving())
                    || !dispatch.block() && !Features.ITEM_RESUME)) hit = null;
            if (!space.matches(frame,hit,plan)) hit=null;
            if (data.has("roamingId") && (hit == null || hit.entity == null
                || hit.entity.getEntityId() != data.get("roamingId").getAsInt() || !LegacyMobTerrain.nativeMob(hit.entity))) hit = null;
        }

        ZoneLoanSource.prepare(loan,data);
        if (!inventory && hit == null) {
            Count.BLOCK_PICK_REJECTED.hit();
            if (loan.cancel()!=null) ZoneLoanSource.completed(id,epoch);
            return;
        }
        Edge edge = ZoneUse.edge(data);
        ZoneInventoryLoan.Entry entry = inventory ? loan.claimInventory(edge) : loan.claim(edge);
        if (entry == null) return;
        Target incoming = new Target(id,epoch,loan,p,hit,ray,frame);
        frame.physicalOrigin=physical;
        frame.pose=ray;
        if (attack && hit.entity == null) incoming.digRay = ray;
        target = incoming;
        try {
            load(p, entry.inventory());
            incoming.loanLoaded = true;
            if (!inventory) incoming.use=new ZoneItemUse.Dispatch(dispatch,
                LegacyActions.item(p,false).getItem()==LegacyContent.STORED,
                LegacyActions.item(p,true).getItem()==LegacyContent.STORED);
            if (!switchMode(p,mode)) return;
            boolean nativeUse=!inventory && !attack && hit.entity==null && data.has("nativeUse") && dispatch.block();
            if (ray!=null && !frame.moving()) {
                Point at = ray.origin();
                if (nativeUse) p.setPositionAndRotation(at.x(),at.y(),at.z(),ray.yaw(),ray.pitch());
                else LegacyPlayers.teleport(p,at.x(),at.y(),at.z(),ray.yaw(),ray.pitch());
                p.rotationYawHead = ray.yaw();
            }
            if (ray!=null) p.setSneaking(data.has("secondary") && data.get("secondary").getAsBoolean());
            sync(p);
            if (nativeUse) {
                ZoneHeldUse.View view=ZoneHeldUse.View.read(ray,data);
                incoming.input=new LegacyHeldUse(world,incoming,edge.sequence(),view);
                try {
                    LegacyHeldUse.motion(p,view.motion());
                    incoming.input.attach();
                } catch (RuntimeException | LinkageError failure) {
                    incoming.endInput();
                    throw new IllegalStateException("Cannot bind the borrowed native use",failure);
                }
            } else if (inventory) {
                incoming.bindMenu(p.inventoryContainer);
                world.runtime.execute(() -> world.runtime.input.openBorrowed(incoming));
            } else {
                action = true;
                long started = System.nanoTime();
                try (Pose ignored=pose(incoming)) {
                    incoming.acted = interact(incoming,attack,entry.attackTicks(),data.get("offhand").getAsBoolean());
                }
                if (!attack && hit.entity != null)
                    (incoming.acted ? Count.ACTOR_USE_CONSUMED : Count.ACTOR_USE_UNCONSUMED).hit();
                ZoneSessionState.interaction(com.nobodiiiii.nexus.zone.ZoneTelemetry.Event.INTERACTION_APPLIED,
                    id,epoch,"NativeAction",started);
                if (p.openContainer != p.inventoryContainer) {
                    incoming.bindMenu(p.openContainer);
                }
            }
        } finally {
            action = false;
            if (incoming.menu == null && !incoming.mining && incoming.input==null) finish(incoming);
        }
    }

    private boolean interact(Target incoming, boolean attack, int attackTicks, boolean offhand) throws IOException {
        Placement plan=incoming.use.plan.target();
        EntityPlayerMP p = incoming.player;
        LegacyPick hit = incoming.hit;
        if (hit.entity == null && !LegacyActions.mayEdit(p,world.level,hit.position)) return false;
        if (!incoming.use.plan.block()) {
            ItemStack stack=LegacyActions.item(p,plan.offhand());
            if (LegacyStacks.empty(stack)) return false;
            if (incoming.use.returnItem(stack.getItem()==LegacyContent.STORED)) return false;
            Outcome result=incoming.use.plan.start()==Start.AIR ? LegacyActions.air(p,world.level,plan.offhand())
                : projectedItem(incoming.id,incoming.epoch,incoming.frame,p,hit,plan,plan.supportFlags());
            incoming.use.completed(result);
            if (result==Outcome.REJECTED) incoming.loanLoaded=false;
            return result==Outcome.CONSUMED;
        }
        if (attack) {
            if (hit.entity != null) incoming.attackSpent = NativeAttack.hit(p,hit.entity,attackTicks);
            else {
                LegacyActions.mine(p,hit);
                if (!p.capabilities.isCreativeMode && LegacyActions.miningStage(p) >= 0 && !world.box.air(hit.position)) {
                    incoming.mining = true;
                    incoming.until = System.nanoTime() + 500_000_000L;
                }
            }
            return true;
        }
        return LegacyActions.useHands(p,world.level,hit,offhand,null)==Outcome.CONSUMED;
    }

    private Outcome projectedItem(UUID id,long epoch,ZoneInteractionFrame frame,EntityPlayerMP p,
                                  LegacyPick hit,Placement plan,int flags) throws IOException {
        ZonePlacementLease.Invocation<Outcome> call=new ZonePlacementLease.Invocation<>(
            ()->LegacyActions.useItemOn(p,world.level,hit,plan.offhand()),result->result==Outcome.CONSUMED,
            world.box.cells::hasWrites);
        if (call.rejected(capture(id,epoch,frame,plan,flags,call))) return Outcome.REJECTED;
        return call.result==Outcome.PASS ? LegacyActions.air(p,world.level,plan.offhand()) : call.result;
    }

    boolean place(Target open,boolean off,ZonePlacementLease.Invocation<?> call) throws IOException {
        LegacyPick hit=open.hit;
        Placement plan=new Placement(hit.position,hit.face,off,hit.point,open.use.revision,0);
        ZoneInventoryLoan.Inventory before=world.player.inventory(open.player);
        try {
            if (call.rejected(capture(open.id,open.epoch,open.frame,plan,0,call))) {
                open.closing=true;
                load(open.player,before);
                sync(open.player);
                return false;
            }
            if (!open.use.advance(open.input,world.box.manifest().layoutRevision())) open.closing=true;
            return true;
        } catch (RuntimeException | IOException failed) {
            open.closing=true;
            throw failed;
        }
    }

    void resume(Target open,boolean off,Stage stage) {
        open.input.stopHands();
        if (!Features.ITEM_RESUME) return;
        LegacyPick hit=open.hit;
        if (open.player.openContainer!=open.player.inventoryContainer || LegacyPlayers.using(open.player)
                || world.box.manifest().layoutRevision()!=open.use.revision) return;
        int flags=stage==Stage.USE_ON ? world.box.read(true,hit.x(),hit.y(),hit.z()) & 511 : 0;
        open.use.resume=new Resume(stage,new Placement(hit.position,hit.face,off,hit.point,open.use.revision,flags));
    }

    private boolean canCapture() {
        return !world.level.captureBlockSnapshots && !world.level.restoringBlockSnapshots
            && world.level.capturedBlockSnapshots.isEmpty();
    }

    private boolean capture(UUID id, long epoch, ZoneInteractionFrame frame, Placement plan, int flags,
                            java.util.function.BooleanSupplier call) throws IOException {
        if (!canCapture()) return false;
        return world.box.cells.place(plan.support(),plan.revision(),flags,frame.id,
            new ZonePlacementLease(id,epoch,plan.revision(),world.box.cells::observed), () -> {
                try { return call.getAsBoolean(); }
                finally {
                    world.box.clearSupport();
                    world.level.captureBlockSnapshots=world.level.restoringBlockSnapshots=false;
                    world.level.capturedBlockSnapshots.clear();
                }
            });
    }

    private void stopMining(Target incoming, boolean abort) {
        action = true;
        try (Pose ignored=pose(incoming)) { LegacyActions.stopMining(incoming.player,incoming.hit,abort); }
        finally { incoming.mining = action = false; }
    }

    private static void sync(EntityPlayerMP p) {
        p.sendContainerToPlayer(p.inventoryContainer);
        LegacyPlayers.notifySlot(p);
    }

    private void finish(Target incoming) throws Exception {
        if (incoming.input!=null && !incoming.input.settleTasks()) { incoming.finishRequested=true; return; }
        try (Pose ignored=pose(incoming)) { finishAtPose(incoming); }
    }

    private void finishAtPose(Target incoming) throws Exception {
        incoming.closing = true;
        incoming.bindViewer(null);
        incoming.endInput();
        EntityPlayerMP p = incoming.player;
        if (LegacyPlayers.using(p)) LegacyPlayers.clearUse(p);
        if (incoming.mining && incoming.here()) stopMining(incoming,true);
        if (p.openContainer != p.inventoryContainer || incoming.inventory)
            withDropOrigin(incoming, p::closeScreen);
        // Ordinary edits use native dirty chunks and the shared save barrier.
        // Keep the container close checkpoint for inventory-bearing menus.
        Resume resume = incoming.finishReturn(() -> world.box.air(incoming.hit.position), () -> world.player.inventory(p));
        if (resume!=null && resume.stage()==Stage.USE_ON) returnedItem=incoming;
        clear(p);
        p.setSneaking(false);
        switchMode(p,incoming.previousMode);
        p.noClip = true;
        sync(p);
        target = null;
        ZoneLoanSource.completed(incoming.id,incoming.epoch);
        world.runtime.execute(() -> world.runtime.input.closed(incoming));
    }

    private boolean switchMode(EntityPlayerMP player, int mode) {
        LegacyPlayers.mode(player,mode);
        int actual = LegacyPlayers.mode(player);
        if (actual == mode) return true;
        world.runtime.error("zoneInteractionError", new IOException("Native player mode mismatch: requested " + mode + ", got " + actual));
        return false;
    }

    private void sendUsePose(ZoneLoanSource<EntityPlayerMP> open) {
        if (!current(open.epoch,true)) return;
        EntityPlayerMP p=open.player;
        boolean repeat=ZoneHeldUse.takeRepeat(open.id);
        Ray ray=space.live(open,p.rotationYaw,p.rotationPitch,false,repeat);
        ZoneHeldUse.pose(open,ray,repeat,LegacyAvatar.motion(p),origin(p));
    }

    boolean validUse(Target active) {
        return target==active && !active.closing && !active.resuming() && current(active.epoch,false)
            && WorldAccess.zoneObserver() && !world.player.owns() && useBound(active);
    }

    private boolean useBound(Target active) {
        return world.box!=null && world.box.owns(active.hit.position)
            && space.stillValid(active.frame,active.hit.position);
    }

    private void updateUse(Target open,JsonObject data) {
        Ray live=Ray.read(data);
        LegacyHeldUse input=open.input;
        Ray previous=input.view.ray();
        if (!live.sameReach(previous)) return;
        Point at=open.frame.origin(data,live);
        if (!useBound(open)) {
            open.closing=true;
            return;
        }
        open.frame.physicalOrigin=at;
        open.frame.pose=live;
        ZoneHeldUse.View view=input.renew(live,data);
        EntityPlayerMP p=open.player;
        p.setPositionAndRotation(at.x(),at.y(),at.z(),live.yaw(),live.pitch());
        p.rotationYawHead=live.yaw();
        LegacyHeldUse.motion(p,view.motion());
        if (open.resuming() || !input.repeatReady(data,open.use.revision,LegacyPlayers.using(p))) return;
        LegacyPick hit=LegacyPick.pickRemote(world.box,p,live);
        if (hit==null || hit.entity!=null || !LegacyActions.mayEdit(p,world.level,hit.position)
                || !world.box.owns(hit.position) || !space.stillValid(open.frame,hit.position)) return;
        if (world.box.manifest().layoutRevision()!=open.use.revision) { open.closing=true; return; }
        open.hit=hit;
        input.hit=hit;
        input.dispatchRepeat();
    }

    void tickItem(Target open) {
        if (!LegacyPlayers.using(open.player)) return;
        action=true;
        try (Pose ignored=pose(open)) { open.input.tickItem(); }
        finally { action=false; }
    }

    void handleUse(Target open,Object packet,Runnable dispatch) {
        if (target!=open || open.input==null || open.closing || open.resuming() || !current(open.epoch,false)
                || !useBound(open) || !open.input.accepts(packet) || !open.input.consume(packet)) return;
        try (Pose ignored=pose(open)) {
            if (LegacyHeldUse.isBlockPacket(packet) && !inRange(open)) return;
            action=true;
            try { dispatch.run(); Count.BLOCK_USE_PACKET.hit(); } finally { action=false; }
            if (LegacyHeldUse.isSlotPacket(packet)) open.closing=true;
            if (open.player.openContainer!=open.player.inventoryContainer) open.bindMenu(open.player.openContainer);
        }
    }

    private boolean inRange(Target active) {
        if (active.inventory) return true;
        LegacyPick hit = active.hit;
        if (!space.stillValid(active.frame,hit.position)) return false;
        Point eye = eye(active.player);
        if (hit.entity == null)
            return world.box.owns(hit.position) && eye.distance(hit.point) <= active.reach + .001;
        return !hit.entity.isDead && world.level.getEntityByID(hit.entity.getEntityId()) == hit.entity
            && (LegacyMobTerrain.nativeMob(hit.entity) || world.box.owns(LegacyPick.cell(hit.entity)))
            && LegacyActions.inReach(hit.entity,eye,active.reach);
    }

    private static void withDropOrigin(Target open, Runnable dispatch) {
        if (open.inventory || open.frame.moving() || !open.here()) { dispatch.run(); return; }
        EntityPlayerMP p = open.player;
        double x = p.posX, y = p.posY, z = p.posZ;
        long at = open.hit.entity == null ? open.hit.position : LegacyPick.cell(open.hit.entity);
        p.setPosition(com.nobodiiiii.nexus.zone.ZoneCells.x(at)+.5, com.nobodiiiii.nexus.zone.ZoneCells.y(at),
            com.nobodiiiii.nexus.zone.ZoneCells.z(at)+.5);
        try { dispatch.run(); }
        finally { if (open.here()) p.setPosition(x,y,z); }
    }

    void handleMenu(Target open, Container admitted, Runnable dispatch) {
        if (target != open || open.closing || !open.here() || open.menu != admitted || open.player.openContainer != admitted
                || !current(open.epoch,false)) {
            Count.BLOCK_MENU_REJECTED.hit();
            return;
        }
        try (Pose ignored=pose(open)) { dispatchMenu(open,admitted,dispatch); }
    }

    private void dispatchMenu(Target open,Container admitted,Runnable dispatch) {
        if (!inRange(open) || !admitted.canInteractWith(open.player)) {
            Count.BLOCK_MENU_REJECTED.hit();
            open.closing = true;
            return;
        }
        withDropOrigin(open, dispatch);
        Container next = open.player.openContainer;
        if (!open.inventory && next != open.player.inventoryContainer && next != admitted)
            open.bindMenu(next);
        else if (next == open.player.inventoryContainer) open.bindViewer(null);
    }

    private void targetTick(Target active) throws Exception {
        EntityPlayerMP p = active.player;
        if (active.menu!=null && active.input!=null && active.input.settleTasks()) active.endInput();
        // The local loader can open a second container from a native payload.
        if (!active.inventory && (active.menu != null || active.input!=null) && p.openContainer != active.menu
                && p.openContainer != p.inventoryContainer && !active.closing)
            active.bindMenu(p.openContainer);
        try (Pose ignored=active.input==null ? pose(active) : null) { tickAtPose(active); }
    }

    private void tickAtPose(Target active) throws Exception {
        EntityPlayerMP p = active.player;
        long now = System.nanoTime();
        if (active.closing || active.finishRequested || active.presentation.rejected()
            || !current(active.epoch,false) || !ZoneLocalSession.handoffAvailable()
            || active.input!=null && (active.input.finished() || active.resuming() || !useBound(active))
            || active.menu != null && (p.openContainer != active.menu || !inRange(active)
                || !active.menu.canInteractWith(p) || active.presentationExpired(now))) {
            finish(active);
        } else if (active.mining) {
            int stage = LegacyActions.miningStage(p);
            if (now < active.until && stage >= 0 && stage < 10) return;
            stopMining(active,now >= active.until || stage < 0 || !sameBlock(active,active.digRay));
            finish(active);
        } else if (active.inventory && active.presentation.shown() && (world.box.gameTime() & 3) == 0 &&
            LegacyStacks.empty(p.inventory.getItemStack()) && LegacyActions.craftingEmpty(p)) {
            ZoneInventoryLoan.Inventory value = world.player.inventory(p);
            if (!value.equals(active.checked)) {
                active.loan.checkpointInventory(value);
                active.checked = value;
            }
        }
    }

    private EntityItem collecting;
    boolean pickingUp(EntityItem item) { return collecting == item && Thread.currentThread() == world.thread; }

    boolean pickupDuringUse(EntityItem item) {
        Target open=target;
        if (Thread.currentThread()!=world.thread || open==null || open.input==null || !open.input.executingInput()
                || world.level.getEntityByID(item.getEntityId())!=item || item.isDead) return false;
        // The existing use receipt captures the resulting inventory. The item stays in its native world.
        try { return open.holdsInventory(); }
        catch (IOException failure) { world.runtime.error("zoneInteractionError",failure); return false; }
    }

    private boolean canCollect(EntityPlayerMP p, long epoch) {
        if (!Features.DROPS_PICKUP) return false;
        return p != null && !busy() && current(epoch,true) && !world.player.frozen() && world.player.epoch() == epoch
            && p.isEntityAlive() && !p.isRiding() && !LegacyDropAccess.using(p) && LegacyPlayers.mode(p) != 3
            && p.openContainer == p.inventoryContainer && LegacyStacks.empty(p.inventory.getItemStack())
            && LegacyActions.craftingEmpty(p);
    }

    private void pickupMessage(UUID id, long epoch, JsonObject data, String kind) throws Exception {
        if (!Features.DROPS_PICKUP) return;
        LegacyBox box = world.box;
        EntityPlayerMP p = world.resident();
        if (busy() || box == null || !box.live() || !ZoneLocalSession.interactions() || p == null
            || p.openContainer != p.inventoryContainer) return;
        LegacyDrops drops = box.drops;
        if ("dropFound".equals(kind)) {
            if (!canCollect(p,epoch)) return;
            JsonObject request = drops.offer(id,epoch,origin(p),LegacyPlayers.mode(p));
            if (request != null) lend(p,id,epoch,null,request);
            return;
        }
        if (!current(epoch,false) || !WorldAccess.zoneObserver() || world.player.owns()) return;
        Point at = Point.read(data,"");
        ZoneSessionState.State view = config();
        if (view == null || !view.bounds().nearDrops(world.guest,at.x(),at.y(),at.z())) return;
        if ("dropProbe".equals(kind)) {
            if (!drops.eligible(LegacyDropAccess.nearby(world.level,at.x()-1.3,at.y()-.5,at.z()-1.3,
                at.x()+1.3,at.y()+2.3,at.z()+1.3)).isEmpty()) drops.invite(id,epoch,at);
            return;
        }
        int mode = data.get("mode").getAsInt();
        if (mode < 0 || mode > 2 || !drops.accepts(id,epoch,at)) return;
        ZoneInventoryLoan loan = loan(id,epoch);
        int previous = LegacyPlayers.mode(p);
        double x = p.posX, y = p.posY, z = p.posZ;
        p.setPosition(at.x(),at.y(),at.z());
        try {
            drops.pickup(loan, drops.eligible(LegacyDropAccess.touching(world.level,p)), new ZoneDrops.Touch<EntityItem>() {
                private boolean ready;
                public void load(ZoneInventoryLoan.Inventory inventory) throws Exception {
                    LegacyInteraction.this.load(p,inventory);
                    ready = switchMode(p,mode);
                }
                public void touch(EntityItem item) {
                    if (!ready) return;
                    collecting = item;
                    try { item.onCollideWithPlayer(p); }
                    finally { collecting = null; }
                }
                public ZoneInventoryLoan.Inventory result() throws Exception { return world.player.inventory(p); }
            });
        } finally {
            clear(p);
            switchMode(p,previous);
            p.noClip = true;
            p.setPosition(x,y,z);
            sync(p);
        }
    }

    void tick() throws Exception {
        releaseReturned(false);
        EntityPlayerMP owner = world.resident();
        if (world.box.live() && canCollect(owner, world.player.epoch())) world.box.drops.probe(config(), origin(owner));
        if (source!=null && source.nativeUse() && ZoneHeldUse.needsPose(source.id)) sendUsePose(source);
        if (target != null) targetTick(target);
        settle(false);
        if (settled != null && current(settled.epoch,true)) settled.announce();
    }

    // The native player can leave the mounted level before the receipt arrives.
    void tickAway() throws Exception {
        releaseReturned(false);
        if (target != null && !target.here()) finish(target);
        if (source != null && LegacyBindings.world(source.player) != world.level) settle(false);
        if (settled != null && current(settled.epoch,true)) settled.announce();
    }

    private void settle(boolean notified) throws Exception {
        ZoneLoanSource<EntityPlayerMP> outgoing = source;
        if (outgoing != null) {
            boolean here = LegacyBindings.world(outgoing.player) == world.level;
            ZoneInventoryLoan.Entry entry = outgoing.poll(here && current(outgoing.epoch,true),here ? eye(outgoing.player) : null,notified);
            if (entry != null) {
                int recovered = outgoing.attackRecovery(entry,world.box.gameTime());
                if (!outgoing.applied()) {
                    if (outgoing.request == null) BoxMigration.refresh(world.box);
                    world.box.cells.release(outgoing.id);
                    if (!outgoing.itemResumed) {
                        load(outgoing.player,entry.inventory());
                        if (here && current(outgoing.epoch,true) && world.box.live() && outgoing.canResumeItem(entry)) {
                            outgoing.itemResumed=true;
                            outgoing.nextHand=resumeItem(outgoing,entry);
                        }
                    }
                    world.player.returned(outgoing);
                    if (recovered >= 0) NativeAttack.CLOCK.recover(outgoing.player,recovered);
                    sync(outgoing.player);
                }
                outgoing.settle(entry);
                source = null;
                if (outgoing.placement()) world.publishLayout();
                world.runtime.bridge().diagnostics.put("zoneInventoryLoan", "RETURNED");
                if (outgoing.pickup()) return;
                settled = new ZoneLoanSource.Settlement(outgoing.id,outgoing.epoch,entry.menu());
                world.runtime.execute(() -> {
                    dig.finished(outgoing.id,entry.digResult());
                    if (recovered >= 0 && current(outgoing.epoch,true))
                        NativeAttack.CLOCK.recover(LegacyBindings.clientPlayer(world.runtime.mc),recovered);
                    world.runtime.input.returned(outgoing.id,outgoing.epoch,outgoing.inventory(),entry.acted(),entry.reopenLocal());
                    if (outgoing.nextHand && current(outgoing.epoch,true) && world.runtime.mc.currentScreen==null)
                        request(false,false,world.runtime.input.remoteSelected(),entry.edge(),LegacyBindings.clientPlayer(world.runtime.mc),
                            null,false,entry.continuation().hit());
                });
            }
        }
    }

    private boolean resumeItem(ZoneLoanSource<EntityPlayerMP> outgoing,ZoneInventoryLoan.Entry entry) throws Exception {
        LegacyBox box=world.box;
        EntityPlayerMP p=outgoing.player;
        Resume resume=entry.continuation();
        Placement plan=resume.hit();
        ZoneInteractionFrame frame=outgoing.frame;
        LegacyPick hit=new LegacyPick(plan.support(),plan.hit(),plan.face().ordinal(),frame.id);
        boolean local=!Plan.read(outgoing.request).block();
        if (box.manifest().layoutRevision()!=plan.revision() || p.openContainer!=p.inventoryContainer
                || LegacyPlayers.using(p) || LegacyPlayers.mode(p)==3 || frame.moving() && frame.pose==null
                || space.owns(frame,plan.support())!=local) return false;
        Outcome outcome;
        try (Pose ignored=space.enter(p,frame)) {
            if (resume.stage()==Stage.NEXT_HAND) outcome=Outcome.PASS;
            else if (resume.stage()==Stage.AIR) outcome=LegacyActions.air(p,world.level,plan.offhand());
            else {
                if (!local && plan.supportFlags()==0) return false;
                Count.BLOCK_ITEM_RESUMED.hit();
                outcome=Outcome.REJECTED;
                try {
                    outcome=projectedItem(outgoing.id,outgoing.epoch,frame,p,hit,plan,local ? 0 : plan.supportFlags());
                } finally {
                    if (outcome==Outcome.REJECTED) {
                        load(p,entry.inventory());
                        Count.BLOCK_ITEM_REJECTED.hit();
                    }
                }
                world.publishLayout();
            }
        }
        return outcome==Outcome.PASS && !plan.offhand() && p.openContainer==p.inventoryContainer
            && !LegacyPlayers.using(p) && box.manifest().layoutRevision()==plan.revision();
    }

    private void releaseReturned(boolean closing) throws IOException {
        Target open=returnedItem;
        if (open==null || !closing && current(open.epoch,false) && open.loan.read()!=null) return;
        if (open.frame.reserving) {
            world.box.cells.release(open.id);
            Count.BLOCK_ITEM_RELEASED.hit();
            world.publishLayout();
        }
        returnedItem=null;
    }

    void recover(UUID id, long epoch) throws IOException {
        if (busy()) throw new IOException("另一笔背包交互仍未结算");
        EntityPlayerMP p = world.resident();
        source = new ZoneLoanSource<>(p,id,world.player.epoch(),loan(id,epoch),eye(p),null);
    }

    void drainForSave() {
        // Closing never runs queued clicks. Only already-issued loans need to drain.
        pending = false;
        try {
            drainIssuedLoans();
        } catch (Exception failure) { world.runtime.error("zoneInteractionDrain", failure); }
    }

    void closeForMigration() throws Exception {
        drainIssuedLoans();
        // Native input tasks can defer finish(). Migration requires the loan to be settled.
        if (busy()) throw new IOException("远端背包仍在结算");
    }

    private void drainIssuedLoans() throws Exception {
        if (target != null) finish(target);
        releaseReturned(true);
        if (source != null) {
            source.loan.cancel();
            source.cancel();
            settle(true);
        }
    }
}
