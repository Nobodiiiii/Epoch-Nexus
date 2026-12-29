package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.nobodiiiii.nexus.bridge.ItemIdentity;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** Session ledger. Only unresolved jobs cross a clean session boundary. */
public final class BoundaryTransferLedger implements AutoCloseable {
    public enum Kind { ITEM, FLUID, ENERGY }
    public enum Phase { PENDING_DEBIT, IN_FLIGHT, CREDITED, ROLLED_BACK }
    public enum ReceiptState { DEBITED, CREDITED, REJECTED, SETTLED, ROLLED_BACK }
    public enum Next { WAIT, DEBIT_SOURCE, CREDIT_TARGET, REJECT_TARGET, SETTLE_SOURCE, ROLLBACK_SOURCE, DONE }

    public static final int MAX_WORK_PER_TICK = 64;
    static final int RECENT_LIMIT = MAX_WORK_PER_TICK * 8;
    private static final Pattern RESOURCE_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    public record Endpoint(String instanceId, int x, int y, int z) {
        public Endpoint {
            BlockBoxManifest.requireInstance(instanceId);
            BlockBoxManifest.requirePosition(x, y, z);
        }

        JsonObject json() { return AtomicFiles.objectOf("instanceId", instanceId, "x", x, "y", y, "z", z); }

        static Endpoint read(JsonObject data) {
            return new Endpoint(BoxJson.string(data.get("instanceId")), BoxJson.integer(data.get("x")),
                BoxJson.integer(data.get("y")), BoxJson.integer(data.get("z")));
        }
    }

    /** Shared key for balancing, reservations and stock. Receipt equality remains exact. */
    record ResourceKey(Kind kind, ItemIdentity item, String fluidId, String fluidTag) {
        boolean matches(Resource value) {
            return value!=null && kind==value.kind() && (item!=null ? item.equals(value.item().identity())
                : fluidId.equals(value.fluidId()) && fluidTag.equals(value.fluidTag()));
        }
    }

    /** The native quantity may exceed the item codec's count field. Keep only a unit
     * in the descriptor. Receipts retain the exact request, matching uses its identity. */
    public record Resource(Kind kind, long amount, PortableItem item, String fluidId, String fluidTag) {
        public Resource(Kind kind, String id, long amount, String nbt) {
            this(kind, amount, kind == Kind.ITEM ? new PortableItem(new ItemIdentity(id,nbt),1,null,"",0) : null,
                kind == Kind.ITEM ? "" : id, kind == Kind.ITEM ? "" : nbt);
        }

        public Resource {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(fluidId);
            Objects.requireNonNull(fluidTag);
            if (amount <= 0 || (kind == Kind.ITEM) != (item != null)
                || item != null && (item.count()!=1 || item.slot()!=null || item.identity().data().length()>16_384
                    || item.identity().id().length()>256)
                || (kind == Kind.FLUID ? fluidTag.length()>16_384 || fluidId.length()>256 || !RESOURCE_ID.matcher(fluidId).matches()
                    : !fluidId.isEmpty() || !fluidTag.isEmpty()))
                throw new IllegalArgumentException("无效边界转运资源");
        }

        public String id() { return item == null ? fluidId : item.identity().id(); }
        public String nbt() { return item == null ? fluidTag : item.identity().data(); }
        ResourceKey key() { return new ResourceKey(kind,item==null ? null : item.identity(),fluidId,fluidTag); }
        public boolean sameIdentity(Resource other) { return key().matches(other); }
        public Resource withAmount(long count) { return count == amount ? this : new Resource(kind, count, item, fluidId, fluidTag); }
        public static Resource item(PortableItem unit, long amount) { return new Resource(Kind.ITEM,amount,unit,"",""); }
        public static Resource energy(long amount) { return new Resource(Kind.ENERGY, "", amount, ""); }

        JsonObject json() {
            var data=AtomicFiles.objectOf("kind",kind,"id",id(),"amount",amount,"nbt",nbt());
            if (item!=null) {
                if (!item.icon().isEmpty()) data.addProperty("icon",item.icon());
                if (item.limit()!=0) data.addProperty("limit",item.limit());
            }
            return data;
        }

