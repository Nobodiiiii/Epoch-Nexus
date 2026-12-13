package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.ZoneFrameWire.UiGeometry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.lwjgl.glfw.GLFW.*;

final class ZoneLocalSession {
    private static final Set<String> PLAYER_CONTROL = Set.of("zonePlayerFence", "zonePlayerPrepare", "zonePlayerDemote",
        "zonePlayerPromote", "zonePlayerCancel", "zonePlayerResume", "zonePlayerReady", "zonePlayerRestore", "zonePlayerSettle");

    static boolean priorityPlayerCommand(String action) { return PLAYER_CONTROL.contains(action); }
    private static final byte[] PROOF = LoopbackHub.secret();
    private static final LoopbackHub.Standby STANDBY = new LoopbackHub.Standby();
    private static final ScheduledExecutorService DISCOVERY = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Epoch Nexus local instance discovery");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile ZoneCoordinator main;
    private static net.minecraft.server.MinecraftServer mainServer;
    private static volatile ZoneFrameSync remoteFrames;
    private static java.util.concurrent.ScheduledFuture<?> keepalive;
    private static volatile LoopbackHub.HandoffPeer remoteHandoff;
    private static long probeAfter;
    private static boolean probing;
    private static volatile boolean disconnected;
    private static volatile String issue = "";

    private ZoneLocalSession() {}

    static synchronized void startMain(Minecraft client) {
        if (main != null || AutoRuntime.managed() || !ZoneUiRuntime.eligibility(client).isEmpty()
            || System.getProperty("nexus.ipcAuthority", "").isEmpty()) return;
        try {
            var server = client.getSingleplayerServer();
            String instanceId = System.getProperty("nexus.instanceId");
            var host = new ZoneCoordinator(server.getWorldPath(LevelResource.ROOT), instanceId,
                client.player.getGameProfile().getName(), client.player.getUUID());
            host.frames().bindTimeline(host.id(), instanceId);
            mainServer = server;
            main = host;
            issue = "";
        } catch (BindException occupied) {
            issue = "epoch_nexus.gui.hub_in_use";
        } catch (IOException | RuntimeException failed) {
            issue = failed.getMessage();
        }
    }

    static ZoneCoordinator main() { return main; }

    static synchronized void serverStopped(net.minecraft.server.MinecraftServer server) {
        if (mainServer == server && main != null) closeMain(main);
    }

    private static synchronized void closeMain(ZoneCoordinator current) {
        if (main != current) return;
        main = null;
        mainServer = null;
        current.close();
    }

    static boolean handoffAvailable() {
        var relay = remoteHandoff;
        var host = main;
        return AutoRuntime.managed() ? relay != null && relay.link().open() : host != null && host.handoffAvailable();
    }

    static boolean canStartCrossing() {
        var host = main;
        var sync = frames();
        return sync != null && sync.config() != null
            && (AutoRuntime.managed() ? !disconnected && sync.interactionPeer() : host != null && host.nativePeerReady());
    }

    static boolean ownsAuthority() {
        var sync = frames();
        return sync != null && sync.ownsAuthority(sync.config());
    }

    static boolean ownsNativePlayer() {
        if (WorldAccess.zoneObserver()) return false;
        var sync = frames();
        var config = sync == null ? null : sync.config();
        return config == null ? !AutoRuntime.managed() : sync.ownsAuthority(config);
    }

    static boolean interactions() {
        var sync = frames();
        return sync != null && sync.interactionPeer() && handoffAvailable() && live();
    }

    static boolean sendInteraction(UUID id, com.google.gson.JsonObject data) {
        return sendPeer(ZoneHandoffControl.Type.CROSS_ACTION, id, data);
    }

    static boolean sendPeer(ZoneHandoffControl.Type type, UUID id, com.google.gson.JsonObject data) {
        if (!interactions()) return false;
        var message = new ZoneHandoffControl.Message(type, id, UUID.randomUUID(), data);
        var peer = remoteHandoff;
        var host = main;
        return AutoRuntime.managed() ? peer != null && peer.link().send(message) : host != null && host.sendPeer(message);
    }

    static boolean publishHandoff(ZoneHandoffControl.Type type, UUID crossing, com.google.gson.JsonObject body) {
        var message = new ZoneHandoffControl.Message(type, crossing, UUID.randomUUID(), body);
        var relay = remoteHandoff;
        var host = main;
        if (AutoRuntime.managed()) return relay != null && relay.link().send(message);
        return host != null && host.localHandoff(message);
    }

