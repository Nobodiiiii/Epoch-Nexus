package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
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
import java.util.zip.CRC32C;

/** Single-writer coordinator log. Open, recovery and advancement run on the I/O worker. */
public final class BoundaryTransferLedger implements AutoCloseable {
    public enum Kind { ITEM, FLUID, ENERGY }
    public enum Phase { PENDING_DEBIT, IN_FLIGHT, CREDITED, ROLLED_BACK }
    public enum ReceiptState { DEBITED, CREDITED, REJECTED, SETTLED, ROLLED_BACK }
    public enum Next { WAIT, DEBIT_SOURCE, CREDIT_TARGET, REJECT_TARGET, SETTLE_SOURCE, ROLLBACK_SOURCE, DONE }

    public static final int MAX_WORK_PER_TICK = 64;
    private static final int MAX_RECORD_BYTES = 128 * 1024;
    private static final Pattern RESOURCE_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    public record Endpoint(String instanceId, int x, int y, int z) {
        public Endpoint {
            BlockBoxManifest.requireInstance(instanceId);
            ProxyDeltaBatch.validatePosition(x, y, z);
        }

        JsonObject json() { return AtomicFiles.objectOf("instanceId", instanceId, "x", x, "y", y, "z", z); }

        static Endpoint read(JsonObject data) {
            return new Endpoint(BoxJson.string(data.get("instanceId")), BoxJson.integer(data.get("x")),
                BoxJson.integer(data.get("y")), BoxJson.integer(data.get("z")));
        }
    }

    public record Resource(Kind kind, String id, long amount, String nbt) {
        public Resource {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(id);
            Objects.requireNonNull(nbt);
            if (amount <= 0 || nbt.length() > 16_384 || id.length() > 256
                || (kind == Kind.ENERGY ? !id.isEmpty() || !nbt.isEmpty() : !RESOURCE_ID.matcher(id).matches()))
                throw new IllegalArgumentException("无效边界转运资源");
        }

        public static Resource energy(long amount) { return new Resource(Kind.ENERGY, "", amount, ""); }

        JsonObject json() { return AtomicFiles.objectOf("kind", kind, "id", id, "amount", amount, "nbt", nbt); }

        static Resource read(JsonObject data) {
            return new Resource(Kind.valueOf(BoxJson.string(data.get("kind"))), BoxJson.string(data.get("id")),
                BoxJson.number(data.get("amount")), BoxJson.string(data.get("nbt")));
        }
    }

    public record Transfer(UUID txId, UUID zoneId, long geometryRevision, long scopeEpoch,
                           Endpoint source, Endpoint target, Resource resource) {
        public Transfer {
            Objects.requireNonNull(txId);
            Objects.requireNonNull(zoneId);
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            Objects.requireNonNull(resource);
            if (geometryRevision < 0 || scopeEpoch < 1 || source.instanceId.equals(target.instanceId))
                throw new IllegalArgumentException("无效边界转运端点或代次");
        }

        public void validateFor(BlockBoxManifest manifest) {
            boolean endpointsMatch = source.instanceId.equals(manifest.mainInstanceId()) && target.instanceId.equals(manifest.targetInstanceId())
                || source.instanceId.equals(manifest.targetInstanceId()) && target.instanceId.equals(manifest.mainInstanceId());
            if (!zoneId.equals(manifest.zoneId()) || geometryRevision != manifest.geometryRevision() || scopeEpoch != manifest.scopeEpoch()
                || !endpointsMatch || !manifest.bounds().isBoundaryBlock(source.x, source.y, source.z)
                || !manifest.bounds().isBoundaryBlock(target.x, target.y, target.z))
                throw new IllegalArgumentException("转运与当前方块盒边界不符");
        }

        JsonObject json() {
            return AtomicFiles.objectOf("txId", txId, "zoneId", zoneId, "geometryRevision", geometryRevision, "scopeEpoch", scopeEpoch,
                "source", source.json(), "target", target.json(), "resource", resource.json());
        }

        static Transfer read(JsonObject data) {
            return new Transfer(BoxJson.uuid(data.get("txId")), BoxJson.uuid(data.get("zoneId")),
                BoxJson.number(data.get("geometryRevision")), BoxJson.number(data.get("scopeEpoch")),
                Endpoint.read(data.getAsJsonObject("source")), Endpoint.read(data.getAsJsonObject("target")),
                Resource.read(data.getAsJsonObject("resource")));
        }
    }

    /** A receipt accompanies the same durable endpoint checkpoint as the resource and escrow change. */
    public record Receipt(Transfer transfer, ReceiptState state) {
        public Receipt {
            Objects.requireNonNull(transfer);
            Objects.requireNonNull(state);
        }