        static Resource read(JsonObject data) {
            return read(Kind.valueOf(BoxJson.string(data.get("kind"))),data);
        }
        static Resource read(Kind kind,JsonObject data) {
            String id=BoxJson.string(data.get("id")), nbt=BoxJson.string(data.get("nbt"));
            long amount=BoxJson.number(data.get("amount"));
            if (kind!=Kind.ITEM) return new Resource(kind,id,amount,nbt);
            return item(new PortableItem(new ItemIdentity(id,nbt),1,null,
                data.has("icon") ? BoxJson.string(data.get("icon")) : "",
                data.has("limit") ? BoxJson.integer(data.get("limit")) : 0),amount);
        }
    }

    public record Transfer(UUID txId, UUID zoneId, long geometryRevision, long scopeEpoch,
                           Endpoint source, Endpoint target, Resource resource, int face, boolean returning) {
        public Transfer(UUID txId, UUID zoneId, long geometryRevision, long scopeEpoch,
                        Endpoint source, Endpoint target, Resource resource) {
            this(txId, zoneId, geometryRevision, scopeEpoch, source, target, resource, -1, false);
        }

        public Transfer {
            Objects.requireNonNull(txId);
            Objects.requireNonNull(zoneId);
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            Objects.requireNonNull(resource);
            if (geometryRevision < 0 || scopeEpoch < 1 || source.instanceId.equals(target.instanceId) || face < -1 || face > 5)
                throw new IllegalArgumentException("无效边界转运端点或代次");
        }

        public void validateFor(ResourceScope manifest) {
            boolean endpointsMatch = source.instanceId.equals(manifest.mainInstanceId()) && target.instanceId.equals(manifest.targetInstanceId())
                || source.instanceId.equals(manifest.targetInstanceId()) && target.instanceId.equals(manifest.mainInstanceId());
            boolean mirrored = source.x == target.x && source.y == target.y && source.z == target.z;
            boolean boundary = !mirrored && manifest.bounds().isBlockBox()
                && manifest.bounds().isBoundaryBlock(source.x, source.y, source.z)
                && manifest.bounds().isBoundaryBlock(target.x, target.y, target.z);
            if (manifest instanceof ResourceScope.Columns || !zoneId.equals(manifest.zoneId())
                || geometryRevision != manifest.geometryRevision() || scopeEpoch != manifest.scopeEpoch()
                || !endpointsMatch || !mirrored && !boundary)
                throw new IllegalArgumentException("转运与当前世界接口或坐标不符");
        }

        JsonObject json() {
            return AtomicFiles.objectOf("txId", txId, "zoneId", zoneId, "geometryRevision", geometryRevision, "scopeEpoch", scopeEpoch,
                "source", source.json(), "target", target.json(), "resource", resource.json(), "face", face, "returning", returning);
        }

        static Transfer read(JsonObject data) {
            return new Transfer(BoxJson.uuid(data.get("txId")), BoxJson.uuid(data.get("zoneId")),
                BoxJson.number(data.get("geometryRevision")), BoxJson.number(data.get("scopeEpoch")),
                Endpoint.read(data.getAsJsonObject("source")), Endpoint.read(data.getAsJsonObject("target")),
                Resource.read(data.getAsJsonObject("resource")), BoxJson.integer(data.get("face")),
                data.get("returning").getAsBoolean());
        }
    }

    /** An endpoint updates the receipt alongside its local balance on the server thread. */
    public record Receipt(Transfer transfer, ReceiptState state, long amount) {
        public Receipt(Transfer transfer, ReceiptState state) {
            this(transfer, state, state == ReceiptState.REJECTED || state == ReceiptState.ROLLED_BACK
                ? 0 : transfer.resource().amount());
        }

        public Receipt {
            Objects.requireNonNull(transfer);
            Objects.requireNonNull(state);
            boolean empty = state == ReceiptState.REJECTED || state == ReceiptState.ROLLED_BACK;
            if (amount < 0 || amount > transfer.resource().amount() || (amount == 0) != empty)
                throw new IllegalArgumentException("转运回执数量无效");
        }

        boolean source() { return state == ReceiptState.DEBITED || state == ReceiptState.SETTLED || state == ReceiptState.ROLLED_BACK; }
        Endpoint endpoint() { return source() ? transfer.source : transfer.target; }
        public JsonObject json() { return AtomicFiles.objectOf("transfer", transfer.json(), "state", state, "amount", amount); }
        public static Receipt read(JsonObject data) {
            return new Receipt(Transfer.read(data.getAsJsonObject("transfer")), ReceiptState.valueOf(BoxJson.string(data.get("state"))), BoxJson.number(data.get("amount")));
        }
    }

