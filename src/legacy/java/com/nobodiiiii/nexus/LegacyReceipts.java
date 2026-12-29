package com.nobodiiiii.nexus;

import com.google.gson.JsonParser;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Receipt;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.PortStorage;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.*;

/** Per-native-chunk projection bits and transfer receipts, saved with the inventory that was changed. */
final class LegacyReceipts {
    private static final String TAG = "EpochNexusBoundary";
    private static final Map<Chunk,LegacyReceipts> PAGES = new WeakHashMap<>();
    private static final int BYTES = 16 * 16 * 256 * 2;
    private final Map<UUID,Receipt> records = new HashMap<>();
    PortStorage ports = new PortStorage();
    private byte[] projection;

    static LegacyReceipts of(WorldServer world, int x, int z) {
        return of(LegacyBlocks.chunk(world, x >> 4, z >> 4));
    }

    static LegacyReceipts of(Chunk chunk) {
        synchronized (PAGES) { return PAGES.computeIfAbsent(chunk, unused -> new LegacyReceipts()); }
    }

    static void load(Chunk chunk, NBTTagCompound data) {
        if (!data.hasKey(TAG, 10)) return;
        NBTTagCompound payload = data.getCompoundTag(TAG);
        LegacyReceipts entry = new LegacyReceipts();
        if (payload.hasKey("ports",7))
            entry.ports = PortStorage.read(payload.getByteArray("ports"),LegacyTerrainAccess.chunkX(chunk),LegacyTerrainAccess.chunkZ(chunk));
        if (payload.hasKey("flags", 7)) {
            byte[] flags = payload.getByteArray("flags");
            if (flags.length == BYTES) entry.projection = flags;
        }
        NBTTagList list = payload.getTagList("receipts", 10);
        for (int n = 0; n < list.tagCount(); n++) {
            String encoded = list.getCompoundTagAt(n).getString("value");
            Receipt receipt = Receipt.read(new JsonParser().parse(encoded).getAsJsonObject());
            entry.records.put(receipt.transfer().txId(), receipt);
        }
        synchronized (PAGES) { PAGES.put(chunk, entry); }
    }

    static void save(Chunk chunk, NBTTagCompound data) {
        LegacyReceipts entry;
        synchronized (PAGES) { entry = PAGES.get(chunk); }
        if (entry == null) return;
        synchronized (entry) {
            byte[] ports = entry.ports.snapshot();
            if (entry.records.isEmpty() && entry.projection == null && ports == null) {
                data.removeTag(TAG);
                return;
            }
            NBTTagCompound payload = new NBTTagCompound();
            if (ports != null) payload.setByteArray("ports",ports);
            if (entry.projection != null) payload.setByteArray("flags", entry.projection.clone());
            NBTTagList list = new NBTTagList();
            for (Receipt receipt : entry.records.values()) {
                NBTTagCompound item = new NBTTagCompound();
                item.setString("value", receipt.json().toString());
                list.appendTag(item);
            }
            payload.setTag("receipts", list);
            data.setTag(TAG, payload);
        }
    }

    private static int offset(long p) {
        return ((ZoneCells.y(p) << 8) | ((ZoneCells.z(p) & 15) << 4) | (ZoneCells.x(p) & 15)) * 2;
    }

    synchronized int flags(long p, int meta) {
        int at = offset(p);
        int packed = projection != null && at >= 0 && at < BYTES
            ? (projection[at] & 255) | (projection[at + 1] & 255) << 8 : 0;
        if (packed == 0 || LegacyPlatform.proxyMeta(ProxyBlockFlags.unpack(packed)) != meta)
            throw new IllegalStateException("占位记录缺失或与原生方块不符 (" +
                ZoneCells.x(p) + ", " + ZoneCells.y(p) + ", " + ZoneCells.z(p) + ")");
        return packed;
    }

    synchronized void flags(long p, int packed, WorldServer world, int x, int z) {
        if (packed == 0 && projection == null) return;
        int at = offset(p);
        if (projection == null) projection = new byte[BYTES];
        if (projection[at] == (byte) packed && projection[at + 1] == (byte)(packed >>> 8)) return;
        projection[at] = (byte) packed;
        projection[at + 1] = (byte) (packed >>> 8);
        LegacyBlocks.dirty(LegacyBlocks.chunk(world, x >> 4, z >> 4));
    }

    synchronized Receipt read(Transfer tx) {
        Receipt previous = records.get(tx.txId());
        if (previous != null && !previous.transfer().equals(tx)) throw new IllegalArgumentException("Transfer ID reused");
        return previous;
    }
    synchronized void record(Receipt receipt) { records.put(receipt.transfer().txId(), receipt); }
    synchronized boolean completed(UUID id) { return records.remove(id) != null; }
}
