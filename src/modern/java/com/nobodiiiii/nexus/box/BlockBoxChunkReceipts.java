package com.nobodiiiii.nexus.box;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Receipt;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.WeakHashMap;

/** Live receipts are objects. Only open operations go into the normal Anvil chunk save. */
final class BlockBoxChunkReceipts {
    private static final String KEY = "NexusBoxPendingTransfers";
    private static final String PORTS = "NexusWorldPortBalances";
    static boolean present(CompoundTag tag) { return tag.contains(KEY) || tag.contains(PORTS); }
    PortStorage ports = new PortStorage();
    private static final Map<LevelChunk, BlockBoxChunkReceipts> RECORDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static boolean listening;
    private final Map<UUID, Receipt> open = new HashMap<>();
    private final Map<UUID, Receipt> recent = new LinkedHashMap<>();
    static final int RECENT_LIMIT = 32;

    BlockBoxChunkReceipts() {}

    BlockBoxChunkReceipts(CompoundTag saved) {
        for (var key : saved.getAllKeys()) {
            var receipt = Receipt.read(JsonParser.parseString(
                new String(saved.getByteArray(key), StandardCharsets.UTF_8)).getAsJsonObject());
            if (!receipt.transfer().txId().toString().equals(key)) throw new IllegalArgumentException("Invalid chunk receipt id");
            open.put(receipt.transfer().txId(), receipt);
        }
    }

    synchronized CompoundTag snapshot() {
        var tag = new CompoundTag();
        open.forEach((id, receipt) -> tag.putByteArray(id.toString(), receipt.json().toString().getBytes(StandardCharsets.UTF_8)));
        return tag;
    }

    static synchronized void listen() {
        if (!listening) BoxPlatform.listenForReceipts();
        listening = true;
    }

    static synchronized void stop() {
        if (!listening) return;
        BoxPlatform.stopListeningForReceipts();
        listening = false;
        RECORDS.clear();
    }

    static void load(ChunkAccess source, CompoundTag root) {
        var chunk = full(source);
        if (chunk == null) return;
        var saved = root.getCompound(KEY);
        if (!saved.isEmpty() || root.contains(PORTS)) {
            var page = new BlockBoxChunkReceipts(saved);
            page.ports = PortStorage.read(root.getByteArray(PORTS),chunk.getPos().x,chunk.getPos().z);
            RECORDS.put(chunk,page);
        }
    }

    static void save(ChunkAccess source, CompoundTag root) {
        var chunk = full(source);
        if (chunk == null) return;
        var records = RECORDS.get(chunk);
        if (records == null) return;
        var saved = records.snapshot();
        if (saved.isEmpty()) root.remove(KEY);
        else root.put(KEY, saved);
        byte[] balances = records.ports.snapshot();
        if (balances == null) root.remove(PORTS);
        else root.putByteArray(PORTS,balances);
    }

    private static LevelChunk full(ChunkAccess source) {
        return source instanceof LevelChunk full ? full : source instanceof ImposterProtoChunk wrapper ? wrapper.getWrapped() : null;
    }

    static BlockBoxChunkReceipts of(LevelChunk chunk) {
        if (!(chunk.getLevel() instanceof ServerLevel level) || !BlockBoxWorldStore.receiptColumn(level, chunk.getPos())) return null;
        return RECORDS.computeIfAbsent(chunk, ignored -> new BlockBoxChunkReceipts());
    }

    synchronized Receipt read(Transfer transfer) {
        var receipt = open.get(transfer.txId());
        if (receipt == null) receipt = recent.get(transfer.txId());
        if (receipt != null && !receipt.transfer().equals(transfer))
            throw new IllegalArgumentException("原生回执绑定另一笔转运");
        return receipt;
    }

    synchronized void record(Transfer transfer, Receipt receipt) {
        if (!transfer.equals(receipt.transfer())) throw new IllegalArgumentException("Mismatched chunk receipt");
        open.put(transfer.txId(), receipt);
    }

    /** Forget only after coordinator confirmation, never on a timer or merely on target credit. */
    synchronized boolean completed(UUID id) {
        var receipt = open.get(id);
        if (receipt == null || receipt.state() == BoundaryTransferLedger.ReceiptState.DEBITED) return false;
        open.remove(id);
        recent.put(id, receipt);
        if (recent.size() > RECENT_LIMIT) recent.remove(recent.keySet().iterator().next());
        return true;
    }
}