    public record Observation(boolean reachable, Receipt receipt) {
        public Observation {
            if (!reachable && receipt != null) throw new IllegalArgumentException("不可达的端点没有新回执");
        }
        public static Observation unavailable() { return new Observation(false, null); }
        public static Observation absent() { return new Observation(true, null); }
        public static Observation confirmed(Receipt receipt) { return new Observation(true, Objects.requireNonNull(receipt)); }
    }

    public record Entry(Transfer transfer, Phase phase, boolean settled) {
        public boolean complete() { return settled || phase == Phase.ROLLED_BACK; }
    }

    private final Path snapshot;
    private final FileChannel lock;
    private final LinkedHashSet<UUID> recent = new LinkedHashSet<>();
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final LinkedHashSet<UUID> pending = new LinkedHashSet<>();


    public static BoundaryTransferLedger open(Path snapshot) throws IOException {
        Files.createDirectories(snapshot.toAbsolutePath().getParent());
        var lock = FileChannel.open(snapshot.resolveSibling(snapshot.getFileName() + ".lock"),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lock.tryLock() == null) throw new IOException("方块盒转运账本已有写者");
            var ledger = new BoundaryTransferLedger(snapshot, lock);
            if (Files.exists(snapshot)) ledger.restore(AtomicFiles.readObject(snapshot));
            return ledger;
        } catch (IOException | RuntimeException | Error failure) {
            try { lock.close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            if (failure instanceof OverlappingFileLockException) throw new IOException("方块盒转运账本已有写者", failure);
            if (failure instanceof RuntimeException) throw new IOException("无效的待结算转运", failure);
            throw failure;
        }
    }

    private BoundaryTransferLedger(Path snapshot, FileChannel lock) {
        this.snapshot = snapshot;
        this.lock = lock;
    }

    private void restore(JsonObject root) throws IOException {
        if (BoxJson.integer(root.get("schema")) != 1) throw new IOException("无效的待结算转运格式");
        for (var element : root.getAsJsonArray("pending")) {
            var saved = element.getAsJsonObject();
            var transfer = Transfer.read(saved.getAsJsonObject("transfer"));
            var phase = Phase.valueOf(BoxJson.string(saved.get("phase")));
            if (phase == Phase.ROLLED_BACK || entries.containsKey(transfer.txId)) throw new IOException("无效或重复的待结算转运");
            install(new Entry(transfer, phase, false));
        }
    }

    public Entry entry(UUID txId) { return entries.get(txId); }

    public boolean hasPending() { return !pending.isEmpty(); }

    public Entry begin(Transfer transfer) throws IOException {
        requireOpen();
        Entry existing = entries.get(transfer.txId);
        if (existing != null) {
            if (!existing.transfer.equals(transfer)) throw new IllegalArgumentException("转运 ID 已绑定另一笔交易");
            return existing;
        }
        var entry = new Entry(transfer, Phase.PENDING_DEBIT, false);
        install(entry);
        return entry;
    }

    /** Round-robin visits only work that still needs a response. */
    public List<UUID> work(int budget) {
        if (budget < 0) throw new IllegalArgumentException("转运预算不能为负");
        int count = Math.min(pending.size(), Math.min(budget, MAX_WORK_PER_TICK));
        var next = new ArrayList<UUID>(count);
        var cursor = pending.iterator();
        while (next.size() < count) {
            next.add(cursor.next());
            cursor.remove();
        }
        pending.addAll(next);
        return List.copyOf(next);
    }

    public Next advance(UUID txId, Observation source, Observation target) throws IOException {
        return decide(txId, source, target, false);
    }

    public Next recover(UUID txId, Observation source, Observation target) throws IOException {
        return decide(txId, source, target, true);
    }

