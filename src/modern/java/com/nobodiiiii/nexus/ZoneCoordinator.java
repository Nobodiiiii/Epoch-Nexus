package com.nobodiiiii.nexus;

import com.google.gson.*;
import com.nobodiiiii.nexus.bridge.*;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxPlayerStore;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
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
        "zoneReadEnvironment", "zonePostSoundBatch", "zoneReadSoundBatch");
    private final String sessionId = UUID.randomUUID().toString();
    private final String worldId, active, username;
    private final UUID playerId;
    private final Path world;
    private final JsonObject binding;
    private final WorldService worldService;
    final LoopbackHub hub;
    private final ScheduledExecutorService worker;
    private final ZoneFrameSync sync = new ZoneFrameSync(null);

    private volatile LoopbackHub.Lease selected;
    private volatile ControlPeer controlPeer;
    private final AtomicBoolean controlScheduled = new AtomicBoolean();
    private final AtomicReference<ControlEvent> warmEvent = new AtomicReference<>();
    private final ArrayBlockingQueue<ControlEvent> motionEvents = new ArrayBlockingQueue<>(ZoneHandoffControl.QUEUE_SIZE);
    private final ConcurrentMap<UUID, AwaitingControl> controlReplies = new ConcurrentHashMap<>();
    private WarmOffer warming, warmed;
    private ZonePreparedHandoff.Ticket fastResume;
    private volatile List<String> storedItems = List.of();
    private volatile boolean closed;
    private volatile boolean nativePeerReady;
    private long nextPeerHealthCheck;
    private long nextRecovery;
    private ZoneRollback pendingRollback;
    private volatile String error = "", zoneBorderMode = "auto";
    private volatile ZonePreview zonePreview;
    private volatile ZonePlayers zonePlayers;
    private ZoneStaging zoneStaging;
    private ZoneSeal zoneActivationSeal;
    private ZoneMotionSignal zoneMotionCursor, zoneNativeReady;
    private ForegroundWait foregroundWait;
    private volatile long zoneResourceEpoch = 1, zoneBorderRevision = 1, zoneViewPlayerEpoch;
    private volatile ZoneFrameWire.UiGeometry viewport;
    private final ZoneSurface zoneSurface = new ZoneSurface();
    private volatile NativeBox nativeBox;

    private record ZonePreview(String target, String scope, long epoch, String world, String action) {}
    private record ZoneStaging(String id, int x, int z) {}
    private record ZoneSeal(long revision, long simulationTick) {}
    private record ZoneRollback(ZoneStaging stage, ZoneSeal activation) {}
    private record ZonePlayers(UUID id, ZonePlayerHandoff handoff, ZoneBounds bounds) {}
    private record ControlPeer(LoopbackHub.Lease lease, UUID process, ZoneHandoffControl.Link link) {}
    private record ControlEvent(String instance, ZoneHandoffControl.Message message, ZoneTelemetry.Clock receipt) {}
    private record AwaitingControl(String instance, UUID crossing, CompletableFuture<JsonObject> result) {}
    private record WarmOffer(ZonePreparedHandoff.Ticket ticket, CompletableFuture<JsonObject> ready, long expires) {}
    private record ForegroundWait(UUID crossing, long targetEpoch, String sourceScope, JsonObject from, long deadline) {}
    private static final class NativeReplyPending extends IOException {
        NativeReplyPending(String message) { super(message); }
    }

    ZoneCoordinator(Path world, String active, String username, UUID player) throws IOException {
        this.world = world.toRealPath();
        this.active = active;
        this.username = username;
        playerId = player;
        worldId = System.getProperty("nexus.worldId", "");
        Path authority = Path.of(System.getProperty("nexus.ipcAuthority")).toRealPath();
        if (!authority.startsWith(this.world.resolve("nexus/authority"))) throw new IOException("Authority is outside the main world");
        worldService = WorldService.open(authority, worldId);
        binding = new Gson().toJsonTree(WorldBinding.read(this.world.resolve("nexus/main-binding.json"))).getAsJsonObject();
        var existingBox = BlockBoxWorldStore.registered(this.world);
        hub = new LoopbackHub(Nexus.VERSION, sessionId, this::remote);
        hub.handoff(this::connectHandoff);
        hub.frameControl((lease, link) -> sync.connect(link, () -> lease == selected && hub.active(lease) && !closed));
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "Epoch Nexus zone coordinator");
            thread.setDaemon(true);
            return thread;
        });
        System.setProperty("nexus.sessionId", sessionId);
        if (existingBox != null && existingBox.state() != BlockBoxManifest.State.ARCHIVED) {
            nativeBox = new NativeBox(existingBox);
            nativeBox.show();
        }
        worker.scheduleWithFixedDelay(this::pump, 0, 8, TimeUnit.MILLISECONDS);
    }

    private synchronized java.util.function.Consumer<ZoneHandoffControl.Message> connectHandoff(
            LoopbackHub.Lease lease, UUID process, ZoneHandoffControl.Link link) throws IOException {
        if (lease != selected || closed || process.equals(ZoneHandoffControl.PROCESS)) throw new IOException("时区控制会话已失效");
        var peer = new ControlPeer(lease, process, link);
        var previous = controlPeer;
        controlPeer = peer;
        if (previous != null) previous.link().close();
        return message -> {
            if (controlPeer != peer || selected != lease) return;
            if (message.type() == ZoneHandoffControl.Type.CROSS_ACTION && sync.interactionPeer()) ZoneCrossInteraction.receive(message);
            else if (message.type() == ZoneHandoffControl.Type.CROSS_RETURNED && sync.interactionPeer()) ZoneCrossInteraction.receiveReturned(message);
            else if (message.type() == ZoneHandoffControl.Type.UI_STATE && sync.interactionPeer()
                && message.crossing().toString().equals(sessionId)) ZoneRemoteUi.receiveState(lease, message.body());
            else if (message.type() == ZoneHandoffControl.Type.UI_INPUT && sync.interactionPeer()
                && message.crossing().toString().equals(sessionId)) ZoneRemoteUi.receiveInput(lease, message.body());
            else synchronized (this) {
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
                    awaiting.result().completeExceptionally(retryable ? new NativeReplyPending(error) : new IOException(error));
                }
                else awaiting.result().complete(message.body().getAsJsonObject("result"));
            }
            case WARM -> {
                sync.prewarmHandoff();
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
        return peer != null && peer.lease() == selected && sync.interactionPeer() && peer.link().send(message);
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
    BlockBoxManifest box() { var box = nativeBox; return box == null ? null : box.manifest; }
    ZoneFrameSync frames() { return sync; }
    List<String> storedItems() { return online() ? storedItems : List.of(); }
    boolean online() {
        var target = selected;
        return target != null && hub.active(target);
    }

    WorldService service() { return worldService; }

    void viewport(ZoneFrameWire.UiGeometry geometry) {
        if (!Objects.equals(geometry, viewport)) viewport = geometry;
    }

    private JsonElement remote(LoopbackHub.Lease lease, String op, JsonObject args, String id) throws IOException {
        if (args == null || id.length() > 36 || !hub.active(lease)) throw new IOException("Invalid local session frame");
        if (lease.settings().has("boxNative") && (op.equals("boxPanelView") || op.equals("boxPanelAction")))
            return boxPanel(lease, op, args);
        if (lease.settings().has("boxNative") && !CHANNEL.contains(op))
            throw new IOException("方块盒客端仅访问会话命令、移动和视图通道");
        if (op.equals("projectionDefinition")) return WorldDefinition.forBinding(binding);
        String scope = lease.settings().get("scope").getAsString();
        if (CHANNEL.contains(op)) {
            args.addProperty("session", sessionId);
            args.addProperty("instance", lease.instance());
            args.remove("peerChannel");
            if (PEER_MAILBOX.contains(op)) args.add("peerChannel", lease.settings().get("peerChannel"));
            if (op.equals("postStatus")) {
                var data = args.getAsJsonObject("status");
                // The health check can revoke a closing peer before its final LEAVE arrives.
                if (same(data, "zoneLocalExit", "true")) hub.preventResume(lease);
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

    private JsonElement boxPanel(LoopbackHub.Lease lease, String op, JsonObject args) throws IOException {
        var box = nativeBox;
        var config = sync.config();
        if (box == null || selected != lease || config == null || config.owner() != 1
            || !same(args, "playerUuid", playerId.toString())) throw new IOException("时区菜单需要当前玩家写权");
        if (op.equals("boxPanelView"))
            return AtomicFiles.objectOf("manifest", box.manifest.json(), "transport", config.backendName().toLowerCase(Locale.ROOT),
                "border", !"off".equals(zoneBorderMode), "problem", error());
        String action = args.get("action").getAsString();
        if (!Set.of("unlock", "unlockAll", "unlockBox", "releasePart", "evacuate", "border").contains(action) || args.has("chunkX"))
            throw new IOException("客端只能管理当前时区");
        synchronized (box.panelRequests) {
            if (!box.panelRequests.add(UUID.fromString(args.get("requestId").getAsString()))) return new JsonPrimitive(true);
            if (box.panelRequests.size() > 32) box.panelRequests.remove(box.panelRequests.iterator().next());
        }
        submit(action, args.deepCopy());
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
        phases.forEach(wait::add);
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
            if (phase.equals("ERROR")) throw new IOException(status.get("detail").getAsString());
        }
        String message = "等待 " + instance + " 原生回执 " + phases;
        if (alive(instance)) throw new NativeReplyPending(message + " 超时 (commandId=" + id + ")");
        throw new IOException(message + " 时中继已断开 (commandId=" + id + ")");
    }

    private LoopbackHub.Instance targetEntry(String selector) throws IOException {
        return hub.instances().stream().filter(item -> item.id().equals(selector) || item.version().equals(selector))
            .min(Comparator.comparing(item -> !item.id().equals(selector))).orElseThrow(() -> new IOException("Selected local instance is offline"));
    }

    private void awaitMenu(String target) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var item = targetEntry(target);
        while (!closed && item.status() == LoopbackHub.Status.HIDDEN && System.nanoTime() < deadline) {
            Thread.sleep(50);
            item = targetEntry(target);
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
        ZoneAccess.preflight(request);
        hub.preflight(target, request);
    }

    private void prepareZonePreview(String zoneId) throws Exception {
        var registered = zoneRegistration(zoneId);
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
        var grant = AtomicFiles.objectOf("worldId", worldId, "authority", binding.get("authority"), "scope", scope, "peerChannel", peerChannel,
            "columnNative", world.toString(), "marker", marker, "username", username, "player", playerId.toString(),
            "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF);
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

    CompletableFuture<String> submit(String action, JsonObject args) {
        // Opening and cleanup run on the same worker. Signal a pending wait before queuing cleanup.
        var current = nativeBox;
        boolean cancel = action.equals("cancelBox") || current != null && current.creating()
            && !args.has("chunkX") && Set.of("unlockBox", "unlock", "unlockAll").contains(action);
        if (cancel) {
            if (current == null || !current.creating() || args.has("playerUuid") && !same(args, "playerUuid", playerId.toString())
                || action.equals("cancelBox") && !same(args, "zoneId", current.manifest.zoneId().toString()))
                return CompletableFuture.failedFuture(new IOException("时区创建状态已变化，请刷新后重试"));
            current.cancelRequested = true;
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                if (closed) throw new IOException("Epoch Nexus session has closed");
                if (cancel) {
                    if (current != nativeBox) throw new IOException("时区创建请求已失效");
                    current.cancelCreation();
                    error = "";
                    return "时区创建已取消。";
                }
                if (action.equals("createBox") || nativeBox != null) {
                    String result = boxAction(action, args);
                    error = "";
                    return result;
                }
                if (pendingRollback != null) recoverZone();
                var request = UUID.randomUUID();
                String result = switch (action) {
                    case "create", "reconnect" -> {
                        if (BlockBoxWorldStore.registered(world) != null)
                            throw new IOException("此存档使用方块盒存储，请用时区调谐器创建新时区");
                        String target = args.get("target").getAsString();
                        if (zonePreview == null && hasOpenZone(zoneQuery("zoneStatus", new JsonObject()))) {
                            var item = targetEntry(target);
                            var registration = zoneQuery("zoneStatus", new JsonObject()).getAsJsonArray("zones");
                            for (JsonElement value : registration) {
                                var zone = value.getAsJsonObject();
                                if (same(zone, "state", "ARCHIVED")) continue;
                                if (!same(zone, "targetInstanceId", item.id())) throw new IOException("Existing zone belongs to a different instance");
                                reopenResidentZone(zone, target);
                                break;
                            }
                        } else createZone(target, args.get("chunkX").getAsInt(), args.get("chunkZ").getAsInt());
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
                error = "";
                return result;
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception failure) {
                error = failure.toString();
                log("时区操作失败 " + action + " " + error);
                for (Throwable suppressed : failure.getSuppressed()) log("时区回滚失败 " + suppressed);
                throw new CompletionException(failure);
            } finally {
                if (cancel) current.cancelRequested = false;
            }
        }, worker);
    }

    private void disconnect(boolean requested, String reason) throws Exception {
        var preview = zonePreview;
        if (preview == null) return;
        log("时区断开 " + preview.scope() + " scopeEpoch=" + preview.epoch() + " " + reason);
        var stage = new ZoneStaging(preview.scope().substring(5), 0, 0);
        if (requested && online() && preview.action().equals("ZONE_ACTIVE")) {
            try {
                zoneNative(preview.target(), "zonePauseTarget", "ZONE_TARGET_PAUSED",
                    zoneBasis(stage, new ZoneSeal(-1, -1), preview.epoch()), PEER_PARK_TIMEOUT_MS);
            } catch (Exception unavailable) {
                log("时区断开前无法确认最终保存 " + unavailable);
            }
        }
        rollbackZone(stage, zoneActivationSeal, requested);
    }

    boolean nativePeerReady() { return nativePeerReady; }

    private void restoreMainAfterDisconnect(boolean ensureNative) throws Exception {
        var query = AtomicFiles.objectOf("playerUuid", playerId.toString());
        var saved = worldService.callZone("zonePlayerStatus", query, UUID.randomUUID());
        if (saved.isJsonObject()) {
            var grant = saved.getAsJsonObject();
            if (!same(grant, "ownerScope", ZoneProtocol.MAIN) || !same(grant, "phase", "READY")) {
                query.add("playerEpoch", grant.get("playerEpoch"));
                grant = zoneWrite("zoneRestoreMainPlayer", query, UUID.randomUUID());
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

    private void pump() {
        if (closed) return;
        try {
            if (nativeBox != null) {
                nativeBox.pump();
                return;
            }
            if (pendingRollback != null && System.nanoTime() >= nextRecovery) recoverZone();
            String disconnected = peerFailure();
            if (!disconnected.isEmpty()) disconnect(false, disconnected);
            if (zonePlayers != null && zoneSurface.active) zoneSurface.refresh();
            pumpZoneMotion();
        } catch (Exception failure) {
            error = failure.toString();
            if (nativeBox != null && failure instanceof NativeReplyPending) log("方块盒原生回执超时 " + error);
            Nexus.bridge().diagnostics.put("zoneCoordinatorError", error);
        }
    }

    private void log(String message) { System.out.println("[Epoch Nexus] " + message); }

    private String boxAction(String action, JsonObject args) throws Exception {
        if (args.has("playerUuid") && !same(args, "playerUuid", playerId.toString())) throw new IOException("方块盒玩家不属于此会话");
        if (action.equals("createBox")) {
            var request = UUID.fromString(args.get("requestId").getAsString());
            var bounds = ZoneBounds.readGeometry(args.getAsJsonObject("geometry"));
            var target = targetEntry(args.get("target").getAsString());
            if (bounds.parts().size() != 1 || target.version().equals(Nexus.VERSION) || !Set.of("1.18.2", "1.20.1").contains(target.version()))
                throw new IOException("创建时区需要另一个受支持的版本");
            if (bounds.partId() != null && !request.equals(bounds.partId())) throw new IOException("无效的时区创建请求");
            var registered = nativeBox;
            if (registered == null) {
                if (zonePreview != null || hasOpenZone(zoneQuery("zoneStatus", new JsonObject())))
                    throw new IOException("请先释放当前的区块列时区");
                preflight(target.id(), ZoneProtocol.scope(request), true);
                var manifest = new BlockBoxManifest(request, bounds, active, target.id(), target.version(), BlockBoxManifest.State.CREATING,
                    Math.incrementExact(zoneBorderRevision), 1);
                if (Files.exists(manifest.manifestPath(world))) {
                    if (!BlockBoxManifest.load(world, request).json().equals(manifest.json()))
                        throw new IOException("时区创建请求已失效，请重新选择区域");
                } else manifest.save(world);
                registered = new NativeBox(manifest);
                registered.command(active, "zoneBoxMountMain");
                nativeBox = registered;
                registered.show();
                registered.open(true);
                return "时区已激活。";
            } else {
                if (!registered.target().equals(target.id())) throw new IOException("同一存档的时区须使用同一客端");
                var parts = registered.manifest.bounds().parts();
                if (parts.stream().anyMatch(b -> request.equals(b.partId())) || request.equals(registered.manifest.zoneId()))
                    BlockBoxManifest.member(registered.manifest.bounds(), bounds);
                else {
                    registered.edit(bounds.identified(request, bounds.isChunkPart()), true);
                    return "新时区已激活。";
                }
            }
            if (registered.handoff == null) registered.open();
            return "时区已激活。";
        }
        var box = nativeBox;
        return switch (action) {
            case "releasePart" -> {
                if (!same(args, "zoneId", box.manifest.zoneId().toString())) throw new IOException("时区已经变化，请重新选择");
                var part = BlockBoxManifest.member(box.manifest.bounds(), ZoneBounds.readGeometry(args.getAsJsonObject("geometry")));
                if (box.manifest.bounds().parts().size() == 1) box.unlock();
                else box.edit(part, false);
                yield "所选时区已迁回主世界。";
            }
            case "reconnect" -> {
                if (!box.manifest.targetInstanceId().equals(args.get("target").getAsString())) throw new IOException("须连接已绑定的目标实例");
                if (box.handoff == null) box.open();
                yield "时区已恢复。";
            }
            case "unlock", "unlockAll", "unlockBox" -> {
                if (args.has("chunkX")) throw new IOException("此时区无法逐列释放，请使用 /epoch_nexus zone unlock");
                box.unlock();
                yield "时区已迁回主世界。";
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
            case "disconnect" -> { box.disconnect(true); yield "时区已进入休眠。"; }
            case "evacuate" -> { box.evacuate(); yield "玩家已回到主世界。"; }
            default -> throw new IOException("当前世界已有三维时区");
        };
    }

    private final class NativeBox {
        private volatile BlockBoxManifest manifest;
        private ZonePlayerHandoff handoff;
        private ForegroundWait arrival;
        private ZoneMotionSignal lastMotion, readyInput;
        private long retryAfter, nextStatus;
        private volatile String migrationRejection;
        private boolean mainRecovered;
        private volatile boolean cancelRequested;
        private final Set<UUID> panelRequests = new LinkedHashSet<>();

        NativeBox(BlockBoxManifest manifest) { this.manifest = manifest; }
        boolean creating() { return manifest.state() == BlockBoxManifest.State.CREATING; }
        void checkCancellation() {
            if (cancelRequested && creating()) throw new CancellationException("正在取消时区创建");
        }
        String scope() { return ZoneProtocol.scope(manifest.zoneId()); }
        String target() { return manifest.targetInstanceId(); }
        void show() { ZoneBorder.setBox(zoneBorderMode, manifest); }

        JsonObject command(String instance, String action) throws Exception {
            return zoneNative(instance, action, "ZONE_BOX_ACK",
                AtomicFiles.objectOf("zoneScope", scope(), "scopeEpoch", manifest.scopeEpoch(), "zoneBorderMode", zoneBorderMode),
                5000).getAsJsonObject("zoneResponse");
        }

        void refresh() throws IOException {
            manifest = BlockBoxManifest.load(world, manifest.zoneId());
            show();
        }

        void open() throws Exception {
            open(false);
        }

        void open(boolean preflightDone) throws Exception {
            if (online()) throw new IOException("正在连接时区，请稍候");
            migrationRejection = null;
            if (!preflightDone) preflight(target(), scope(), true);
            checkCancellation();
            error = "";
            boolean openingPeer = false;
            try {
                SaveFormat.prepareBox(world, manifest, username, playerId);
                try (var peerMount = BlockBoxWorldStore.prepare(world, manifest.zoneId(), true)) {
                    // Prepare the marker only; the guest locks and owns its own Anvil root.
                }
                String peerChannel = UUID.randomUUID().toString();
                var grant = AtomicFiles.objectOf("worldId", worldId, "authority", binding.get("authority"), "scope", scope(),
                    "peerChannel", peerChannel, "boxNative", world.toString(), "player", playerId.toString(),
                    "username", username, "preparedHandoff", ZoneProtocol.PREPARED_HANDOFF);
                try {
                    worldService.call("openPeerChannel", mailbox(active, peerChannel));
                    worldService.call("openPeerChannel", mailbox(target(), peerChannel));
                    synchronized (ZoneCoordinator.this) {
                        if (closed) throw new IOException("Epoch Nexus 会话已关闭");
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
                    archived();
                    return;
                }
                await(phase == BlockBoxManifest.State.DEGRADED ? phase : BlockBoxManifest.State.ACTIVE, true);
                command(active, "zoneBoxOnline");
                refresh();
                command(active, "zoneBoxRecover");
                var resident = resident(ZoneProtocol.MAIN);
                var snapshot = resident.nativePlayer("zonePlayerSnapshot", null, 0);
                var safe = snapshot.remove("zoneSafeMainPosition").getAsJsonObject();
                var store = new BlockBoxPlayerStore(world, manifest, playerId);
                handoff = new ZonePlayerHandoff(store, playerId, active, manifest.scopeEpoch());
                handoff.start(endpoint(resident), snapshot, safe);
                zoneBorderRevision = manifest.geometryRevision();
                zoneSurface.layout(manifest.bounds(), handoff.authority().playerEpoch, false);
                zoneSurface.activate();
                nativePeerReady = true;
                show();
            } catch (Exception failed) {
                // Keep the channel alive until cancellation has archived the source and parked the guest.
                if (failed instanceof CancellationException && cancelRequested) throw failed;
                if (openingPeer && online()) {
                    log("方块盒客端加载失败 " + target() + " " + failed);
                    try { parkZone(target(), scope()); }
                    catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                }
                retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                try { disconnect(false); }
                catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                throw failed;
            }
        }

        private void await(BlockBoxManifest.State desired, boolean projections) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(projections ? 5 : 2);
            while (online() && System.nanoTime() < deadline) {
                refresh();
                checkCancellation();
                if (manifest.state() == desired && !projections) return;
                if (sync.localPaused()) {
                    long start = System.nanoTime();
                    Thread.sleep(200);
                    deadline += System.nanoTime() - start;
                    continue;
                }
                var main = command(active, "zoneBoxStatus");
                var guest = command(target(), "zoneBoxStatus");
                if (manifest.state() == desired && main.get("ready").getAsBoolean() && guest.get("ready").getAsBoolean()) return;
                for (var status : List.of(main, guest)) {
                    String issue = status.get("problem").getAsString();
                    if (!issue.isEmpty() && !issue.contains("尚未") && !issue.contains("未就绪")) {
                        migrationRejection = issue;
                        throw new IOException(issue);
                    }
                }
                Thread.sleep(200);
            }
            throw new IOException("等待原生方块盒迁移或占位同步超时");
        }

        void pump() throws Exception {
            if (closed || cancelRequested) return;
            long now = System.nanoTime();
            if (now >= nextStatus) {
                nextStatus = now + TimeUnit.MILLISECONDS.toNanos(250);
                refresh();
                if (handoff != null && (!online() || !peerHealthy())) {
                    disconnect(false);
                    return;
                }
                // A delayed native acknowledgement may arrive after the UI request timed out.
                if (handoff != null && manifest.state() == BlockBoxManifest.State.ACTIVE
                    && zoneBorderRevision != manifest.geometryRevision()) {
                    finishEdit();
                    return;
                }
                if (handoff == null && manifest.state() == BlockBoxManifest.State.ACTIVE) {
                    command(active, "zoneBoxDegrade");
                    refresh();
                }
                if (handoff == null && !mainRecovered && manifest.state() == BlockBoxManifest.State.DEGRADED) {
                    command(active, "zoneBoxRecover");
                    mainRecovered = true;
                }
                if (handoff == null && !sync.localPaused() && migrationRejection == null && now >= retryAfter && targetPresent()) {
                    retryAfter = now + TimeUnit.SECONDS.toNanos(8);
                    open();
                    return;
                }
            }
            if (handoff != null && nativePeerReady) {
                zoneSurface.refresh();
                motion();
            }
        }

        private boolean targetPresent() {
            return hub.canResume(target());
        }

        private boolean peerHealthy() throws IOException {
            var response = worldService.call("getStatus", channel(target()));
            return ZonePeerHealth.failure(true, true, response).isEmpty();
        }

        private ZoneResidentPlayer resident(String scope) {
            return new ZoneResidentPlayer(ZoneProtocol.MAIN.equals(scope) ? active : target(), scope);
        }

        private ZonePlayerHandoff.Endpoint endpoint(ZoneResidentPlayer player) {
            return new ZonePlayerHandoff.Endpoint(player.scope, manifest.scopeEpoch(), player);
        }

        private void motion() throws Exception {
            if (readyInput != null) {
                try {
                    resident(readyInput.scope).nativePlayer("zonePlayerReady", readyInput.crossing, readyInput.epoch, readyInput.input);
                } catch (NativeReplyPending late) {
                    Nexus.bridge().diagnostics.put("zoneNativeReadyPending", late.getMessage());
                    return;
                }
                Nexus.bridge().diagnostics.remove("zoneNativeReadyPending");
                readyInput = null;
                arrival = null;
            }
            if (handoff.authority() == null) handoff.retryInterrupted();
            var owner = handoff.authority();
            if (owner == null) return;
            if (arrival != null && System.nanoTime() >= arrival.deadline()) {
                var config = sync.config();
                var then = owner.scope.equals(ZoneProtocol.MAIN) ? sync.localWindow() : sync.peerWindow();
                boolean focused = config != null && ZoneWindowHandoff.Status.focused(then, config);
                var completed = handoff.resolvePresentation(arrival.crossing(), arrival.targetEpoch(), focused, arrival.sourceScope(), arrival.from());
                if (completed != null) {
                    updateAuthority(completed.authority());
                    resident(completed.authority().scope).nativePlayer(focused ? "zonePlayerSettle" : "zonePlayerRestore",
                        arrival.crossing(), completed.authority().playerEpoch);
                }
                arrival = null;
                return;
            }
            var source = resident(owner.scope);
            long after = lastMotion != null && lastMotion.epoch == owner.playerEpoch ? Math.max(owner.lastInputSeq, lastMotion.input) : owner.lastInputSeq;
            var queued = nextMotion(source.instance, owner.playerEpoch, after);
            String peerChannel = motionChannel();
            if (peerChannel == null) return;
            var query = mailbox(source.instance, peerChannel);
            query.addProperty("afterEpoch", owner.playerEpoch);
            query.addProperty("afterInput", after);
            var payload = queued != null ? queued.message().body() : worldService.callZone("zoneMotionAfter", query, UUID.randomUUID());
            if (!payload.isJsonObject()) return;
            var signal = ZoneMotionSignal.read(payload.getAsJsonObject());
            if (!signal.player.equals(playerId) || signal.epoch != owner.playerEpoch || !signal.scope.equals(owner.scope)) return;
            lastMotion = signal;
            if (signal.kind == ZoneMotionSignal.Kind.INPUT_ACK) {
                if (signal.crossing.equals(owner.crossingId)) {
                    handoff.acknowledgeNativeInput(signal.scope, signal.epoch, signal.input);
                    readyInput = signal;
                }
                return;
            }
            if (owner.phase != ZoneProtocol.Phase.READY) return;
            var check = ZoneMotionSignal.sweep(signal.crossing, signal.player, signal.scope, signal.epoch, signal.input,
                manifest.bounds(), signal.from, signal.through);
            if (check == null || !check.landing.json().equals(signal.landing.json())) throw new IOException("方块盒无法复验六面交点");
            boolean fromMain = ZoneProtocol.MAIN.equals(owner.scope);
            var destination = resident(fromMain ? scope() : ZoneProtocol.MAIN);
            var from = signal.from.json();
            from.addProperty("dimension", "minecraft:overworld");
            var safe = fromMain ? command(active, "zoneBoxSafe") : null;
            sync.prewarmLanding(signal.landing);
            arrival = foregroundWait(signal.crossing, owner.playerEpoch + 1, owner.scope, from);
            var crossed = handoff.cross(endpoint(source), endpoint(destination), signal.crossing, signal.input, safe);
            updateAuthority(crossed.authority());
        }

        private void updateAuthority(ZoneProtocol.PlayerAuthority authority) {
            zoneSurface.authority(authority.playerEpoch, !ZoneProtocol.MAIN.equals(authority.scope));
        }

        void evacuate() throws Exception {
            if (handoff == null) {
                command(active, "zoneBoxRecover");
                return;
            }
            command(target(), "zoneBoxCloseInteractions");
            command(active, "zoneBoxCloseInteractions");
            var owner = handoff.authority();
            if (owner == null || owner.phase != ZoneProtocol.Phase.READY) throw new IOException("须先等待当前越界完成");
            if (owner.scope.equals(ZoneProtocol.MAIN)) return;
            var source = resident(scope());
            source.administrativeLanding = command(active, "zoneBoxSafe");
            UUID crossing = UUID.randomUUID();
            var main = resident(ZoneProtocol.MAIN);
            var moved = handoff.cross(endpoint(source), endpoint(main), crossing, Math.max(0, owner.lastInputSeq), null);
            updateAuthority(moved.authority());
            handoff.resolvePresentation(crossing, moved.authority().playerEpoch, true, scope(), null);
            main.nativePlayer("zonePlayerSettle", crossing, moved.authority().playerEpoch);
            arrival = null;
        }

        void disconnect(boolean requested) throws Exception {
            if (requested) hub.preventResume(selected);
            if (requested && handoff != null) evacuate();
            mainRecovered = false;
            nativePeerReady = false;
            closeZonePresentation();
            try {
                command(active, "zoneBoxDegrade");
                refresh();
                if (requested && online()) parkZone(target(), scope());
            } finally {
                handoff = null;
                arrival = null;
                lastMotion = readyInput = null;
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
                    if (handoff != null) finishEdit();
                    else if (online()) disconnect(true);
                }
            } catch (Exception failed) {
                if (nativeBox == this && handoff == null && online()) {
                    try { disconnect(false); }
                    catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                }
                throw failed;
            }
        }

        void edit(ZoneBounds part, boolean adding) throws Exception {
            refresh();
            if (handoff == null) open();
            manifest.edit(part, adding); // Validate overlap and membership before moving the player.
            evacuate();
            nativePeerReady = false;
            try {
                zoneNative(active, "zoneBoxEdit", "ZONE_BOX_ACK", AtomicFiles.objectOf("zoneScope", scope(),
                    "scopeEpoch", manifest.scopeEpoch(), "zoneRevision", manifest.geometryRevision(),
                    "zoneActivation", adding, "zonePart", part.writeGeometry()), 30000);
                finishEdit();
            } finally {
                refresh();
                if (manifest.state() == BlockBoxManifest.State.ACTIVE && zoneBorderRevision == manifest.geometryRevision())
                    nativePeerReady = true;
            }
        }

        private void finishEdit() throws Exception {
            await(BlockBoxManifest.State.ACTIVE, true);
            command(active, "zoneBoxOnline");
            zoneBorderRevision = manifest.geometryRevision();
            zoneSurface.layout(manifest.bounds(), handoff.authority().playerEpoch, false);
            migrationRejection = null;
            nativePeerReady = true;
        }

        void unlock() throws Exception {
            refresh();
            if (creating()) {
                cancelCreation();
                return;
            }
            if (manifest.state() == BlockBoxManifest.State.UNLOCKING && online()) {
                if (manifest.change() != null) {
                    finishEdit();
                    return;
                }
                await(BlockBoxManifest.State.ARCHIVED, false);
                archived();
                return;
            }
            if (handoff == null) {
                open();
                if (nativeBox == null) return;
            }
            evacuate();
            command(active, "zoneBoxUnlock");
            nativePeerReady = false;
            closeZonePresentation();
            await(BlockBoxManifest.State.ARCHIVED, false);
            archived();
        }

        private void archived() throws Exception {
            try {
                command(active, "zoneBoxReleaseMain");
            }
            finally {
                try { if (online()) parkZone(target(), scope()); }
                finally {
                    ZoneBorder.clearBox();
                    releasePeer();
                    nativeBox = null;
                }
            }
        }
    }
    private void closeZonePresentation() { zoneSurface.deactivate(); }
    private void publishZoneLayout() { zoneSurface.refresh(); }

    private final class ZoneSurface {
        private volatile boolean active;
        private ZoneBounds bounds;
        private long epoch, uiEpoch, uiResource = -1;
        private ZoneFrameWire.UiGeometry geometry;
        private boolean special;
        private int gpuBackend;
        void activate() {
            zoneResourceEpoch++;
            active = true;
            refresh();
        }
        void deactivate() {
            active = false;
            sync.clear();
        }
        void authority(long epoch, boolean special) { this.epoch = epoch; this.special = special; refresh(); }
        void layout(ZoneBounds bounds, long epoch, boolean special) {
            this.bounds = bounds;
            authority(epoch, special);
        }
        void refresh() {
            var peer = sync.peerWindow();
            var local = sync.localWindow();
            boolean peerFront = peer != null && peer.front() && (local == null || !local.front() || peer.frontEpoch() > local.frontEpoch());
            var nextGeometry = peerFront ? peer.geometry() : viewport;
            if (nextGeometry == null || !active || bounds == null) return;
            int width = nextGeometry.viewWidth(), height = nextGeometry.viewHeight();
            var bridge = sync.gpu();
            int selectedBackend = bridge == null ? 0 : bridge.backend(width, height);
            if (geometry == null || geometry.viewWidth() != width || geometry.viewHeight() != height || gpuBackend != selectedBackend) {
                gpuBackend = selectedBackend;
                zoneResourceEpoch++;
            }
            if (uiResource != zoneResourceEpoch || !nextGeometry.equals(geometry)) {
                geometry = nextGeometry;
                uiResource = zoneResourceEpoch;
                uiEpoch = Math.incrementExact(uiEpoch);
            }
            sync.configure(new ZoneFrameWire.RenderLayout(zoneResourceEpoch, zoneBorderRevision, width, height), bounds, epoch, special,
                geometry, uiEpoch, selectedBackend);
        }
    }


    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        worker.shutdownNow();
        releasePeer();
        hub.close();
        sync.close();
    }


    private JsonObject zoneNative(String instance, String operation, String expected, JsonObject args, long timeout) throws Exception {
        String id = UUID.randomUUID().toString();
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
        }
    }

    private JsonObject zoneQuery(String operation, JsonObject args) throws IOException {
        return worldService.callZone(operation, args, UUID.randomUUID()).getAsJsonObject();
    }

    private void parkZone(String target, String scope) throws Exception {
        if (!alive(target)) return;
        JsonObject args = new JsonObject();
        args.addProperty("zoneScope", scope);
        zoneNative(target, "zonepark", "PARKED", args, PEER_PARK_TIMEOUT_MS);
    }

    private JsonObject zoneWrite(String operation, JsonObject args, UUID requestId) throws IOException {
        return worldService.callZoneAsWriter(active, operation, args, requestId).getAsJsonObject();
    }

    private JsonObject zoneRegistration(String id) throws IOException {
        for (JsonElement value : zoneQuery("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
            JsonObject entry = value.getAsJsonObject();
            if (entry.get("zoneId").getAsString().equals(id)) return entry;
        }
        return null;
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
            JsonObject lease = zoneQuery("zoneScope", args);
            args.addProperty("zoneScope", "main");
            args.add("scopeEpoch", lease.get("scopeEpoch"));
        }
        zoneNative(active, "zoneResumeSource", "ZONE_SOURCE_RESUMED", args, 45000);
    }

    /** Register and verify a native preview while the main scope continues to own the column. */
    private void stageZonePreview(String selector, int x, int z) throws Exception {
        if (zonePreview != null || zoneStaging != null)
            throw new IOException("宿主已有时区预热，或当前会话尚未就绪");
        if (hasOpenZone(zoneQuery("zoneStatus", new JsonObject())))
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
            zoneWrite("zoneCreate", create, UUID.randomUUID());
            JsonObject registration = zoneRegistration(stage.id());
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
            log("时区预热已确认封存修订 " + revision + " " + stage.id());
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
        var registration = zoneRegistration(id);
        String version = registration.get("targetVersion").getAsString();
        var entry = targetEntry(preview.target());
        if (!version.equals(selector) && !preview.target().equals(selector)
            && !entry.label().equals(selector))
            throw new IOException("当前常驻时区绑定 Forge " + version + "，追加区块须使用同一目标版本和实例");
        if (players.bounds().columns().contains(column)) throw new IOException("区块 (" + column.x + ", " + column.z + ") 已在当前时区中");
        if (players.bounds().columns().size() >= ZoneBounds.MAX_COLUMNS)
            throw new IOException("时区列数已达上限 " + ZoneBounds.MAX_COLUMNS);
        var handoff = players.handoff();
        var authority = handoff.authority();
        if (authority == null || authority.phase != ZoneProtocol.Phase.READY)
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
            var oldSafe = zoneQuery("zonePlayerStatus", query).getAsJsonObject("lastSafeMainPosition");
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
            zoneWrite("zoneAppendColumn", basis.deepCopy(), appendRequest);
            long nextEpoch = Math.addExact(preview.epoch(), 1);
            var committed = zoneBasis(stage, seal, nextEpoch);
            zoneNative(active, "zoneInstallMain", "ZONE_MAIN_MIRROR", committed.deepCopy(), 45000);
            zoneNative(preview.target(), "zoneResumeTarget", "ZONE_TARGET_ACTIVE", committed, 20000);

            resumeZoneSource(true);
            publishZoneMembership(preview, zoneRegistration(id));
            if (handoffPlayer) {
                var main = new ZoneResidentPlayer(active, ZoneProtocol.MAIN);
                main.administrativeLanding = location;
                var special = new ZoneResidentPlayer(preview.target(), preview.scope());
                try {
                    handoff.cross(zonePlayerEndpoint(active, main.scope, main), zonePlayerEndpoint(preview.target(), special.scope, special),
                        authority.lastInputSeq, safe);
                } catch (Exception crossing) {
                    var persisted = zoneQuery("zonePlayerStatus", query);
                    if (!preview.scope().equals(persisted.get("ownerScope").getAsString())
                        || persisted.get("playerEpoch").getAsLong() != authority.playerEpoch + 1) {
                        handoff.retryInterrupted();
                        throw crossing;
                    }
                    // The player grant committed. The ordinary crossing recovery will complete promotion.
                    log("新增列的玩家写权已提交，等待恢复原生交接 " + crossing);
                }
            }
            log("已追加时区列 " + column + " 复用 " + preview.target() + " scopeEpoch=" + nextEpoch);
        } catch (Exception failure) {
            try {
                undoZoneAddition(preview, stage, basis, stagingTarget, appendRequest);
            } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void undoZoneAddition(ZonePreview preview, ZoneStaging stage, JsonObject basis,
                                  boolean stagingTarget, UUID appendRequest) throws Exception {
        long epoch = zoneRegistration(stage.id()).get("scopeEpoch").getAsLong();
        boolean committed = epoch != preview.epoch();
        if (committed) {
            zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
            var paused = zoneNative(preview.target(), "zonePauseTarget", "ZONE_TARGET_PAUSED",
                zoneBasis(stage, new ZoneSeal(-1, -1), epoch), 45000);
            var undo = basis.deepCopy();
            undo.addProperty("scopeEpoch", epoch);
            undo.addProperty("appendRequest", appendRequest.toString());
            var result = zoneWrite("zoneUndoAppend", undo, UUID.randomUUID());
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
            if (committed) publishZoneMembership(preview, zoneRegistration(stage.id()));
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
        var bounds = ZoneBounds.registered(registration, -64, 320);
        long epoch = registration.get("scopeEpoch").getAsLong();
        var handoff = zonePlayers.handoff();
        var authority = handoff.authority();
        zonePlayers = new ZonePlayers(zonePlayers.id(), handoff, bounds);
        zonePreview = new ZonePreview(previous.target(), previous.scope(), epoch, previous.world(), "ZONE_ACTIVE");
        zoneBorderRevision++;
        zoneSurface.layout(bounds, authority.playerEpoch, !ZoneProtocol.MAIN.equals(authority.scope));
        handoff.bindViews(sessionId, previous.scope());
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
            var registration = zoneRegistration(stage.id());
            if (registration != null && registration.has("columns")) args.add("zoneColumns", registration.get("columns"));
        }
        zoneNative(active, "zoneBorderState", "ZONE_BORDER_UPDATED", args, 10000);
        if (zoneSurface.active && "ACTIVE".equals(state)) {
            zoneBorderRevision++;
            zoneSurface.refresh();
        }
    }

    private void showZoneBorder(ZoneStaging stage, String state) {
        try { nativeBorder(stage, state); }
        catch (Exception failure) { log("时区参考线更新失败 " + failure); }
    }

    private String changeZoneBorder(JsonObject arguments) throws Exception {
        if (arguments.has("mode")) {
            String requested = arguments.get("mode").getAsString();
            if (!Set.of("on", "off", "auto").contains(requested)) throw new IOException("边界显示模式应为 on、off 或 auto");
            String previous = zoneBorderMode;
            zoneBorderMode = requested;
            try {
                for (JsonElement value : zoneQuery("zoneStatus", new JsonObject()).getAsJsonArray("zones")) {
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
            var registration = zoneRegistration(scope.substring(5));
            if (registration == null || !registration.get("state").getAsString().equals("DEGRADED"))
                throw new IOException("仅故障降级后的时区可执行紧急撤离");
            long epoch = grant.get("playerEpoch").getAsLong();
            nativeMain.nativePlayer("zonePlayerCheckEvacuation", evacuation, epoch);
            JsonObject transaction = query.deepCopy();
            transaction.addProperty("playerEpoch", epoch);
            transaction.addProperty("crossingId", evacuation.toString());
            grant = zoneWrite("zoneEvacuate", transaction, evacuation);
        }
        long epoch = grant.get("playerEpoch").getAsLong();
        nativeMain.nativePlayer("zonePlayerEvacuate", evacuation, epoch);
        query.addProperty("playerEpoch", epoch);
        query.addProperty("step", "finishEvacuation");
        query.addProperty("crossingId", evacuation.toString());
        zoneWrite("zonePlayerStep", query, UUID.nameUUIDFromBytes((evacuation + ":finishEvacuation").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        log("故障时区玩家已撤离 crossingId=" + evacuation + " playerEpoch=" + epoch);
    }

    private void unlockZone(JsonObject arguments, UUID request) throws Exception {
        var preview = zonePreview;
        var players = zonePlayers;
        if (preview == null || players == null || !preview.action().equals("ZONE_ACTIVE") || !alive(preview.target()))
            throw new IOException("释放时区前，两侧原生世界都必须就绪");
        String id = preview.scope().substring(5);
        var registration = zoneRegistration(id);
        if (registration == null || !registration.get("state").getAsString().equals("ACTIVE"))
            throw new IOException("时区当前无法释放");
        var authority = players.handoff().authority();
        if (authority == null || authority.phase != ZoneProtocol.Phase.READY)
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
        zoneWrite("zoneBeginUnlock", grant.deepCopy(), request);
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
            zoneWrite(last ? "zoneArchive" : "zoneRemoveColumn", basis, UUID.randomUUID());
            var finalBasis = zoneBasis(stage, seal, Math.addExact(preview.epoch(), 1));
            finalBasis.addProperty("zoneRetainColumns", !last);
            try { zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED", finalBasis.deepCopy(), 45000); }
            catch (IOException retry) { zoneNative(active, "zoneRestoreMain", "ZONE_MAIN_RESTORED", finalBasis, 45000); }
            if (!last) {
                zoneNative(preview.target(), "zoneResumeTarget", "ZONE_TARGET_ACTIVE", finalBasis.deepCopy(), 20000);
                resumeZoneSource(true);
                publishZoneMembership(preview, zoneRegistration(id));
                log("时区已释放区块列 " + column + "，保留常驻实例 " + preview.target());
                return;
            }
            resumeZoneSource(false);
            try { parkZone(preview.target(), preview.scope()); }
            finally { releasePeer(); }
            showZoneBorder(null, "ARCHIVED");
            log("时区释放后归档 " + id + " revision=" + seal.revision());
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
        zoneWrite("zoneBindPreview", environment, UUID.randomUUID());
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
            args.addProperty("zonePlayerEpoch", playerEpoch);
            args.addProperty("zoneFinalInput", finalInput);
            if (crossing != null && ZoneLocalSession.priorityPlayerCommand(action)) {
                var reply = playerControl(instance, crossing, action, args);
                if (reply != null) return reply;
            }
            long timeout = switch (action) {
                case "zonePlayerFence", "zonePlayerPrepare", "zonePlayerDemote", "zonePlayerPromote", "zonePlayerCancel",
                     "zonePlayerResume", "zonePlayerReady", "zonePlayerRestore", "zonePlayerSettle" -> PLAYER_COMMAND_TIMEOUT_MS;
                default -> 20000;
            };
            return zoneNative(instance, action, "ZONE_PLAYER_ACK", args, timeout).getAsJsonObject("zoneResponse");
        }
        @Override public JsonObject fence(UUID crossing, long input) throws Exception {
            return nativePlayer("zonePlayerFence", crossing, 0, input);
        }
        @Override public void prepare(UUID crossing, JsonObject snapshot) throws Exception {
            nativePlayer("zonePlayerPrepare", crossing, 0);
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
        JsonObject query = new JsonObject();
        query.addProperty("scopeId", scope);
        var grant = zoneQuery("zoneScope", query);
        if (!instance.equals(grant.get("owner").getAsString()) || !grant.get("state").getAsString().equals(state))
            throw new IOException("本机没有玩家操作所需的时区作用域");
        return new ZonePlayerHandoff.Endpoint(scope, grant.get("scopeEpoch").getAsLong(), player);
    }

    private void bindZonePlayers(ZonePreview preview, ZoneStaging stage, ZoneSeal seal, JsonObject authorization) throws Exception {
        var nativeMain = new ZoneResidentPlayer(active, "main");
        JsonObject snapshot = nativeMain.nativePlayer("zonePlayerSnapshot", null, 0);
        if (snapshot == null) throw new IOException("主区没有返回原生玩家快照");
        UUID player = UUID.fromString(snapshot.get("playerUuid").getAsString());
        long writerEpoch = worldService.requireWriter(active).epoch;
        JsonObject safePosition = snapshot.remove("zoneSafeMainPosition").getAsJsonObject();
        var handoff = new ZonePlayerHandoff(worldService, player, active, writerEpoch);
        var main = zonePlayerEndpoint(active, "main", nativeMain);
        handoff.start(main, snapshot, safePosition);
        var bounds = ZoneBounds.registered(zoneRegistration(stage.id()), -64, 320);
        if (bounds.owns(snapshot.get("x").getAsDouble(), snapshot.get("z").getAsDouble())) {
            nativeMain.administrativeLanding = new JsonObject();
            for (String field : List.of("x", "y", "z")) nativeMain.administrativeLanding.add(field, snapshot.get(field));
            var nativeSpecial = new ZoneResidentPlayer(preview.target(), preview.scope());
            nativeSpecial.startBeforePromotion = authorization.deepCopy();
            var special = zonePlayerEndpoint(preview.target(), preview.scope(), nativeSpecial, "ACTIVATING");
            var grant = handoff.crossInitial(main, special, seal.revision(), safePosition);
            foregroundWait = foregroundWait(grant.authority().crossingId, grant.authority().playerEpoch, main.scope(), safePosition);
        } else {
            zoneWrite("zoneArmActivation", authorization.deepCopy(), UUID.randomUUID());
            zoneNative(preview.target(), "zoneStartTarget", "ZONE_TARGET_ACTIVE", authorization.deepCopy(), 20000);
        }
        openZoneControllers(preview, stage, player, handoff, bounds, authorization.get("scopeEpoch").getAsLong());
    }

    private void openZoneControllers(ZonePreview preview, ZoneStaging stage, UUID player, ZonePlayerHandoff handoff,
                                     ZoneBounds bounds, long epoch) throws Exception {
        bindZoneEnvironment(stage.id(), epoch);
        zonePlayers = new ZonePlayers(player, handoff, bounds);
        zoneMotionCursor = zoneNativeReady = null;
        handoff.bindViews(sessionId, preview.scope());
        var authority = handoff.authority();
        zoneViewPlayerEpoch = authority.playerEpoch;
        zoneSurface.layout(bounds, authority.playerEpoch, !ZoneProtocol.MAIN.equals(authority.scope));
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
            registration = zoneRegistration(id);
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
            zoneWrite("zoneReopen", basis, UUID.randomUUID());
            long epoch = Math.addExact(oldEpoch, 1);
            var targetBasis = zoneBasis(stage, seal, epoch);
            zoneNative(preview.target(), "zoneStartTarget", "ZONE_TARGET_ACTIVE", targetBasis, 20000);
            remountResidentPlayer(preview, stage, epoch);
            resumeZoneSource(true);
            zonePreview = new ZonePreview(preview.target(), preview.scope(), epoch, preview.world(), "ZONE_ACTIVE");
            zoneSurface.activate();
            showZoneBorder(stage, "ACTIVE");
            log("时区已按登记实例重开 " + stage.id() + " scopeEpoch=" + epoch);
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
        long writerEpoch = worldService.requireWriter(active).epoch;
        var handoff = new ZonePlayerHandoff(worldService, player, active, writerEpoch);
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
                zoneWrite("zonePlayerStep", abort, UUID.randomUUID());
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
            zoneWrite("zoneRemountPlayer", query, crossing);
            handoff.recover(endpoint);
        }
        var bounds = ZoneBounds.registered(zoneRegistration(stage.id()), -64, 320);
        openZoneControllers(preview, stage, player, handoff, bounds, epoch);
    }

    private ZoneResidentPlayer zoneResident(String scope) throws IOException {
        if (ZoneProtocol.MAIN.equals(scope)) return new ZoneResidentPlayer(active, scope);
        if (zonePreview != null && zonePreview.scope().equals(scope)) return new ZoneResidentPlayer(zonePreview.target(), scope);
        throw new IOException("玩家写权不属于当前常驻双域");
    }

    private void pumpZoneMotion() throws Exception {
        if (zonePreview == null || !zonePreview.action().equals("ZONE_ACTIVE") || zonePlayers == null) return;
        if (zoneNativeReady != null) {
            ZoneMotionSignal ready = zoneNativeReady;
            var fast = fastResume;
            boolean applied = false;
            if (fast != null && fast.crossing().equals(ready.crossing)) {
                try {
                    control(fast.target(), fast, ZoneHandoffControl.Action.READY,
                        AtomicFiles.objectOf("inputSeq", ready.input, "epoch", ready.epoch)).get();
                    applied = true;
                } catch (ExecutionException unavailable) {
                    Nexus.bridge().diagnostics.put("zonePreparedReadyFallback", unavailable.getCause().toString());
                }
            }
            try {
                if (!applied) zoneResident(ready.scope).nativePlayer("zonePlayerReady", ready.crossing, ready.epoch, ready.input);
            } catch (NativeReplyPending late) {
                // The durable input ACK already owns this epoch. Reissue READY without revoking terrain authority.
                Nexus.bridge().diagnostics.put("zoneNativeReadyPending", late.getMessage());
                return;
            } catch (Exception failed) {
                try { disconnect(false, "原生玩家回执失败 " + failed); }
                catch (Exception recovery) { failed.addSuppressed(recovery); }
                throw failed;
            }
            recordStage(ZoneTelemetry.Event.INPUT_APPLIED, ready.crossing,
                fast == null ? null : fast.source().instance(), zoneResident(ready.scope).instance, ready.epoch, ready.input,
                ZoneTelemetry.Clock.coordinatorReceipt(), null);
            Nexus.bridge().diagnostics.remove("zoneNativeReadyPending");
            zoneNativeReady = null;
            fastResume = null;
            foregroundWait = null;
        }
        ZonePlayerHandoff handoff = zonePlayers.handoff();
        if (resolveExpiredForeground(handoff)) return;
        if (handoff.authority() == null) handoff.retryInterrupted();
        var authority = handoff.authority();
        if (authority == null) return;
        bindZonePlayerViews(handoff, authority.playerEpoch);
        var source = zoneResident(authority.scope);
        String motionChannel = motionChannel();
        if (motionChannel == null) return;
        JsonObject query = mailbox(source.instance, motionChannel);
        query.addProperty("afterEpoch", authority.playerEpoch);
        long afterInput = authority.lastInputSeq;
        if (zoneMotionCursor != null && zoneMotionCursor.epoch == authority.playerEpoch)
            afterInput = Math.max(afterInput, zoneMotionCursor.input);
        query.addProperty("afterInput", afterInput);
        collectWarm();
        ControlEvent control = nextMotion(source.instance, authority.playerEpoch, afterInput);
        if (control == null) {
            var prediction = warmEvent.getAndSet(null);
            if (prediction != null && authority.phase == ZoneProtocol.Phase.READY && prediction.instance().equals(source.instance))
                prepareWarm(source, prediction, authority);
        }
        JsonElement result = control == null ? worldService.callZone("zoneMotionAfter", query, UUID.randomUUID()) : control.message().body();
        if (!result.isJsonObject()) return;
        ZoneMotionSignal signal = ZoneMotionSignal.read(result.getAsJsonObject());
        if (signal.epoch != authority.playerEpoch || !signal.scope.equals(authority.scope) || !signal.player.equals(zonePlayers.id())) return;
        if (signal.kind == ZoneMotionSignal.Kind.INPUT_ACK) {
            if (!signal.crossing.equals(authority.crossingId)) return;
            handoff.acknowledgeNativeInput(signal.scope, signal.epoch, signal.input);
            zoneMotionCursor = zoneNativeReady = signal;

            log("时区首条真实输入已确认 crossingId=" + signal.crossing + " playerEpoch=" + signal.epoch + " inputSeq=" + signal.input);
            return;
        }
        if (authority.phase != ZoneProtocol.Phase.READY) return;
        var sweep = ZoneMotionSignal.sweep(signal.crossing, signal.player, signal.scope, signal.epoch, signal.input,
            zonePlayers.bounds(), signal.from, signal.through);
        if (sweep == null || !sweep.landing.json().equals(signal.landing.json())) throw new IOException("主机无法重放原生边界交点");
        zoneMotionCursor = signal;
        sync.prewarmLanding(signal.landing);
        boolean fromMain = ZoneProtocol.MAIN.equals(signal.scope);
        var destination = zoneResident(fromMain ? zonePreview.scope() : ZoneProtocol.MAIN);
        JsonObject from = signal.from.json();
        from.addProperty("dimension", "minecraft:overworld");
        JsonObject safe = fromMain ? from : null;
        log("原生越界意图 crossingId=" + signal.crossing + " playerEpoch=" + signal.epoch + " inputSeq=" + signal.input);
        var offer = warmed;
        warmed = warming = null;
        warmEvent.set(null);
        var ticket = offer == null ? null : offer.ticket();
        boolean hot = ticket != null && offer.expires() >= System.nanoTime() && ticket.crossing().equals(signal.crossing)
            && ticket.playerEpoch() == signal.epoch && ticket.borderRevision() == zoneBorderRevision && handoffAvailable();
        recordStage(ZoneTelemetry.Event.CROSS_DETECTED, signal.crossing, source.instance, destination.instance, signal.epoch, signal.input,
            control == null ? ZoneTelemetry.Clock.coordinatorReceipt() : control.receipt(), hot ? "BOUNDARY_PREDICTION" : null);
        handoff.observe((event, id, epoch, input) -> recordStage(event, id, source.instance, destination.instance,
            epoch, input, ZoneTelemetry.Clock.coordinatorReceipt(), hot ? "BOUNDARY_PREDICTION" : null));
        foregroundWait = foregroundWait(signal.crossing, Math.addExact(signal.epoch, 1), source.scope, from);
        ZonePlayerHandoff.Grant grant;
        if (hot) {
            var sourceEndpoint = new ZonePlayerHandoff.Endpoint(source.scope, ticket.source().scopeEpoch(), source);
            var targetEndpoint = new ZonePlayerHandoff.Endpoint(destination.scope, ticket.target().scopeEpoch(), destination);
            grant = handoff.crossPrepared(sourceEndpoint, targetEndpoint, ticket, signal.input, safe,
                resultReceipt -> recordJournal(ticket, signal.input, resultReceipt));
        } else {
            grant = handoff.cross(zonePlayerEndpoint(source.instance, source.scope, source),
                zonePlayerEndpoint(destination.instance, destination.scope, destination), signal.crossing, signal.input, safe);
        }
        if (fastResume == null)
            recordStage(ZoneTelemetry.Event.TARGET_APPLIED, signal.crossing, source.instance, destination.instance,
                grant.authority().playerEpoch, signal.input, ZoneTelemetry.Clock.coordinatorReceipt(), null);
        bindZonePlayerViews(handoff, grant.authority().playerEpoch);
        foregroundWait = foregroundWait(signal.crossing, grant.authority().playerEpoch, source.scope, from);
        log("原生玩家写权已提交 crossingId=" + signal.crossing + " playerEpoch=" + grant.authority().playerEpoch);
    }

    private static ForegroundWait foregroundWait(UUID crossing, long epoch, String source, JsonObject from) {
        return new ForegroundWait(crossing, epoch, source, from, System.nanoTime() + FOREGROUND_TIMEOUT_NS);
    }

    private boolean resolveExpiredForeground(ZonePlayerHandoff handoff) throws Exception {
        var waiting = foregroundWait;
        if (waiting == null || System.nanoTime() < waiting.deadline()) return false;
        var config = sync.config();
        var target = waiting.sourceScope().equals(ZoneProtocol.MAIN) ? sync.peerWindow() : sync.localWindow();
        boolean focused = config != null && config.epoch() == waiting.targetEpoch() && ZoneWindowHandoff.Status.focused(target, config);
        var ready = handoff.resolvePresentation(waiting.crossing(), waiting.targetEpoch(), focused, waiting.sourceScope(), waiting.from());
        if (ready == null) {
            if (handoff.authority() != null && handoff.authority().phase == ZoneProtocol.Phase.READY) foregroundWait = null;
            return false;
        }
        try {
            var authority = ready.authority();
            bindZonePlayerViews(handoff, authority.playerEpoch);
            zoneResident(authority.scope).nativePlayer(focused ? "zonePlayerSettle" : "zonePlayerRestore",
                waiting.crossing(), authority.playerEpoch);
            Nexus.bridge().diagnostics.put("zoneForegroundResolution", focused ? "settled" : "returned_to_source");
            log("前台接续已结算 crossingId=" + waiting.crossing() + " playerEpoch=" + authority.playerEpoch
                + " mode=" + (focused ? "focused" : "restored_source"));
            foregroundWait = null;
            fastResume = null;
            return true;
        } catch (Exception failed) {
            try { disconnect(false, "前台接续恢复失败 " + failed); }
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
            sync.prewarmLanding(prediction.landing);
            var snapshot = offer.message().body().getAsJsonObject("snapshot");
            var destination = zoneResident(ZoneProtocol.MAIN.equals(source.scope) ? zonePreview.scope() : ZoneProtocol.MAIN);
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
            Nexus.bridge().diagnostics.put("zonePreparedFallback", unavailable.toString());
        }
    }

    private void recordJournal(ZonePreparedHandoff.Ticket ticket, long input, JsonObject receipt) {
        fastResume = ticket;
        ZoneTelemetry.Clock clock = ZoneTelemetry.Clock.local();
        var timing = receipt.getAsJsonObject("journal");
        if (timing != null) {
            var begin = new ZoneTelemetry.Clock(clock.clockKind(), clock.clockDomain(), timing.get("begin").getAsLong(), clock.qpcFrequency());
            clock = new ZoneTelemetry.Clock(clock.clockKind(), clock.clockDomain(), timing.get("durable").getAsLong(), clock.qpcFrequency());
            recordStage(ZoneTelemetry.Event.JOURNAL_BEGIN, ticket.crossing(), ticket.source().instance(), ticket.target().instance(),
                ticket.playerEpoch(), input, begin, "BOUNDARY_PREDICTION");
            Nexus.bridge().diagnostics.put("zoneHandoffJournal", timing);
        }
        recordStage(ZoneTelemetry.Event.COMMITTED_DURABLE, ticket.crossing(), ticket.source().instance(), ticket.target().instance(),
            receipt.get("newEpoch").getAsLong(), input, clock, "BOUNDARY_PREDICTION");
    }

    private void recordStage(ZoneTelemetry.Event event, UUID crossing, String before, String after, long epoch, long input,
                             ZoneTelemetry.Clock clock, String reason) {
        var timeline = sync.timeline();
        if (timeline != null) timeline.record(new ZoneTelemetry.Sample(sessionId, crossing, active, before, after,
            epoch, input, zoneResourceEpoch, -1, -1, "handoff", null, event, clock, reason, null));
    }

    private void bindZonePlayerViews(ZonePlayerHandoff handoff, long epoch) throws IOException {
        if (zoneViewPlayerEpoch == epoch) return;
        var authority = handoff.authority();
        if (authority == null || authority.playerEpoch != epoch) return;
        zoneSurface.authority(epoch, !ZoneProtocol.MAIN.equals(authority.scope));
        handoff.bindViews(sessionId, zonePreview.scope());
        zoneViewPlayerEpoch = epoch;
    }

    private void activateStagedZone() throws Exception {
        ZoneStaging stage = zoneStaging;
        ZonePreview preview = zonePreview;
        if (stage == null || preview == null || !preview.action().equals("ZONE_READY") || !alive(preview.target()))
            throw new IOException("当前会话没有就绪的时区观察端");
        var registration = zoneRegistration(stage.id());
        if (registration == null || !registration.get("state").getAsString().equals("CREATING"))
            throw new IOException("时区登记状态已经改变");
        zoneActivationSeal = sealZoneSource(stage, true);
        ZoneSeal seal = zoneActivationSeal;
        JsonObject activate = zoneBasis(stage, seal, preview.epoch());
        zoneNative(preview.target(), "zoneStageTarget", "ZONE_TARGET_STAGED", activate.deepCopy(), 45000);
        activate.add("profileFingerprint", registration.get("profileFingerprint"));
        zoneWrite("zoneActivate", activate, UUID.randomUUID());
        long epoch = Math.addExact(preview.epoch(), 1);
        JsonObject authorized = zoneBasis(stage, seal, epoch);
        zoneNative(active, "zoneInstallMain", "ZONE_MAIN_MIRROR", authorized.deepCopy(), 45000);
        bindZonePlayers(preview, stage, seal, authorized);
        resumeZoneSource(true);
        zonePreview = new ZonePreview(preview.target(), preview.scope(), epoch, preview.world(), "ZONE_ACTIVE");
        zoneSurface.activate();
        showZoneBorder(stage, "ACTIVE");
        zoneActivationSeal = null;
        zoneStaging = null;
        log("双侧原生列写权已接管 " + preview.scope() + " scopeEpoch=" + epoch);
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
        zoneSurface.deactivate();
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
            var registration = zoneRegistration(stage.id());
            if (registration != null) {
                String state = registration.get("state").getAsString();
                long epoch = registration.get("scopeEpoch").getAsLong();
                var args = AtomicFiles.objectOf("zoneId", stage.id(), "scopeEpoch", epoch);
                if (Set.of("CREATING", "ACTIVE", "UNLOCKING").contains(state)) {
                    zoneNative(active, "zonePauseSource", "ZONE_SOURCE_PAUSED", new JsonObject(), 45000);
                    if (state.equals("CREATING")) {
                        zoneWrite("zoneAbortCreate", args, UUID.randomUUID());
                    } else if (rollback.activation() != null && same(zoneQuery("zoneScope",
                            AtomicFiles.objectOf("scopeId", "zone:" + stage.id())), "state", "ACTIVATING")) {
                        zoneWrite("zoneCancelActivation", zoneBasis(stage, rollback.activation(), epoch), UUID.randomUUID());
                    } else {
                        zoneWrite("zoneDegrade", args, UUID.randomUUID());
                    }
                }
                latest = zoneRegistration(stage.id());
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
                    var registration = zoneRegistration(stage.id());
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
            log("时区已降级 " + stage.id() + " scopeEpoch=" + latest.get("scopeEpoch").getAsLong());
        } else {
            showZoneBorder(null, "ARCHIVED");
        }
        pendingRollback = null;
    }

    private void releasePeer() {
        LoopbackHub.Lease lease;
        synchronized (this) {
            lease = selected;
            selected = null;
            var peer = controlPeer;
            controlPeer = null;
            if (peer != null) peer.link().close();
            hub.revoke();
            warmEvent.set(null);
            motionEvents.clear();
            controlReplies.values().forEach(waiting -> waiting.result().completeExceptionally(new IOException("时区中继已结束")));
            controlReplies.clear();
        }
        zonePreview = null;
        zoneStaging = null;
        zoneActivationSeal = null;
        zonePlayers = null;
        zoneMotionCursor = zoneNativeReady = null;
        foregroundWait = null;
        warming = warmed = null;
        fastResume = null;
        nativePeerReady = false;
        nextPeerHealthCheck = 0;
        zoneViewPlayerEpoch = 0;
        storedItems = List.of();
        zoneSurface.deactivate();
        sync.resetPeer();
        if (lease != null) {
            try { closePeerChannels(lease.instance(), lease.settings().get("peerChannel").getAsString()); }
            catch (IOException unavailable) { if (!closed) log("时区命令通道清理失败 " + unavailable); }
        } else if (!closed) {
            try { worldService.call("clearZoneView", AtomicFiles.objectOf("session", sessionId)); }
            catch (IOException unavailable) { log("时区视图清理失败 " + unavailable); }
        }
    }
}
