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
import java.util.WeakHashMap;

/** A receipt is saved in the same Anvil chunk as the native balance, even across BE replacement. */
final class BlockBoxChunkReceipts {
    private static final String KEY = "NexusBoxTransferReceipts";
    private static final Map<LevelChunk, BlockBoxChunkReceipts> RECORDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static boolean listening;
    private final CompoundTag receipts;

    private BlockBoxChunkReceipts(CompoundTag receipts) { this.receipts = receipts; }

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
        if (!saved.isEmpty()) RECORDS.put(chunk, new BlockBoxChunkReceipts(saved.copy()));
    }

    static void save(ChunkAccess source, CompoundTag root) {
        var chunk = full(source);
        if (chunk == null) return;
        var records = RECORDS.get(chunk);
        if (records != null && !records.receipts.isEmpty()) root.put(KEY, records.receipts.copy());
    }

    private static LevelChunk full(ChunkAccess source) {
        return source instanceof LevelChunk full ? full : source instanceof ImposterProtoChunk wrapper ? wrapper.getWrapped() : null;
    }

    static BlockBoxChunkReceipts of(LevelChunk chunk) {
        if (!(chunk.getLevel() instanceof ServerLevel level) || !BlockBoxWorldStore.receiptColumn(level, chunk.getPos())) return null;
        return RECORDS.computeIfAbsent(chunk, ignored -> new BlockBoxChunkReceipts(new CompoundTag()));
    }

    Receipt read(Transfer transfer) {
        var bytes = receipts.getByteArray(transfer.txId().toString());
        if (bytes.length == 0) return null;
        var receipt = Receipt.read(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject());
        if (!receipt.transfer().equals(transfer)) throw new IllegalArgumentException("原生回执绑定另一笔转运");
        return receipt;
    }

    void record(Transfer transfer, Receipt receipt) {
        String id = transfer.txId().toString();
        if (receipt == null) receipts.remove(id);
        else receipts.putByteArray(id, receipt.json().toString().getBytes(StandardCharsets.UTF_8));
    }
}
