package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class LegacyInput {
    private final LegacyRuntime runtime;
    private final Minecraft mc;
    private final LegacyScreens screens;
    private final LegacyTuners tools;
    private CompletableFuture<Void> connecting;
    private InventoryTarget version, selected;
    private long expires, selectedEpoch, edge;
    private LegacyWorld current;
    private int cooldown;
    private boolean useHeld;
    private GuiScreen autoOpen;
    private boolean outlines = true;
    private volatile long openInventoryEpoch = -1;
    volatile long sequence;
    static volatile boolean dormant = true;

    /** Only the client terrain cache needs invalidation. No metadata or save writes for an offline transition. */
    void dormant(boolean value) {
        if (dormant == value) return;
        dormant = value;
        LegacyWorld attached = runtime.server;
        runtime.execute(() -> {
            if (runtime.server != attached || attached == null || attached.box == null || dormant != value
                    || !LegacyBindings.inOverworld(mc) || mc.renderGlobal == null) return;
            for (ZoneSpatialIndex.Slice slice : attached.box.manifest().bounds().spatial(0, 256).sections()) {
                int x = slice.section.x() << 4, y = slice.section.y() << 4, z = slice.section.z() << 4;
                mc.renderGlobal.markBlockRangeForRenderUpdate(x, y, z, x + 15, y + 15, z + 15);
            }
        });
    }

    LegacyInput(LegacyRuntime runtime) {
        this.runtime = runtime;
        mc = runtime.mc;
        tools = new LegacyTuners(runtime);
        screens = new LegacyScreens(runtime);
    }

    void receive(LoopbackHub.Lease lease, JsonObject data, boolean input) { screens.receive(lease,data,input); }
    int screen(boolean active) { return screens.screen(active); }
    void openAfterSwitch(long epoch) { openInventoryEpoch = epoch; }
    boolean remoteSelected() { return false; }

    static boolean remoteBlock(ItemStack stack, boolean remote) {
        return !LegacyStacks.empty(stack) && ZoneInteractionRules.placementItem(
            stack.getItem() == LegacyContent.STORED, remote, stack.getItem() instanceof net.minecraft.item.ItemBlock);
    }
    void openBorrowed(LegacyInteraction.Target loan) { screens.open(loan); }
    void closed(LegacyInteraction.Target loan) { screens.closed(loan); }
    void tip(String key, Object... args) {
        if (LegacyBindings.clientPlayer(mc) != null) LegacyActions.message(mc,I18n.format("epoch_nexus."+key,args));
    }
    static String problem(Throwable failure) {
        while (failure.getCause() != null && failure.getCause() != failure) failure = failure.getCause();
        return failure.getMessage() == null ? failure.toString() : failure.getMessage();
    }
    ZoneCreation creation() { return tools.creation; }
    void resetTuner() { tools.reset(); }
    void drawBorders(float partial) {
        if (outlines && runtime.server != null && !runtime.published()) {
            try { tools.draw(partial); }
            catch (RuntimeException | LinkageError failure) {
                runtime.error("zoneBorderError",failure);
                outlines = false;
            }
        }
    }
    boolean wheel(int amount) {
        return runtime.server != null && !runtime.published() && !WorldAccess.zoneObserver() && tools.wheel(amount);
    }
    boolean eligible() {
        return runtime.server != null && !runtime.published() && LegacyBindings.clientPlayer(mc) != null
            && LegacyBindings.inOverworld(mc) && !WorldAccess.zoneObserver();
    }

    void openPanel(boolean inventory) {
        if (!Features.PANEL || inventory && !ZonePlayerSwitch.available()) { tip("gui.disabled"); return; }
        if (!eligible()) { tip(runtime.published() || runtime.server == null ? "gui.singleplayer" : "gui.overworld"); return; }
        ZoneLocalSession.startMain();
        mc.displayGuiScreen(new LegacyPanel(runtime,null,null,inventory));
    }

    ZoneFramePairs.Pick pick() {
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        LegacyWorld world = runtime.server;
        if (player == null || world == null || world.box == null) return ZoneFramePairs.Pick.MISS;
        LegacyPick hit = LegacyActions.client(mc);
        if (hit!=null && hit.space!=null) Count.SPACE_MOUSE_HIT.hit();
        if (!Features.ENTITY) return pick(hit, null);
        Point eye = LegacyInteraction.eye(player);
        double local = hit != null && hit.entity == null && hit.space==null && !world.box.owns(hit.position) ? 7 : LegacyActions.distance(mc, eye);
        Integer actor = ZoneWorld.aim(eye, ZoneUse.direction(player.rotationYaw, player.rotationPitch),
            Math.min(local, player.capabilities.isCreativeMode ? ZoneInteractionRules.MAX_REACH : 3));
        return pick(hit, actor);
    }

    private static ZoneFramePairs.Pick pick(LegacyPick hit, Integer actor) {
        if (actor != null) return ZoneFramePairs.Pick.actor(actor);
        if (hit == null) return ZoneFramePairs.Pick.MISS;
        if (hit.entity != null) return ZoneFramePairs.Pick.entity(hit.entity.getEntityId());
        if (hit.projectedLayout>=0) return ZoneFramePairs.Pick.projection(hit.position,hit.face.ordinal());
        return ZoneFramePairs.Pick.block(hit.position, hit.face.ordinal());
    }

    /** True when the click belongs to Nexus or is fenced by a handoff. */
    boolean click(boolean attack) {
        if (!attack && LegacyHeldUse.dispatching()) return false;
        if (!attack && ZoneHeldUse.repeatKey()) return true;
        boolean repeat = !attack && useHeld;
        if (!attack) useHeld = LegacyActions.useHeld(mc);
        return click(attack,repeat);
    }

    private boolean click(boolean attack, boolean repeat) {
        LegacyWorld world = runtime.server;
        if (world == null || runtime.published() || !LegacyBindings.inOverworld(mc)) return false;
        if (WorldAccess.zoneObserver()) return true;
        if (world.box != null && !world.box.archived()) {
            if (world.player.frozen()) return true;
            if (world.interactions.busy()) {
                if (!repeat) Count.BLOCK_PICK_BUSY.hit();
                return true;
            }
        }
        if (cooldown > 0) return true;
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        if (player == null || mc.currentScreen != null) return false;
        if (!attack && (repeat ? tools.holdingTool() : tools.click())) return true;
        ZoneSessionState.State view = LegacyInteraction.config();
        LegacyPick hit = LegacyActions.client(mc);
        if (hit!=null && hit.space!=null) Count.SPACE_MOUSE_CLICK.hit();
        boolean surface = !attack && hit != null && hit.entity == null;
        boolean item = Features.BLOCK_USE && Features.ITEM_RESUME && surface;
        boolean candidate = item && LegacyInteraction.remoteHand(player,remoteSelected()) != null;
        if (view == null || world.box == null || !ZoneLocalSession.ownsAuthority()) {
            if (candidate && Features.INVENTORY_CONNECT && Features.HANDOFF_MANUAL) { tip("inventory.select"); return true; }
            return false;
        }
        boolean own = hit != null && (hit.entity != null || world.box.owns(hit.position));
        if (hit!=null && hit.projectedLayout>=0 && (own || hit.projectedLayout!=view.layoutRevision())) {
            Count.BLOCK_PICK_STALE.hit();
            return true;
        }
        boolean placement = item && own && LegacyInteraction.crossingHand(player,world.box,hit) != null;
        Point eye = LegacyInteraction.eye(player), look = ZoneUse.direction(player.rotationYaw,player.rotationPitch);
        double local = hit != null && hit.space==null && !own ? 7 : LegacyActions.distance(mc,eye);
        Integer actor = ZoneWorld.aim(eye,look,Math.min(local,player.capabilities.isCreativeMode ? ZoneInteractionRules.MAX_REACH : 3));
        if (!ZoneInteractionRules.canAim(attack, actor != null, hit != null && hit.space != null, attack && repeat))
            return actor != null || hit != null && !own;
        boolean across = ZoneInteractionRules.reachesPeer(view.bounds(),world.guest,eye.x(),eye.y(),eye.z(),
            look.x(),look.y(),look.z(),ZoneInteractionRules.MAX_REACH,local);
        if (hit!=null && hit.space!=null && actor==null) {
            if (hit.space.equals(world.box.manifest().spaces().get(hit.position)) && own
                    && (!item || !candidate && LegacyInteraction.blockHand(player)==null)) return false;
            across=true;
        }
        if (actor == null && !across && !placement && !candidate && (hit == null || own)) return false;
        if (repeat && attack && actor != null) return true;
        if (!runtime.frames.permits(pick(hit, actor))) return true;
        // Passing through a foreign cell does not transfer a local block hit.
        if (actor==null && !candidate && !placement && own && hit.entity==null && hit.space==null
                && view.bounds().isBlockBox()) return false;
        if (world.interactions.request(false,attack,remoteSelected(),new ZonePlayGate.Edge(view.epoch(),++edge),player,actor,attack && repeat)) {
            if (attack) LegacyActions.swing(player);
        } else if (!attack) tip("inventory.offline");
        return true;
    }

    // GuiInventory.initGui can open the creative screen before its own Post event fires.
    // Keep each target on its button so nested screen initialization cannot replace it.
    static class InventoryButton extends GuiButton {
        final InventoryTarget target;

        InventoryButton(int id, int x, int y, int width, String text, InventoryTarget target) {
            super(id, x, y, width, InventoryTab.HEIGHT, text);
            this.target = target;
        }
    }

    void inventoryButtons(GuiScreen screen, java.util.function.Consumer<GuiButton> add) {
        if (screen != mc.currentScreen || !(screen instanceof GuiInventory || screen instanceof GuiContainerCreative)
            || runtime.server == null || runtime.published() || !LegacyBindings.inOverworld(mc)) return;
        LegacyInteraction.Target open = runtime.server.interactions.target();
        if (WorldAccess.zoneObserver() && (open == null || !open.inventory)) return;
        if (!WorldAccess.zoneObserver() && !ZonePlayerSwitch.available()) return;
        for (InventoryTab tab : InventoryTab.entries()) add.accept(new LegacyInventoryTab(screen, tab));
    }

    boolean inventoryButton(GuiScreen screen, GuiButton button) {
        if (!(button instanceof InventoryButton) || runtime.server == null || screen != mc.currentScreen) return false;
        if (button instanceof LegacyInventoryTab && ((LegacyInventoryTab)button).selected()) return true;
        InventoryTarget choice = ((InventoryButton)button).target;
        EntityPlayer player = LegacyBindings.clientPlayer(mc);
        if (player == null || !LegacyStacks.empty(player.inventory.getItemStack())) { tip("inventory.busy"); return true; }
        for (int i=1; i<=4; i++) if (!LegacyStacks.empty(player.inventoryContainer.getSlot(i).getStack())) {
            tip("inventory.busy");
            return true;
        }
        LegacyInteraction.Target incoming = runtime.server.interactions.target();
        if (incoming != null && incoming.inventory) {
            incoming.reopenLocal = true;
            player.closeScreen();
            incoming.closing = true;
        } else if (eligible()) select(choice);
        return true;
    }

    void select(InventoryTarget choice) {
        if (!ZonePlayerSwitch.available()) return;
        ZoneSessionState.State active = ZoneLocalSession.activeBoxOwner();
        if (active == null) { connect(choice); return; }
        LegacyWorld world = runtime.server;
        List<InventoryTarget> targets = ZoneLocalSession.inventoryTargets();
        if (!eligible() || connecting != null || targets.size() != 1 || !choice.equals(targets.get(0))
            || !ZoneLocalSession.interactions() && !ZoneLocalSession.saving()) { tip("inventory.offline"); return; }
        ZonePlayerSwitch request = new ZonePlayerSwitch(active, true);
        mc.displayGuiScreen(null);
        tip("inventory.player_wait");
        if (!world.submit(commands -> world.player.switchPlayer(request))) tip("inventory.offline");
    }

    void connect(InventoryTarget name) {
        if (!Features.INVENTORY_CONNECT || !Features.HANDOFF_MANUAL || !eligible() || connecting != null) return;
        EntityPlayer p = LegacyBindings.clientPlayer(mc);
        mc.displayGuiScreen(null);
        ZoneLocalSession.startMain();
        ZoneCoordinator coordinator = ZoneLocalSession.main();
        version = name;
        connecting = coordinator == null ? CompletableFuture.completedFuture(null)
            : coordinator.inventorySession(name,(int)Math.floor(p.posX),(int)Math.floor(LegacyPlayers.feet(p)),(int)Math.floor(p.posZ));
        expires = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
        tip("inventory.wait");
    }

    private void advance(LegacyWorld world) {
        if (connecting == null) return;
        if (System.nanoTime() >= expires) { connecting = null; tip("inventory.offline"); return; }
        if (!connecting.isDone() || mc.currentScreen != null || !eligible()) return;
        try { connecting.join(); }
        catch (RuntimeException failed) { connecting = null; tip("inventory.failed",problem(failed)); return; }
        if (world.box == null || !world.box.live() || world.player.frozen() || !ZoneLocalSession.interactions()) return;
        ZoneSessionState.State active = ZoneLocalSession.activeBoxOwner();
        if (active == null || !ZoneLocalSession.presentation().presentationReady()) return;
        connecting = null;
        ZonePlayerSwitch request = new ZonePlayerSwitch(active, true);
        tip("inventory.player_wait");
        if (!world.submit(commands -> world.player.switchPlayer(request))) tip("inventory.offline");
    }

    void returned(UUID id, long epoch, boolean inventory, boolean opened, boolean back) {
        if (ZoneHeldUse.tracking()) LegacyHooks.discardUseClicks(mc.gameSettings.keyBindUseItem);
        ZoneHeldUse.returned(id);
        screens.returned(id);
        if (!inventory || current == null || current.player.epoch() != epoch) return;
        cooldown = 3;
        selected = opened && !back ? version : null;
        selectedEpoch = epoch;
        if (!opened) tip("inventory.offline");
        else if (back) {
            if (eligible() && mc.currentScreen == null) mc.displayGuiScreen(new GuiInventory(LegacyBindings.clientPlayer(mc)));
            tip("inventory.local",runtime.version());
        } else tip("inventory.active",version.caption());
    }

    static ZoneHeldUse.Keys useKeys(Minecraft mc) { return LegacyActions.useKeys(mc); }

    void tick() {
        if (!LegacyActions.useHeld(mc)) useHeld = false;
        LegacyWorld server = runtime.server;
        if (server != current) {
            dormant = true;
            clear();
            current = server;
        }
        boolean panel = Features.HOTKEY && LegacyContent.PANEL != null && LegacyContent.PANEL.isPressed();
        if (server == null || runtime.published()) return;
        if (Features.MENU) screens.tick(server);
        if (LegacyBindings.clientPlayer(mc)!=null && ZoneHeldUse.tracking()) {
            boolean focused=ZoneLocalSession.ownsNativePlayer() && org.lwjgl.opengl.Display.isActive();
            ZoneHeldUse.poll(LegacyActions.useHeld(mc),focused && mc.currentScreen==null,
                focused && mc.currentScreen instanceof LegacyRemoteScreen,useKeys(mc));
        }
        tools.poll();
        if (!eligible()) { server.interactions.hold(false); selected = null; autoOpen = null; openInventoryEpoch = -1; return; }
        if (!remoteSelected()) selected = null;
        if (cooldown > 0) cooldown--;
        if (mc.currentScreen == null && runtime.frames.front()) {
            sequence++;
            if (panel && !runtime.frames.blocksInput() && !server.interactions.busy()) openPanel(false);
            if (Features.BLOCK_MINE && server.interactions.hold(LegacyActions.attackHeld(mc))) click(true,true);
        } else server.interactions.hold(false);
        long openEpoch = openInventoryEpoch;
        if (openEpoch > 0) {
            if (!server.player.owns() || server.player.epoch() > openEpoch) openInventoryEpoch = -1;
            else if (server.player.epoch() == openEpoch && !server.player.frozen()
                    && mc.currentScreen == null && runtime.frames.front() && !runtime.frames.blocksInput()) {
                openInventoryEpoch = -1;
                mc.displayGuiScreen(new GuiInventory(LegacyBindings.clientPlayer(mc)));
            }
        }
        if (autoOpen != null) {
            if (autoOpen == mc.currentScreen && selected != null) connect(selected);
            autoOpen = null;
        }
        advance(server);
    }

    void clear() {
        ZoneHeldUse.detach();
        useHeld = false;
        tools.clear();
        screens.clear();
        connecting = null;
        selected = null;
        autoOpen = null;
        openInventoryEpoch = -1;
        cooldown = 0;
        outlines = true;
    }
}
