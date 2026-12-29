package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.*;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;

import java.io.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/** One private integrated server per process. No game calls are made by the relay or journal threads. */
final class LegacyWorld implements SessionPlatform.Commands, AutoCloseable {
    final LegacyRuntime runtime;
    final MinecraftServer server;
    final Thread thread = Thread.currentThread();
    final WorldServer level;
    final Path save;
    final LegacyInteraction interactions;
    final LegacyPlayer player;
    final boolean guest;
    final ArrayBlockingQueue<Runnable> tasks = new ArrayBlockingQueue<>(256);
    final ZoneHandoffControl.SafePoint<LegacyWorld> input = new ZoneHandoffControl.SafePoint<>();
    volatile LegacyBox box;
    private Path authority;
    private WorldSession session;
    volatile boolean ended;
    private boolean announced;

    LegacyWorld(LegacyRuntime runtime, MinecraftServer server) throws IOException {
        this.runtime = runtime;
        this.server = server;
        level = LegacyBindings.overworld(server);
        save = LegacyPlatform.savePath(server, level).toRealPath();
        guest = AutoRuntime.managed();
        player = new LegacyPlayer(this);
        interactions = new LegacyInteraction(this);
    }

    private static void requireTickHooks() {
        com.nobodiiiii.nexus.hooks.LegacyTransformer.requireTickHooks(net.minecraft.world.World.class,WorldServer.class);
    }

    void open() throws Exception {
        WorldAccess.nativeStarted();
        String instance = System.getProperty("nexus.instanceId");
        if (guest) {
            ZoneMountSpec spec = WorldAccess.zoneProjection();
            if (spec == null || !spec.save.equals(save) || !spec.bounds.isBlockBox())
                throw new IOException("客端只能使用已登记的原生存档");
            requireTickHooks();
            box = new LegacyBox(this, BlockBoxMounts.open(save));
        } else {
            // Revalidate after the client check, before claiming any world state.
            BlockBoxManifest registered = BlockBoxMounts.checkMain(save,runtime.version(),instance);
            if (registered != null && registered.state() != BlockBoxManifest.State.ARCHIVED)
                requireTickHooks();
            WorldBinding binding = WorldBinding.open(save, runtime.version(), instance);
            authority = Paths.get(binding.authority);
            session = WorldSession.open(authority, instance, false);
            AutoRuntime.bindWorld(binding);
            WorldService service = WorldService.open(authority, binding.worldId);
            JsonObject current = service.state();
            service.call("transfer", AtomicFiles.objectOf("expected", current.get("epoch").getAsLong(), "owner", instance));
            if (registered != null && registered.state() != BlockBoxManifest.State.ARCHIVED) {
                if (!Files.exists(save.resolve(BlockBoxMounts.MARKER))) BlockBoxMounts.prepare(save, registered.zoneId(), false);
                box = new LegacyBox(this, BlockBoxMounts.open(save));
                WorldAccess.zoneBoundaryBlocked(true);
            }
        }
        if (box!=null) ZoneEntry.open(server,box.manifest());
        runtime.bridge().status("", "OPENING", "Native integrated level attached");
    }

    void requireThread() {
        if (Thread.currentThread() != thread || ended) throw new IllegalStateException("Native server thread required");
    }

    EntityPlayerMP resident() {
        EntityPlayerMP resident = LegacyBindings.player(server);
        return resident != null && LegacyBindings.world(resident) == level ? resident : null;
    }

    void save() throws IOException {
        requireThread();
        try {
            LegacyPlatform.save(level);
        } catch (Exception failed) { throw new IOException("无法保存原生世界", failed); }
    }

