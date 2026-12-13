package com.nobodiiiii.nexus.runtime;

import com.google.gson.*;
import com.nobodiiiii.nexus.zone.ZoneControlChannel;
import com.nobodiiiii.nexus.zone.ZoneFrameWire;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.runtime.WorldJson.*;

/** The authority lives in the game process that owns the native main world. */
public final class WorldAuthority implements AutoCloseable {
    private static final Set<String> CONTROL = Set.of("sendCommand", "nextCommand", "postStatus", "getStatus",
        "openPeerChannel", "closePeerChannel", "clearZoneView");
    private static final Set<String> PUBLISH = Set.of("definition", "save", "restore", "transfer");
    private static final Set<String> VIEW_CHANGES = Set.of("zonePlayerStep", "zoneEvacuate", "zoneRemountPlayer", ZonePreparedHandoff.COMMIT,
        "zoneDegrade", "zoneReopen", "zoneRestoreMainPlayer", "zoneBeginUnlock", "zoneArchive", "zoneAbortCreate", "zoneActivate", "zoneCancelActivation",
        "zoneAppendColumn", "zoneUndoAppend", "zoneRemoveColumn");
    private final Path root;
    private final JournalTables keepOpen;
    private final WorldWriteLanes lanes = new WorldWriteLanes();
    private final Mailboxes mailboxes = new Mailboxes();
    private final ZoneViewRelay zoneViews = new ZoneViewRelay();

    public WorldAuthority(Path root, String world) throws IOException {
        this.root = root;
        WorldStore.initialize(root, world);
        keepOpen = WorldStore.connect(root);
        if (!java.nio.file.Files.isRegularFile(root.resolve("published-view.json"))) {
            try { publishView(keepOpen); }
            catch (IOException | RuntimeException failed) {
                keepOpen.close();
                throw failed;
            }
        }
    }

    public static boolean control(String operation) {
        return CONTROL.contains(operation) || ZoneMotionSignal.relayed(operation) || ZoneControlChannel.relayed(operation)
            || ZoneFrameWire.relayed(operation) || operation.equals("zoneWriteMetrics");
    }

    public JsonElement call(String op, JsonObject args, String id) throws IOException {
        try {
            if (op.equals("zoneWriteMetrics")) {
                WorldZones.requireProtocol(args);
                var stats = lanes.metrics();
                return object("controlDepth", stats.controlDepth(), "bulkDepth", stats.bulkDepth(),
                    "maxControlWaitNanos", stats.maxControlWaitNanos(), "maxControlSlotNanos", stats.maxControlSlotNanos(),
                    "maxBulkSlotNanos", stats.maxBulkSlotNanos(), "slowBulkSlots", stats.slowBulkSlots());
            }
            if (op.equals("clearZoneView")) {
                zoneViews.unbind(string(args, "session"));
                return value(true);
            }
            if (op.equals("closePeerChannel")) zoneViews.unbind(string(args, "session"));
            if (CONTROL.contains(op) || ZoneMotionSignal.relayed(op) || ZoneControlChannel.relayed(op))
                return mailboxes.dispatch(op, args);
            if (ZoneFrameWire.relayed(op)) return zoneViews.dispatch(op, args);
            try (var db = WorldStore.connect(root, lanes)) {
                if (op.equals("zoneBindView") || op.equals("zoneBindPreview")) return zoneViews.bind(db, args, op.equals("zoneBindPreview"));
                JsonElement result = WorldStore.operate(db, op, args, id, null);
                if (op.equals(ZonePreparedHandoff.COMMIT) && db.appendTiming() != null) {
                    var timing = db.appendTiming();
                    result.getAsJsonObject().add("journal", object("begin", timing.encodeAt(), "durable", timing.durableAt(),
                        "queueNanos", timing.acquiredAt() - timing.queuedAt(), "validationNanos", timing.encodeAt() - timing.acquiredAt(),
                        "encodeNanos", timing.appendAt() - timing.encodeAt(), "appendNanos", timing.forceAt() - timing.appendAt(),
                        "forceNanos", timing.durableAt() - timing.forceAt()));
                }
                if (VIEW_CHANGES.contains(op)) zoneViews.revalidate(db);
                if (PUBLISH.contains(op) && !(op.equals("transfer") && flag(args, "hot")))
                    synchronized (this) { publishView(db); }
                return result;
            }
        } catch (UncheckedIOException failed) {
            throw new IOException("世界日志暂不可用", failed.getCause());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted world request", stopped);
        } catch (WorldStore.Conflict denied) {
            throw new com.nobodiiiii.nexus.bridge.WorldService.Conflict(denied.getMessage());
        } catch (IllegalArgumentException rejected) {
            if (op.startsWith("zone")) throw new com.nobodiiiii.nexus.bridge.WorldService.Rejected(rejected.getMessage());
            throw new IOException(rejected.getMessage(), rejected);
        }
    }

