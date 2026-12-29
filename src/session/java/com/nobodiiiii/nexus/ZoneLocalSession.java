package com.nobodiiiii.nexus;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.runtime.*;

import java.io.IOException;
import java.net.BindException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class ZoneLocalSession {
    private static final Set<String> PLAYER_CONTROL = Set.of("zonePlayerFence", "zonePlayerPrepare", "zonePlayerDemote",
        "zonePlayerPromote", "zonePlayerCancel", "zonePlayerResume", "zonePlayerReady", "zonePlayerRestore", "zonePlayerSettle",
        "zonePlayerRelinquish");

    static boolean priorityPlayerCommand(String action) { return PLAYER_CONTROL.contains(action); }
    private static final byte[] PROOF = LoopbackHub.secret();
    private static final LoopbackHub.Standby STANDBY = new LoopbackHub.Standby();
    private static final ScheduledExecutorService DISCOVERY = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Epoch Nexus local instance discovery");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile ZoneCoordinator main;
    // Peer menu RPCs hold the request cache. Shutdown takes the session
    // monitor before clearing that cache, so never take it from a setting.
    private static final Object FRAME_MODE = new Object();
    private static volatile boolean smoothFrames = Features.SMOOTH;
    private static volatile boolean autoSwitchPlayer = Features.HANDOFF_AUTO;
    // Unlike the current world's options, this preference survives closing it.
    private static volatile boolean waitForZones = Features.WAIT_FOR_ZONES;
    private static Object mainServer;
    private static volatile ZoneSessionState remoteState;
    private static java.util.concurrent.ScheduledFuture<?> keepalive;
    private static volatile LoopbackHub.HandoffPeer remoteHandoff;
    private static volatile ZoneBoxLink remoteBox;
    private static volatile ZoneBoxLink remoteEnvironment;
    private static volatile ZoneBoxLink remoteVisuals;
    private static volatile ZoneBoxLink remoteCapabilities;
    private static volatile ZoneBoxLink remoteMount;
    private static volatile LiveMount remoteMemory;
    private static long probeAfter;
    private static boolean probing;
    private static volatile boolean disconnected;
    private static volatile String issue = "";

    private static volatile SessionPlatform client;
    private static volatile ZonePresentationHooks presentation = ZonePresentationHooks.NONE;
    private ZoneLocalSession() {}

    static void install(SessionPlatform platform) { client = java.util.Objects.requireNonNull(platform); }
    static SessionPlatform platform() { return client; }
    static void installPresentation(ZonePresentationHooks hooks) {
        presentation = hooks == null ? ZonePresentationHooks.NONE : hooks;
    }
    static ZonePresentationHooks presentation() { return presentation; }

    static void clientInput(Runnable work) {
        client.executeInput(work);
        // Notify a parked native event loop after enqueueing. The queue and its
        // receipts remain valid without a presentation observer.
        if (WorldAccess.zoneObserver()) presentation.wake();
    }

    /** Both sides enforce the same session and authorization checks before reaching native input. */
    static boolean route(LoopbackHub.Lease lease, ZoneHandoffControl.Message message) {
        if (message.type() == ZoneHandoffControl.Type.CROSS_ACTION && ZonePlacementLease.reply(message)) return true;
        if (!canRelay(message.type(), message.body())) return false;
        if (message.type()==ZoneHandoffControl.Type.CROSS_ACTION && ZoneHeldUse.route(message)) return true;
        switch (message.type()) {
            case CROSS_ACTION, CROSS_RETURNED ->
                client.cross(message, message.type() == ZoneHandoffControl.Type.CROSS_RETURNED);
            case UI_INPUT, UI_STATE -> {
                if (message.crossing().toString().equals(lease.session()))
                    client.screen(lease, message.body(), message.type() == ZoneHandoffControl.Type.UI_INPUT);
            }
            default -> { return false; }
        }
        return true;
    }

    static synchronized void startMain() {
        if (main != null || AutoRuntime.managed() || System.getProperty("nexus.ipcAuthority", "").isEmpty()) return;
        try {
            var host = client.eligibleHost();
            if (host == null) return;
            String instanceId = System.getProperty("nexus.instanceId");
            var coordinator = new ZoneCoordinator(host.save(), instanceId, host.name(), host.player(),client.bridge());
            coordinator.state().bindTimeline(coordinator.id(), instanceId);
            coordinator.state().autoSwitch(autoSwitchPlayer);
            mainServer = host.serverIdentity();
            main = coordinator;
            coordinator.state().presentation.onMainStarted(coordinator.state());
            issue = "";
        } catch (BindException occupied) {
            issue = "epoch_nexus.gui.hub_in_use";
        } catch (IOException | RuntimeException failed) {
            issue = failed.getMessage();
        }
    }

    static ZoneCoordinator main() { return main; }

    static boolean smoothFrames() { return smoothFrames; }

    static boolean waitForZones() { return waitForZones; }

    static void waitForZones(ZoneCoordinator owner, boolean enabled) {
        synchronized (FRAME_MODE) {
            if (owner!=main || AutoRuntime.managed()) throw new IllegalStateException("World entry session changed");
            waitForZones=enabled;
        }
    }

    static void smoothFrames(ZoneCoordinator owner, boolean enabled) {
        synchronized (FRAME_MODE) {
            if (owner != main || AutoRuntime.managed()) throw new IllegalStateException("Frame session changed");
            smoothFrames = enabled;
            // The panel can set the initial mode before a world session exists.
            if (owner != null) owner.state().presentation.onFrameSyncChanged(owner.state(), enabled);
        }
    }

    static boolean autoSwitchPlayer() {
        if (AutoRuntime.managed()) {
            var session = remoteState;
            return Features.HANDOFF_AUTO && (session == null || session.autoSwitch());
        }
        return autoSwitchPlayer;
    }

    static void autoSwitchPlayer(ZoneCoordinator owner, boolean enabled) {
        synchronized (FRAME_MODE) {
            if (owner != main || AutoRuntime.managed()) throw new IllegalStateException("Player switch session changed");
            if (enabled && !Features.HANDOFF_AUTO) throw new IllegalStateException("跨界自动切换已在 features.json 中禁用");
            autoSwitchPlayer = enabled;
            if (owner != null) owner.state().autoSwitch(enabled);
        }
    }

    static synchronized void serverStopping(Object server) {
        ZoneEntry.close(server);
        if (mainServer == server && main != null) main.serverStopping();
    }

    static synchronized void serverStopped(Object server) {
        if (mainServer == server && main != null) closeMain(main);
    }

    private static synchronized void closeMain(ZoneCoordinator current) {
        if (main != current) return;
        synchronized (FRAME_MODE) {
            main = null;
            smoothFrames = Features.SMOOTH;
            autoSwitchPlayer = Features.HANDOFF_AUTO;
        }
        mainServer = null;
        current.state().presentation.onMainClosed(current.state());
        current.close();
    }

    static boolean handoffAvailable() {
        var relay = remoteHandoff;
        var host = main;
        return AutoRuntime.managed() ? relay != null && relay.link().open() : host != null && host.handoffAvailable();
    }

    static boolean canStartCrossing() {
        var host = main;
        var session = state();
        var memory=remoteMemory;
        if (memory!=null && (!memory.online() || memory.saving())) return false;
        return session != null && session.current() != null
            && (AutoRuntime.managed() ? !disconnected && session.interactionPeer() : host != null && host.nativePeerReady());
    }

    static boolean saving() {
        var memory = remoteMemory;
        var host = main;
        return AutoRuntime.managed() ? memory != null && memory.saving() : host != null && host.saving();
    }

    static boolean ownsAuthority() {
        var session = state();
        return session != null && session.ownsAuthority(session.current());
    }

    /** The gameplay owner supplies the pause state. A hidden client's own GUI is irrelevant. */
    static boolean serverPaused(boolean local) {
        var session = state();
        var current = session == null ? null : session.current();
        if (current == null || !session.interactionPeer() || session.ownsAuthority(current)) return local;
        return session.pausedByPeer();
    }

    static boolean peerControls(long epoch, long revision) {
        var session = state();
        var view = session == null ? null : session.current();
        return view != null && session.interactionPeer() && !session.ownsAuthority(view)
            && view.epoch() == epoch && view.layoutRevision() == revision;
    }

    static boolean ownsNativePlayer() {
        if (WorldAccess.zoneObserver()) return false;
        var session = state();
        var current = session == null ? null : session.current();
        return current == null ? !AutoRuntime.managed() : session.ownsAuthority(current);
    }

    static ZoneSessionState.State activeBoxOwner() {
        var session = state();
        var current = session == null ? null : session.current();
        return current != null && current.bounds().isBlockBox() && session.ownsAuthority(current)
            && !WorldAccess.zoneObserver() ? current : null;
    }

    static boolean interactions() {
        var session = state();
        return session != null && session.interactionPeer() && handoffAvailable() && live() && !WorldAccess.zoneBoundaryBlocked();
    }

    /** Recheck on the native server thread, after a queued click may have crossed a save or layout change. */
    static boolean acceptsAction(long epoch, int mode, boolean worldReady) {
        var session = state();
        var view = session == null ? null : session.current();
        return worldReady && view != null && view.epoch() == epoch && !session.ownsAuthority(view)
            && mode >= 0 && mode <= 2 && interactions();
    }

    static boolean sendInteraction(UUID id, JsonObject data) {
        return sendPeer(ZoneHandoffControl.Type.CROSS_ACTION, id, data);
    }

    // A save cut blocks new actions. Closing messages for already accepted
    // loans still need the authenticated link, even if neither world ticks.
    static boolean settlement(ZoneHandoffControl.Type type, JsonObject data) {
        if (type == ZoneHandoffControl.Type.CROSS_RETURNED) return true;
        // A save waits for borrowed inventories. A bound screen must be able to process its
        // ordered input (including the close key) and send its close receipt during that wait.
        // Both UI receivers still validate the interaction, menu, revision and geometry.
        if (type == ZoneHandoffControl.Type.UI_STATE || type == ZoneHandoffControl.Type.UI_INPUT)
            return data.has("interaction") && data.has("menu") && data.has("revision") && data.has("geometry");
        if (type != ZoneHandoffControl.Type.CROSS_ACTION || !data.has("kind")) return false;
        String kind = data.get("kind").getAsString();
        return "actionResult".equals(kind) || "useLayout".equals(kind) || "cancel".equals(kind) || "cellReply".equals(kind)
            || "useReply".equals(kind) && data.has("sequence")
            || "usePose".equals(kind) && data.has("repeat") && !data.get("repeat").getAsBoolean()
            || "useInput".equals(kind) && data.has("event") && data.has("sequence")
            || "hold".equals(kind) && data.has("down") && !data.get("down").getAsBoolean();
    }

    private static boolean canRelay(ZoneHandoffControl.Type type, JsonObject data) {
        return interactions() || handoffAvailable() && settlement(type, data);
    }

    static boolean sendPeer(ZoneHandoffControl.Type type, UUID id, JsonObject data) {
        if (!canRelay(type, data)) return false;
        var message = new ZoneHandoffControl.Message(type, id, UUID.randomUUID(), data);
        var peer = remoteHandoff;
        var host = main;
        return AutoRuntime.managed() ? peer != null && peer.link().send(message) : host != null && host.sendPeer(message);
    }

    static boolean publishHandoff(ZoneHandoffControl.Type type, UUID crossing, JsonObject body) {
        var message = new ZoneHandoffControl.Message(type, crossing, UUID.randomUUID(), body);
        var relay = remoteHandoff;
        var host = main;
        if (AutoRuntime.managed()) return relay != null && relay.link().send(message);
        return host != null && host.localHandoff(message);
    }

    static void queueHandoff(ZoneHandoffControl.Message message, BooleanSupplier current, Consumer<ZoneHandoffControl.Message> reply) {
        long enqueued=System.nanoTime();
        if (!client.submit(commands -> {
            if (!current.getAsBoolean()) return;
            long start=System.nanoTime();
            TerrainMetrics.record("handoffQueue",start-enqueued);
            var result = new JsonObject();
            try {
                if (message.body().has("playerCommand")) {
                    var body = message.body();
                    var command = new BridgeFiles.Command();
                    command.action = body.get("playerCommand").getAsString();
                    if (!priorityPlayerCommand(command.action))
                        throw new IOException("原生交接命令无效");
                    command.zoneCrossing = message.crossing().toString();
                    command.zoneScope = body.get("zoneScope").getAsString();
                    command.zonePlayerEpoch = body.get("zonePlayerEpoch").getAsLong();
                    command.zoneFinalInput = body.get("zoneFinalInput").getAsLong();
                    if (body.has("zoneSwitchFailure")) command.zoneSwitchFailure = body.get("zoneSwitchFailure").getAsString();
                    command.zoneLanding = body.has("zoneLanding") ? body.getAsJsonObject("zoneLanding") : null;
                    var nativeResult = commands.player(command);
                    result.add("result", nativeResult == null ? new JsonObject() : nativeResult);
                } else {
                    result.add("result", commands.prepared(message));
                }
            } catch (Exception failed) {
                result.addProperty("error", failed.getMessage() == null ? failed.toString() : failed.getMessage());
                if (failed instanceof WorldService.Unavailable) result.addProperty("retryable", true);
                if (failed instanceof ZonePlayerSwitch.Blocked) result.addProperty("landingBlocked", true);
            }
            TerrainMetrics.record("handoffNative",System.nanoTime()-start);
            reply.accept(new ZoneHandoffControl.Message(ZoneHandoffControl.Type.REPLY, message.crossing(), message.request(), result));
        })) {
            reply.accept(new ZoneHandoffControl.Message(ZoneHandoffControl.Type.REPLY, message.crossing(), message.request(),
                AtomicFiles.objectOf("error", "原生时区控制队列未就绪或已满", "retryable", true)));
        }
    }

    static ZoneBoxLink boxLink() {
        var host = main;
        return AutoRuntime.managed() ? disconnected ? null : remoteBox : host == null ? null : host.boxLink();
    }

    static ZoneBoxLink environmentLink() {
        var host = main;
        return AutoRuntime.managed() ? disconnected ? null : remoteEnvironment : host == null ? null : host.environmentLink();
    }

    static ZoneBoxLink capabilityLink() {
        var host=main;
        return AutoRuntime.managed() ? disconnected ? null : remoteCapabilities : host==null ? null : host.capabilityLink();
    }

    static ZoneBoxLink mountLink() {
        var host=main;
        return AutoRuntime.managed() ? disconnected ? null : remoteMount : host==null ? null : host.mountLink();
    }

    private static void openMount(LoopbackHub.Lease grant) {
        var existing=remoteMount;
        if (existing!=null && existing.open() || !grant.settings().has("boxNative")) return;
        ZoneBoxLink link=null;
        try {
            link=LoopbackHub.openMount(grant);
            var settings=grant.settings();
            var binding=ZoneAccess.mainBinding(settings.get("boxNative").getAsString(),
                settings.get("worldId").getAsString(),settings.get("authority").getAsString());
            var memory=LiveMount.peer(java.nio.file.Path.of(binding.sourceWorld),UUID.fromString(link.scope().substring(5)),link.control());
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote()!=grant || disconnected) { link.close(); memory.close(); }
                else { remoteMemory=memory; remoteMount=link; }
            }
            client.bridge().diagnostics.remove("mountLink");
        } catch (IOException | RuntimeException unavailable) {
            if (link!=null) link.close();
            client.bridge().diagnostics.put("mountLink",unavailable.toString());
        }
    }

    private static void openCapabilities(LoopbackHub.Lease grant) {
        var existing=remoteCapabilities;
        if (existing!=null && existing.open() || !grant.settings().has("boxNative")
                && !(grant.settings().has("columnNative") && grant.settings().has("resourceHost"))) return;
        try {
            var link=LoopbackHub.openCapabilities(grant);
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote()!=grant || disconnected) link.close();
                else remoteCapabilities=link;
            }
            client.bridge().diagnostics.remove("capabilityLink");
        } catch (IOException unavailable) {
            client.bridge().diagnostics.put("capabilityLink",unavailable.toString());
        }
    }

    private static void openVisuals(LoopbackHub.Lease grant) {
        var existing = remoteVisuals;
        if (presentation == ZonePresentationHooks.NONE || existing != null && existing.open()) return;
        var settings = grant.settings();
        if (!settings.has("visualHost")) return;
        ZoneBoxLink link = null;
        try {
            link = LoopbackHub.openVisuals(grant);
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote() != grant || disconnected) { link.close(); return; }
                presentation.onVisuals(settings.get("visualHost").getAsString(), link);
                remoteVisuals = link;
            }
            client.bridge().diagnostics.remove("appearanceLink");
        } catch (IOException | RuntimeException unavailable) {
            if (link != null) link.close();
            client.bridge().diagnostics.put("appearanceLink", unavailable.toString());
        }
    }

    private static void openEnvironment(LoopbackHub.Lease grant) {
        var existing = remoteEnvironment;
        if (existing != null && existing.open()
            || !grant.settings().has("boxNative") && !grant.settings().has("columnNative")) return;
        try {
            var link = LoopbackHub.openEnvironment(grant);
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote() != grant || disconnected) link.close();
                else remoteEnvironment = link;
            }
            client.bridge().diagnostics.remove("terrainLink");
        } catch (IOException unavailable) {
            client.bridge().diagnostics.put("terrainLink", unavailable.toString());
        }
    }

    private static void openBox(LoopbackHub.Lease grant) {
        var existing = remoteBox;
        if (existing != null && existing.open()
            || !grant.settings().has("boxNative") && !grant.settings().has("resourceHost")) return;
        try {
            var link = LoopbackHub.openBox(grant);
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote() != grant || disconnected) link.close();
                else remoteBox = link;
            }
        } catch (IOException unavailable) {
            client.bridge().diagnostics.put("zoneBoxRelay", unavailable.toString());
        }
    }

    private static void openHandoff(LoopbackHub.Lease grant) {
        var existing = remoteHandoff;
        if (existing != null && existing.link().open() || !grant.settings().has("preparedHandoff")) return;
        try {
            var peer = LoopbackHub.openHandoff(grant);
            synchronized (ZoneLocalSession.class) {
                if (AutoRuntime.remote() != grant || disconnected) {
                    peer.link().close();
                    return;
                }
                remoteHandoff = peer;
            }
            peer.link().start(message -> {
                if (AutoRuntime.remote() != grant || remoteHandoff != peer || disconnected) return;
                if (message.type() == ZoneHandoffControl.Type.COMMAND)
                    queueHandoff(message, () -> AutoRuntime.remote() == grant && remoteHandoff == peer && !disconnected, peer.link()::send);
                else {
                    var session = remoteState;
                    if (session != null && session.interactionPeer()) route(grant, message);
                }
            });
        } catch (IOException | RuntimeException unavailable) {
            client.bridge().diagnostics.put("zoneHandoffControl", unavailable.toString());
        }
    }
    static List<InventoryTarget> inventoryTargets() {
        var peer = AutoRuntime.remote();
        if (peer != null) {
            var settings = peer.settings();
            String version = settings.get("hostVersion").getAsString();
            String loader = settings.get("hostLoader").getAsString();
            return List.of(new InventoryTarget(version, loader, "", GameVersion.display(version, loader)));
        }
        var host = main;
        var bound = host == null ? null : host.inventoryTarget();
        if (bound != null) return List.of(bound);
        return InventoryTarget.choices(client.version(), instances());
    }

    static String issue() { return issue; }
    static List<LoopbackHub.Instance> instances() {
        var host = main;
        return host == null ? List.of() : host.hub.instances();
    }

    static boolean live() {
        if (AutoRuntime.managed()) return !disconnected;
        var host = main;
        return host != null && host.online() && host.state().current() != null;
    }

    static ZoneSessionState state() {
        var host = main;
        if (!AutoRuntime.managed()) return host == null ? null : host.state();
        // Let vanilla present disconnect and title screens while the integrated server drains.
        return disconnected || WorldAccess.localExit() || WorldAccess.draining() ? null : remoteState;
    }

    static void tick() {
        var session = state();
        if (session != null) session.localPaused(client.paused());
        if (session != null && session.debugging() && client.hasLevel() && !client.published()) session.debugTick(client);
        client.tickInput();
        ZoneHeldUse.clientTick();
        var current = main;
        if (current != null && current.draining()) return;
        if (current != null && (!client.hasServer() || client.published())) {
            closeMain(current);
            current = null;
            client.detach();
            issue = "";
        }
        if (current != null) {
            if (current.exitRequested()) {
                // The client owns the native disconnect. Never hold the session
                // monitor while it waits for the integrated server to stop.
                var host = client.eligibleHost();
                if (host != null && host.serverIdentity() == mainServer && current == main) client.leaveWorld();
            }
            return;
        }
        if (AutoRuntime.managed()) {
            if (!client.hasLevel() && WorldAccess.idle()
                && (disconnected || WorldAccess.localExit() || WorldAccess.awaitingReleaseExpired())) restore();
            return;
        }
        if (client.published() || !client.hasServer() && client.hasLevel()) return;
        if (WorldAccess.zoneBoundaryBlocked()) {
            startMain();
            if (main != null) return;
        }
        long now = System.nanoTime();
        if (probing || now < probeAfter) return;
        var status = client.title() ? LoopbackHub.Status.MENU : LoopbackHub.Status.WORLD;
        String id = System.getProperty("nexus.instanceId");
        String label = client.loader() + " " + client.version() + " · " + id;
        var info = new LoopbackHub.Instance(id, client.version(), label, status, client.loader());
        probeAfter = now + TimeUnit.MILLISECONDS.toNanos(1400);
        probing = true;
        DISCOVERY.execute(() -> probe(info));
    }

    private static void probe(LoopbackHub.Instance info) {
        LoopbackHub.Lease discovered = null;
        try {
            discovered = LoopbackHub.discover(info, PROOF, STANDBY);
            client.bridge().diagnostics.remove("zoneDiscoveryError");
        } catch (java.net.ConnectException offline) {
            // No coordinator listening is normal while the other instance is starting.
        } catch (IOException | RuntimeException failure) {
            client.bridge().diagnostics.put("zoneDiscoveryError", failure.getClass().getSimpleName());
        }
        var grant = discovered;
        client.execute(() -> {
            probing = false;
            if (grant == null && STANDBY.ready()) probeAfter = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
            if (grant != null && main == null && client.title() && !AutoRuntime.managed()) {
                takeOver(info, grant);
            }
        });
    }

    private static void takeOver(LoopbackHub.Instance info, LoopbackHub.Lease grant) {
        disconnected = false;
        AutoRuntime.adopt(grant);
        if (grant.settings().has("boxNative")) openMount(grant);
        var adopted = new ZoneSessionState(grant);
        remoteState = adopted;
        adopted.presentation.onRemoteAdopted(grant, adopted);
        adopted.presentation.wake();
        WorldAccess.standby();
        client.bridge().beginRelay();
        keepalive = DISCOVERY.scheduleWithFixedDelay(new Runnable() {
            private long lastReply = System.nanoTime();
            private int offline;
            @Override public void run() {
                if (AutoRuntime.remote() != grant || disconnected) return;
                try {
                    var hidden = new LoopbackHub.Instance(info.id(), info.version(), info.label(), LoopbackHub.Status.HIDDEN, info.loader());
                    var reply = LoopbackHub.discover(hidden, PROOF);
                    if (reply != null && reply.peer().equals(grant.peer()) && reply.session().equals(grant.session())
                        && java.security.MessageDigest.isEqual(reply.token(), grant.token())) {
                        lastReply = System.nanoTime();
                        offline = 0;
                        WorldAccess.checkOpeningTimeout(client.bridge());
                        client.bridge().heartbeat();
                        openMount(grant);
                        openHandoff(grant);
                        openBox(grant);
                        openEnvironment(grant);
                        openCapabilities(grant);
                        openVisuals(grant);
                        return;
                    }
                } catch (IOException | RuntimeException transientFailure) {
                    var session = remoteState;
                    var handoff = remoteHandoff;
                    // Preserve the normal grace for a busy host. On exit both persistent links
                    // disappear and repeated connection attempts fail.
                    if (session != null && session.interactionPeer() || handoff != null && handoff.link().open())
                        offline = 0;
                    else offline++;
                    if (offline < 3 && System.nanoTime() - lastReply < LoopbackHub.PRESENCE_GRACE_NS) return;
                }
                // A stalled loadLevel cannot run queued client tasks. Stop renewing the old HIDDEN
                // presence immediately and let the server's preload check see the revoked lease.
                synchronized (ZoneLocalSession.class) {
                    if (AutoRuntime.remote() != grant || disconnected) return;
                    disconnected = true;
                    WorldAccess.relayLost();
                }
                presentation.wake();
                client.execute(() -> {
                    if (AutoRuntime.remote() != grant) return;
                    WorldAccess.relayLost();
                    if (!client.hasLevel() && WorldAccess.idle()) restore();
                });
            }
        }, 0, 450, TimeUnit.MILLISECONDS);
    }

    private static void stopRelay() {
        if (keepalive != null) keepalive.cancel(false);
        keepalive = null;
        var stopping = remoteState;
        (stopping == null ? presentation : stopping.presentation).onRemoteStopped(stopping);
        if (stopping != null) stopping.close();
        remoteState = null;
        synchronized (ZoneLocalSession.class) {
            disconnected = true;
            if (remoteHandoff != null) remoteHandoff.link().close();
            remoteHandoff = null;
            if (remoteBox != null) remoteBox.close();
            remoteBox = null;
            if (remoteEnvironment != null) remoteEnvironment.close();
            remoteEnvironment = null;
            if (remoteVisuals != null) remoteVisuals.close();
            remoteVisuals = null;
            if (remoteCapabilities!=null) remoteCapabilities.close();
            remoteCapabilities=null;
            if (remoteMount!=null) remoteMount.close();
            remoteMount=null;
            if (remoteMemory!=null) remoteMemory.close();
            remoteMemory=null;
        }
    }

    private static void withdraw(LoopbackHub.Lease grant) {
        try { LoopbackHub.withdraw(grant); }
        catch (IOException unavailable) { client.bridge().diagnostics.put("zoneLeaveError", unavailable.toString()); }
    }

    static void shutdown() {
        var host = main;
        if (host != null) closeMain(host);
        var grant = AutoRuntime.remote();
        if (grant == null) return;
        boolean notify = !disconnected;
        stopRelay();
        if (notify) withdraw(grant);
    }

    private static void restore() {
        var grant = AutoRuntime.remote();
        if (grant == null) return;
        boolean notify = !disconnected;
        stopRelay();
        if (notify) DISCOVERY.execute(() -> withdraw(grant));
        AutoRuntime.endRemote();
        WorldService.releaseRemote(grant);
        WorldAccess.relayEnded();
        probeAfter = 0;
        client.detach();
        client.returnToMenu();
        client.bridge().endRelay();
    }
}