    private void mount(BridgeFiles.Command cmd) throws Exception {
        if (guest || resident() == null) throw new IOException("请在原生主世界创建时区");
        UUID id = UUID.fromString(ZoneProtocol.requireScope(cmd.zoneScope).substring(5));
        BlockBoxManifest manifest = BlockBoxManifest.load(save, id);
        if (!manifest.mainInstanceId().equals(System.getProperty("nexus.instanceId")) || manifest.scopeEpoch() != cmd.scopeEpoch)
            throw new IOException("主区挂载身份已变化");
        requireTickHooks();
        if (box != null && box.archived()) release(box);
        if (box != null) return;
        if (!manifest.bounds().playerSpace().empty()) player.prepareArea(manifest.bounds().playerSpace());
        BlockBoxMounts.Mount mount = BlockBoxMounts.prepare(save, id, false);
        try { box = new LegacyBox(this, mount); }
        catch (Exception failed) { mount.close(); throw failed; }
    }

    void release(LegacyBox current) throws Exception {
        if (current != box) return;
        ZoneEntry.close(server);
        player.release();
        current.close();
        box = null;
        WorldAccess.clearZonePlayerOwner();
        WorldAccess.zoneBoundaryBlocked(false);
        ZoneBorderState.clearBox();
    }

    private void command(BridgeFiles.Command cmd) throws Exception {
        if (cmd.action.startsWith("zoneBox")) {
            if ("zoneBoxMountMain".equals(cmd.action)) mount(cmd);
            BoxLifecycle.command(runtime.bridge(), cmd, box, box);
        } else if (cmd.action.startsWith("zonePlayer")) {
            runtime.bridge().status(cmd.id, "ZONE_PLAYER_ACK", "原生玩家操作已确认", player(cmd));
        } else throw new IOException("当前版本仅接收原生时区命令 " + cmd.action);
    }

    @Override public JsonObject player(BridgeFiles.Command command) throws Exception {
        requireThread();
        if (box == null || !box.scope().equals(command.zoneScope) || resident() == null) throw new IOException("原生玩家作用域不符");
        player.join();
        return player.command(command);
    }

    @Override public JsonObject prepared(ZoneHandoffControl.Message message) throws Exception {
        requireThread();
        if (box == null || !WorldAccess.mayPublish() || box.manifest().state() != BlockBoxManifest.State.ACTIVE ||
            resident() == null) throw new IOException("原生时区尚未就绪");
        return player.prepared(message);
    }

    boolean serving() { return !ended && !runtime.published() && runtime.server == this; }

    // Keep the general control queue (migration, player handoff, shutdown)
    // on the tick boundary. Only interaction messages can wake the idle loop.
    boolean input(Runnable action) {
        return !ended && input.enqueue(this, thread, new ZoneHandoffControl.SafePoint.Cancellable() {
            @Override public void run() {
                ZoneWorld scope=ZoneWorld.beginServerTask();
                ZoneHeldUse prior=ZoneHeldUse.taskScope(null);
                try { action.run(); }
                catch (RuntimeException failure) { runtime.error("zoneInteractionError", failure); }
                finally {
                    ZoneHeldUse.taskScope(prior);
                    if (scope!=null) scope.endBlockCallback();
                }
            }
            @Override public void discard() {
                if (action instanceof ZoneHandoffControl.SafePoint.Cancellable)
                    ((ZoneHandoffControl.SafePoint.Cancellable)action).discard();
            }
        });
    }

    boolean submit(Consumer<SessionPlatform.Commands> callback) {
        return !ended && tasks.offer(() -> {
            if (!ended && !runtime.published()) callback.accept(this);
        });
    }

