package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxMounts;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Hook;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.World;

/** Stable, mapping-independent call targets. All checks are inert outside our private integrated level. */
public final class LegacyHooks {
    private LegacyHooks() {}

    /** A native generator may decorate neighbours before FMLServerStartingEvent
     * attaches the live world. Scope only the generator calls on the server thread. */
    static final class Generation {
        final World world;
        final Thread thread=Thread.currentThread();
        ZoneBounds opening;
        com.nobodiiiii.nexus.box.LiveMount mount;
        final boolean guest;
        int depth;
        Generation(World world,ZoneBounds opening,boolean guest) {
            this.world=world;
            this.opening=opening;
            this.guest=guest;
        }
    }
    static volatile Generation generation;
    static boolean generating(Object world) {
        Generation scope=generation;
        return scope!=null && scope.world==world && scope.thread==Thread.currentThread() && scope.depth>0;
    }
    static boolean openingWrite(Object world,int x,int y,int z) {
        Generation scope=generation;
        return scope==null || scope.world!=world || scope.thread!=Thread.currentThread()
            || scope.depth==0 || scope.opening==null || scope.guest==scope.opening.ownsBlock(x,y,z);
    }

    static void checkOffline(java.nio.file.Path save) throws java.io.IOException {
        if (Features.SESSION)
            BlockBoxMounts.checkOffline(save, LegacyBindings.VERSION, "Win64 原生桥不可用，请查看日志并恢复原生桥后重启。");
        else BlockBoxMounts.checkOffline(save, LegacyBindings.VERSION);
    }