    @Override public void close() { keepOpen.close(); }
    private void publishView(JournalTables db) throws IOException {
        JsonObject view = db.transaction(false, () -> {
            JournalTables.Row row = db.row("SELECT id,selected,definition FROM @world");
            if (row == null || row.bytes(2) == null || row.bytes(2).length == 0) return null;
            JsonObject definition = parse(row.bytes(2)).getAsJsonObject();
            String selected = row.string(1);
            JsonObject snapshot = null;
            if (selected != null && !selected.isEmpty()) {
                WorldStore.Checkpoint saved = WorldStore.findCheckpoint(db, selected);
                snapshot = compressed(saved.snapshot()).getAsJsonObject();
                definition = WorldDefinition.overlay(definition, snapshot.getAsJsonObject("settings").getAsJsonObject("values"));
            }
            JsonObject result = object("worldId", row.string(0), "checkpoint", selected, "definition", definition);
            if (snapshot != null) {
                JsonObject player = new JsonObject();
                for (String key : List.of("dimension", "x", "y", "z"))
                    if (snapshot.has(key)) player.add(key, snapshot.get(key));
                result.add("player", player);
                result.add("version", get(snapshot, "version"));
            }
            return result;
        });
        if (view != null) AtomicFiles.atomicBytes(root.resolve("published-view.json"), encode(view));
    }

    private static final class Mailboxes {
        private record ChannelId(String session, String instance, String peer) {}
        private static final class Channel {
            long sequence;
            JsonElement command = JsonNull.INSTANCE, status = JsonNull.INSTANCE;
            ZoneMotionSignal motion;
            final Map<String, JsonObject> requests = new LinkedHashMap<>(), receipts = new LinkedHashMap<>();
        }
        private final Map<ChannelId,Channel> channels = new HashMap<>();