    static void queueHandoff(ZoneHandoffControl.Message message, BooleanSupplier current, Consumer<ZoneHandoffControl.Message> reply) {
        var server = net.minecraftforge.server.ServerLifecycleHooks.getCurrentServer();
        if (!ZoneServerWake.submitHandoff(server, () -> {
            if (!current.getAsBoolean() || server instanceof net.minecraft.client.server.IntegratedServer integrated && integrated.isPublished())
                return;
            var result = new com.google.gson.JsonObject();
            try {
                if (message.body().has("playerCommand")) {
                    var body = message.body();
                    var command = new com.nobodiiiii.nexus.bridge.BridgeFiles.Command();
                    command.action = body.get("playerCommand").getAsString();
                    if (!priorityPlayerCommand(command.action))
                        throw new IOException("原生交接命令无效");
                    command.zoneCrossing = message.crossing().toString();
                    command.zoneScope = body.get("zoneScope").getAsString();
                    command.zonePlayerEpoch = body.get("zonePlayerEpoch").getAsLong();
                    command.zoneFinalInput = body.get("zoneFinalInput").getAsLong();
                    command.zoneLanding = body.has("zoneLanding") ? body.getAsJsonObject("zoneLanding") : null;
                    var nativeResult = Nexus.instance.runZonePlayerCommand(server, command);
                    result.add("result", nativeResult == null ? new com.google.gson.JsonObject() : nativeResult);
                } else result.add("result", StreamingWorld.preparedZoneCommand(server.overworld(), Nexus.instance.player(server), message));
            } catch (Exception failed) {
                result.addProperty("error", failed.getMessage() == null ? failed.toString() : failed.getMessage());
                if (failed instanceof WorldService.Unavailable) result.addProperty("retryable", true);
            }
            reply.accept(new ZoneHandoffControl.Message(ZoneHandoffControl.Type.REPLY, message.crossing(), message.request(), result));
        })) {
            reply.accept(new ZoneHandoffControl.Message(ZoneHandoffControl.Type.REPLY, message.crossing(), message.request(),
                AtomicFiles.objectOf("error", "原生时区控制队列未就绪或已满", "retryable", true)));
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
                else if (message.type() == ZoneHandoffControl.Type.CROSS_ACTION && interactions()) ZoneCrossInteraction.receive(message);
                else if (message.type() == ZoneHandoffControl.Type.UI_INPUT && interactions()
                    && message.crossing().toString().equals(grant.session())) ZoneRemoteUi.receiveInput(grant, message.body());
                else if (message.type() == ZoneHandoffControl.Type.UI_STATE && interactions()
                    && message.crossing().toString().equals(grant.session())) ZoneRemoteUi.receiveState(grant, message.body());
                else if (message.type() == ZoneHandoffControl.Type.CROSS_RETURNED && interactions()) ZoneCrossInteraction.receiveReturned(message);
            });
        } catch (IOException | RuntimeException unavailable) {
            Nexus.bridge().diagnostics.put("zoneHandoffControl", unavailable.toString());
        }
    }
    static String issue() { return issue; }
    static List<LoopbackHub.Instance> instances() { return main == null ? List.of() : main.hub.instances(); }

    static boolean live() {
        return AutoRuntime.managed() ? !disconnected : main != null && main.online() && main.frames().config() != null;
    }

    static ZoneFrameSync frames() {
        var host = main;
        if (!AutoRuntime.managed()) return host == null ? null : host.frames();
        // Let vanilla present disconnect and title screens while the integrated server drains.
        return disconnected || WorldAccess.localExit() || WorldAccess.draining() ? null : remoteFrames;
    }

    /** Sample GLFW, Window and Main RT together, before binding this render's framebuffer. */
    static UiGeometry sampleGeometry(Minecraft client) {
        var window = client.getWindow();
        var target = client.getMainRenderTarget();
        try (var stack = MemoryStack.stackPush()) {
            var w = stack.mallocInt(1);
            var h = stack.mallocInt(1);
            glfwGetFramebufferSize(window.getWindow(), w, h);
            int physicalWidth = w.get(0), physicalHeight = h.get(0);
            if (physicalWidth < 1 || physicalHeight < 1) return null;
            glfwGetWindowSize(window.getWindow(), w, h);
            var x = stack.mallocFloat(1);
            var y = stack.mallocFloat(1);
            glfwGetWindowContentScale(window.getWindow(), x, y);
            return new UiGeometry(physicalWidth, physicalHeight, window.getWidth(), window.getHeight(),
                target.viewWidth, target.viewHeight, target.width, target.height, w.get(0), h.get(0), x.get(0), y.get(0),
                window.getGuiScale(), window.getGuiScaledWidth(), window.getGuiScaledHeight());
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
    }

    static void tick(Minecraft client) {
        var sync = frames();
        if (sync != null) sync.localPaused(client.isPaused());
        ZoneInputRouter.tick();
        ZoneRemoteUi.tick(client);
        var integrated = client.getSingleplayerServer();
        var current = main;
        if (current != null && (integrated == null || integrated.isPublished() || client.level == null)) {
            closeMain(current);
            current = null;
            ZoneRemoteUi.detach(client);
            issue = "";
        }
        if (current != null) {
            return;
        }
        if (AutoRuntime.managed()) {
            if (client.level == null && WorldAccess.idle()
                && (disconnected || WorldAccess.localExit() || WorldAccess.awaitingReleaseExpired())) {
                restore(client);
            }
            return;
        }
        if (integrated != null && integrated.isPublished() || integrated == null && client.level != null) return;
        if (WorldAccess.zoneBoundaryBlocked()) {
            startMain(client);
            if (main != null) return;
        }
        long now = System.nanoTime();
        if (probing || now < probeAfter) return;
        boolean title = client.screen instanceof TitleScreen && integrated == null && client.level == null;
        var status = AutoRuntime.managed() ? LoopbackHub.Status.HIDDEN : title ? LoopbackHub.Status.MENU : LoopbackHub.Status.WORLD;
        String id = System.getProperty("nexus.instanceId");
        String label = "Forge " + Nexus.VERSION + " · " + id;
        var info = new LoopbackHub.Instance(id, Nexus.VERSION, label, status);
        probeAfter = now + TimeUnit.MILLISECONDS.toNanos(1400);
        probing = true;
        DISCOVERY.execute(() -> probe(client, info));
    }

    private static void probe(Minecraft client, LoopbackHub.Instance info) {
        LoopbackHub.Lease discovered = null;
        try {
            discovered = LoopbackHub.discover(info, PROOF, STANDBY);
            Nexus.bridge().diagnostics.remove("zoneDiscoveryError");
        } catch (java.net.ConnectException offline) {
            // No coordinator listening is normal while the other instance is starting.
        } catch (IOException | RuntimeException failure) {
            Nexus.bridge().diagnostics.put("zoneDiscoveryError", failure.getClass().getSimpleName());
        }
        var grant = discovered;
        client.execute(() -> {
            probing = false;
            if (grant == null && STANDBY.ready()) probeAfter = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250);
            if (grant != null && main == null && client.screen instanceof TitleScreen
                && client.getSingleplayerServer() == null && !AutoRuntime.managed()) {
                takeOver(client, info, grant);
            }
        });
    }

    private static void takeOver(Minecraft client, LoopbackHub.Instance info, LoopbackHub.Lease grant) {
        disconnected = false;
        var window = client.getWindow();
        AutoRuntime.adopt(grant);
        remoteFrames = new ZoneFrameSync(grant);
        ZoneFramePresenter.wake();
        WorldAccess.standby();
        Nexus.bridge().beginRelay();
        Nexus.bridge().diagnostics.put("zoneWindowVisible", glfwGetWindowAttrib(window.getWindow(), GLFW_VISIBLE));
        keepalive = DISCOVERY.scheduleWithFixedDelay(new Runnable() {
            private long lastReply = System.nanoTime();
            private int offline;
            @Override public void run() {
                if (AutoRuntime.remote() != grant || disconnected) return;
                try {
                    var hidden = new LoopbackHub.Instance(info.id(), info.version(), info.label(), LoopbackHub.Status.HIDDEN);
                    var reply = LoopbackHub.discover(hidden, PROOF);
                    if (reply != null && reply.peer().equals(grant.peer()) && reply.session().equals(grant.session())
                        && java.security.MessageDigest.isEqual(reply.token(), grant.token())) {
                        lastReply = System.nanoTime();
                        offline = 0;
                        WorldAccess.checkOpeningTimeout(Nexus.bridge());
                        Nexus.bridge().heartbeat();
                        openHandoff(grant);
                        return;
                    }
                } catch (IOException | RuntimeException transientFailure) {
                    var frames = remoteFrames;
                    var handoff = remoteHandoff;
                    // Preserve the normal grace for a busy host. On exit both persistent links
                    // disappear and repeated connection attempts fail.
                    if (frames != null && frames.interactionPeer() || handoff != null && handoff.link().open())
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
                ZoneFramePresenter.wake();
                client.execute(() -> {
                    if (AutoRuntime.remote() != grant) return;
                    WorldAccess.relayLost();
                    if (client.level == null && WorldAccess.idle()) restore(client);
                });
            }
        }, 0, 450, TimeUnit.MILLISECONDS);
    }

    private static void stopRelay() {
        if (keepalive != null) keepalive.cancel(false);
        keepalive = null;
        if (remoteFrames != null) remoteFrames.close();
        remoteFrames = null;
        synchronized (ZoneLocalSession.class) {
            disconnected = true;
            if (remoteHandoff != null) remoteHandoff.link().close();
            remoteHandoff = null;
        }
    }

    private static void withdraw(LoopbackHub.Lease grant) {
        try { LoopbackHub.withdraw(grant); }
        catch (IOException unavailable) { Nexus.bridge().diagnostics.put("zoneLeaveError", unavailable.toString()); }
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

    private static void restore(Minecraft client) {
        var grant = AutoRuntime.remote();
        if (grant == null) return;
        boolean notify = !disconnected;
        stopRelay();
        if (notify) DISCOVERY.execute(() -> withdraw(grant));
        ZoneFramePresenter.restoreWindow(client);
        ZoneCameraClient.detach();
        AutoRuntime.endRemote();
        WorldService.releaseRemote(grant);
        WorldAccess.relayEnded();
        probeAfter = 0;
        ZoneRemoteUi.detach(client);
        var window = client.getWindow();
        if (!(client.screen instanceof TitleScreen)) client.setScreen(new TitleScreen());
        Nexus.bridge().diagnostics.put("zoneWindowVisible", glfwGetWindowAttrib(window.getWindow(), GLFW_VISIBLE));
        Nexus.bridge().endRelay();
    }
}