    void tick() throws Exception {
        requireThread();
        if (runtime.published()) {
            ZoneWorld.detach(level);
            ZoneLocalSession.serverStopped(server);
            WorldAccess.zoneBoundaryBlocked(box != null);
            return;
        }
        control();
        EntityPlayerMP current = resident();
        LegacyBox store = box;
        if (store == null) { ZoneWorld.detach(level); return; }
        if (store.archived()) {
            ZoneEntry.close(server);
            ZoneWorld.detach(level);
            if (!guest) WorldAccess.zoneBoundaryBlocked(false);
            return;
        }
        if (current != null) {
            player.join();
            if (guest && WorldAccess.zoneOpening() && store.nativeReady()) WorldAccess.zoneReady(runtime.bridge());
        }
        store.tick();
        LegacyMobTerrain.endTick(store);
        boolean mounted = !store.archived();
        WorldAccess.zoneBoundaryBlocked(mounted && !store.live(), mounted && store.saving());
        if (ZoneEntry.waiting(server)) ZoneEntry.advance(server,store.manifest(),store.live());
        if (!store.archived() && current != null) {
            interactions.tick();
            // A completed loan can install the committed layout in this very tick.
            publishLayout();
            player.tick();
            syncEnvironment(store);
        } else {
            if (mounted) interactions.tickAway();
            publishLayout();
        }
    }

    void tickPaused() throws Exception {
        requireThread();
        if (!tasks.isEmpty() || runtime.bridge().needsWorldTick()) control();
        if (box != null && !box.archived()) box.checkpoint();
    }

    private void control() {
        input.drain(this, thread, this::serving);
        for (int i = 0; i < 128; i++) {
            Runnable job = tasks.poll();
            if (job == null) break;
            job.run();
        }
        EntityPlayerMP current = resident();
        if (current != null && !announced && !guest) {
            announced = true;
            runtime.bridge().status("", "READY", "Integrated world ready");
        }
        BridgeFiles.Command cmd = runtime.bridge().poll();
        if (cmd != null) {
            try { command(cmd); }
            catch (Exception failed) { runtime.bridge().status(cmd.id, "ERROR", failed.toString()); }
        }
    }

    void publishLayout() {
        ZoneCoordinator coordinator = ZoneLocalSession.main();
        if (!guest && coordinator != null && box != null) coordinator.nativeLayout(box.manifest());
    }

    private void syncEnvironment(LegacyBox store) {
        if (!Features.ENVIRONMENT) return;
        ZoneSessionState session = ZoneLocalSession.state();
        ZoneSessionState.State current = session == null ? null : session.current();
        if (current == null || !session.interactionPeer() || !store.live() || current.layoutRevision() != store.manifest().layoutRevision()) return;
        ZoneBoxEnvironment update = session.exchangeEnvironment(current,
            session.ownsAuthority(current) ? LegacyClimate.capture(level) : null);
        if (update != null) LegacyClimate.apply(level, update);
    }

    // Both Forge generations may remove the resident before FMLServerStoppingEvent.
    void checkpoint() {
        if (box == null || box.archived() || resident() == null) return;
        try {
            interactions.closeForMigration();
            player.checkpoint();
        } catch (Exception failed) { runtime.error("zoneClose", failed); }
    }

    @Override public void close() {
        if (ended) return;
        ZoneLocalSession.serverStopping(server);
        WorldAccess.nativeStopping();
        checkpoint();
        if (box != null && !box.archived()) {
            try { box.finishSaving(); }
            catch (Exception failed) { runtime.error("zoneBoxSaveError",failed); }
        }
        ended = true;
        input.discard(this);
        ZoneWorld.detach(level);
        if (!guest) ZoneLocalSession.serverStopped(server);
        try {
            player.close();
            if (box != null) box.close();
            if (session != null) session.close();
        } catch (Exception failed) { runtime.error("zoneStop", failed); }
        finally {
            if (authority != null) try { WorldService.release(authority); }
            catch (java.io.UncheckedIOException failed) { runtime.error("zoneClose", failed); }
            WorldAccess.nativeStopped();
            if (guest) System.setProperty("nexus.saveMounted", "false");
            else {
                runtime.bridge().status("", "NO_WORLD", "Integrated world stopped");
                AutoRuntime.worldStopped();
            }
            ZoneBorderState.clearBox();
        }
    }
}