        synchronized JsonElement dispatch(String op, JsonObject args) throws InterruptedException, IOException {
            ChannelId id = new ChannelId(string(args, "session"), string(args, "instance"), string(args, "peerChannel", ""));
            if (op.equals("openPeerChannel")) {
                WorldZones.requireUuid(id.peer());
                channels.putIfAbsent(id, new Channel());
                return value(true);
            }
            if (op.equals("closePeerChannel")) {
                channels.remove(id);
                notifyAll();
                return value(true);
            }
            Channel channel = id.peer().isEmpty() ? channels.computeIfAbsent(id, ignored -> new Channel()) : channels.get(id);
            if (channel == null) throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Epoch Nexus peer command channel closed");
            if (ZoneControlChannel.relayed(op)) return zoneControl(channel, op, args);
            switch (op) {
                case "sendCommand" -> {
                    channel.command = args.get("command");
                    channel.sequence++;
                    notifyAll();
                    return value(channel.sequence);
                }
                case "nextCommand" -> {
                    long after = number(args, "after");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (channels.get(id) == channel && channel.sequence == after && await(deadline)) { }
                    if (channels.get(id) != channel) throw new com.nobodiiiii.nexus.bridge.WorldService.Unavailable("Epoch Nexus peer command channel closed");
                    return object("seq", channel.sequence, "command", channel.command);
                }
                case "postStatus" -> {
                    channel.status = args.get("status");
                    notifyAll();
                    return value(true);
                }
                case "zonePostMotion" -> {
                    WorldZones.requireProtocol(args);
                    var signal = ZoneMotionSignal.read(args.getAsJsonObject("motion"));
                    var previous = channel.motion;
                    if (previous == null || signal.newerThan(previous.epoch, previous.input)) channel.motion = signal;
                    // A retry keeps the first authoritative sample for this sequence.
                    return value(true);
                }
                case "zoneMotionAfter" -> {
                    WorldZones.requireProtocol(args);
                    var signal = channel.motion;
                    return signal != null && signal.newerThan(number(args, "afterEpoch", -1), number(args, "afterInput", -1))
                        ? signal.json() : JsonNull.INSTANCE;
                }
                default -> {
                    JsonElement wait = get(args, "waitFor");
                    if (wait.isJsonArray() && !wait.getAsJsonArray().isEmpty()) {
                        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(50);
                        JsonElement command = get(args, "commandId");
                        while (channels.get(id) == channel && !acknowledged(channel.status, wait.getAsJsonArray(), command)
                            && await(deadline)) { }
                    }
                    return channel.status;
                }
            }
        }

        private JsonElement zoneControl(Channel channel, String op, JsonObject args) throws InterruptedException {
            WorldZones.requireProtocol(args);
            if (!string(args, "instance").equals("nexus-zone-host"))
                throw new IllegalArgumentException("Invalid zone coordinator channel");
            if (op.equals("zoneNextControl"))
                return channel.requests.isEmpty() ? JsonNull.INSTANCE : channel.requests.values().iterator().next();
            String request = WorldZones.requireUuid(string(args, "requestId"));
            switch (op) {
                case "zoneSubmitControl" -> {
                    if (channel.requests.containsKey(request) || channel.receipts.containsKey(request)) return value(true);
                    if (channel.requests.size() >= 8) return value(false);
                    String source = string(args, "source"), action = string(args, "action");
                    JsonObject arguments = args.getAsJsonObject("arguments");
                    if (!source.matches("[A-Za-z0-9_.-]{1,128}") || arguments == null || encode(arguments).length > 4096
                        || !Set.of("create", "border", "unlock", "unlockAll", "evacuate").contains(action)) throw new IllegalArgumentException("Invalid zone control request");
                    channel.requests.put(request, object("requestId", request, "source", source, "action", action, "arguments", arguments));
                    return value(true);
                }
                case "zoneFinishControl" -> {
                    if (channel.requests.remove(request) == null) return value(channel.receipts.containsKey(request));
                    channel.receipts.put(request, object("success", flag(args, "success"), "message", string(args, "message")));
                    if (channel.receipts.size() > 64) channel.receipts.remove(channel.receipts.keySet().iterator().next());
                    notifyAll();
                    return value(true);
                }
                case "zoneControlResult" -> {
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                    while (!channel.receipts.containsKey(request) && await(deadline)) { }
                    JsonObject receipt = channel.receipts.get(request);
                    return receipt != null ? receipt : JsonNull.INSTANCE;
                }
                default -> throw new IllegalArgumentException("Unknown zone control operation");
            }
        }

        private boolean await(long deadline) throws InterruptedException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
            return true;
        }

        private static boolean acknowledged(JsonElement status, JsonArray phases, JsonElement command) {
            if (!status.isJsonObject()) return false;
            JsonObject data = status.getAsJsonObject();
            if (!get(data, "commandId").equals(command)) return false;
            JsonElement phase = get(data, "phase");
            String name = string(data, "phase", "");
            return name.equals("ERROR") || phases.contains(phase)
                && (!(name.equals("IMPORTED") || name.equals("MOUNTED")) || flag(data, "clientReady"));
        }
    }
}