    private Next decide(UUID txId, Observation source, Observation target, boolean recovering) throws IOException {
        requireOpen();
        var entry = entries.get(txId);
        if (entry == null) throw new IllegalArgumentException("未知转运 ID");
        var debit = state(entry, source, true);
        var credit = state(entry, target, false);
        if (credit == ReceiptState.CREDITED && debit != null &&
            (target.receipt().amount() > source.receipt().amount()
                || debit == ReceiptState.SETTLED && source.receipt().amount() != target.receipt().amount()))
            throw inconsistent();
        if (entry.phase == Phase.ROLLED_BACK) {
            if (credit == ReceiptState.CREDITED || debit == ReceiptState.SETTLED) throw inconsistent();
            return Next.DONE;
        }
        if (entry.phase == Phase.CREDITED || credit == ReceiptState.CREDITED) {
            if (debit == ReceiptState.ROLLED_BACK || source.reachable && debit == null
                || target.reachable && credit != ReceiptState.CREDITED) throw inconsistent();
            if (entry.phase == Phase.PENDING_DEBIT) {
                if (debit == null) return Next.WAIT;
                entry = transition(entry, Phase.IN_FLIGHT, false);
            }
            if (entry.phase == Phase.IN_FLIGHT) entry = transition(entry, Phase.CREDITED, false);
            if (entry.settled) return Next.DONE;
            if (debit == ReceiptState.SETTLED) {
                transition(entry, Phase.CREDITED, true);
                return Next.DONE;
            }
            return debit == ReceiptState.DEBITED && credit == ReceiptState.CREDITED ? Next.SETTLE_SOURCE : Next.WAIT;
        }
        if (debit == ReceiptState.SETTLED) {
            if (target.reachable) throw inconsistent();
            return Next.WAIT;
        }
        if (credit == ReceiptState.REJECTED) {
            if (debit == ReceiptState.ROLLED_BACK) {
                transition(entry, Phase.ROLLED_BACK, false);
                return Next.DONE;
            }
            return source.reachable ? Next.ROLLBACK_SOURCE : Next.WAIT;
        }
        if (debit == ReceiptState.DEBITED) {
            if (entry.phase == Phase.PENDING_DEBIT) transition(entry, Phase.IN_FLIGHT, false);
            return target.reachable ? Next.CREDIT_TARGET : Next.WAIT;
        }
        if (!source.reachable || !target.reachable) return Next.WAIT;
        if (entry.phase == Phase.IN_FLIGHT && debit == null) throw inconsistent();
        return recovering || debit == ReceiptState.ROLLED_BACK ? Next.REJECT_TARGET : Next.DEBIT_SOURCE;
    }

    private static ReceiptState state(Entry entry, Observation observation, boolean source) throws IOException {
        var receipt = observation.receipt;
        if (receipt == null) return null;
        if (receipt.source() != source || !receipt.transfer.equals(entry.transfer)) throw inconsistent();
        return receipt.state;
    }

    private static IOException inconsistent() { return new IOException("边界转运回执冲突，保留当前资源预留等待恢复"); }

    private Entry transition(Entry before, Phase phase, boolean settled) throws IOException {
        var next = next(before, phase, settled);
        install(next);
        return next;
    }

    private static Entry next(Entry before, Phase phase, boolean settled) {
        boolean legal = switch (before.phase) {
            case PENDING_DEBIT -> !settled && (phase == Phase.IN_FLIGHT || phase == Phase.ROLLED_BACK);
            case IN_FLIGHT -> !settled && (phase == Phase.CREDITED || phase == Phase.ROLLED_BACK);
            case CREDITED -> phase == Phase.CREDITED && !before.settled && settled;
            case ROLLED_BACK -> false;
        };
        if (!legal) throw new IllegalArgumentException("无效边界转运阶段");
        return new Entry(before.transfer, phase, settled);
    }

    private void install(Entry entry) {
        UUID id = entry.transfer.txId;
        entries.put(id, entry);
        if (!entry.complete()) {
            pending.add(id);
            return;
        }
        pending.remove(id);
        recent.add(id);
        if (recent.size() > RECENT_LIMIT) {
            UUID oldest = recent.iterator().next();
            recent.remove(oldest);
            entries.remove(oldest);
        }
    }

    private void requireOpen() throws IOException {
        if (!lock.isOpen()) throw new IOException("转运账本已关闭");
    }

    @Override public void close() throws IOException {
        if (!lock.isOpen()) return;
        try (lock) {
            if (pending.isEmpty()) {
                Files.deleteIfExists(snapshot);
                return;
            }
            var jobs = new JsonArray(pending.size());
            for (var id : pending) {
                var entry = entries.get(id);
                jobs.add(AtomicFiles.objectOf("transfer", entry.transfer.json(), "phase", entry.phase));
            }
            AtomicFiles.atomicJson(snapshot, AtomicFiles.objectOf("schema", 1, "pending", jobs));
        }
    }
}