        boolean source() { return state == ReceiptState.DEBITED || state == ReceiptState.SETTLED || state == ReceiptState.ROLLED_BACK; }
        Endpoint endpoint() { return source() ? transfer.source : transfer.target; }
        JsonObject json() { return AtomicFiles.objectOf("transfer", transfer.json(), "state", state); }
        static Receipt read(JsonObject data) {
            return new Receipt(Transfer.read(data.getAsJsonObject("transfer")), ReceiptState.valueOf(BoxJson.string(data.get("state"))));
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

    private final FileChannel file;
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private final LinkedHashSet<UUID> pending = new LinkedHashSet<>();
    private boolean failed;

    public static BoundaryTransferLedger open(Path ledgerFile) throws IOException {
        Files.createDirectories(ledgerFile.toAbsolutePath().getParent());
        FileChannel file = FileChannel.open(ledgerFile, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            if (file.tryLock() == null) throw new IOException("方块盒转运账本已有写者");
            var ledger = new BoundaryTransferLedger(file);
            ledger.replay();
            return ledger;
        } catch (IOException | RuntimeException | Error failure) {
            try { file.close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            if (failure instanceof OverlappingFileLockException) throw new IOException("方块盒转运账本已有写者", failure);
            throw failure;
        }
    }

    private BoundaryTransferLedger(FileChannel file) { this.file = file; }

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
        append(AtomicFiles.objectOf("transfer", transfer.json()));
        install(entry);
        return entry;
    }

    /** Round-robin visits only work that still has a durable step to complete. */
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
        append(AtomicFiles.objectOf("txId", before.transfer.txId, "phase", phase, "settled", settled));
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
        entries.put(entry.transfer.txId, entry);
        if (entry.complete()) pending.remove(entry.transfer.txId);
        else pending.add(entry.transfer.txId);
    }

    private void append(JsonObject data) throws IOException {
        String envelope = AtomicFiles.objectOf("record", data, "crc32c", checksum(data)).toString();
        byte[] bytes = (envelope + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_RECORD_BYTES) throw new IOException("转运日志记录过大");
        try {
            ByteBuffer remaining = ByteBuffer.wrap(bytes);
            while (remaining.hasRemaining()) file.write(remaining);
            file.force(true);
        } catch (IOException uncertain) {
            failed = true;
            throw uncertain;
        }
    }

    private void replay() throws IOException {
        var chunk = ByteBuffer.allocate(8192);
        var line = new ByteArrayOutputStream();
        long offset = 0, lastRecord = 0;
        while (file.read(chunk) > 0) {
            chunk.flip();
            while (chunk.hasRemaining()) {
                byte b = chunk.get();
                offset++;
                if (b == '\n') {
                    replayLine(line);
                    line.reset();
                    lastRecord = offset;
                } else {
                    if (line.size() >= MAX_RECORD_BYTES - 1) throw new IOException("转运日志记录过大");
                    line.write(b);
                }
            }
            chunk.clear();
        }
        if (offset != lastRecord) file.truncate(lastRecord);
        file.force(true);
        file.position(lastRecord);
    }

    private void replayLine(ByteArrayOutputStream line) throws IOException {
        try {
            var envelope = JsonParser.parseString(line.toString(StandardCharsets.UTF_8)).getAsJsonObject();
            var data = envelope.getAsJsonObject("record");
            if (checksum(data) != BoxJson.number(envelope.get("crc32c"))) throw new IllegalArgumentException("校验和不符");
            if (data.has("transfer")) {
                var transfer = Transfer.read(data.getAsJsonObject("transfer"));
                if (entries.containsKey(transfer.txId)) throw new IllegalArgumentException("转运 ID 重复");
                install(new Entry(transfer, Phase.PENDING_DEBIT, false));
                return;
            }
            var old = entries.get(BoxJson.uuid(data.get("txId")));
            var settled = data.get("settled");
            if (old == null || settled == null || !settled.isJsonPrimitive() || !settled.getAsJsonPrimitive().isBoolean())
                throw new IllegalArgumentException("转运状态记录无效");
            install(next(old, Phase.valueOf(BoxJson.string(data.get("phase"))), settled.getAsBoolean()));
        } catch (RuntimeException invalid) {
            throw new IOException("转运日志含有无效的完整记录", invalid);
        }
    }

    private static long checksum(JsonObject data) {
        var crc = new CRC32C();
        crc.update(data.toString().getBytes(StandardCharsets.UTF_8));
        return crc.getValue();
    }

    private void requireOpen() throws IOException {
        if (failed || !file.isOpen()) throw new IOException("请重新打开转运账本以确认最终事务状态");
    }

    @Override public void close() throws IOException { file.close(); }
}