    /** A selection error must not enter FML's persistent startup error list. */
    public static boolean canOpenWorld(String folder) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null) {
            net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getMinecraft();
            try {
                checkOffline(LegacyBindings.home(client).resolve("saves").resolve(folder));
                return true;
            } catch (java.io.IOException | RuntimeException denied) {
                LegacyControls.refused(client, String.valueOf(denied.getMessage()));
                return false;
            }
        }
        if (com.nobodiiiii.nexus.bridge.AutoRuntime.managed()) return true;
        try {
            BlockBoxMounts.checkMain(LegacyControls.selection(runtime,folder),
                runtime.version(),System.getProperty("nexus.instanceId"));
            return true;
        } catch (java.io.IOException | RuntimeException invalid) {
            runtime.error("worldSelectionError",invalid);
            LegacyControls.refused(runtime.mc,String.valueOf(invalid.getMessage()));
            return false;
        }
    }

    static LegacyWorld integrated() {
        LegacyRuntime runtime = LegacyRuntime.current;
        LegacyWorld server = runtime == null ? null : runtime.server;
        return server != null && !server.ended ? server : null;
    }

    public static void waitBetweenTicks(long millis) throws InterruptedException {
        LegacyWorld world = integrated();
        if (world == null || world.thread != Thread.currentThread() || world.box == null || !world.serving()) {
            Thread.sleep(millis);
            return;
        }
        world.input.waitBetweenTicks(world, world.thread, world::serving, millis,ZoneWorld::safePoint);
    }

    public static java.util.function.BooleanSupplier inputCondition(java.util.function.BooleanSupplier original) {
        LegacyWorld world = integrated();
        if (world == null || world.thread != Thread.currentThread() || world.box == null || !world.serving()) return original;
        java.util.function.BooleanSupplier condition=world.input.condition(original, world, world.thread, world::serving);
        return () -> { ZoneWorld.safePoint(); return condition.getAsBoolean(); };
    }

    static LegacyBox box(Object level) {
        LegacyWorld server = integrated();
        return server == null || level != server.level ? null : server.box;
    }

    /** The legacy player already holds the dimension used by PlayerList.
     * Only the returned tag is consulted later for native vehicle spawning. */
    public static Object loginData(Object value,Object entity) throws java.io.IOException {
        LegacyWorld world=integrated();
        if (value==null || world==null || world.guest || Thread.currentThread()!=world.thread
                || world.box==null || world.box.archived()) return value;
        EntityPlayerMP player=(EntityPlayerMP)entity;
        if (!LegacyBindings.playerName(player).equals(world.server.getServerOwner())) return value;
        LegacyBox box=world.box;
        com.nobodiiiii.nexus.box.BlockBoxPlayerStore store=new com.nobodiiiii.nexus.box.BlockBoxPlayerStore(
            box.mainWorld(),box.manifest(),player.getUniqueID());
        com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point home=store.observerHome();
        if (home==null) return value;
        net.minecraft.nbt.NBTTagCompound observer=(net.minecraft.nbt.NBTTagCompound)((net.minecraft.nbt.NBTTagCompound)value).copy();
        LegacyBindings.observerHome(player,world.level,observer,home);
        return observer;
    }

    static void worldSaved(Object level) {
        LegacyBox box = box(level);
        if (box == null || Thread.currentThread() != box.owner.thread) return;
        // Keep the native player's last pose and inventory in the same save as the world.
        // Unlike logout, an autosave must not close an open native interaction.
        try {
            if (!box.archived()) box.owner.player.checkpoint();
            box.worldSaved();
        }
        catch (Exception failed) { box.owner.runtime.error("zoneBoxSaveError", failed); }
    }

    public static boolean mayWrite(Object level, int x, int y, int z) {
        return mayWrite(level,x,y,z,"STORAGE");
    }

    static boolean mayWrite(Object level,int x,int y,int z,String operation) {
        LegacyBox box = box(level);
        if (box==null) return openingWrite(level,x,y,z);
        String reason=box.writeDenial(x,y,z);
        if (reason==null) return true;
        // Height rejections may lie outside the wire coordinate range.
        if (Features.DETAILS) Count.WORLD_GUARD_DENIED.event(operation+"."+reason,
            operation+" ("+x+", "+y+", "+z+") "+reason);
        Count.WORLD_WRITE_DENIED.hit();
        return false;
    }

    public static boolean placeBlock(Object level, int x, int y, int z) {
        LegacyBox box = box(level);
        if (box == null) return true;
        if (Thread.currentThread() != box.owner.thread || !box.cells.placing() || !box.world.captureBlockSnapshots
                || box.world.restoringBlockSnapshots) return box.permits(x,y,z);
        if (y < 0 || y >= 256) return box.cells.reject();
        long at = com.nobodiiiii.nexus.zone.ZoneCells.pack(x,y,z);
        EntityPlayerMP player = box.owner.resident();
        return player != null && LegacyActions.mayEdit(player,box.world,at) ? box.cells.write(at) : box.cells.reject();
    }

    public static boolean simulate(Object level, int x, int y, int z) {
        LegacyBox box = box(level);
        return box == null || box.permits(x,y,z) && (!box.special() || box.live());
    }

    @SuppressWarnings("unchecked")
    static boolean retainTick(Object level,int x,int y,int z,Object entry,Object indexed,Object sorted) {
        LegacyBox box = box(level);
        if (box == null || box.archived()) return false;
        com.nobodiiiii.nexus.box.BlockBoxManifest m=box.manifest();
        if (!m.frozen(x,y,z) && !(m.holdScheduled(box.special(),box.live(),box.saving(),x,y,z)
                && box.owns(x,y,z))) return false;
        java.util.Set<Object> set = (java.util.Set<Object>)indexed;
        if (set.add(entry) && !((java.util.Set<Object>)sorted).add(entry)) {
            set.remove(entry);
            throw new IllegalStateException("Native pending tick indices diverged");
        }
        return true;
    }

    static void changed(World world, int x, int y, int z) {
        LegacyBox box = box(world);
        if (box != null && Thread.currentThread() == box.owner.thread) {
            ZoneWorld.changed(world,x,y,z);
            box.changed(x,y,z);
        }
    }

    public static boolean entity(Object level, Object value) {
        Hook.ENTITY_TICK.entered();
        LegacyBox box = box(level);
        if (value instanceof EntityPlayerMP) return true;
        Entity entity = (Entity)value;
        if (generating(level)) {
            int x=(int)Math.floor(entity.posX),y=(int)Math.floor(entity.posY),z=(int)Math.floor(entity.posZ);
            return box==null ? openingWrite(level,x,y,z) : box.permits(x,y,z);
        }
        if (box==null) return true;
        if (!box.archived() && LegacyMobTerrain.creature(entity) && Thread.currentThread() == box.owner.thread)
            return LegacyMobTerrain.admit(box,entity);
        if (!box.archived() && LegacyDrops.stock(entity) && Thread.currentThread() == box.owner.thread) {
            boolean own = box.drops.watch((net.minecraft.entity.item.EntityItem)entity, box.manifest().bounds());
            // The same hook guards spawn and update. A new drop must be registered before it can be escrowed.
            if (box.world.getEntityByID(entity.getEntityId()) != entity) return true;
            if (!own) return false;
        }
        int x = (int)Math.floor(entity.posX), y = (int)Math.floor(entity.posY), z = (int)Math.floor(entity.posZ);
        // Entity motion is valid outside the native block range. Keep the write guard finite.
        if (!box.archived() && (y < 0 || y >= 256))
            return box.owns(x,y,z) && (!box.special() || box.live());
        return simulate(level,x,y,z);
    }

    private static LegacyWorld scope(Object value) {
        LegacyWorld server = integrated();
        return server != null && server.box != null && !server.box.archived() && value instanceof EntityPlayerMP
            && (server.interactions.holds(value) || LegacyBindings.world((EntityPlayerMP)value) == server.level
                && server.resident() == value) ? server : null;
    }

    static boolean rejectPickup(Object player, net.minecraft.entity.item.EntityItem item) {
        LegacyWorld world = scope(player);
        if (world == null) return false;
        return LegacyBindings.world((EntityPlayerMP)player) != world.level
            || !world.box.owns((int)Math.floor(item.posX), (int)Math.floor(item.posY), (int)Math.floor(item.posZ))
            || world.box.drops.frozen(item) || frozen(world) && !world.interactions.pickingUp(item)
                && !world.interactions.pickupDuringUse(item);
    }

    private static boolean frozen(LegacyWorld server) {
        return server != null && (server.player.frozen() || server.interactions.lending());
    }

    /** Observers do not simulate a second player. Native inventory listeners and mining still need a server tick. */
    public static boolean playerTick(Object value) {
        LegacyWorld world = scope(value);
        if (!frozen(world)) return true;
        LegacyInteraction.Target open = world.interactions.target();
        if (open != null && open.player == value && open.here() && !open.closing) {
            if (open.input!=null) world.interactions.tickItem(open);
            if (open.mining) world.interactions.tickMining(open);
            if (open.menu != null && open.menu == open.player.openContainer) world.interactions.tickMenu(open);
        }
        return false;
    }

    // Only borrowed actions lack an actor-side prediction; ordinary broadcasts stay unchanged.
    static Object feedbackExclusion(Object excluded) {
        LegacyWorld world = excluded == null ? null : scope(excluded);
        return world != null && world.interactions.feedbackActor(excluded) ? null : excluded;
    }

    public static boolean excludesCrackRecipient(int recipientId, int actorId, int x, int y, int z) {
        if (recipientId != actorId) return false;
        if (!Features.FEEDBACK_CRACK) return true;
        LegacyWorld world = integrated();
        return world == null || !world.interactions.feedbackCrack(actorId,x,y,z);
    }

    public static boolean playerActive(Object value) {
        return !frozen(scope(value));
    }

    public static void sentRemovals(Object value) {
        if (frozen(scope(value)))
            com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.ACTOR_OBSERVER_REMOVAL_BATCH.hit();
    }

    // processPlayer and the local player's onUpdate own movement. The server's
    // inventory-dependent onUpdateEntity, combat and save hooks use frozen().
    static boolean moves(LegacyWorld world) {
        return world == null || !ZoneEntry.waiting(world.server) && !world.player.frozen() && world.interactions.permitsMovement();
    }

    public static boolean movementPacket(Object handler) {
        return integrated() == null || moves(scope(LegacyNative.player(handler)));
    }

    public static boolean playerCommand(Object handler, Object command) {
        return packet(handler, false) || LegacyNative.movementCommand(command) && movementPacket(handler);
    }

    public static boolean packet(Object handler, boolean menu) {
        if (integrated() == null) return true;
        EntityPlayerMP player = LegacyNative.player(handler);
        LegacyWorld server = scope(player);
        return !frozen(server) || menu && server.interactions.borrowedMenu(player);
    }

    public static boolean allowLan() {
        LegacyWorld server = integrated();
        if (server == null || server.box == null || server.box.archived()) return true;
        server.runtime.execute(() -> server.runtime.input.tip("gui.lan_active"));
        return false;
    }

    public static boolean clientActive() {
        LegacyWorld world = integrated();
        return world == null || world.box == null || world.box.archived() || !LegacyBindings.inOverworld(world.runtime.mc)
            || moves(world);
    }

    private static boolean usePending() {
        LegacyWorld world = integrated();
        return world!=null && world.runtime.mc.currentScreen==null && (world.interactions.busy()
            || world.box!=null && !world.box.archived() && world.player.frozen());
    }

    public static boolean consumeUse(Object key) {
        net.minecraft.client.settings.KeyBinding use=(net.minecraft.client.settings.KeyBinding)key;
        if (!usePending()) return use.isPressed();
        discardUseClicks(use);
        return false;
    }

    static void discardUseClicks(net.minecraft.client.settings.KeyBinding use) {
        while (use.isPressed()) { /* preserve the held bit only */ }
    }

    public static boolean repeatUse(Object key) {
        return ZoneHeldUse.canRepeat(usePending()) && LegacyActions.keyDown(key);
    }

    public static Object[] hands(Object[] all) { return ZoneHeldUse.hands(all); }
    public static void airFallback(Enum<?> hand) { ZoneHeldUse.airFallback(hand); }

    public static boolean click(boolean attack) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null) return false;
        try { return runtime.input.click(attack); }
        catch (RuntimeException failed) { runtime.error("zoneClick",failed); return true; }
    }

    public static boolean hold(boolean down) {
        LegacyWorld world = integrated();
        if (world == null || world.box == null || world.box.archived()) return false;
        if (!down) world.interactions.hold(false);
        return !clientActive() || world.interactions.busy() || world.interactions.holding();
    }

    public static boolean fullscreen() {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime != null && runtime.toggleFullscreen();
    }

    public static boolean blocksInput() {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime != null && runtime.frames.blocksInput();
    }

    /** Only the rear view shares the presenting window's focus. The OS input gate stays closed. */
    public static boolean displayActive(boolean local) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null) return local;
        boolean active = local || WorldAccess.zoneObserver() && runtime.frames.blocksInput() && peerFocused();
        runtime.displayActive = active;
        return active;
    }

    private static boolean peerFocused() {
        ZoneFrameSync sync = ZoneRenderSession.frames();
        if (sync == null || !sync.peerConnected()) return false;
        ZoneFrameSync.Config view = sync.config();
        return !sync.ownsAuthority(view) && ZoneWindowHandoff.Status.focused(sync.peerWindow(),view);
    }

    public static boolean holdDisplay() {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime != null && runtime.frames.holdDisplay(false);
    }

    public static void swapped() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.swapped();
    }

    // Forge drains jobs, asynchronous chunk reads, login and network work
    // outside the dimension loop. Do not pause those or ServerTickEvent.END.
    private static final Integer[] NO_DIMENSIONS=new Integer[0];
    public static Integer[] tickingDimensions(Integer[] dimensions,Object server) {
        return ZoneEntry.waiting(server) ? NO_DIMENSIONS : dimensions;
    }

    public static boolean paused(boolean vanilla) {
        LegacyWorld server = integrated();
        if (server == null || !server.serving()) return vanilla;
        boolean paused = ZoneLocalSession.serverPaused(vanilla);
        if (paused && Thread.currentThread() == server.thread) {
            try { server.tickPaused(); }
            catch (Exception failed) { server.runtime.error("zoneBoxSaveError",failed); }
        }
        return paused;
    }

    public static void limit(int fps) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null || !runtime.frames.paced()) LegacyView.limit(fps);
    }

    public static void setListener(Object handler, Object entity, float partial) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.audio.listen(handler, entity, partial);
        else LegacyBindings.listen(handler, entity, partial);
    }

    public static boolean drawWorld() {
        Hook.RENDER.entered();
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime == null || runtime.frames.drawWorld();
    }

    public static boolean drawEnvironment() {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime == null || !runtime.frames.supplyingScene();
    }

    public static void camera(float partial) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.matrices(partial);
    }

    public static void terrainProjection() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.terrainProjection();
    }

    public static void solidTerrain() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.solidTerrain();
    }

    public static void cutoutTerrain(boolean mipped) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.cutoutTerrain(mipped);
    }

    public static void beginActors() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.beginActors();
    }

    public static void endActors() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.endActors();
    }

    public static boolean drawActor(Object value) {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime == null || runtime.frames.drawActor(value);
    }

    public static void particleBorn(Object value) {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.particleBorn(value);
    }

    public static void beginParticles() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.beginParticles();
    }

    public static void endParticles() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.endParticles();
    }

    static boolean drawParticle(Object value) {
        LegacyRuntime runtime = LegacyRuntime.current;
        return runtime == null || runtime.frames.drawParticle(value);
    }

    // Classic Forge normally disables Z writes for every sheet, including solid debris.
    public static boolean particleDepth(boolean write) {
        LegacyRuntime runtime = LegacyRuntime.current;
        return write || runtime != null && runtime.frames.capturingParticles();
    }

    public static void translucent() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.beforeTranslucent();
    }
    public static void afterTranslucent() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime != null) runtime.frames.afterTranslucent();
    }

    public static void cleanup() {
        LegacyRuntime runtime = LegacyRuntime.current;
        if (runtime == null) return;
        runtime.input.clear();
        runtime.frames.detach();
    }
}
