package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxMounts;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.box.WorldOwners;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.box.MappingControl;

import com.google.gson.*;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.zone.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class ZoneCoordinator implements AutoCloseable {
    private static final long PLAYER_COMMAND_TIMEOUT_MS = 3000;
    private static final long PEER_PARK_TIMEOUT_MS = 8000;
    private static final Set<String> PEER_MAILBOX = Set.of("nextCommand", "postStatus", "zonePostMotion");
    private static final long FOREGROUND_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(3);
    private static final Set<String> READS = Set.of("state", "read", "revision", "revisions", "revisionChanges", "discarded",
        "origins", "recordedPages", "getPage", "getObjectPages", "arrowAnchorState", "dragonFightActors", "portalSections",
        "zoneStatus", "zoneScope", "zoneRoot", "zoneRootRead", "zonePlayerStatus");
    private static final Set<String> SCOPED_WRITES = Set.of("stage", "commit", "mark", "putPage", "putPages",
        "putPagesWithDormantActors", "zoneCheckpointPlayer", "zoneCheckpointScope");
    private static final Set<String> CHANNEL = Set.of("nextCommand", "postStatus", "zonePostMotion",
        "zoneReadEnvironment");
    private final UUID session = UUID.randomUUID();
    private final String sessionId = session.toString();
    private final String worldId, active, username;
    private final UUID playerId;
    private final Path world;
    private final JsonObject binding;
    private final WorldService worldService;
    private final ZoneStorage.Columns columnStore;
    private volatile boolean nativeWorld;
    final LoopbackHub hub;
    private final ScheduledExecutorService worker;
    private final ZoneManagement management;
    private final SessionPlatform platform = ZoneLocalSession.platform();
    private final BridgeFiles statusBridge;
    private final ZoneSessionState state = new ZoneSessionState(null);

    private volatile LoopbackHub.Lease selected;
    private volatile LoopbackHub.Lease exitingPeer;
    private volatile ControlPeer controlPeer;
    private volatile ZoneBoxLink boxLink;
    private volatile ZoneBoxLink environmentLink;
    private volatile ZoneBoxLink capabilityLink;
    private volatile ZoneBoxLink mountLink;
    private final AtomicBoolean controlScheduled = new AtomicBoolean();
    private final AtomicReference<ControlEvent> warmEvent = new AtomicReference<>();
    private final ArrayBlockingQueue<ControlEvent> motionEvents = new ArrayBlockingQueue<>(ZoneHandoffControl.QUEUE_SIZE);
    private final ConcurrentMap<UUID, AwaitingControl> controlReplies = new ConcurrentHashMap<>();
    private WarmOffer warming, warmed;
    private ZonePreparedHandoff.Ticket fastResume;
    private volatile List<String> storedItems = List.of();
    private volatile boolean closed;
    private volatile boolean draining;
    private volatile boolean exitRequested;
    void serverStopping() { draining = nativeBox != null; }
    boolean draining() { return draining; }
    boolean exitRequested() { return exitRequested; }
    private volatile boolean nativePeerReady;
    private long nextPeerHealthCheck, nextMotionPoll;
    private long nextRecovery;
    private ZoneRollback pendingRollback;
    private volatile String error = "", zoneBorderMode = Features.BORDER;
    private volatile ZonePreview zonePreview;
    private volatile ZonePlayers zonePlayers;
    private ZoneStaging zoneStaging;
    private ZoneSeal zoneActivationSeal;
    private ZoneMotionSignal zoneMotionCursor, zoneNativeReady;
    private ForegroundWait foregroundWait;
    private long playerRetryAt, playerRetryUntil;
    private volatile long zoneBorderRevision = 1, zoneViewPlayerEpoch;
    private final LogicSurface logicSurface = new LogicSurface();
    private volatile NativeBox nativeBox;
    private final Map<UUID, CompletableFuture<String>> panelRequests = new LinkedHashMap<>();

    private record ZonePreview(String target, String scope, long epoch, String world, String action) {}
    private record ZoneStaging(String id, int x, int z) {}
    private record ZoneSeal(long revision, long simulationTick) {}
    private record ZoneRollback(ZoneStaging stage, ZoneSeal activation) {}
    private record ZonePlayers(UUID id, ZonePlayerHandoff handoff, ZoneBounds bounds) {}
    private record ControlPeer(LoopbackHub.Lease lease, UUID process, ZoneHandoffControl.Link link) {}
    private record ControlEvent(String instance, ZoneHandoffControl.Message message, ZoneTelemetry.Clock receipt) {}
    private record AwaitingControl(String instance, UUID crossing, CompletableFuture<JsonObject> result) {}
    private record WarmOffer(ZonePreparedHandoff.Ticket ticket, CompletableFuture<JsonObject> ready, long expires) {}
    private record ForegroundWait(ZoneArrival arrival, long deadline, long retryAt) {}
    private static final class NativeReplyPending extends IOException {
        NativeReplyPending(String message) { super(message); }
    }
    private static final class NativeRejected extends IOException {
        NativeRejected(String message) { super(message); }
    }
    private static final class ColumnRetained extends IOException {
        final boolean beforeEdit;
        ColumnRetained(String message, boolean beforeEdit) { super(message); this.beforeEdit = beforeEdit; }
    }

    ZoneCoordinator(Path world, String active, String username, UUID player) throws IOException {
        this(world,active,username,player,null);
    }

    ZoneCoordinator(Path world, String active, String username, UUID player, BridgeFiles statusBridge) throws IOException {
        this.statusBridge=statusBridge;
        this.world = world.toRealPath();
        this.active = active;
        this.username = username;
        playerId = player;
        worldId = System.getProperty("nexus.worldId", "");
        Path authority = Path.of(System.getProperty("nexus.ipcAuthority")).toRealPath();
        if (!authority.startsWith(this.world.resolve("nexus/authority"))) throw new IOException("Authority is outside the main world");
        worldService = WorldService.open(authority, worldId);
        columnStore = new ZoneStorage.Columns(worldService, active, session);
        binding = new Gson().toJsonTree(WorldBinding.read(this.world.resolve("nexus/main-binding.json"))).getAsJsonObject();
        var existingBox = BlockBoxMounts.registered(this.world);
        if (existingBox != null && existingBox.state() != BlockBoxManifest.State.ARCHIVED) {
            if (!existingBox.mainInstanceId().equals(active)) throw new IOException("原生主世界绑定了另一实例");
            WorldOwners.load(this.world).peer(existingBox);
        }
        nativeWorld = existingBox != null;
        hub = new LoopbackHub(platform.version(), sessionId, this::remote);
        hub.handoff(this::connectHandoff);
        hub.box(this::connectBox);
        hub.environment(this::connectEnvironment);
        hub.visuals(this::connectVisuals);
        hub.capabilities(this::connectCapabilities);
        hub.mount(this::connectMount);
        hub.sessionControl((lease, link) -> state.connect(link, () -> lease == selected && hub.active(lease) && !closed));
        hub.frameControl((lease, link) -> state.presentation.onFrameControl(state, link,
            () -> lease == selected && hub.active(lease) && !closed));
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "Epoch Nexus zone coordinator");
            thread.setDaemon(true);
            return thread;
        });
        management = new ZoneManagement(worker);
        System.setProperty("nexus.sessionId", sessionId);
        if (existingBox != null && existingBox.state() != BlockBoxManifest.State.ARCHIVED) {
            nativeBox = new NativeBox(existingBox);
            nativeBox.show();
        }
        worker.scheduleWithFixedDelay(this::pump, 0, 8, TimeUnit.MILLISECONDS);
    }

    // Both callers hold the coordinator lock through admission and link publication.
    // A column resource host serves these links without a NativeBox.
    private boolean acceptsResourceLink(LoopbackHub.Lease lease, ZoneBoxLink link) {
        boolean column = lease.settings().has("columnNative") && lease.settings().has("resourceHost");
        return !closed && selected == lease && hub.active(lease)
            && lease.settings().get("scope").getAsString().equals(link.scope())
            && (column || nativeBox != null && nativeBox.scope().equals(link.scope()));
    }

    private synchronized void connectBox(LoopbackHub.Lease lease, ZoneBoxLink link) throws IOException {
        if (!acceptsResourceLink(lease, link)) throw new IOException("方块盒投影会话已失效");
        var previous = boxLink;
        boxLink = link;
        if (previous != null) previous.close();
    }

    ZoneBoxLink boxLink() { return boxLink; }

    private synchronized void connectEnvironment(LoopbackHub.Lease lease, ZoneBoxLink link) throws IOException {
        if (closed || selected != lease || !hub.active(lease) || !lease.settings().get("scope").getAsString().equals(link.scope()))
            throw new IOException("地形查询会话已失效");
        var previous = environmentLink;
        environmentLink = link;
        if (previous != null) previous.close();
    }

    ZoneBoxLink environmentLink() { return environmentLink; }

    private synchronized void connectVisuals(LoopbackHub.Lease lease, ZoneBoxLink link) throws IOException {
        if (closed || selected != lease || !hub.active(lease) || state.presentation == ZonePresentationHooks.NONE)
            throw new IOException("No active appearance session");
        state.presentation.onVisuals(lease.instance(), link);
    }

    private synchronized void connectCapabilities(LoopbackHub.Lease lease, ZoneBoxLink link) throws IOException {
        if (!acceptsResourceLink(lease, link) || capabilityLink != null && capabilityLink.open())
            throw new IOException("Invalid or duplicate capability lane");
        capabilityLink = link;
    }

    ZoneBoxLink capabilityLink() { return capabilityLink; }

    private synchronized void connectMount(LoopbackHub.Lease lease,ZoneBoxLink link) throws IOException {
        if (closed || draining || selected!=lease || !hub.active(lease) || nativeBox==null || !nativeBox.scope().equals(link.scope())
            || mountLink!=null && mountLink.open()) throw new IOException("Invalid or duplicate mount lane");
        nativeBox.memory.attach(link.control(),lease.peer());
        mountLink=link;
    }

    ZoneBoxLink mountLink() { return mountLink; }

    private synchronized java.util.function.Consumer<ZoneHandoffControl.Message> connectHandoff(
            LoopbackHub.Lease lease, UUID process, ZoneHandoffControl.Link link) throws IOException {
        if (lease != selected || closed || process.equals(ZoneHandoffControl.PROCESS)) throw new IOException("时区控制会话已失效");
        var peer = new ControlPeer(lease, process, link);
        var previous = controlPeer;
        controlPeer = peer;
        if (previous != null) previous.link().close();
        return message -> {
            if (controlPeer != peer || selected != lease) return;
            if (state.interactionPeer() && ZoneLocalSession.route(lease, message)) return;
            synchronized (this) {
                if (controlPeer == peer && selected == lease) receiveControl(lease.instance(), message);
            }
        };
    }

    boolean handoffAvailable() {
        var peer = controlPeer;
        return peer != null && peer.lease() == selected && peer.link().open() && !closed;
    }

    synchronized boolean localHandoff(ZoneHandoffControl.Message message) {
        return handoffAvailable() && receiveControl(active, message);
    }

    private boolean receiveControl(String instance, ZoneHandoffControl.Message message) {
        switch (message.type()) {
            case REPLY -> {
                var awaiting = controlReplies.get(message.request());
                if (awaiting == null || !awaiting.instance().equals(instance) || !awaiting.crossing().equals(message.crossing()))
                    return false;
                if (message.body().has("error")) {
                    String error = message.body().get("error").getAsString();
                    boolean retryable = message.body().has("retryable") && message.body().get("retryable").getAsBoolean();
                    boolean blocked = message.body().has("landingBlocked") && message.body().get("landingBlocked").getAsBoolean();
                    awaiting.result().completeExceptionally(blocked ? new ZonePlayerSwitch.Blocked(error)
                        : retryable ? new NativeReplyPending(error) : new IOException(error));
                }
                else awaiting.result().complete(message.body().getAsJsonObject("result"));
            }
            case WARM -> {
                state.prewarmHandoff();
                warmEvent.set(new ControlEvent(instance, message, ZoneTelemetry.Clock.coordinatorReceipt()));
                wakeControl();
            }
            case MOTION -> {
                if (!motionEvents.offer(new ControlEvent(instance, message, ZoneTelemetry.Clock.coordinatorReceipt()))) return false;
                wakeControl();
            }
            default -> { return false; }
        }
        return true;
    }

    private void wakeControl() {
        if (closed || !controlScheduled.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                controlScheduled.set(false);
                pump();
            });
        } catch (RejectedExecutionException stopped) {
            controlScheduled.set(false);
        }
    }

    private CompletableFuture<JsonObject> control(ZonePreparedHandoff.Side side, ZonePreparedHandoff.Ticket ticket,
                                                   ZoneHandoffControl.Action action, JsonObject args) {
        if (controlReplies.size() >= ZoneHandoffControl.QUEUE_SIZE)
            return CompletableFuture.failedFuture(new IOException("快路径回执队列已满"));
        UUID request = UUID.randomUUID();
        JsonObject body = args.deepCopy();
        body.addProperty("action", action.name());
        body.add("ticket", ticket.json());
        var message = new ZoneHandoffControl.Message(ZoneHandoffControl.Type.COMMAND, ticket.crossing(), request, body);
        var result = new CompletableFuture<JsonObject>();
        var awaiting = new AwaitingControl(side.instance(), ticket.crossing(), result);
        controlReplies.put(request, awaiting);
        result.orTimeout(750, TimeUnit.MILLISECONDS).whenComplete((ignored, failure) -> controlReplies.remove(request, awaiting));
        if (active.equals(side.instance()) && side.process().equals(ZoneHandoffControl.PROCESS)) {
            ZoneLocalSession.queueHandoff(message, () -> !closed && ZoneLocalSession.main() == this
                && ticket.session().toString().equals(sessionId), reply -> receiveControl(active, reply));
        } else {
            var peer = controlPeer;
            if (peer == null || peer.lease() != selected || !side.instance().equals(peer.lease().instance())
                || !side.process().equals(peer.process()) || !peer.link().send(message))
                result.completeExceptionally(new IOException("快路径对端进程已失效"));
        }
        return result;
    }

    boolean sendPeer(ZoneHandoffControl.Message message) {
        var peer = controlPeer;
        return peer != null && peer.lease() == selected && state.interactionPeer() && peer.link().send(message);
    }

    private static boolean hasOpenZone(JsonObject catalog) {
        for (JsonElement value : catalog.getAsJsonArray("zones"))
            if (!same(value.getAsJsonObject(), "state", "ARCHIVED")) return true;
        return false;
    }

    String id() { return sessionId; }
    String error() {
        var box = nativeBox;
        var rejected = box == null ? null : box.migrationRejection;
        return rejected == null ? error : rejected;
    }
    String borderMode() { return zoneBorderMode; }
    String terrainMode() {
        var box = nativeBox;
        return box == null ? "main" : box.memory.terrainMode();
    }
    boolean terrainReady() {
        var box = nativeBox;
        if (!Features.ZONE_COLUMN || box == null || closed || draining || exitRequested || !online()
                || !nativePeerReady() || !box.memory.online() || box.manifest.state() != BlockBoxManifest.State.ACTIVE)
            return false;
        return GameVersion.terrainPair(platform.version(),box.manifest.targetVersion());
    }
    BlockBoxManifest box() { var box = nativeBox; return box == null ? null : box.manifest; }
    ZoneSessionState state() { return state; }
    List<String> storedItems() { return online() ? storedItems : List.of(); }
    boolean online() {
        var target = selected;
        return target != null && hub.active(target);
    }

    ZoneStorage storage() throws IOException {
        var box = nativeBox;
        // A disconnected journal still needs to be visible for reconnect and release.
        // An empty world always starts new selections in the native area store.
        if (box == null && !nativeWorld && (zonePreview != null || GameVersion.supports(platform.version(), GameVersion.Feature.COLUMNS)
                && hasOpenZone(columnStore.query("zoneStatus", new JsonObject())))) return columnStore;
        return new ZoneStorage.Native(world, active, session, box == null ? null : box.manifest);
    }

    // The server publishes an immutable snapshot after the native use and any rollback.
    // Only the current coordinator or its exclusive management operation can
    // publish camera, handoff and presentation state.
    void nativeLayout(BlockBoxManifest applied) {
        var box = nativeBox;
        if (box == null || !box.manifest.zoneId().equals(applied.zoneId())
                || box.manifest.scopeEpoch() != applied.scopeEpoch()) return;
        // Single producer (the integrated server). Coalesce edits while the
        // coordinator is busy and never republish a superseded receipt.
        var prior = box.applied;
        if (prior == applied || prior != null && prior.layoutRevision() > applied.layoutRevision()) return;
        box.applied = applied;
        if (applied.layoutRevision() > zoneBorderRevision &&
            (prior == null || prior.layoutRevision() != applied.layoutRevision())) wakeControl();
    }

    private JsonElement remote(LoopbackHub.Lease lease, String op, JsonObject args, String id) throws IOException {
        if (args == null || id.length() > 36 || !hub.active(lease)) throw new IOException("Invalid local session frame");
        if (op.equals("zonePanelView") || op.equals("zonePanelAction")) return peerPanel(lease, op, args, id);
        if (lease.settings().has("boxNative") && !CHANNEL.contains(op))
            throw new IOException("方块盒客端仅访问会话命令、移动和视图通道");
        if (op.equals("projectionDefinition")) return worldService.call(op, new JsonObject(), id);
        String scope = lease.settings().get("scope").getAsString();
        if (CHANNEL.contains(op)) {
            args.addProperty("session", sessionId);
            args.addProperty("instance", lease.instance());
            args.remove("peerChannel");
            if (PEER_MAILBOX.contains(op)) args.add("peerChannel", lease.settings().get("peerChannel"));
            if (op.equals("postStatus")) {
                var data = args.getAsJsonObject("status");
                // The health check can revoke a closing peer before its final LEAVE arrives.
                if (same(data, "zoneLocalExit", "true")) {
                    hub.preventResume(lease);
                    // LEAVE may revoke the lease before the next health poll. Retain the
                    // authenticated exit for this selection only, independently of link liveness.
                    if (selected == lease) exitingPeer = lease;
                }
                var details = data == null ? null : data.getAsJsonObject("diagnostics");
                var items = details == null ? null : details.getAsJsonArray("storedItems");
                if (items != null && items.size() <= 128) {
                    var values = new ArrayList<String>();
                    for (var item : items) {
                        if (item.isJsonPrimitive() && item.getAsString().length() <= 256) values.add(item.getAsString());
                    }
                    synchronized (this) {
                        if (selected == lease) storedItems = List.copyOf(values);
                    }
                }
            }
        } else if (SCOPED_WRITES.contains(op)) {
            if (!same(args, "scopeId", scope) || !same(args, "owner", lease.instance()))
                throw new IOException("Special instance may write only to its own scope");
            if (op.equals("zoneCheckpointPlayer") && !same(args, "playerUuid", playerId.toString()))
                throw new IOException("Special instance cannot checkpoint a different player");
        } else if (READS.contains(op)) {
            if (op.equals("zonePlayerStatus") && !same(args, "playerUuid", playerId.toString()))
                throw new IOException("Special instance cannot read a different player");
        } else throw new IOException("Operation is outside the approved special instance scope");
        return worldService.call(op, args, id);
    }

    private static boolean same(JsonObject obj, String field, String expected) {
        return obj != null && obj.has(field) && obj.get(field).isJsonPrimitive() && expected.equals(obj.get(field).getAsString());
    }

    private ZoneSessionState.State requirePeerOwner(LoopbackHub.Lease lease, JsonObject args) throws IOException {
        var current = state.current();
        var players = zonePlayers;
        var authority = players == null ? null : players.handoff().authority();
        if (lease != selected || !hub.active(lease) || !nativePeerReady || current == null || current.owner() != 1
            || authority == null || authority.phase != ZoneProtocol.Phase.READY || authority.playerEpoch != current.epoch()
            || !same(lease.settings(), "scope", authority.scope) || !same(args, "playerUuid", players.id().toString())
            || !same(args, "playerEpoch", Long.toString(current.epoch()))
            || !same(args, "borderRevision", Long.toString(current.layoutRevision())))
            throw new IOException("时区菜单需要当前玩家写权和边界版本");
        return current;
    }

    private JsonElement peerPanel(LoopbackHub.Lease lease, String op, JsonObject args, String callId) throws IOException {
        var current = requirePeerOwner(lease, args);
        if (op.equals("zonePanelView")) return ZonePanelService.peerView(this,lease.instance(),current);
        String action = args.get("action").getAsString();
        if (!ZonePanelState.peerAction(current.bounds(), action, args)) throw new IOException("客端只能管理当前时区");
        // A deliberate resubmission after a preview reuses the area's identity.
        // Only retransmission of the same RPC should receive the original result.
        var requestId = UUID.fromString(callId);
        var request = args.deepCopy();
        if (action.equals("createBox")) request.addProperty("target", lease.instance());
        CompletableFuture<String> result;
        synchronized (panelRequests) {
            result = panelRequests.get(requestId);
            if (result == null) {
                if (panelRequests.size() >= 32) {
                    var completed = panelRequests.entrySet().stream().filter(entry -> entry.getValue().isDone()).findFirst();
                    if (!completed.isPresent()) throw new IOException("请等待当前时区操作完成");
                    panelRequests.remove(completed.get().getKey());
                }
                result = submit(action, request, lease);
                panelRequests.put(requestId, result);
            }
        }
        if (result.isCompletedExceptionally() || action.equals("mapping") || action.equals("createBox") || action.equals("border") || ZonePanelState.setting(action)) {
            // Dedicated relay worker. Report a preview or rejection to the requesting
            // player instead of reporting a queued operation as a successful creation.
            try { return new JsonPrimitive(result.get(150, TimeUnit.SECONDS)); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待时区操作时被中断", interrupted);
            } catch (ExecutionException failed) { throw new IOException(failed.getCause().getMessage(), failed.getCause()); }
            catch (TimeoutException timeout) { throw new IOException("时区操作仍未完成，请查看当前状态", timeout); }
        }
        return new JsonPrimitive(true);
    }

    private boolean alive(String instance) {
        if (closed) return false;
        var target = selected;
        return active.equals(instance) || target != null && target.instance().equals(instance) && hub.active(target);
    }

    private JsonObject channel(String instance) {
        var target = selected;
        return mailbox(instance, target != null && target.instance().equals(instance)
            ? target.settings().get("peerChannel").getAsString() : "");
    }

    private JsonObject mailbox(String instance, String peerChannel) {
        return AtomicFiles.objectOf("session", sessionId, "instance", instance, "peerChannel", peerChannel);
    }

    String motionChannel() {
        var target = selected;
        return target == null ? null : target.settings().get("peerChannel").getAsString();
    }

    private void closePeerChannels(String target, String peerChannel) throws IOException {
        try { worldService.call("closePeerChannel", mailbox(active, peerChannel)); }
        finally { worldService.call("closePeerChannel", mailbox(target, peerChannel)); }
    }

    private void dispatch(String instance, JsonObject command) throws IOException {
        var request = channel(instance);
        request.add("command", command);
        worldService.call("sendCommand", request);
    }

    private JsonObject waitFor(String instance, String id, Set<String> phases, long millis) throws Exception {
        var query = channel(instance);
        query.addProperty("commandId", id);
        var wait = new JsonArray();
        for (String phase : phases) wait.add(phase);
        query.add("waitFor", wait);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (alive(instance) && System.nanoTime() < deadline) {
            var box = nativeBox;
            if (box != null && phases.contains("ZONE_READY")) box.checkCancellation();
            var result = worldService.call("getStatus", query);
            if (!result.isJsonObject()) continue;
            var status = result.getAsJsonObject();
            if (!active.equals(instance) && !phases.contains("PARKED") && status.has("zoneFailure"))
                throw new IOException(status.get("zoneFailure").getAsString());
            if (!same(status, "commandId", id)) {
                if (!active.equals(instance) && !phases.contains("PARKED")
                        && same(status, "zoneLifecycle", "CLOSING"))
                    throw new IOException("时区原生服务端在等待 " + phases + " 时关闭");
                continue;
            }
            String phase = status.get("phase").getAsString();
            if (phases.contains(phase)) return status;
            if (phase.equals("ERROR")) throw new NativeRejected(status.get("detail").getAsString());
        }
        String message = "等待 " + instance + " 原生回执 " + phases;
        if (alive(instance)) throw new NativeReplyPending(message + " 超时 (commandId=" + id + ")");
        throw new IOException(message + " 时中继已断开 (commandId=" + id + ")");
    }

    private LoopbackHub.Instance targetEntry(String selector) throws IOException {
        var peers = hub.instances();
        for (var item : peers) if (item.id().equals(selector)) return item;
        var matching = peers.stream().filter(item -> item.version().equals(selector)).toList();
        if (matching.size() > 1) throw new IOException("检测到多个同版本实例，请在面板中选择目标实例");
        if (matching.isEmpty()) throw new IOException("所选实例不在线");
        return matching.get(0);
    }

    private void awaitMenu(String target) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var item = targetEntry(target);
        if (!closed && item.status() == LoopbackHub.Status.HIDDEN) {
            item = management.observeAfter(50, () -> {
                if (closed || draining) throw new IOException("Epoch Nexus 会话已关闭");
                if (nativeBox != null) nativeBox.checkCancellation();
                var current = targetEntry(target);
                return current.status() != LoopbackHub.Status.HIDDEN || System.nanoTime() >= deadline ? current : null;
            });
        }
        if (closed) throw new IOException("Epoch Nexus 会话已关闭");
        if (item.status() == LoopbackHub.Status.HIDDEN)
            throw new IOException("后台实例 " + item.version() + " 尚未退出上一次时区挂载，请等待加载或关闭完成");
        if (item.status() != LoopbackHub.Status.MENU) throw new IOException("目标实例须返回主菜单");
    }

    private void preflight(String target, String scope, boolean box) throws Exception {
        awaitMenu(target);
        var request = AtomicFiles.objectOf("worldId", worldId, "authority", binding.get("authority"), "scope", scope);
        request.addProperty(box ? "boxNative" : "columnNative", world.toString());
        if (box) request.addProperty("boxVersion",targetEntry(target).version());
        ZoneAccess.preflight(request);
        hub.preflight(target, request);
    }

    private void prepareZonePreview(String zoneId) throws Exception {
        var registered = columnStore.registration(zoneId);
        String target = registered.get("targetInstanceId").getAsString();
        String scope = "zone:" + zoneId;
        String name = "Epoch Nexus Zone " + zoneId;
        long scopeEpoch = registered.get("scopeEpoch").getAsLong();
        var marker = AtomicFiles.objectOf("world", name, "worldId", worldId, "scopeId", scope, "instanceId", target,
            "version", registered.get("targetVersion"), "profileFingerprint", registered.get("profileFingerprint"),
            "dimension", registered.get("dimension"),
            "chunkX", registered.get("mountChunkX"), "chunkZ", registered.get("mountChunkZ"));
        storedItems = List.of();
        String peerChannel = UUID.randomUUID().toString();
        var grant = AtomicFiles.objectOf("worldId", worldId, "hostVersion", platform.version(), "hostLoader", platform.loader(), "authority", binding.get("authority"), "scope", scope, "peerChannel", peerChannel,
            "columnNative", world.toString(), "marker", marker, "username", username, "player", playerId.toString(),
            "boxWire", ZoneBoxLink.VERSION,
            "hostArbitrates", active.compareTo(target) < 0,
            "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF);
        // Column neighbour updates and signal reads share the ordered link
        // even when all optional item/fluid/energy ports are disabled.
        grant.addProperty("resourceHost", active);
        grant.addProperty("visualHost", active);
        grant.addProperty("resourceEpoch", scopeEpoch);
        awaitMenu(target);
        try {
            worldService.call("openPeerChannel", mailbox(active, peerChannel));
            worldService.call("openPeerChannel", mailbox(target, peerChannel));
            synchronized (this) {
                if (closed) throw new IOException("Epoch Nexus session has closed");
                selected = hub.approve(target, grant);
            }
        } catch (Exception failure) {
            try { closePeerChannels(target, peerChannel); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        zonePreview = new ZonePreview(target, scope, scopeEpoch, name, "ZONE_OPENING");
        zoneNative(target, "zoneopen", "ZONE_READY",
            AtomicFiles.objectOf("path", name, "zoneScope", scope, "scopeEpoch", scopeEpoch), 120000);
        zonePreview = new ZonePreview(target, scope, scopeEpoch, name, "ZONE_READY");
    }

    InventoryTarget inventoryTarget() {
        var manifest = box();
        var preview = zonePreview;
        if (manifest == null && preview == null) return null;
        String id = manifest == null ? preview.target() : manifest.targetInstanceId();
        for (var peer : hub.instances()) if (peer.id().equals(id))
            return new InventoryTarget(peer.version(), peer.loader(), id, GameVersion.display(peer.version(), peer.loader()));
        return manifest == null ? null : new InventoryTarget(manifest.targetVersion(), "", id, manifest.targetVersion());
    }

    private void verifyInventoryTarget(InventoryTarget choice, String version, String instance) throws IOException {
        if (!version.equals(choice.version()) || !choice.instance().isEmpty() && !instance.equals(choice.instance()))
            throw new IOException("此存档已绑定其他实例");
        if (!choice.loader().isEmpty() && hub.instances().stream()
                .anyMatch(i -> i.id().equals(instance) && !i.loader().equals(choice.loader())))
            throw new IOException("所选运行环境与已绑定实例不同");
    }

    /** Explicit inventory selection can pair an empty native world without migrating even one terrain cell. */
    CompletableFuture<Void> inventorySession(InventoryTarget choice, int x, int y, int z) {
        String version = choice.version();
        return management.<Void>submit(() -> {
            try {
                if (closed || !GameVersion.supports(version, GameVersion.Feature.NATIVE_BOX) || version.equals(platform.version()))
                    throw new IOException("背包版本不可用");
                if (online() && zonePlayers != null) {
                    var bound = inventoryTarget();
                    if (bound == null) throw new IOException("已绑定的实例尚未连接");
                    verifyInventoryTarget(choice, bound.version(), bound.instance());
                    return null;
                }
                if (nativeBox != null) {
                    nativeBox.requireMounted();
                    verifyInventoryTarget(choice, nativeBox.manifest.targetVersion(), nativeBox.manifest.targetInstanceId());
                    nativeBox.open();
                    return null;
                }
                if (zonePreview != null) throw new IOException("请等待已有时区接管完成");
                for (var row : columnStore.query("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
                    var zone = row.getAsJsonObject();
                    if (same(zone, "state", "ARCHIVED")) continue;
                    String instance = zone.get("targetInstanceId").getAsString();
                    verifyInventoryTarget(choice, zone.get("targetVersion").getAsString(), instance);
                    reopenResidentZone(zone, instance);
                    return null;
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                Callable<LoopbackHub.Instance> find = () -> {
                    if (closed || draining) throw new IOException("背包连接已关闭");
                    var candidates = hub.instances().stream().filter(choice::matches).toList();
                    if (candidates.size() > 1) throw new IOException("同一环境中有多个实例，请重新打开背包并选择目标实例");
                    if (candidates.size() == 1) return candidates.get(0);
                    if (System.nanoTime() >= deadline) throw new IOException("请将 " + choice.caption() + " 实例停在主菜单");
                    return null;
                };
                var target = find.call();
                if (target == null) target = management.observeAfter(100,find);
                var id = UUID.randomUUID();
                preflight(target.id(), ZoneProtocol.scope(id), true);
                var height = GameVersion.sharedHeight(platform.version(), target.version());
                var empty = ZoneBounds.emptyBox(x, Math.max(height.minY(), Math.min(y, height.maxY() - 1)), z);
                var manifest = new BlockBoxManifest(id, empty, active, target.id(), version, BlockBoxManifest.State.DEGRADED,
                    Math.incrementExact(zoneBorderRevision), 1);
                manifest.save(world);
                var box = mountMain(manifest,target.loader());
                box.open(true);
                return null;
            } catch (Exception failure) { throw new CompletionException(failure); }
        }, null);
    }

    CompletableFuture<String> submit(String action, JsonObject args) {
        return submit(action, args, null);
    }

    private CompletableFuture<String> submit(String action, JsonObject args, LoopbackHub.Lease peer) {
        // Presentation and policy toggles. A lengthy world operation need not delay a menu setting.
        if (action.equals("reconnect") && !Features.RECONNECT)
            return CompletableFuture.failedFuture(new IOException("会话重连已在 features.json 中禁用"));
        // Terrain selection may promote an inventory mount. Serialize it with area edits.
        if (ZonePanelState.setting(action) && !action.equals("terrainMode")) {
            try {
                if (closed || !same(args, "playerUuid", playerId.toString())) throw new IOException("时区会话已变化");
                if (peer != null) requirePeerOwner(peer, args);
                if (action.equals("frameSync")) ZoneLocalSession.smoothFrames(this, args.get("smooth").getAsBoolean());
                else if (action.equals("waitForZones")) ZoneLocalSession.waitForZones(this, args.get("waitForZones").getAsBoolean());
                else if (action.equals("debug")) state.debugging(args.get("debug").getAsBoolean());
                else if (action.equals("logLevel")) state.logLevel(NexusLog.valueOf(args.get("logLevel").getAsString()));
                else ZoneLocalSession.autoSwitchPlayer(this, args.get("autoSwitch").getAsBoolean());
                return CompletableFuture.completedFuture("");
            } catch (IOException | RuntimeException failed) { return CompletableFuture.failedFuture(failed); }
        }
        // The native command channel has a single slot per instance. A report
        // reads an atomic snapshot and needs neither that slot nor a write grant.
        String report = action.equals("mapping") && args.has("mapping") ? args.get("mapping").getAsString() : null;
        if (report != null && MappingControl.reportOnly(report)) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    if (closed || args.has("playerUuid") && !same(args,"playerUuid",playerId.toString()))
                        throw new IOException("时区会话已变化");
                    if (peer != null) requirePeerOwner(peer,args);
                    return MappingControl.run(world,platform.version(),box(),report);
                } catch (IOException failed) { throw new CompletionException(failed); }
            });
        }
        // Signal a pending wait before its serialized cleanup.
        var current = nativeBox;
        boolean cancel = action.equals("cancelBox") || peer == null && current != null && current.creating()
            && !args.has("chunkX") && Set.of("unlockBox", "unlock", "unlockAll").contains(action);
        if (cancel) {
            if (current == null || !current.creating() || args.has("playerUuid") && !same(args, "playerUuid", playerId.toString())
                || action.equals("cancelBox") && !same(args, "zoneId", current.manifest.zoneId().toString()))
                return CompletableFuture.failedFuture(new IOException("时区创建状态已变化，请刷新后重试"));
        }
        return management.submit(() -> {
            try {
                if (closed) throw new IOException("Epoch Nexus session has closed");
                if (peer != null) requirePeerOwner(peer, args);
                if (nativeBox != null) nativeBox.requireMounted();
                if (action.equals("mapping")) {
                    if (args.has("playerUuid") && !same(args,"playerUuid",playerId.toString()))
                        throw new IOException("只有当前玩家可以管理迁移规则");
                    var mount = box();
                    return MappingControl.run(world,platform.version(),mount == null ? null : mount.reload(world),
                        args.get("mapping").getAsString());
                }
                if (cancel) {
                    if (current != nativeBox) throw new IOException("时区创建请求已失效");
                    current.cancelCreation();
                    error = "";
                    return "时区创建已取消。";
                }
                if (action.equals("create")) {
                    var target = targetEntry(args.get("target").getAsString());
                    var column = new ChunkKey(args.get("chunkX").getAsInt(), args.get("chunkZ").getAsInt());
                    UUID id = UUID.randomUUID();
                    var request = args.deepCopy();
                    request.add("geometry", ZoneBounds.nativeColumn(column, target.version(), id).writeGeometry());
                    request.addProperty("requestId", id.toString());
                    String result = boxAction("createBox", request);
                    error = "";
                    return result;
                }
                String result = action.equals("createBox") || nativeBox != null
                    ? boxAction(action, args) : columnAction(action, args);
                error = "";
                return result;
            } catch (BoxMigration.Preview preview) {
                error = "";
                String message = preview.getMessage();
                if (peer != null && Set.of("releasePart", "unlockBox", "unlock", "unlockAll").contains(action))
                    showReleaseMessage(message);
                return message;
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception failure) {
                error = failure.toString();
                NexusLog.WARNING.log("时区操作失败 " + action + " " + error);
                for (Throwable suppressed : failure.getSuppressed()) NexusLog.ERROR.log("时区回滚失败 " + suppressed);
                throw new CompletionException(failure);
            } finally {
                if (cancel) current.cancelRequested = false;
            }
        }, cancel ? current::requestCancel : null);
    }

    private void showReleaseMessage(String message) {
        // The guest menu may have closed as the player returned to the host.
        // Recheck the session and player ownership on the client thread at delivery.
        platform.execute(() -> {
            if (ZoneLocalSession.main() == this && ZoneLocalSession.ownsNativePlayer())
                platform.debugMessage(message);
        });
    }

    private void disconnect(boolean requested, String reason) throws Exception {
        var preview = zonePreview;
        if (preview == null) return;
        (requested ? NexusLog.INFO : NexusLog.WARNING).log("时区断开 " + preview.scope() + " scopeEpoch=" + preview.epoch() + " " + reason);
        var stage = new ZoneStaging(preview.scope().substring(5), 0, 0);
        if (requested && online() && preview.action().equals("ZONE_ACTIVE")) {
            try {
                zoneNative(preview.target(), "zonePauseTarget", "ZONE_TARGET_PAUSED",
                    zoneBasis(stage, new ZoneSeal(-1, -1), preview.epoch()), PEER_PARK_TIMEOUT_MS);
            } catch (Exception unavailable) {
                NexusLog.ERROR.log("时区断开前无法确认最终保存 " + unavailable);
            }
        }
        rollbackZone(stage, zoneActivationSeal, requested);
    }

    boolean nativePeerReady() {
        return nativePeerReady && !saving();
    }

    boolean saving() {
        var box = nativeBox;
        return box != null && box.memory.saving();
    }

    private void restoreMainAfterDisconnect(boolean ensureNative) throws Exception {
        var query = AtomicFiles.objectOf("playerUuid", playerId.toString());
        var saved = worldService.callZone("zonePlayerStatus", query, UUID.randomUUID());
        if (saved.isJsonObject()) {
            var grant = saved.getAsJsonObject();
            if (!same(grant, "ownerScope", ZoneProtocol.MAIN) || !same(grant, "phase", "READY")) {
                query.add("playerEpoch", grant.get("playerEpoch"));
                grant = columnStore.write("zoneRestoreMainPlayer", query, UUID.randomUUID());
                ensureNative = true;
            }
            if (ensureNative) new ZoneResidentPlayer(active, ZoneProtocol.MAIN).nativePlayer("zonePlayerRestore",
                UUID.randomUUID(), grant.get("playerEpoch").getAsLong());
        }
    }

    private String peerFailure() throws IOException {
        var preview = zonePreview;
        long now = System.nanoTime();
        if (preview == null) return "";
        if (!online()) return ZonePeerHealth.failure(false, false, JsonNull.INSTANCE);
        if (!preview.action().equals("ZONE_ACTIVE") || now < nextPeerHealthCheck) return "";
        nextPeerHealthCheck = now + TimeUnit.MILLISECONDS.toNanos(200);
        var status = worldService.call("getStatus", channel(preview.target()));
        String failure = ZonePeerHealth.failure(online(), true, status);
        nativePeerReady = failure.isEmpty() && status.isJsonObject()
            && same(status.getAsJsonObject(), "zoneLifecycle", "ZONE_ACTIVE");
        return failure;
    }

    private void managementFailure(Exception failure) {
        String detail=failure.toString();
        if (nativeBox != null && failure instanceof NativeReplyPending && !detail.equals(error))
            NexusLog.WARNING.log("方块盒原生回执超时 " + detail);
        error = detail;
        if (statusBridge!=null) statusBridge.diagnostics.put("zoneCoordinatorError",error);
    }

    @FunctionalInterface private interface Recovery { void run() throws Exception; }

    // The same exclusive mailbox applies to automatic recovery. If a user
    // command won admission, the next normal pump re-evaluates current state.
    private void recoverAsync(Recovery action) {
        management.submit(() -> {
            try { if (!closed && !draining) action.run(); }
            catch (Exception failure) { managementFailure(failure); }
            return null;
        },null);
    }

    private void pump() {
        if (closed || management.advance()) return;
        try {
            if (nativeBox != null) {
                nativeBox.pump();
                return;
            }
            if (pendingRollback != null && System.nanoTime() >= nextRecovery) {
                recoverAsync(this::recoverZone);
                return;
            }
            String disconnected = peerFailure();
            if (!disconnected.isEmpty()) {
                recoverAsync(() -> disconnect(false, disconnected));
                return;
            }
            if (zonePlayers != null && logicSurface.active) logicSurface.refresh();
            pumpZoneMotion();
        } catch (Exception failure) {
            managementFailure(failure);
        }
    }

    private String columnAction(String action, JsonObject args) throws Exception {
        if (pendingRollback != null) recoverZone();
        var request = UUID.randomUUID();
        return switch (action) {
            case "reconnect" -> {
                if (nativeWorld)
                    throw new IOException("此存档使用方块盒存储，请用时区调谐器创建新时区");
                String target = args.get("target").getAsString();
                if (zonePreview == null && hasOpenZone(columnStore.query("zoneStatus", new JsonObject()))) {
                    var item = targetEntry(target);
                    var registration = columnStore.query("zoneStatus", new JsonObject()).getAsJsonArray("zones");
                    for (JsonElement value : registration) {
                        var zone = value.getAsJsonObject();
                        if (same(zone, "state", "ARCHIVED")) continue;
                        if (!same(zone, "targetInstanceId", item.id())) throw new IOException("Existing zone belongs to a different instance");
                        reopenResidentZone(zone, target);
                        break;
                    }
                } else throw new IOException("当前没有可重新连接的时区");
                yield "时区已接管。";
            }
            case "unlock" -> { unlockZone(args, request); yield "时区列已并回主世界。"; }
            case "unlockAll" -> {
                if (zonePlayers == null) throw new IOException("当前没有可释放的时区");
                for (ChunkKey column : List.copyOf(zonePlayers.bounds().columns())) {
                    unlockZone(AtomicFiles.objectOf("chunkX", column.x, "chunkZ", column.z), UUID.randomUUID());
                }
                yield "全部时区已并回主世界。";
            }
            case "disconnect" -> {
                disconnect(true, "主动断开");
                yield "时区端已断开。";
            }
            case "evacuate" -> { evacuateZone(playerId, request); yield "玩家已恢复到主世界。"; }
            case "border" -> changeZoneBorder(args);
            default -> throw new IOException("Unknown Epoch Nexus action");
        };
    }

    private String boxAction(String action, JsonObject args) throws Exception {
        if (args.has("playerUuid") && !same(args, "playerUuid", playerId.toString())) throw new IOException("方块盒玩家不属于此会话");
        if (action.equals("createBox")) {
            var request = UUID.fromString(args.get("requestId").getAsString());
            var target = targetEntry(args.get("target").getAsString());
            var bounds = ZoneBounds.readGeometry(args.getAsJsonObject("geometry")).forNativePair(platform.version(), target.version());
            if (!bounds.cells().isEmpty() || !bounds.generated().isEmpty() || bounds.parts().size() != 1 || target.version().equals(platform.version())
                || !GameVersion.supports(target.version(), GameVersion.Feature.NATIVE_BOX))
                throw new IOException("创建时区需要另一个受支持的版本");
            if (!ZonePanelState.creationEnabled(bounds))
                throw new IOException("此类时区已在 features.json 中禁用");
            if (bounds.partId() != null && !request.equals(bounds.partId())) throw new IOException("无效的时区创建请求");
            var registered = nativeBox;
            if (registered == null) {
                if (zonePreview != null || hasOpenZone(columnStore.query("zoneStatus", new JsonObject())))
                    throw new IOException("请先释放当前的区块列时区");
                preflight(target.id(), ZoneProtocol.scope(request), true);
                var manifest = new BlockBoxManifest(request, bounds, active, target.id(), target.version(), BlockBoxManifest.State.CREATING,
                    Math.incrementExact(zoneBorderRevision), 1);
                if (Files.exists(manifest.manifestPath(world))) {
                    if (!BlockBoxManifest.load(world, request).json().equals(manifest.json()))
                        throw new IOException("时区创建请求已失效，请重新选择区域");
                } else manifest.save(world);
                registered = mountMain(manifest,target.loader());
                registered.show();
                registered.open(true);
                return "时区已激活。";
            } else {
                if (!registered.target().equals(target.id())) throw new IOException("同一存档的时区须使用同一客端");
                var parts = registered.manifest.bounds().terrain().parts();
                if (parts.stream().anyMatch(b -> request.equals(b.partId())) || request.equals(registered.manifest.zoneId()))
                    BlockBoxManifest.member(registered.manifest.bounds(), bounds);
                else {
                    registered.edit(bounds.identified(request, bounds.isChunkPart()), true);
                    return "新时区已激活。";
                }
            }
            if (zonePlayers == null) registered.open();
            return "时区已激活。";
        }
        var box = nativeBox;
        return switch (action) {
            case "terrainMode" -> {
                if (!same(args, "playerUuid", playerId.toString()) || !same(args, "zoneId", box.manifest.zoneId().toString())
                        || !terrainReady() || !ZonePanelState.peerAction(box.manifest.bounds(), action, args))
                    throw new IOException("新地形设置需要已连接的原生时区，请刷新后重试");
                var mode = args.get("terrainMode").getAsString();
                if (!mode.equals("main") && box.manifest.bounds().empty()) {
                    box.command(active, "zoneBoxPromoteTerrain");
                    if (!terrainReady()) throw new IOException("原生时区尚未就绪");
                }
                box.memory.terrainMode(mode);
                yield "";
            }
            case "releasePart" -> {
                if (!same(args, "zoneId", box.manifest.zoneId().toString())) throw new IOException("时区已经变化，请重新选择");
                var part = BlockBoxManifest.member(box.manifest.bounds(), ZoneBounds.readGeometry(args.getAsJsonObject("geometry")));
                if (box.manifest.bounds().generated().isEmpty() && box.manifest.bounds().terrain().parts().size() == 1
                        && box.memory.terrainMode().equals("main")) box.unlock(null);
                else box.edit(part, false);
                yield box.releaseMessage();
            }
            case "reconnect" -> {
                if (!box.manifest.targetInstanceId().equals(args.get("target").getAsString())) throw new IOException("须连接已绑定的目标实例");
                if (zonePlayers == null) box.open();
                yield "时区已恢复。";
            }
            case "unlock", "unlockAll", "unlockBox" -> {
                if (args.has("chunkX")) throw new IOException("此时区无法逐列释放，请使用 /epoch_nexus zone unlock");
                yield box.unlock(args);
            }
            case "border" -> {
                if (args.has("mode")) {
                    String mode = args.get("mode").getAsString();
                    if (!Set.of("on", "off", "auto").contains(mode)) throw new IOException("边框模式须为 on、off 或 auto");
                    zoneBorderMode = mode;
                }
                box.show();
                if (online()) box.command(box.target(), "zoneBoxBorder");
                yield "时区边界显示为 " + zoneBorderMode;
            }
            case "disconnect" -> { box.disconnect(true,"主动断开"); yield "时区已进入休眠。"; }
            case "evacuate" -> { box.evacuate(); yield "玩家已回到主世界。"; }
            default -> throw new IOException("当前世界已有三维时区");
        };
    }

    private NativeBox mountMain(BlockBoxManifest manifest,String loader) throws Exception {
        WorldOwners.enroll(world,manifest,platform.version(),platform.loader(),loader);
        NativeBox box;
        synchronized (this) {
            if (closed || draining) throw new IOException("原生世界正在保存退出");
            box = new NativeBox(manifest);
            // Publish the lease and exact command together before dispatch.
            // Shutdown must see it even if the native reply never arrives.
            box.mountCommand = UUID.randomUUID().toString();
            nativeBox = box;
        }
        try {
            zoneNative(active,"zoneBoxMountMain","ZONE_BOX_ACK",box.commandArgs(),5000,box.mountCommand);
            box.mountCommand = null;
        } catch (NativeRejected refused) {
            box.mountRefused(refused);
            throw refused;
        } finally { nativeWorld = BlockBoxMounts.registered(world) != null; }
        return box;
    }

    private final class NativeBox {
        private volatile BlockBoxManifest manifest, applied;
        private final LiveMount memory;

        private long retryAfter, nextStatus;
        private volatile String migrationRejection;
        private String mountCommand;
        private NativeRejected mountFailure;
        private boolean mainRecovered;
        private volatile boolean cancelRequested;

        NativeBox(BlockBoxManifest manifest) throws IOException {
            this.manifest=manifest;
            memory=LiveMount.host(world,manifest);
        }
        boolean creating() { return manifest.state() == BlockBoxManifest.State.CREATING; }
        void requireMounted() throws IOException {
            if (mountFailure != null) throw new IOException("主世界挂载失败，注册状态尚未解除，已暂停该挂载",mountFailure);
            if (mountCommand != null) throw new IOException("主世界挂载回执尚未确认，不能覆盖当前命令");
        }

        // A matching refusal before registration is the only proof that the
        // native world was never acquired. Registration alone is not an ACK.
        private void mountRefused(NativeRejected refused) {
            mountCommand = null;
            mountFailure = refused;
            try {
                var registered = BlockBoxMounts.registered(world);
                if (registered == null || !registered.zoneId().equals(manifest.zoneId())) {
                    try { manifest.transition(BlockBoxManifest.State.ARCHIVED).replace(world,manifest); }
                    finally { memory.endSession(); }
                    nativeBox = null;
                }
            } catch (IOException | RuntimeException cleanup) { refused.addSuppressed(cleanup); }
        }

        private void checkMountReceipt() throws IOException {
            var reply = worldService.call("getStatus",channel(active));
            if (!reply.isJsonObject()) return;
            var status = reply.getAsJsonObject();
            if (!same(status,"commandId",mountCommand)) return;
            if (same(status,"phase","ERROR")) {
                var refused = new NativeRejected(status.get("detail").getAsString());
                mountRefused(refused);
                throw refused;
            }
            if (!same(status,"phase","ZONE_BOX_ACK")) return;
            nativeWorld = BlockBoxMounts.registered(world) != null;
            mountCommand = null;
            error = "";
            refresh();
        }
        void requestCancel() {
            cancelRequested = true;
        }
        private void waitForProgress() throws Exception {
            checkCancellation();
            management.observeAfter(200, () -> {
                checkCancellation();
                if (draining || closed) throw new IOException("原生世界正在保存退出");
                if (zonePlayers != null && nativePeerReady) logicSurface.refresh();
                return Boolean.TRUE;
            });
        }
        void checkCancellation() {
            if (cancelRequested && creating()) throw new CancellationException("正在取消时区创建");
        }
        String scope() { return ZoneProtocol.scope(manifest.zoneId()); }
        String target() { return manifest.targetInstanceId(); }
        void show() { ZoneBorderState.setBox(zoneBorderMode, manifest); }

        private JsonObject commandArgs() {
            return AtomicFiles.objectOf("zoneScope", scope(), "scopeEpoch", manifest.scopeEpoch(), "zoneBorderMode", zoneBorderMode);
        }
        JsonObject command(String instance, String action) throws Exception {
            return zoneNative(instance, action, "ZONE_BOX_ACK",commandArgs(),5000).getAsJsonObject("zoneResponse");
        }

        private void awaitPlayerSave() throws Exception {
            if (draining || closed) throw new IOException("原生世界正在保存退出");
            if (!memory.savePending()) return;
            long deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(2);
            management.observeAfter(20, () -> {
                checkCancellation();
                if (draining || closed || !online() || !memory.online()) throw new IOException("等待玩家登记时原生连接已关闭");
                if (!memory.savePending()) return Boolean.TRUE;
                if (System.nanoTime()>=deadline) throw new IOException("等待玩家登记超时。"+memory.saveIssue());
                if (zonePlayers != null && nativePeerReady) logicSurface.refresh();
                return null;
            });
        }

        private void recoverPlayer() throws Exception {
            // A pending save itself needs an interrupted crossing to recover
            // to READY. Wait only if the host refused a change from READY.
            for (;;) {
                var result=command(active,"zoneBoxRecover");
                if (result==null || !result.has("playerSavePending")) return;
                awaitPlayerSave();
            }
        }

        void refresh() throws IOException {
            manifest = manifest.reload(world);
            show();
        }

        void open() throws Exception {
            open(false);
        }

        void open(boolean preflightDone) throws Exception {
            if (draining) throw new IOException("原生世界正在保存退出");
            if (online()) throw new IOException("正在连接时区，请稍候");
            migrationRejection = null;
            if (!preflightDone) preflight(target(), scope(), true);
            var peer = targetEntry(target());
            var registered = WorldOwners.load(world).peer(manifest);
            if (!registered.version().equals(peer.version()) || !registered.loader().equalsIgnoreCase(peer.loader()))
                throw new IOException("原生客端版本或加载器与存档绑定不符");
            checkCancellation();
            error = "";
            boolean openingPeer = false;
            try {
                SaveFormat.prepareBox(world, manifest, username, playerId);
                try (var peerMount = BlockBoxMounts.prepare(world, manifest.zoneId(), true)) {
                    // Prepare the marker only; the guest locks and owns its own Anvil root.
                }
                String peerChannel = UUID.randomUUID().toString();
                var grant = AtomicFiles.objectOf("worldId", worldId, "hostVersion", platform.version(), "hostLoader", platform.loader(), "authority", binding.get("authority"), "scope", scope(),
                    "peerChannel", peerChannel, "boxNative", world.toString(), "boxVersion", manifest.targetVersion(), "boxWire", ZoneBoxLink.VERSION, "player", playerId.toString(),
                    "username", username, "visualHost", active, "hostArbitrates", active.compareTo(target()) < 0,
                    "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF);
                if (ZoneEntry.waiting()) grant.addProperty("waitForZones",true);
                try {
                    worldService.call("openPeerChannel", mailbox(active, peerChannel));
                    worldService.call("openPeerChannel", mailbox(target(), peerChannel));
                    synchronized (ZoneCoordinator.this) {
                        if (closed || draining) throw new IOException("Epoch Nexus 会话已关闭");
                        selected = hub.approve(target(), grant);
                    }
                } catch (Exception failed) {
                    closePeerChannels(target(), peerChannel);
                    throw failed;
                }
                openingPeer = true;
                zoneNative(target(), "zoneopen", "ZONE_READY", AtomicFiles.objectOf("path", "Epoch Nexus Zone " + manifest.zoneId(),
                    "zoneScope", scope(), "scopeEpoch", manifest.scopeEpoch()), 120000);
                checkCancellation();
                command(target(), "zoneBoxActivatePeer");
                openingPeer = false;
                var phase = manifest.state();
                if (phase == BlockBoxManifest.State.UNLOCKING && manifest.change() == null) {
                    await(BlockBoxManifest.State.ARCHIVED, false);
                    if (manifest.state() == BlockBoxManifest.State.ARCHIVED) {
                        archived();
                        return;
                    }
                }
                await(phase == BlockBoxManifest.State.DEGRADED ? phase : BlockBoxManifest.State.ACTIVE, true);
                command(active, "zoneBoxOnline");
                refresh();
                recoverPlayer();
                var resident = resident(ZoneProtocol.MAIN);
                var handoff = storage().player(playerId);
                for (;;) {
                    awaitPlayerSave();
                    var snapshot = resident.nativePlayer("zonePlayerSnapshot", null, 0);
                    var safe = snapshot.remove("zoneSafeMainPosition").getAsJsonObject();
                    try {
                        handoff.start(zonePlayerEndpoint(active, resident.scope, resident), snapshot, safe);
                        break;
                    } catch (LiveMount.PlayerSavePending retry) {
                        // The save won registration. Keep its channel open until
                        // both receipts arrive, then recapture on the server.
                    }
                }
                zonePlayers = new ZonePlayers(playerId, handoff, manifest.bounds());
                zoneViewPlayerEpoch = handoff.authority().playerEpoch;
                zoneBorderRevision = manifest.layoutRevision();
                logicSurface.layout(manifest, handoff.authority().playerEpoch, false);
                logicSurface.activate();
                nativePeerReady = true;
                show();
            } catch (Exception failed) {
                // A declined first region can already have released both mounts.
                // Never degrade a retired mount or replace its refusal with a disconnect.
                if (draining || nativeBox != this) throw failed;
                if (failed instanceof BoxMigration.Preview || failed instanceof CancellationException && cancelRequested) throw failed;
                if (openingPeer && online()) {
                    NexusLog.ERROR.log("方块盒客端加载失败 " + target() + " " + failed);
                    try { parkZone(target(), scope()); }
                    catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                }
                retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                try { disconnect(false,"原生挂载失败 "+failed); }
                catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                throw failed;
            }
        }

        private void await(BlockBoxManifest.State desired, boolean projections) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(projections ? 5 : 2);
            String progress="";
            while (online() && System.nanoTime() < deadline) {
                refresh();
                checkCancellation();
                if (manifest.state() == desired && !projections) return;
                // The last region may return while a machine remains on its native server.
                if (desired == BlockBoxManifest.State.ARCHIVED && manifest.state() == BlockBoxManifest.State.ACTIVE
                        && manifest.bounds().terrain().empty() && manifest.needsCellMount()) return;
                if (state.localPaused()) {
                    long start = System.nanoTime();
                    waitForProgress();
                    deadline += System.nanoTime() - start;
                    continue;
                }
                var main = command(active, "zoneBoxStatus");
                var guest = command(target(), "zoneBoxStatus");
                progress="";
                var statuses=List.of(main, guest);
                for (var status : statuses) {
                    if (status.has("progress"))
                        progress+=(status==main ? " 主端 " : " 客端 ")+status.get("progress").getAsString();
                    if ((creating() || manifest.state() == BlockBoxManifest.State.UNLOCKING) && status.has("refusal")
                            && !status.get("refusal").getAsString().isEmpty()) {
                        String reason = status.get("refusal").getAsString();
                        boolean preview = reason.startsWith(BoxMigration.PREVIEW);
                        if (creating()) {
                            cancelCreation();
                            if (!preview) throw new IOException(reason);
                            throw new BoxMigration.Preview(reason.substring(BoxMigration.PREVIEW.length()));
                        }
                        boolean column = manifest.change()!=null && manifest.change().isGeneratedPart();
                        var restored = command(active, "zoneBoxResumeDeclined");
                        refresh();
                        if (zonePlayers != null) {
                            finishEdit();
                            if (!logicSurface.active) logicSurface.activate();
                        }
                        if (preview) throw new BoxMigration.Preview(reason.substring(BoxMigration.PREVIEW.length()));
                        if (column && restored.has("localConflict") && restored.get("localConflict").getAsBoolean())
                            throw new ColumnRetained(reason,false);
                        throw new IOException(reason);
                    }
                }
                // Either side can publish the refusal. Inspect both receipts
                // before surfacing an error from an earlier polling interval.
                for (var status : statuses) {
                    String issue = status.get("problem").getAsString();
                    if (!issue.isEmpty()) {
                        migrationRejection = issue;
                        throw new IOException(issue);
                    }
                }
                if (manifest.state() == desired && main.get("ready").getAsBoolean() && guest.get("ready").getAsBoolean()) return;
                waitForProgress();
            }
            throw new IOException("等待原生方块盒迁移或占位同步超时"+progress);
        }

        private void publishCells(BlockBoxManifest next) {
            var grant = zonePlayers.handoff().authority();
            if (grant == null) return;
            manifest = next;
            zoneBorderRevision = next.layoutRevision();
            zonePlayers = new ZonePlayers(playerId, zonePlayers.handoff(), next.bounds());
            logicSurface.layout(next, grant.playerEpoch, !ZoneProtocol.MAIN.equals(grant.scope));
            show();
        }

        void pump() throws Exception {
            if (closed || cancelRequested || exitRequested || mountFailure != null) return;
            if (mountCommand != null) {
                long now = System.nanoTime();
                if (now >= nextStatus) {
                    nextStatus = now + TimeUnit.MILLISECONDS.toNanos(250);
                    checkMountReceipt();
                }
                return;
            }
            var local = applied;
            if (local != null && zonePlayers != null && nativePeerReady
                && local.state() == BlockBoxManifest.State.ACTIVE && manifest.state() == BlockBoxManifest.State.ACTIVE
                && local.geometryRevision() == logicSurface.regionRevision && local.geometryRevision() == manifest.geometryRevision()
                && local.layoutRevision() > zoneBorderRevision && local.layoutRevision() >= manifest.layoutRevision())
                publishCells(local);
            long now = System.nanoTime();
            if (now >= nextStatus) {
                nextStatus = now + TimeUnit.MILLISECONDS.toNanos(250);
                refresh();
                if (zonePlayers != null) {
                    var failure=peerFailure();
                    if (!failure.isEmpty()) {
                        recoverAsync(() -> disconnect(false,failure));
                        return;
                    }
                }
                // A delayed native acknowledgement may arrive after the UI request timed out.
                if (zonePlayers != null && manifest.state() == BlockBoxManifest.State.ACTIVE
                    && zoneBorderRevision != manifest.layoutRevision()) {
                    if (manifest.geometryRevision() == logicSurface.regionRevision) {
                        // A provisional reservation may precede the inventory receipt.
                        if (local == null || local.layoutRevision() >= manifest.layoutRevision()) publishCells(manifest);
                    } else {
                        recoverAsync(this::finishEdit);
                        return;
                    }
                }
                if (zonePlayers == null && manifest.state() == BlockBoxManifest.State.ACTIVE && !memory.savePending()) {
                    recoverAsync(() -> {
                        command(active, "zoneBoxDegrade");
                        refresh();
                    });
                    return;
                }
                if (zonePlayers == null && !mainRecovered && manifest.state() == BlockBoxManifest.State.DEGRADED) {
                    recoverAsync(() -> {
                        recoverPlayer();
                        mainRecovered = true;
                    });
                    return;
                }
                if (zonePlayers == null && !state.localPaused() && migrationRejection == null && now >= retryAfter && targetPresent()) {
                    recoverAsync(() -> {
                        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                        open();
                    });
                    return;
                }
            }
            if (zonePlayers != null && nativePeerReady) {
                logicSurface.refresh();
                pumpZoneMotion();
            }
        }

        private boolean targetPresent() {
            return hub.canResume(target());
        }

        private String peerFailure() throws IOException {
            if (!online()) return ZonePeerHealth.failure(false,true,JsonNull.INSTANCE);
            return ZonePeerHealth.failure(true,true,worldService.call("getStatus", channel(target())));
        }

        private ZoneResidentPlayer resident(String scope) {
            return new ZoneResidentPlayer(ZoneProtocol.MAIN.equals(scope) ? active : target(), scope);
        }

        private ZoneProtocol.PlayerAuthority settlePlayer() throws Exception {
            command(target(), "zoneBoxCloseInteractions");
            command(active, "zoneBoxCloseInteractions");
            var owner = zonePlayers.handoff().authority();
            if (owner == null || owner.phase != ZoneProtocol.Phase.READY || nativeDeliveryPending())
                throw new IOException("须先等待当前越界完成");
            return owner;
        }

        void evacuate() throws Exception {
            if (zonePlayers == null) {
                recoverPlayer();
                return;
            }
            var owner = settlePlayer();
            var handoff = zonePlayers.handoff();
            if (owner.scope.equals(ZoneProtocol.MAIN)) return;
            var source = resident(scope());
            source.administrativeLanding = command(active, "zoneBoxSafe");
            UUID crossing = UUID.randomUUID();
            var main = resident(ZoneProtocol.MAIN);
            var arrival = ZoneArrival.evacuation(crossing, Math.incrementExact(owner.playerEpoch), scope());
            foregroundWait = new ForegroundWait(arrival, System.nanoTime(), 0);
            handoff.cross(zonePlayerEndpoint(source.instance, source.scope, source),
                zonePlayerEndpoint(main.instance, main.scope, main), crossing, Math.max(0, owner.lastInputSeq), null);
            arrival.complete(handoff, true, delivery);
            foregroundWait = null;
        }

        void disconnect(boolean requested,String reason) throws Exception {
            if (draining || exitRequested) return;
            // A departing client's status can disappear before its native save
            // receipt. The mount, not the presentation lease, carries that receipt.
            if (!requested && memory.closingSavePending() && memory.online()) return;
            if (!requested) {
                var players=zonePlayers;
                var grant=players==null ? null : players.handoff().authority();
                var current=state.current();
                var lease=selected;
                // Only a settled player owner can leave the shared world. Do not
                // degrade the mount or recover that player into a new main epoch.
                if (lease!=null && exitingPeer==lease && memory.peerCloseComplete()
                        && current!=null && current.specialOwns() && grant!=null && grant.phase==ZoneProtocol.Phase.READY
                        && grant.playerEpoch==current.epoch() && scope().equals(grant.scope) && !nativeDeliveryPending()) {
                    exitRequested=true;
                    NexusLog.INFO.log("持有玩家的客端已保存退出，主端正在返回主菜单 scope="+scope()+" playerEpoch="+grant.playerEpoch);
                    return;
                }
                String detail="scope="+scope()+" layout="+manifest.layoutRevision()
                    +(grant==null ? "" : " playerEpoch="+grant.playerEpoch+" phase="+grant.phase
                        +" crossingId="+grant.crossingId+" inputSeq="+grant.lastInputSeq)
                    +" pendingReady="+(zoneNativeReady!=null)+" "+reason;
                // A failed reconnect must not replace the evidence of the original departure.
                NexusLog.ERROR.log("原生时区断开 "+detail);
                if (statusBridge!=null) statusBridge.diagnostics.put(players==null ? "zoneLastMountFailure" : "zoneLastPlayerDisconnect",
                    System.currentTimeMillis()+" "+detail);
            }
            if (requested) hub.preventResume(selected);
            if (requested && zonePlayers != null) {
                evacuate();
                if (online() && manifest.state() == BlockBoxManifest.State.ACTIVE)
                    zoneNative(active,"zoneBoxCheckpoint","ZONE_BOX_ACK",
                        AtomicFiles.objectOf("zoneScope",scope(),"scopeEpoch",manifest.scopeEpoch()),20000);
            }
            mainRecovered = false;
            nativePeerReady = false;
            closeZonePresentation();
            try {
                command(active, "zoneBoxDegrade");
                refresh();
                if (requested && online()) parkZone(target(), scope());
            } finally {
                releasePeer();
            }
            retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(requested ? 300 : 3);
        }

        void cancelCreation() throws Exception {
            try {
                refresh();
                if (!creating()) throw new IOException("时区已开始接管，无法取消创建");
                command(active, "zoneBoxCancelCreate");
                refresh();
                if (manifest.state() == BlockBoxManifest.State.ARCHIVED) archived();
                else {
                    cancelRequested = false;
                    if (zonePlayers != null) finishEdit();
                    else if (online()) disconnect(true,"取消创建");
                }
            } catch (Exception failed) {
                if (nativeBox == this && zonePlayers == null && online()) {
                    try { disconnect(false,"取消创建失败 "+failed); }
                    catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                }
                throw failed;
            }
        }

        void edit(ZoneBounds part, boolean adding) throws Exception {
            long revision=manifest.layoutRevision();
            refresh();
            if (part.isGeneratedPart() && manifest.layoutRevision()!=revision)
                throw new IOException("新地形归属已变化，请核对剩余区块后重试");
            if (zonePlayers == null) open();
            manifest.edit(part, adding); // Validate overlap and membership before moving the player.
            // Adding disjoint terrain cannot take away the visiting player's current cell.
            // A removal may do so and must still secure a native landing first.
            if (!adding) evacuate();
            var owner = adding ? settlePlayer() : zonePlayers.handoff().authority();
            if (memory.savePending()) awaitPlayerSave();
            nativePeerReady = false;
            try {
                var edit = zoneNative(active, "zoneBoxEdit", "ZONE_BOX_ACK", AtomicFiles.objectOf("zoneScope", scope(),
                    "scopeEpoch", manifest.scopeEpoch(), "zoneRevision", manifest.layoutRevision(),
                    "zonePlayerEpoch", owner.playerEpoch, "zoneActivation", adding, "zonePart", part.writeGeometry()), 30000)
                    .getAsJsonObject("zoneResponse");
                if (edit != null && edit.has("retainedBalance")) {
                    String reason = edit.get("retainedBalance").getAsString();
                    if (adding || !part.isGeneratedPart()) throw new IOException(reason);
                    // Both endpoints must have left the edit barrier on the
                    // original active layout. Never issue an activation for it.
                    for (String instance : List.of(active,target())) {
                        var status = command(instance,"zoneBoxStatus");
                        if (!same(status,"state","ACTIVE") || !same(status,"problem","")
                                || !same(status,"layoutRevision",Long.toString(revision))
                                || !status.get("ready").getAsBoolean()) throw new IOException(reason);
                    }
                    throw new ColumnRetained(reason,true);
                }
                finishEdit();
            } finally {
                refresh();
                if (manifest.state() == BlockBoxManifest.State.ACTIVE && zoneBorderRevision == manifest.layoutRevision())
                    nativePeerReady = true;
            }
        }

        private void finishEdit() throws Exception {
            await(BlockBoxManifest.State.ACTIVE, true);
            command(active, "zoneBoxOnline");
            zoneBorderRevision = manifest.layoutRevision();
            zonePlayers = new ZonePlayers(playerId, zonePlayers.handoff(), manifest.bounds());
            var grant = zonePlayers.handoff().authority();
            logicSurface.layout(manifest, grant.playerEpoch, !ZoneProtocol.MAIN.equals(grant.scope));
            migrationRejection = null;
            nativePeerReady = true;
        }

        String unlock(JsonObject confirmation) throws Exception {
            refresh();
            if (creating()) {
                cancelCreation();
                return "时区创建已取消。";
            }
            if (manifest.state() == BlockBoxManifest.State.UNLOCKING && online()) {
                if (manifest.change() != null) {
                    finishEdit();
                    return releaseMessage();
                }
                finishUnlock();
                return releaseMessage();
            }
            if (zonePlayers == null) {
                open();
                if (nativeBox == null) return releaseMessage();
            }
            // Never include a newly generated column in a previously approved release.
            // Each column uses the existing bounded edit, including its preview and receipts.
            if (!manifest.bounds().generated().isEmpty() || confirmation != null && confirmation.has("confirmedRevision")) {
                if (!same(confirmation, "zoneId", manifest.zoneId().toString())
                        || !same(confirmation, "confirmedRevision", Long.toString(manifest.layoutRevision())))
                    throw new IOException("请在 X 菜单中核对当前释放范围并确认，客端生成的区块将逐列迁回");
            }
            String mode=memory.terrainMode();
            if (!mode.equals("main")) memory.terrainMode("main");
            if (!manifest.bounds().generated().isEmpty()) {
                String partial;
                try { partial=releaseGenerated(); }
                catch (Exception stopped) {
                    if (!mode.equals("main") && nativeBox==this && activeLayout() && !manifest.bounds().generated().isEmpty()) {
                        try { memory.terrainMode(mode); }
                        catch (IOException restore) { stopped.addSuppressed(restore); }
                    }
                    throw stopped;
                }
                if (partial!=null) {
                    if (!mode.equals("main")) memory.terrainMode(mode);
                    showReleaseMessage(partial);
                    return partial;
                }
                if (manifest.bounds().terrain().empty() && manifest.needsCellMount()) return releaseMessage();
            }
            if (manifest.bounds().terrain().empty() && manifest.needsCellMount())
                throw new IOException("独立方块仍在原生实例中运行，需要保持连接");
            evacuate();
            if (memory.savePending()) awaitPlayerSave();
            command(active, "zoneBoxUnlock");
            nativePeerReady = false;
            closeZonePresentation();
            finishUnlock();
            return releaseMessage();
        }

        private boolean activeLayout() {
            return manifest.state()==BlockBoxManifest.State.ACTIVE && manifest.change()==null
                && zoneBorderRevision==manifest.layoutRevision() && nativePeerReady && online() && memory.online();
        }

        private String releaseGenerated() throws Exception {
            // Iterate the immutable confirmation once. Failed columns remain in
            // the live bitmap, never at the head of the work for this command.
            var confirmed=manifest.bounds().generated();
            String first=null;
            for (var at:confirmed.columns()) {
                var before=manifest;
                var expected=before.bounds().generated();
                long revision=before.layoutRevision()+2;
                try {
                    edit(before.bounds().generatedPart(at.x,at.z),false);
                    expected=expected.remove(at.x,at.z);
                } catch (ColumnRetained conflict) {
                    if (conflict.beforeEdit) revision=before.layoutRevision();
                    String reason="区块 ("+at+") "+conflict.getMessage();
                    if (first==null) first=reason;
                    NexusLog.WARNING.log("迁回保留 "+reason);
                }
                // A refusal before editing leaves the revision unchanged.
                // An edit and its commit/rollback each advance it once.
                if (!activeLayout() || manifest.layoutRevision()!=revision
                        || !manifest.bounds().generated().equals(expected))
                    throw new IOException("新地形归属或连接已变化，请核对剩余区块后重试");
            }
            if (first==null) return null;
            int retained=manifest.bounds().generated().size();
            return "已迁回 "+(confirmed.size()-retained)+" 个生成区块，保留 "+retained+" 个。其余时区未释放。"+first;
        }

        private void finishUnlock() throws Exception {
            await(BlockBoxManifest.State.ARCHIVED,false);
            if (manifest.state() == BlockBoxManifest.State.ARCHIVED) archived();
            else {
                finishEdit();
                if (!logicSurface.active) logicSurface.activate();
                show();
            }
        }

        String releaseMessage() {
            var shape = manifest.bounds();
            if (manifest.state() == BlockBoxManifest.State.ACTIVE && !manifest.spaces().isEmpty())
                return "所选区域已释放，移动空间仍有独立方块，需要保持连接。";
            if (manifest.state() == BlockBoxManifest.State.ACTIVE && !shape.cells().isEmpty())
                return "所选区域已释放，仍有 " + shape.cells().size() + " 个独立方块在原生实例运行。";
            return "所选区域已释放。";
        }

        private void archived() throws Exception {
            try {
                command(active, "zoneBoxReleaseMain");
            }
            finally {
                try { if (online()) parkZone(target(), scope()); }
                finally {
                    ZoneBorderState.clearBox();
                    releasePeer();
                    memory.endSession();
                    nativeWorld = BlockBoxMounts.registered(world) != null;
                    nativeBox = null;
                }
            }
        }
    }
    private void closeZonePresentation() { logicSurface.deactivate(); }
    private void publishZoneLayout() { logicSurface.refresh(); }

    /** Pure logical surface publishing authoritative bounds, owner and revisions without viewport/GPU state. */
    private final class LogicSurface {
        private volatile boolean active;
        private ZoneBounds bounds;
        private long epoch;
        private boolean special;
        private long regionRevision;

        void activate() {
            active = true;
            refresh();
        }
        void deactivate() {
            active = false;
            state.clear();
        }
        void authority(long epoch, boolean special) { this.epoch = epoch; this.special = special; refresh(); }
        void layout(BlockBoxManifest box, long epoch, boolean special) {
            regionRevision = box.geometryRevision();
            layout(box.bounds(), epoch, special);
        }
        void layout(ZoneBounds bounds, long epoch, boolean special) {
            this.bounds = bounds;
            authority(epoch, special);
        }
        void refresh() {
            if (!active || bounds == null) return;
            long border = bounds.isBlockBox() ? regionRevision : zoneBorderRevision;
            state.configure(bounds, epoch, special, zoneBorderRevision, border);
        }
    }

    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        management.close();
        worker.shutdownNow();
        releasePeer();
        var box=nativeBox;
        if (box!=null) {
            try { box.memory.endSession(); }
            catch (IOException failure) {
                NexusLog.ERROR.log("原生挂载未确认保存 "+failure);
                platform.bridge().diagnostics.put("zoneBoxSaveError",failure.toString());
            }
        }
        hub.close();
        state.close();
    }


    private JsonObject zoneNative(String instance, String operation, String expected, JsonObject args, long timeout) throws Exception {
        return zoneNative(instance, operation, expected, args, timeout, UUID.randomUUID().toString());
    }

    private JsonObject zoneNative(String instance, String operation, String expected, JsonObject args, long timeout, String id) throws Exception {
        args.addProperty("id", id);
        args.addProperty("action", operation);
        args.addProperty("transactionId", "");
        args.addProperty("sessionId", sessionId);
        args.addProperty("worldId", worldId);
        dispatch(instance, args);
        return waitFor(instance, id, Set.of(expected), timeout);
    }

    private JsonObject playerControl(String instance, UUID crossing, String action, JsonObject args) throws Exception {
        boolean local = active.equals(instance);
        var peer = controlPeer;
        boolean remote = peer != null && peer.lease() == selected && instance.equals(peer.lease().instance()) && peer.link().open();
        if (!local && !remote) return null;
        UUID request = UUID.randomUUID();
        args.addProperty("playerCommand", action);
        var message = new ZoneHandoffControl.Message(ZoneHandoffControl.Type.COMMAND, crossing, request, args);
        var reply = new CompletableFuture<JsonObject>();
        var pending = new AwaitingControl(instance, crossing, reply);
        controlReplies.put(request, pending);
        long start=System.nanoTime();
        try {
            if (local) ZoneLocalSession.queueHandoff(message, () -> !closed && ZoneLocalSession.main() == this && !reply.isDone(),
                result -> receiveControl(active, result));
            else if (!peer.link().send(message)) return null;
            return reply.get(PLAYER_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            reply.cancel(false);
            if (alive(instance)) throw new NativeReplyPending("原生交接回执超时 " + action + " " + crossing);
            throw new IOException("原生交接中继已断开 " + action + " " + crossing, late);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException nativeFailure) throw nativeFailure;
            throw failed;
        } finally {
            controlReplies.remove(request, pending);
            TerrainMetrics.record(local ? "handoffLocal" : "handoffRemote",System.nanoTime()-start);
        }
    }

    private void parkZone(String target, String scope) throws Exception {
        if (!alive(target)) return;
        JsonObject args = new JsonObject();
        args.addProperty("zoneScope", scope);
        zoneNative(target, "zonepark", "PARKED", args, PEER_PARK_TIMEOUT_MS);
    }

    private ZoneSeal sealZoneSource(ZoneStaging stage, boolean activation) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("x", stage.x());
        args.addProperty("z", stage.z());
        args.addProperty("zoneActivation", activation);
        JsonObject sealed = zoneNative(active, "zonePrepareSource", "ZONE_SOURCE_PREPARED", args, 45000);
        var diagnostics = sealed.getAsJsonObject("diagnostics");
        return new ZoneSeal(diagnostics.get("zonePreparedRevision").getAsLong(), diagnostics.get("zoneSealedSimulationTick").getAsLong());
    }

    private void resumeZoneSource(boolean scoped) throws Exception {
        JsonObject args = new JsonObject();
        if (scoped) {
            args.addProperty("scopeId", "main");
            JsonObject lease = columnStore.query("zoneScope", args);
            args.addProperty("zoneScope", "main");
            args.add("scopeEpoch", lease.get("scopeEpoch"));
        }
        zoneNative(active, "zoneResumeSource", "ZONE_SOURCE_RESUMED", args, 45000);
    }

    /** Register and verify a native preview while the main scope continues to own the column. */
    private void stageZonePreview(String selector, int x, int z) throws Exception {
        if (zonePreview != null || zoneStaging != null)
            throw new IOException("宿主已有时区预热，或当前会话尚未就绪");
        if (hasOpenZone(columnStore.query("zoneStatus", new JsonObject())))
            throw new IOException("当前世界已有未归档的时区");
        ChunkKey column = new ChunkKey(x, z);
        
        var target = targetEntry(selector);
        if (target.status() != LoopbackHub.Status.MENU) throw new IOException("所选实例须停留在主菜单");
        ZoneStaging stage = new ZoneStaging(UUID.randomUUID().toString(), column.x, column.z);
        preflight(target.id(), "zone:" + stage.id(), false);
        zoneStaging = stage;
        try {
            sealZoneSource(stage, false);
            JsonObject create = new JsonObject();
            create.addProperty("zoneId", stage.id());
            create.addProperty("chunkX", column.x);
            create.addProperty("chunkZ", column.z);
            create.addProperty("targetInstanceId", target.id());
            create.addProperty("targetVersion", target.version());
            create.addProperty("profileFingerprint", target.id() + "/" + target.version());
            columnStore.write("zoneCreate", create, UUID.randomUUID());
            JsonObject registration = columnStore.registration(stage.id());
            if (registration == null) throw new IOException("宿主未读到已提交的时区登记");
            showZoneBorder(stage, "CREATING");
            bindZoneEnvironment(stage.id(), registration.get("scopeEpoch").getAsLong());
            resumeZoneSource(true);
            prepareZonePreview(stage.id());
            long revision = sealZoneSource(stage, false).revision();
            if (zonePreview == null) throw new IOException("时区观察端在追平前退出");
            JsonObject basis = new JsonObject();
            basis.addProperty("zoneScope", zonePreview.scope());
            basis.addProperty("scopeEpoch", zonePreview.epoch());
            basis.addProperty("zoneRevision", revision);
            zoneNative(zonePreview.target(), "zoneCatchUp", "ZONE_PREVIEW_CAUGHT_UP", basis, 25000);
            resumeZoneSource(true);
            NexusLog.DEBUG.log("时区预热已确认封存修订 " + revision + " " + stage.id());
        } catch (Exception failure) {
            try { abortStagedZone(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void createZone(String selector, int x, int z) throws Exception {
        if (zonePreview != null && zonePreview.action().equals("ZONE_ACTIVE")) {
            appendZoneColumn(selector, new ChunkKey(x, z));
            return;
        }
        stageZonePreview(selector, x, z);
        try { activateStagedZone(); }
        catch (Exception failure) {
            try { abortStagedZone(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void appendZoneColumn(String selector, ChunkKey column) throws Exception {
        var preview = zonePreview;
        var players = zonePlayers;
        if (players == null || !alive(preview.target()))
            throw new IOException("常驻时区当前不可追加区块");
        String id = preview.scope().substring(5);
        var registration = columnStore.registration(id);
        String version = registration.get("targetVersion").getAsString();
        var entry = targetEntry(preview.target());
        if (!version.equals(selector) && !preview.target().equals(selector)
            && !entry.label().equals(selector))
            throw new IOException("当前常驻时区绑定 " + version + "，追加区块须使用同一目标版本和实例");
        if (players.bounds().columns().contains(column)) throw new IOException("区块 (" + column.x + ", " + column.z + ") 已在当前时区中");
        if (players.bounds().columns().size() >= ZoneBounds.MAX_COLUMNS)
            throw new IOException("时区列数已达上限 " + ZoneBounds.MAX_COLUMNS);
        var handoff = players.handoff();
        var authority = handoff.authority();
        if (authority == null || authority.phase != ZoneProtocol.Phase.READY || nativeDeliveryPending())
            throw new IOException("当前玩家越界尚未收到原生输入确认");
        var stage = new ZoneStaging(id, column.x, column.z);
        UUID appendRequest = UUID.randomUUID();
        JsonObject basis = null;
        boolean stagingTarget = false;
        try {
            var seal = sealZoneSource(stage, false);
            basis = zoneBasis(stage, seal, preview.epoch());
            basis.addProperty("chunkX", column.x);
            basis.addProperty("chunkZ", column.z);
            basis.add("profileFingerprint", registration.get("profileFingerprint"));
            var query = new JsonObject();
            query.addProperty("playerUuid", players.id().toString());
            var oldSafe = columnStore.query("zonePlayerStatus", query).getAsJsonObject("lastSafeMainPosition");
            var members = new LinkedHashSet<>(players.bounds().columns());
            members.add(column);
            var proposed = new ZoneBounds(members, players.bounds().minY, players.bounds().maxY);
            boolean mainOwns = ZoneProtocol.MAIN.equals(authority.scope);
            var location = mainOwns ? zonePlayerLocation(active, false) : null;
            boolean handoffPlayer = mainOwns && column.equals(ChunkKey.at(location.get("x").getAsDouble(), location.get("z").getAsDouble()));
            var safe = oldSafe;
            if (handoffPlayer || oldSafe != null && column.equals(ChunkKey.at(oldSafe.get("x").getAsDouble(), oldSafe.get("z").getAsDouble())))
                safe = zonePlayerLocation(mainOwns ? active : preview.target(), true, proposed).getAsJsonObject("safe");
            if (safe != null) {
                basis.addProperty("playerUuid", players.id().toString());
                basis.add("safePosition", safe);
            }
            stagingTarget = true;
            zoneNative(preview.target(), "zoneStageAddition", "ZONE_TARGET_STAGED", basis.deepCopy(), 45000);
            columnStore.write("zoneAppendColumn", basis.deepCopy(), appendRequest);
            long nextEpoch = Math.addExact(preview.epoch(), 1);
            var committed = zoneBasis(stage, seal, nextEpoch);
            zoneNative(active, "zoneInstallMain", "ZONE_MAIN_MIRROR", committed.deepCopy(), 45000);
            zoneNative(preview.target(), "zoneResumeTarget", "ZONE_TARGET_ACTIVE", committed, 20000);

            resumeZoneSource(true);
            publishZoneMembership(preview, columnStore.registration(id));
            if (handoffPlayer) {
                var main = new ZoneResidentPlayer(active, ZoneProtocol.MAIN);
                main.administrativeLanding = location;
                var special = new ZoneResidentPlayer(preview.target(), preview.scope());
                try {
                    handoff.cross(zonePlayerEndpoint(active, main.scope, main), zonePlayerEndpoint(preview.target(), special.scope, special),
                        authority.lastInputSeq, safe);
                } catch (Exception crossing) {
                    var persisted = columnStore.query("zonePlayerStatus", query);
                    if (!preview.scope().equals(persisted.get("ownerScope").getAsString())
                        || persisted.get("playerEpoch").getAsLong() != authority.playerEpoch + 1) {
                        handoff.retryInterrupted();
                        throw crossing;
                    }
                    // The player grant committed. The ordinary crossing recovery will complete promotion.
                    NexusLog.WARNING.log("新增列的玩家写权已提交，等待恢复原生交接 " + crossing);
                }
            }
            NexusLog.INFO.log("已追加时区列 " + column + " 复用 " + preview.target() + " scopeEpoch=" + nextEpoch);
        } catch (Exception failure) {
            try {
                undoZoneAddition(preview, stage, basis, stagingTarget, appendRequest);
            } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void undoZoneAddition(ZonePreview preview, ZoneStaging stage, JsonObject basis,
                                  boolean stagingTarget, UUID appendRequest) throws Exception {
        long epoch = columnStore.registration(stage.id()).get("scopeEpoch").getAsLong();
        boolean committed = epoch != preview.epoch();
        if (committed) {
            zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
            var paused = zoneNative(preview.target(), "zonePauseTarget", "ZONE_TARGET_PAUSED",
                zoneBasis(stage, new ZoneSeal(-1, -1), epoch), 45000);
            var undo = basis.deepCopy();
            undo.addProperty("scopeEpoch", epoch);
            undo.addProperty("appendRequest", appendRequest.toString());
            var result = columnStore.write("zoneUndoAppend", undo, UUID.randomUUID());
            epoch = Math.addExact(epoch, 1);
            long revision = result.get("restoredRevision").getAsLong();
            long ticks = revision == basis.get("expectedRevision").getAsLong() ? basis.get("zoneSimulationTick").getAsLong()
                : paused.getAsJsonObject("diagnostics").get("zoneSealedSimulationTick").getAsLong();
            var restore = zoneBasis(stage, new ZoneSeal(revision, ticks), epoch);
            restore.addProperty("zoneRetainColumns", true);
            zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED", restore, 45000);
        }
        try {
            if (stagingTarget) zoneNative(preview.target(), "zoneResumeTarget", "ZONE_TARGET_ACTIVE",
                zoneBasis(stage, new ZoneSeal(-1, -1), epoch), 20000);
        } finally {
            resumeZoneSource(true);
            if (committed) publishZoneMembership(preview, columnStore.registration(stage.id()));
        }
    }

    private JsonObject zonePlayerLocation(String instance, boolean safe) throws Exception {
        return zonePlayerLocation(instance, safe, null);
    }

    private JsonObject zonePlayerLocation(String instance, boolean safe, ZoneBounds proposed) throws Exception {
        JsonObject query = new JsonObject();
        query.addProperty("zoneFindSafe", safe);
        if (proposed != null) query.add("zoneColumns", proposed.jsonColumns());
        return zoneNative(instance, "zonePlayerLocation", "ZONE_PLAYER_ACK", query, 10000).getAsJsonObject("zoneResponse");
    }

    private void publishZoneMembership(ZonePreview previous, JsonObject registration) throws IOException {
        var bounds = ZoneBounds.registered(registration);
        long epoch = registration.get("scopeEpoch").getAsLong();
        var handoff = zonePlayers.handoff();
        var authority = handoff.authority();
        zonePlayers = new ZonePlayers(zonePlayers.id(), handoff, bounds);
        zonePreview = new ZonePreview(previous.target(), previous.scope(), epoch, previous.world(), "ZONE_ACTIVE");
        zoneBorderRevision++;
        logicSurface.layout(bounds, authority.playerEpoch, !ZoneProtocol.MAIN.equals(authority.scope));
        storage().bind(handoff, previous.scope());
        zoneViewPlayerEpoch = authority.playerEpoch;
        showZoneBorder(new ZoneStaging(previous.scope().substring(5), registration.get("minChunkX").getAsInt(),
            registration.get("minChunkZ").getAsInt()), "ACTIVE");
    }

    private void nativeBorder(ZoneStaging stage, String state) throws Exception {
        JsonObject args = new JsonObject();
        args.addProperty("zoneBorderMode", zoneBorderMode);
        args.addProperty("zoneBorderPhase", state);
        if (stage != null) {
            args.addProperty("x", stage.x());
            args.addProperty("z", stage.z());
            var registration = columnStore.registration(stage.id());
            if (registration != null && registration.has("columns")) args.add("zoneColumns", registration.get("columns"));
        }
        zoneNative(active, "zoneBorderState", "ZONE_BORDER_UPDATED", args, 10000);
        if (logicSurface.active && "ACTIVE".equals(state)) {
            zoneBorderRevision++;
            logicSurface.refresh();
        }
    }

    private void showZoneBorder(ZoneStaging stage, String state) {
        try { nativeBorder(stage, state); }
        catch (Exception failure) { NexusLog.WARNING.log("时区参考线更新失败 " + failure); }
    }

    private String changeZoneBorder(JsonObject arguments) throws Exception {
        if (arguments.has("mode")) {
            String requested = arguments.get("mode").getAsString();
            if (!Set.of("on", "off", "auto").contains(requested)) throw new IOException("边界显示模式应为 on、off 或 auto");
            String previous = zoneBorderMode;
            zoneBorderMode = requested;
            try {
                for (JsonElement value : columnStore.query("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
                    var registration = value.getAsJsonObject();
                    String state = registration.get("state").getAsString();
                    if (state.equals("ARCHIVED")) continue;
                    nativeBorder(new ZoneStaging(registration.get("zoneId").getAsString(),
                        registration.get("minChunkX").getAsInt(), registration.get("minChunkZ").getAsInt()), state);
                    break;
                }
            } catch (Exception failure) {
                zoneBorderMode = previous;
                throw failure;
            }
        }
        return "时区边界显示为 " + zoneBorderMode + "。";
    }

    private void evacuateZone(UUID player, UUID request) throws Exception {
        JsonObject query = new JsonObject();
        query.addProperty("playerUuid", player.toString());
        JsonElement live = worldService.callZone("zonePlayerStatus", query, UUID.randomUUID());
        if (!live.isJsonObject()) throw new IOException("当前玩家没有待撤离的时区写权");
        var grant = live.getAsJsonObject();
        var nativeMain = new ZoneResidentPlayer(active, ZoneProtocol.MAIN);
        String scope = grant.get("ownerScope").getAsString();
        UUID evacuation = request;
        if (ZoneProtocol.MAIN.equals(scope)) {
            if (!grant.get("phase").getAsString().equals("RECOVERING") || !grant.get("sourceScopeEpoch").isJsonNull())
                throw new IOException("当前玩家不在待撤离的故障时区");
            evacuation = UUID.fromString(grant.get("crossingId").getAsString());
        } else {
            var registration = columnStore.registration(scope.substring(5));
            if (registration == null || !registration.get("state").getAsString().equals("DEGRADED"))
                throw new IOException("仅故障降级后的时区可执行紧急撤离");
            long epoch = grant.get("playerEpoch").getAsLong();
            nativeMain.nativePlayer("zonePlayerCheckEvacuation", evacuation, epoch);
            JsonObject transaction = query.deepCopy();
            transaction.addProperty("playerEpoch", epoch);
            transaction.addProperty("crossingId", evacuation.toString());
            grant = columnStore.write("zoneEvacuate", transaction, evacuation);
        }
        long epoch = grant.get("playerEpoch").getAsLong();
        nativeMain.nativePlayer("zonePlayerEvacuate", evacuation, epoch);
        query.addProperty("playerEpoch", epoch);
        query.addProperty("step", "finishEvacuation");
        query.addProperty("crossingId", evacuation.toString());
        columnStore.write("zonePlayerStep", query, UUID.nameUUIDFromBytes((evacuation + ":finishEvacuation").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        NexusLog.WARNING.log("故障时区玩家已撤离 crossingId=" + evacuation + " playerEpoch=" + epoch);
    }

    private void unlockZone(JsonObject arguments, UUID request) throws Exception {
        var preview = zonePreview;
        var players = zonePlayers;
        if (preview == null || players == null || !preview.action().equals("ZONE_ACTIVE") || !alive(preview.target()))
            throw new IOException("释放时区前，两侧原生世界都必须就绪");
        String id = preview.scope().substring(5);
        var registration = columnStore.registration(id);
        if (registration == null || !registration.get("state").getAsString().equals("ACTIVE"))
            throw new IOException("时区当前无法释放");
        var authority = players.handoff().authority();
        if (authority == null || authority.phase != ZoneProtocol.Phase.READY || nativeDeliveryPending())
            throw new IOException("当前玩家越界尚未收到原生输入确认");
        boolean specialOwns = !ZoneProtocol.MAIN.equals(authority.scope);
        boolean last = players.bounds().columns().size() == 1;
        var location = zonePlayerLocation(specialOwns ? preview.target() : active, false);
        var playerColumn = ChunkKey.at(location.get("x").getAsDouble(), location.get("z").getAsDouble());
        ChunkKey column;
        if (arguments.has("chunkX")) column = new ChunkKey(arguments.get("chunkX").getAsInt(), arguments.get("chunkZ").getAsInt());
        else if (players.bounds().columns().contains(playerColumn)) column = playerColumn;
        else if (last) column = players.bounds().columns().iterator().next();
        else throw new IOException("当前时区包含多个区块列。请站在要释放的列内，或执行 /epoch_nexus zone unlock <chunkX> <chunkZ>。");
        if (!players.bounds().columns().contains(column)) throw new IOException("指定坐标没有当前活跃的时区");
        int x = column.x, z = column.z;
        JsonObject grant = new JsonObject();
        grant.addProperty("zoneId", id);
        grant.addProperty("scopeEpoch", preview.epoch());
        columnStore.write("zoneBeginUnlock", grant.deepCopy(), request);
        if (last) closeZonePresentation();
        var stage = new ZoneStaging(id, x, z);
        showZoneBorder(stage, "UNLOCKING");
        ZoneSeal sealedTarget = null;
        try {
            var main = new ZoneResidentPlayer(active, ZoneProtocol.MAIN);
            if (specialOwns && (last || playerColumn.equals(column))) {
                var old = new ZoneResidentPlayer(preview.target(), preview.scope());
                old.administrativeLanding = zonePlayerLocation(preview.target(), true).getAsJsonObject("safe");
                players.handoff().cross(zonePlayerEndpoint(old.instance, old.scope, old, "UNLOCKING"),
                    zonePlayerEndpoint(active, ZoneProtocol.MAIN, main), request, authority.lastInputSeq, null);
                authority = players.handoff().finishUnlockReturn(request, preview.scope()).authority();
                if (!last) main.nativePlayer("zonePlayerResumeAfterColumn", request, authority.playerEpoch);
            }
            if (last) main.nativePlayer("zonePlayerReleaseAfterUnlock", request, authority.playerEpoch);
            JsonObject target = grant.deepCopy();
            target.addProperty("zoneScope", preview.scope());
            target.addProperty("x", x);
            target.addProperty("z", z);
            var sealed = zoneNative(preview.target(), "zoneSealTarget", "ZONE_TARGET_SEALED", target, 45000).getAsJsonObject("diagnostics");
            var seal = new ZoneSeal(sealed.get("zonePreparedRevision").getAsLong(), sealed.get("zoneSealedSimulationTick").getAsLong());
            sealedTarget = seal;
            zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
            var basis = zoneBasis(stage, seal, preview.epoch());
            zoneNative(active, "zoneVerifyMerge", "ZONE_MERGE_VERIFIED", basis.deepCopy(), 45000);
            if (!last) {
                basis.addProperty("chunkX", x);
                basis.addProperty("chunkZ", z);
                basis.add("profileFingerprint", registration.get("profileFingerprint"));
            }
            columnStore.write(last ? "zoneArchive" : "zoneRemoveColumn", basis, UUID.randomUUID());
            var finalBasis = zoneBasis(stage, seal, Math.addExact(preview.epoch(), 1));
            finalBasis.addProperty("zoneRetainColumns", !last);
            try { zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED", finalBasis.deepCopy(), 45000); }
            catch (IOException retry) { zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED", finalBasis, 45000); }
            if (!last) {
                zoneNative(preview.target(), "zoneResumeTarget", "ZONE_TARGET_ACTIVE", finalBasis.deepCopy(), 20000);
                resumeZoneSource(true);
                publishZoneMembership(preview, columnStore.registration(id));
                NexusLog.INFO.log("时区已释放区块列 " + column + "，保留常驻实例 " + preview.target());
                return;
            }
            resumeZoneSource(false);
            try { parkZone(preview.target(), preview.scope()); }
            finally { releasePeer(); }
            showZoneBorder(null, "ARCHIVED");
            NexusLog.INFO.log("时区释放后归档 " + id + " revision=" + seal.revision());
        } catch (Exception failure) {
            try { rollbackZone(stage, last ? sealedTarget : null, true); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void bindZoneEnvironment(String id, long epoch) throws IOException {
        JsonObject environment = new JsonObject();
        environment.addProperty("session", sessionId);
        environment.addProperty("zoneId", id);
        environment.addProperty("scopeEpoch", epoch);
        columnStore.write("zoneBindPreview", environment, UUID.randomUUID());
    }

    private static JsonObject zoneBasis(ZoneStaging stage, ZoneSeal seal, long epoch) {
        JsonObject basis = new JsonObject();
        basis.addProperty("zoneId", stage.id());
        basis.addProperty("zoneScope", "zone:" + stage.id());
        basis.addProperty("scopeEpoch", epoch);
        basis.addProperty("zoneRevision", seal.revision());
        basis.addProperty("expectedRevision", seal.revision());
        basis.addProperty("zoneSimulationTick", seal.simulationTick());
        basis.addProperty("x", stage.x());
        basis.addProperty("z", stage.z());
        return basis;
    }

    private final class ZoneResidentPlayer implements ZonePlayerHandoff.PreparedPlayer {
        private final String instance, scope;
        private JsonObject administrativeLanding, startBeforePromotion;
        // Both endpoints are private to this crossing. Only a successful rollback notifies its source.
        private ZoneResidentPlayer switchSource;
        private String switchFailure;
        ZoneResidentPlayer(String instance, String scope) {
            this.instance = instance;
            this.scope = scope;
        }
        private JsonObject nativePlayer(String action, UUID crossing, long playerEpoch) throws Exception {
            return nativePlayer(action, crossing, playerEpoch, -1);
        }
        private JsonObject nativePlayer(String action, UUID crossing, long playerEpoch, long finalInput) throws Exception {
            JsonObject args = new JsonObject();
            args.addProperty("zoneScope", scope);
            if (crossing != null) args.addProperty("zoneCrossing", crossing.toString());
            if (action.equals("zonePlayerFence") && administrativeLanding != null) args.add("zoneLanding", administrativeLanding);
            if (action.equals("zonePlayerResume") && switchFailure != null) args.addProperty("zoneSwitchFailure", switchFailure);
            args.addProperty("zonePlayerEpoch", playerEpoch);
            args.addProperty("zoneFinalInput", finalInput);
            if (crossing != null && ZoneLocalSession.priorityPlayerCommand(action)) {
                var reply = playerControl(instance, crossing, action, args);
                if (reply != null) return reply;
            }
            long timeout = switch (action) {
                case "zonePlayerFence", "zonePlayerPrepare", "zonePlayerDemote", "zonePlayerPromote", "zonePlayerCancel",
                     "zonePlayerResume", "zonePlayerReady", "zonePlayerRestore", "zonePlayerSettle", "zonePlayerRelinquish" -> PLAYER_COMMAND_TIMEOUT_MS;
                default -> 20000;
            };
            return zoneNative(instance, action, "ZONE_PLAYER_ACK", args, timeout).getAsJsonObject("zoneResponse");
        }
        @Override public JsonObject fence(UUID crossing, long input) throws Exception {
            return nativePlayer("zonePlayerFence", crossing, 0, input);
        }
        @Override public void prepare(UUID crossing, JsonObject snapshot) throws Exception {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PLAYER_COMMAND_TIMEOUT_MS);
            while (true) {
                JsonObject reply;
                try {
                    reply = nativePlayer("zonePlayerPrepare", crossing, 0);
                } catch (ZonePlayerSwitch.Blocked blocked) {
                    if (switchSource != null) switchSource.switchFailure = "collision";
                    throw blocked;
                }
                if (reply == null || !reply.has("terrainPending")) return;
                if (!HandoffAuthorization.inPlace(snapshot, crossing) || System.nanoTime() >= until) {
                    if (switchSource != null) switchSource.switchFailure = "terrain";
                    throw new IOException("目标玩家落点的地形详情未就绪");
                }
                // Only the coordinator waits. Both servers continue publishing native terrain.
                Thread.sleep(25);
            }
        }
        @Override public void demote(UUID crossing) throws Exception {
            nativePlayer("zonePlayerDemote", crossing, 0);
        }
        @Override public void promote(UUID crossing, long playerEpoch, JsonObject snapshot) throws Exception {
            if (startBeforePromotion != null) {
                zoneNative(instance, "zoneStartTarget", "ZONE_TARGET_ACTIVE", startBeforePromotion, 20000);
                startBeforePromotion = null;
            }
            nativePlayer("zonePlayerPromote", crossing, playerEpoch);
        }
        @Override public void cancelPreparation(UUID crossing) throws Exception {
            nativePlayer("zonePlayerCancel", crossing, 0);
        }
        @Override public void resumeFencedSource(UUID crossing, long playerEpoch) throws Exception {
            nativePlayer("zonePlayerResume", crossing, playerEpoch);
        }
        @Override public ZonePreparedHandoff.SourceSealed seal(ZonePreparedHandoff.Ticket ticket, long finalInput) throws Exception {
            return ZonePreparedHandoff.SourceSealed.read(control(ticket.source(), ticket, ZoneHandoffControl.Action.SEAL,
                AtomicFiles.objectOf("finalInputSeq", finalInput)).get());
        }
        @Override public ZonePreparedHandoff.TargetPrepared validate(ZonePreparedHandoff.SourceSealed seal) throws Exception {
            var ticket = seal.ticket();
            return ZonePreparedHandoff.TargetPrepared.read(control(ticket.target(), ticket, ZoneHandoffControl.Action.PREPARE,
                AtomicFiles.objectOf("seal", seal.json())).get());
        }
        @Override public CompletableFuture<Void> demotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) {
            return control(ticket.source(), ticket, ZoneHandoffControl.Action.DEMOTE, AtomicFiles.objectOf("receipt", receipt.json()))
                .thenAccept(reply -> {});
        }
        @Override public void promotePrepared(ZonePreparedHandoff.Ticket ticket, ZonePreparedHandoff.Receipt receipt) throws Exception {
            control(ticket.target(), ticket, ZoneHandoffControl.Action.PROMOTE, AtomicFiles.objectOf("receipt", receipt.json())).get();
        }
    }

    private ZonePlayerHandoff.Endpoint zonePlayerEndpoint(String instance, String scope, ZoneResidentPlayer player) throws IOException {
        return zonePlayerEndpoint(instance, scope, player, "ACTIVE");
    }

    private ZonePlayerHandoff.Endpoint zonePlayerEndpoint(String instance, String scope, ZoneResidentPlayer player, String state) throws IOException {
        return new ZonePlayerHandoff.Endpoint(scope, storage().epoch(instance, scope, state), player);
    }

    private void bindZonePlayers(ZonePreview preview, ZoneStaging stage, ZoneSeal seal, JsonObject authorization) throws Exception {
        var nativeMain = new ZoneResidentPlayer(active, "main");
        JsonObject snapshot = nativeMain.nativePlayer("zonePlayerSnapshot", null, 0);
        if (snapshot == null) throw new IOException("主区没有返回原生玩家快照");
        UUID player = UUID.fromString(snapshot.get("playerUuid").getAsString());
        JsonObject safePosition = snapshot.remove("zoneSafeMainPosition").getAsJsonObject();
        var handoff = storage().player(player);
        var main = zonePlayerEndpoint(active, "main", nativeMain);
        handoff.start(main, snapshot, safePosition);
        var bounds = ZoneBounds.registered(columnStore.registration(stage.id()));
        if (bounds.owns(snapshot.get("x").getAsDouble(), snapshot.get("z").getAsDouble())) {
            nativeMain.administrativeLanding = new JsonObject();
            for (String field : List.of("x", "y", "z")) nativeMain.administrativeLanding.add(field, snapshot.get(field));
            var nativeSpecial = new ZoneResidentPlayer(preview.target(), preview.scope());
            nativeSpecial.startBeforePromotion = authorization.deepCopy();
            var special = zonePlayerEndpoint(preview.target(), preview.scope(), nativeSpecial, "ACTIVATING");
            var grant = handoff.crossInitial(main, special, seal.revision(), safePosition);
            foregroundWait = foregroundWait(grant.authority().crossingId, grant.authority().playerEpoch, main.scope(), special.scope(), safePosition);
        } else {
            columnStore.write("zoneArmActivation", authorization.deepCopy(), UUID.randomUUID());
            zoneNative(preview.target(), "zoneStartTarget", "ZONE_TARGET_ACTIVE", authorization.deepCopy(), 20000);
        }
        openZoneControllers(preview, stage, player, handoff, bounds, authorization.get("scopeEpoch").getAsLong());
    }

    private void openZoneControllers(ZonePreview preview, ZoneStaging stage, UUID player, ZonePlayerHandoff handoff,
                                     ZoneBounds bounds, long epoch) throws Exception {
        bindZoneEnvironment(stage.id(), epoch);
        zonePlayers = new ZonePlayers(player, handoff, bounds);
        zoneMotionCursor = zoneNativeReady = null;
        storage().bind(handoff, preview.scope());
        var authority = handoff.authority();
        zoneViewPlayerEpoch = authority.playerEpoch;
        logicSurface.layout(bounds, authority.playerEpoch, !ZoneProtocol.MAIN.equals(authority.scope));
        zoneBorderRevision = Math.max(zoneBorderRevision + 1, epoch);
        publishZoneLayout();
    }

    private void reopenResidentZone(JsonObject registration, String selector) throws Exception {
        String state = registration.get("state").getAsString(), id = registration.get("zoneId").getAsString();
        var stage = registeredStage(registration);
        if (state.equals("CREATING")) {
            rollbackZone(stage, null, false);
            createZone(selector, stage.x(), stage.z());
            return;
        }
        if (!state.equals("DEGRADED")) {
            rollbackZone(stage, null, false);
            registration = columnStore.registration(id);
        } else showZoneBorder(stage, "DEGRADED");
        reopenDegradedZone(stage, registration);
    }

    private void reopenDegradedZone(ZoneStaging stage, JsonObject registration) throws Exception {
        preflight(registration.get("targetInstanceId").getAsString(), "zone:" + stage.id(), false);
        long oldEpoch = registration.get("scopeEpoch").getAsLong();
        try {
            bindZoneEnvironment(stage.id(), oldEpoch);
            prepareZonePreview(stage.id());
            var preview = zonePreview;
            JsonObject at = new JsonObject();
            at.addProperty("x", stage.x());
            at.addProperty("z", stage.z());
            long revision = worldService.callZone("revision", at, UUID.randomUUID()).getAsLong();
            var seal = new ZoneSeal(revision, -1);
            var basis = zoneBasis(stage, seal, oldEpoch);
            zoneNative(preview.target(), "zoneStageTarget", "ZONE_TARGET_STAGED", basis.deepCopy(), 45000);
            zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
            basis.add("profileFingerprint", registration.get("profileFingerprint"));
            columnStore.write("zoneReopen", basis, UUID.randomUUID());
            long epoch = Math.addExact(oldEpoch, 1);
            var targetBasis = zoneBasis(stage, seal, epoch);
            zoneNative(preview.target(), "zoneStartTarget", "ZONE_TARGET_ACTIVE", targetBasis, 20000);
            remountResidentPlayer(preview, stage, epoch);
            resumeZoneSource(true);
            zonePreview = new ZonePreview(preview.target(), preview.scope(), epoch, preview.world(), "ZONE_ACTIVE");
            logicSurface.activate();
            showZoneBorder(stage, "ACTIVE");
            NexusLog.INFO.log("时区已按登记实例重开 " + stage.id() + " scopeEpoch=" + epoch);
        } catch (Exception failure) {
            try { rollbackZone(stage, null, true); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void remountResidentPlayer(ZonePreview preview, ZoneStaging stage, long epoch) throws Exception {
        var nativeMain = new ZoneResidentPlayer(active, ZoneProtocol.MAIN);
        var identity = nativeMain.nativePlayer("zonePlayerIdentity", null, 0);
        UUID player = UUID.fromString(identity.get("playerUuid").getAsString());
        JsonObject query = new JsonObject();
        query.addProperty("playerUuid", player.toString());
        JsonElement saved = worldService.callZone("zonePlayerStatus", query, UUID.randomUUID());
        JsonObject grant = saved.isJsonObject() ? saved.getAsJsonObject() : null;
        var handoff = storage().player(player);
        if (grant == null || ZoneProtocol.MAIN.equals(grant.get("ownerScope").getAsString())
                && grant.get("phase").getAsString().equals("READY")) {
            var snapshot = nativeMain.nativePlayer("zonePlayerSnapshot", null, 0);
            var safe = snapshot.remove("zoneSafeMainPosition").getAsJsonObject();
            handoff.start(zonePlayerEndpoint(active, ZoneProtocol.MAIN, nativeMain), snapshot, safe);
        } else {
            String phase = grant.get("phase").getAsString(), scope = grant.get("ownerScope").getAsString();
            long oldPlayerEpoch = grant.get("playerEpoch").getAsLong();
            if (phase.equals("FENCED") || phase.equals("PREPARED")) {
                var abort = query.deepCopy();
                abort.addProperty("playerEpoch", oldPlayerEpoch);
                abort.add("crossingId", grant.get("crossingId"));
                abort.addProperty("step", "abort");
                columnStore.write("zonePlayerStep", abort, UUID.randomUUID());
            }
            ZoneResidentPlayer owner;
            if (ZoneProtocol.MAIN.equals(scope)) owner = nativeMain;
            else if (scope.equals(preview.scope())) owner = new ZoneResidentPlayer(preview.target(), scope);
            else throw new IOException("玩家写权属于另一个时区");
            var endpoint = zonePlayerEndpoint(owner.instance, scope, owner);
            query.addProperty("targetScopeEpoch", endpoint.scopeEpoch());
            query.addProperty("playerEpoch", oldPlayerEpoch);
            UUID crossing = UUID.randomUUID();
            query.addProperty("crossingId", crossing.toString());
            columnStore.write("zoneRemountPlayer", query, crossing);
            handoff.recover(endpoint);
        }
        var bounds = ZoneBounds.registered(columnStore.registration(stage.id()));
        openZoneControllers(preview, stage, player, handoff, bounds, epoch);
    }

    private String specialScope() {
        return nativeBox != null ? nativeBox.scope() : zonePreview.scope();
    }

    private ZoneResidentPlayer zoneResident(String scope) throws IOException {
        if (nativeBox != null && nativeBox.scope().equals(scope)) return nativeBox.resident(scope);
        if (ZoneProtocol.MAIN.equals(scope)) return new ZoneResidentPlayer(active, scope);
        if (zonePreview != null && zonePreview.scope().equals(scope)) return new ZoneResidentPlayer(zonePreview.target(), scope);
        throw new IOException("玩家写权不属于当前常驻双域");
    }

    private void pumpZoneMotion() throws Exception {
        if (zonePlayers == null || nativeBox == null && (zonePreview == null || !zonePreview.action().equals("ZONE_ACTIVE"))) return;
        ZonePlayerHandoff handoff = zonePlayers.handoff();
        if (playerRetryAt != 0 && System.nanoTime() < playerRetryAt) return;
        if (zoneNativeReady != null && !deliverNativeReady(handoff, zoneNativeReady)) return;

        boolean interrupted = handoff.authority() == null;
        if (interrupted) {
            try {
                handoff.retryInterrupted();
                playerDelivered();
            } catch (Exception failed) {
                retryPlayer(failed);
                return;
            }
        }
        var authority = handoff.authority();
        if (authority == null) return;
        if (interrupted && foregroundWait != null) {
            var arrival = foregroundWait.arrival();
            if (arrival.crossing().equals(authority.crossingId) && arrival.epoch() == authority.playerEpoch) {
                // A delayed promotion must get a full focus interval after its views are published.
                bindZonePlayerViews(handoff, authority.playerEpoch);
                if (!arrival.focused()) foregroundWait = new ForegroundWait(arrival, System.nanoTime() + FOREGROUND_TIMEOUT_NS, 0);
            } else {
                foregroundWait = null;
                fastResume = null;
            }
        }
        if (resolveExpiredForeground(handoff)) return;
        bindZonePlayerViews(handoff, authority.playerEpoch);
        var box=nativeBox;
        // Saving waits for the current handoff to reach READY. Let recovery and
        // pending delivery progress before pausing new motion.
        if (box!=null && box.memory.saving() && authority.phase==ZoneProtocol.Phase.READY && !nativeDeliveryPending()) return;
        var source = zoneResident(authority.scope);
        String motionChannel = motionChannel();
        if (motionChannel == null) return;
        long afterInput = authority.lastInputSeq;
        if (zoneMotionCursor != null && zoneMotionCursor.epoch == authority.playerEpoch)
            afterInput = Math.max(afterInput, zoneMotionCursor.input);
        collectWarm();
        ControlEvent control = nextMotion(source.instance, authority.playerEpoch, afterInput);
        JsonElement result;
        if (control == null) {
            var prediction = warmEvent.getAndSet(null);
            if (prediction != null && authority.phase == ZoneProtocol.Phase.READY && prediction.instance().equals(source.instance))
                prepareWarm(source, prediction, authority);
            // Push wakes the coordinator immediately. Retain a low-rate fallback for a lost or saturated control stream.
            long now = System.nanoTime();
            if (now < nextMotionPoll && handoffAvailable()) return;
            nextMotionPoll = now + TimeUnit.MILLISECONDS.toNanos(50);
            JsonObject query = mailbox(source.instance, motionChannel);
            query.addProperty("afterEpoch", authority.playerEpoch);
            query.addProperty("afterInput", afterInput);
            result = worldService.callZone("zoneMotionAfter", query, UUID.randomUUID());
        } else result = control.message().body();
        if (!result.isJsonObject()) return;
        ZoneMotionSignal signal = ZoneMotionSignal.read(result.getAsJsonObject());
        if (signal.epoch != authority.playerEpoch || !signal.scope.equals(authority.scope) || !signal.player.equals(zonePlayers.id())) return;
        if (signal.kind == ZoneMotionSignal.Kind.INPUT_ACK) {
            if (!signal.crossing.equals(authority.crossingId) || signal.input <= authority.lastInputSeq) return;
            // Preserve the receipt across an ambiguous journal reply. Do not resolve by focus after input was admitted.
            zoneMotionCursor = zoneNativeReady = signal;
            try {
                handoff.acknowledgeNativeInput(signal.scope, signal.epoch, signal.input);
            } catch (IOException failed) {
                retryPlayer(failed);
            }
            // Even after a successful ACK, deliver READY on the next pump.
            // Native delivery can resume the player's remaining movement.
            return;
        }
        if (authority.phase != ZoneProtocol.Phase.READY) return;
        if (signal.inPlace()) {
            if (box == null || !zonePlayers.bounds().isBlockBox() || signal.input <= afterInput) return;
        } else {
            var sweep = ZoneMotionSignal.sweep(signal.crossing, signal.player, signal.scope, signal.epoch, signal.input,
                zonePlayers.bounds(), signal.from, signal.through);
            if (sweep == null || !sweep.landing.json().equals(signal.landing.json())) throw new IOException("主机无法重放原生边界交点");
        }
        try (var hold = box == null ? null : box.memory.terrain.handoff()) {
            zoneMotionCursor = signal;
            state.prewarmLanding(signal.landing);
            boolean fromMain = ZoneProtocol.MAIN.equals(signal.scope);
            var destination = zoneResident(fromMain ? specialScope() : ZoneProtocol.MAIN);
            if (signal.inPlace()) destination.switchSource = source;
            JsonObject from = signal.from.json();
            from.addProperty("dimension", "minecraft:overworld");
            JsonObject safe = fromMain && nativeBox == null ? from : null;
            String eventName = signal.inPlace() ? "手动切换玩家" : "原生越界意图";
            NexusLog.DEBUG.log(eventName + " crossingId=" + signal.crossing + " playerEpoch=" + signal.epoch + " inputSeq=" + signal.input);
            var offer = warmed;
            warmed = warming = null;
            warmEvent.set(null);
            var ticket = offer == null ? null : offer.ticket();
            boolean hot = !signal.inPlace() && ticket != null && offer.expires() >= System.nanoTime() && ticket.crossing().equals(signal.crossing)
                && ticket.playerEpoch() == signal.epoch && ticket.borderRevision() == zoneBorderRevision
                && (box == null || ticket.borderRevision() == box.memory.terrain.current().layoutRevision()) && handoffAvailable();
            recordStage(ZoneTelemetry.Event.CROSS_DETECTED, signal.crossing, source.instance, destination.instance, signal.epoch, signal.input,
                control == null ? ZoneTelemetry.Clock.coordinatorReceipt() : control.receipt(), hot ? "BOUNDARY_PREDICTION" : null);
            handoff.observe((event, id, epoch, input) -> recordStage(event, id, source.instance, destination.instance,
                epoch, input, ZoneTelemetry.Clock.coordinatorReceipt(), hot ? "BOUNDARY_PREDICTION" : null));
            foregroundWait = foregroundWait(signal.crossing, Math.addExact(signal.epoch, 1), source.scope, destination.scope, from);
            ZonePlayerHandoff.Grant grant;
            if (hot) {
                var sourceEndpoint = new ZonePlayerHandoff.Endpoint(source.scope, ticket.source().scopeEpoch(), source);
                var targetEndpoint = new ZonePlayerHandoff.Endpoint(destination.scope, ticket.target().scopeEpoch(), destination);
                grant = handoff.crossPrepared(sourceEndpoint, targetEndpoint, ticket, signal.input, safe,
                    resultReceipt -> recordCommit(ticket, signal.input, resultReceipt));
            } else {
                try {
                    grant = handoff.cross(zonePlayerEndpoint(source.instance, source.scope, source),
                        zonePlayerEndpoint(destination.instance, destination.scope, destination), signal.crossing, signal.input, safe);
                } catch (Exception failed) {
                    if (signal.inPlace()) {
                        NexusLog.WARNING.log(eventName + "未完成 crossingId=" + signal.crossing + " playerEpoch=" + signal.epoch
                            + " from=" + signal.scope + " to=" + destination.scope + " foot=" + signal.from.json() + " " + failed);
                        var current = handoff.authority();
                        if (current != null && current.playerEpoch == signal.epoch && current.phase == ZoneProtocol.Phase.READY)
                            foregroundWait = null;
                    }
                    throw failed;
                }
            }
            if (fastResume == null)
                recordStage(ZoneTelemetry.Event.TARGET_APPLIED, signal.crossing, source.instance, destination.instance,
                    grant.authority().playerEpoch, signal.input, ZoneTelemetry.Clock.coordinatorReceipt(), null);
            bindZonePlayerViews(handoff, grant.authority().playerEpoch);
            foregroundWait = foregroundWait(signal.crossing, grant.authority().playerEpoch, source.scope, destination.scope, from);
            NexusLog.INFO.log("原生玩家写权已提交 crossingId=" + signal.crossing + " playerEpoch=" + grant.authority().playerEpoch);
        }
    }

    /** A scheduled retry stops this pump. Successful delivery lets it continue immediately. */
    private boolean deliverNativeReady(ZonePlayerHandoff handoff, ZoneMotionSignal ready) throws Exception {
        if (handoff.authority().phase != ZoneProtocol.Phase.READY) {
            try {
                handoff.acknowledgeNativeInput(ready.scope, ready.epoch, ready.input);
            } catch (IOException failed) {
                retryPlayer(failed);
                return false;
            }
        }

        var fast = fastResume;
        boolean applied = false;
        if (fast != null && fast.crossing().equals(ready.crossing)) {
            try {
                control(fast.target(), fast, ZoneHandoffControl.Action.READY,
                    AtomicFiles.objectOf("inputSeq", ready.input, "epoch", ready.epoch)).get();
                applied = true;
            } catch (ExecutionException unavailable) {
                platform.bridge().diagnostics.put("zonePreparedReadyFallback", unavailable.getCause().toString());
            }
        }
        try {
            if (!applied) zoneResident(ready.scope).nativePlayer("zonePlayerReady", ready.crossing, ready.epoch, ready.input);
        } catch (NativeReplyPending late) {
            // The durable input ACK already owns this epoch. Reissue READY without revoking terrain authority.
            retryPlayer(late);
            return false;
        } catch (Exception failed) {
            try { disconnectPlayer("原生玩家回执失败 " + failed); }
            catch (Exception recovery) { failed.addSuppressed(recovery); }
            throw failed;
        }

        recordStage(ZoneTelemetry.Event.INPUT_APPLIED, ready.crossing,
            fast == null ? null : fast.source().instance(), zoneResident(ready.scope).instance, ready.epoch, ready.input,
            ZoneTelemetry.Clock.coordinatorReceipt(), null);
        NexusLog.INFO.log("时区首条真实输入已确认 crossingId=" + ready.crossing + " playerEpoch=" + ready.epoch + " inputSeq=" + ready.input);
        playerDelivered();
        zoneNativeReady = null;
        fastResume = null;
        foregroundWait = null;
        return true;
    }

    private static ForegroundWait foregroundWait(UUID crossing, long epoch, String source, String target, JsonObject from) {
        return new ForegroundWait(new ZoneArrival(crossing, epoch, source, target, from), System.nanoTime() + FOREGROUND_TIMEOUT_NS, 0);
    }

    private boolean nativeDeliveryPending() { return foregroundWait != null || zoneNativeReady != null; }

    private void retryPlayer(Exception failed) throws Exception {
        long now = System.nanoTime();
        if (playerRetryUntil == 0) playerRetryUntil = now + TimeUnit.SECONDS.toNanos(10);
        if (online() && now < playerRetryUntil) {
            playerRetryAt = now + TimeUnit.MILLISECONDS.toNanos(100);
            platform.bridge().diagnostics.put("zoneNativeReadyPending", failed.toString());
            return;
        }
        try { disconnectPlayer("原生玩家交接恢复失败 " + failed); }
        catch (Exception recovery) { failed.addSuppressed(recovery); }
        throw failed;
    }

    private void playerDelivered() {
        if (playerRetryUntil == 0) return;
        playerRetryAt = playerRetryUntil = 0;
        platform.bridge().diagnostics.remove("zoneNativeReadyPending");
    }

    private void disconnectPlayer(String reason) throws Exception {
        if (nativeBox == null) disconnect(false, reason);
        else nativeBox.disconnect(false,reason);
    }

    private final ZoneArrival.Delivery delivery = new ZoneArrival.Delivery() {
        @Override public void publish(ZoneProtocol.PlayerAuthority authority) throws IOException {
            bindZonePlayerViews(zonePlayers.handoff(), authority.playerEpoch);
        }

        @Override public void release(String scope, UUID crossing, long epoch) throws Exception {
            if (nativeBox != null) zoneResident(scope).nativePlayer("zonePlayerRelinquish", crossing, epoch);
        }

        @Override public void apply(String scope, UUID crossing, long epoch, boolean focused) throws Exception {
            zoneResident(scope).nativePlayer(focused ? "zonePlayerSettle" : "zonePlayerRestore", crossing, epoch);
        }
    };

    /** Stop this pump after settlement or while waiting to retry. A superseded arrival can be skipped. */
    private boolean resolveExpiredForeground(ZonePlayerHandoff handoff) throws Exception {
        var waiting = foregroundWait;
        long now = System.nanoTime();
        if (waiting == null || now < waiting.deadline()) return false;
        if (now < waiting.retryAt()) return true;
        var arrival = waiting.arrival();
        boolean toMain = arrival.target().equals(ZoneProtocol.MAIN);
        var focus = state.presentation.probeFocus(state, arrival.epoch(), toMain);
        boolean focused = focus.focused();
        String waitingFor = focus.waitingFor();
        try {
            boolean completed = arrival.complete(handoff, focused, delivery);
            if (completed) {
                String result = arrival.focused() ? "focused" : "restored_source";
                platform.bridge().diagnostics.put("zoneForegroundResolution", result);
                platform.bridge().diagnostics.put("zoneLastForegroundWait", waitingFor);
                NexusLog.INFO.log("前台接续已结算 crossingId=" + arrival.crossing() + " mode=" + result
                    + " playerEpoch=" + arrival.epoch() + " waitingFor=" + waitingFor);
            }
            platform.bridge().diagnostics.remove("zoneForegroundPending");
            foregroundWait = null;
            fastResume = null;
            return completed;
        } catch (Exception failed) {
            // Reissue only the missing native acknowledgement, even if the log already says READY.
            if (online() && now - waiting.deadline() < TimeUnit.SECONDS.toNanos(10)) {
                foregroundWait = new ForegroundWait(arrival, waiting.deadline(), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100));
                platform.bridge().diagnostics.put("zoneForegroundPending", failed.toString());
                return true;
            }
            try { disconnectPlayer("前台接续恢复失败 " + failed); }
            catch (Exception recovery) { failed.addSuppressed(recovery); }
            throw failed;
        }
    }

    private ControlEvent nextMotion(String instance, long epoch, long after) {
        for (ControlEvent event; (event = motionEvents.poll()) != null;) {
            if (!instance.equals(event.instance())) continue;
            var signal = ZoneMotionSignal.read(event.message().body());
            if (event.message().crossing().equals(signal.crossing) && signal.epoch == epoch && signal.input > after) return event;
        }
        return null;
    }

    private void collectWarm() {
        var current = warming;
        if (current == null || !current.ready().isDone()) return;
        warming = null;
        if (!current.ready().isCompletedExceptionally() && current.expires() >= System.nanoTime()) warmed = current;
    }

    private void prepareWarm(ZoneResidentPlayer source, ControlEvent offer, ZoneProtocol.PlayerAuthority authority) {
        if (!handoffAvailable() || warming != null) return;
        try {
            var motion = ZoneMotionSignal.read(offer.message().body().getAsJsonObject("motion"));
            if (!motion.crossing.equals(offer.message().crossing()) || !motion.player.equals(zonePlayers.id())
                || motion.epoch != authority.playerEpoch || !motion.scope.equals(authority.scope)
                || motion.kind != ZoneMotionSignal.Kind.CROSS) return;
            var prediction = ZoneMotionSignal.sweep(motion.crossing, motion.player, motion.scope, motion.epoch,
                motion.input, zonePlayers.bounds(), motion.from, motion.through);
            if (prediction == null || !prediction.landing.json().equals(motion.landing.json())) return;
            state.prewarmLanding(prediction.landing);
            var snapshot = offer.message().body().getAsJsonObject("snapshot");
            var destination = zoneResident(ZoneProtocol.MAIN.equals(source.scope) ? specialScope() : ZoneProtocol.MAIN);
            var from = zonePlayerEndpoint(source.instance, source.scope, source);
            var to = zonePlayerEndpoint(destination.instance, destination.scope, destination);
            var peer = controlPeer;
            if (peer == null || peer.lease() != selected) return;
            UUID sourceProcess = active.equals(source.instance) ? ZoneHandoffControl.PROCESS : peer.process();
            UUID targetProcess = active.equals(destination.instance) ? ZoneHandoffControl.PROCESS : peer.process();
            var ticket = new ZonePreparedHandoff.Ticket(UUID.fromString(sessionId), motion.crossing, motion.player,
                motion.epoch, zoneBorderRevision, new ZonePreparedHandoff.Side(source.instance, sourceProcess, source.scope, from.scopeEpoch()),
                new ZonePreparedHandoff.Side(destination.instance, targetProcess, destination.scope, to.scopeEpoch()),
                ZonePreparedHandoff.hash(snapshot));
            warming = new WarmOffer(ticket, control(ticket.target(), ticket, ZoneHandoffControl.Action.WARM,
                AtomicFiles.objectOf("snapshot", snapshot)), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400));
        } catch (IOException | RuntimeException unavailable) {
            platform.bridge().diagnostics.put("zonePreparedFallback", unavailable.toString());
        }
    }

    private void recordCommit(ZonePreparedHandoff.Ticket ticket, long input, JsonObject receipt) {
        fastResume = ticket;
        if (!Features.DETAILS) return;
        ZoneTelemetry.Clock clock = ZoneTelemetry.Clock.local();
        var timing = receipt.getAsJsonObject("commitTiming");
        if (timing != null) {
            var begin = new ZoneTelemetry.Clock(clock.clockKind(), clock.clockDomain(), timing.get("begin").getAsLong(), clock.qpcFrequency());
            clock = new ZoneTelemetry.Clock(clock.clockKind(), clock.clockDomain(), timing.get("committed").getAsLong(), clock.qpcFrequency());
            recordStage(ZoneTelemetry.Event.COMMIT_BEGIN, ticket.crossing(), ticket.source().instance(), ticket.target().instance(),
                ticket.playerEpoch(), input, begin, "BOUNDARY_PREDICTION");
        }
        recordStage(ZoneTelemetry.Event.COMMITTED, ticket.crossing(), ticket.source().instance(), ticket.target().instance(),
            receipt.get("newEpoch").getAsLong(), input, clock, "BOUNDARY_PREDICTION", timing);
    }

    private void recordStage(ZoneTelemetry.Event event, UUID crossing, String before, String after, long epoch, long input,
                             ZoneTelemetry.Clock clock, String reason) {
        recordStage(event, crossing, before, after, epoch, input, clock, reason, null);
    }

    private void recordStage(ZoneTelemetry.Event event, UUID crossing, String before, String after, long epoch, long input,
                             ZoneTelemetry.Clock clock, String reason, JsonObject timing) {
        if (!Features.DETAILS) return;
        if (event == ZoneTelemetry.Event.COMMITTED && platform.bridge() != null) {
            var sample = timing == null ? new JsonObject() : timing.deepCopy();
            sample.addProperty("committed", clock.qpc());
            sample.addProperty("source", timing == null ? "coordinatorReceipt" : "journal");
            sample.addProperty("crossing", crossing.toString());
            sample.addProperty("playerEpoch", epoch);
            sample.addProperty("input", input);
            sample.addProperty("from", before);
            sample.addProperty("to", after);
            platform.bridge().diagnostics.put("zoneHandoffCommit", sample);
        }
        var timeline = state.timeline();
        if (timeline != null) timeline.record(new ZoneTelemetry.Sample(sessionId, crossing, active, before, after,
            epoch, input, zoneBorderRevision, -1, -1, "handoff", null, event, clock, reason, null));
    }

    private void bindZonePlayerViews(ZonePlayerHandoff handoff, long epoch) throws IOException {
        if (zoneViewPlayerEpoch == epoch) return;
        var authority = handoff.authority();
        if (authority == null || authority.playerEpoch != epoch) return;
        logicSurface.authority(epoch, !ZoneProtocol.MAIN.equals(authority.scope));
        storage().bind(handoff, specialScope());
        zoneViewPlayerEpoch = epoch;
    }

    private void activateStagedZone() throws Exception {
        ZoneStaging stage = zoneStaging;
        ZonePreview preview = zonePreview;
        if (stage == null || preview == null || !preview.action().equals("ZONE_READY") || !alive(preview.target()))
            throw new IOException("当前会话没有就绪的时区观察端");
        var registration = columnStore.registration(stage.id());
        if (registration == null || !registration.get("state").getAsString().equals("CREATING"))
            throw new IOException("时区登记状态已经改变");
        zoneActivationSeal = sealZoneSource(stage, true);
        ZoneSeal seal = zoneActivationSeal;
        JsonObject activate = zoneBasis(stage, seal, preview.epoch());
        zoneNative(preview.target(), "zoneStageTarget", "ZONE_TARGET_STAGED", activate.deepCopy(), 45000);
        activate.add("profileFingerprint", registration.get("profileFingerprint"));
        columnStore.write("zoneActivate", activate, UUID.randomUUID());
        long epoch = Math.addExact(preview.epoch(), 1);
        JsonObject authorized = zoneBasis(stage, seal, epoch);
        zoneNative(active, "zoneInstallMain", "ZONE_MAIN_MIRROR", authorized.deepCopy(), 45000);
        bindZonePlayers(preview, stage, seal, authorized);
        resumeZoneSource(true);
        zonePreview = new ZonePreview(preview.target(), preview.scope(), epoch, preview.world(), "ZONE_ACTIVE");
        logicSurface.activate();
        showZoneBorder(stage, "ACTIVE");
        zoneActivationSeal = null;
        zoneStaging = null;
        NexusLog.INFO.log("双侧原生列写权已接管 " + preview.scope() + " scopeEpoch=" + epoch);
    }

    private void abortStagedZone() throws Exception {
        if (zoneStaging != null) rollbackZone(zoneStaging, zoneActivationSeal, true);
    }

    private static ZoneStaging registeredStage(JsonObject registration) {
        return new ZoneStaging(registration.get("zoneId").getAsString(),
            registration.get("minChunkX").getAsInt(), registration.get("minChunkZ").getAsInt());
    }

    private void rollbackZone(ZoneStaging stage, ZoneSeal activation, boolean park) throws Exception {
        pendingRollback = new ZoneRollback(stage, activation);
        nativePeerReady = false;
        logicSurface.deactivate();
        try {
            recoverZone();
            var peer = zonePreview;
            if (park && peer != null) parkZone(peer.target(), peer.scope());
        } finally {
            releasePeer();
        }
    }

    /** The journal decides recovery even when the final native acknowledgement never arrived. */
    private void recoverZone() throws Exception {
        ZoneRollback rollback = pendingRollback;
        ZoneStaging stage = rollback.stage();
        nextRecovery = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        Exception primary = null;
        JsonObject latest = null;
        try {
            var registration = columnStore.registration(stage.id());
            if (registration != null) {
                String state = registration.get("state").getAsString();
                long epoch = registration.get("scopeEpoch").getAsLong();
                var args = AtomicFiles.objectOf("zoneId", stage.id(), "scopeEpoch", epoch);
                if (Set.of("CREATING", "ACTIVE", "UNLOCKING").contains(state)) {
                    zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
                    if (state.equals("CREATING")) {
                        columnStore.write("zoneAbortCreate", args, UUID.randomUUID());
                    } else if (rollback.activation() != null && same(columnStore.query("zoneScope",
                            AtomicFiles.objectOf("scopeId", "zone:" + stage.id())), "state", "ACTIVATING")) {
                        columnStore.write("zoneCancelActivation", zoneBasis(stage, rollback.activation(), epoch), UUID.randomUUID());
                    } else {
                        columnStore.write("zoneDegrade", args, UUID.randomUUID());
                    }
                }
                latest = columnStore.registration(stage.id());
                if (same(latest, "state", "ARCHIVED") && rollback.activation() != null) {
                    if (state.equals("ARCHIVED"))
                        zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
                    restoreMainAfterDisconnect(false);
                    zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED",
                        zoneBasis(stage, rollback.activation(), latest.get("scopeEpoch").getAsLong()), 45000);
                }
            }
        } catch (Exception failure) {
            primary = failure;
            throw failure;
        } finally {
            try {
                if (!closed) {
                    var registration = columnStore.registration(stage.id());
                    resumeZoneSource(registration != null && !same(registration, "state", "ARCHIVED"));
                }
            } catch (Exception resume) {
                if (primary == null) throw resume;
                primary.addSuppressed(resume);
            }
        }
        if (latest != null && same(latest, "state", "DEGRADED")) {
            restoreMainAfterDisconnect(true);
            showZoneBorder(registeredStage(latest), "DEGRADED");
            NexusLog.WARNING.log("时区已降级 " + stage.id() + " scopeEpoch=" + latest.get("scopeEpoch").getAsLong());
        } else {
            showZoneBorder(null, "ARCHIVED");
        }
        pendingRollback = null;
    }

    private void releasePeer() {
        LoopbackHub.Lease lease;
        synchronized (this) {
            // A command can time out after the native server has stopped
            // polling commands. Its control link still carries save receipts.
            if (draining && !closed) return;
            lease = selected;
            selected = null;
            exitingPeer = null;
            var peer = controlPeer;
            var projection = boxLink;
            boxLink = null;
            if (projection != null) projection.close();
            var environment = environmentLink;
            environmentLink = null;
            if (environment != null) environment.close();
            var capabilities = capabilityLink;
            capabilityLink = null;
            if (capabilities!=null) capabilities.close();
            var mount = mountLink;
            mountLink = null;
            if (mount!=null) mount.close();
            controlPeer = null;
            if (peer != null) peer.link().close();
            hub.revoke();
            warmEvent.set(null);
            motionEvents.clear();
            synchronized (panelRequests) { panelRequests.clear(); }
            controlReplies.values().forEach(waiting -> waiting.result().completeExceptionally(new IOException("时区中继已结束")));
            controlReplies.clear();
        }
        zonePreview = null;
        zoneStaging = null;
        zoneActivationSeal = null;
        zonePlayers = null;
        zoneMotionCursor = zoneNativeReady = null;
        playerDelivered();
        foregroundWait = null;
        warming = warmed = null;
        fastResume = null;
        nativePeerReady = false;
        nextPeerHealthCheck = nextMotionPoll = 0;
        zoneViewPlayerEpoch = 0;
        storedItems = List.of();
        logicSurface.deactivate();
        state.resetPeer();
        if (lease != null) {
            try { closePeerChannels(lease.instance(), lease.settings().get("peerChannel").getAsString()); }
            catch (IOException unavailable) { if (!closed) NexusLog.WARNING.log("时区命令通道清理失败 " + unavailable); }
        } else if (!closed) {
            try { worldService.call("clearZoneView", AtomicFiles.objectOf("session", sessionId)); }
            catch (IOException unavailable) { NexusLog.WARNING.log("时区视图清理失败 " + unavailable); }
        }
    }
}
