package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.ChunkPos;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class BlockBoxMailboxTest {
    public static void verify(Path world, BlockBoxManifest manifest) throws Exception {
        verifyReopen(manifest);
        verifyLeaves();
        verifyPendingTransfer(world, manifest.transition(BlockBoxManifest.State.ACTIVE));
        Path file = manifest.directory(world).resolve("proxy-peer.json");
        var boot = UUID.randomUUID();
        var bounds = manifest.bounds();
        var batch = new ProxyDeltaBatch(manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(), 1,
            List.of(new ProxyDeltaBatch.Change(bounds.minX, bounds.minY, bounds.minZ, ProxyBlockFlags.AIR)));
        for (var offer : List.of(
            new BlockBoxWorldStore.Offer(boot, 0, 0, true, true, false, 1, null, BlockBoxAutomation.Traffic.EMPTY),
            new BlockBoxWorldStore.Offer(boot, 1, 0, true, true, false, 2, batch, BlockBoxAutomation.Traffic.EMPTY),
            new BlockBoxWorldStore.Offer(boot, 1, 1, true, true, true, 3, null, BlockBoxAutomation.Traffic.EMPTY))) {
            BlockBoxWorldStore.write(file, manifest, offer);
            if (!offer.equals(BlockBoxWorldStore.read(file, manifest)))
                throw new AssertionError("方块盒初次连接、增量和空批次确认必须能通过实际文件往返");
        }
        var ack = AtomicFiles.readObject(file);
        ack.add("batch", com.google.gson.JsonNull.INSTANCE);
        Files.writeString(file, ack.toString());
        if (!BlockBoxWorldStore.read(file, manifest).projected()) throw new AssertionError("显式空批次保留同步完成标记");
        ack.addProperty("epoch", manifest.scopeEpoch() + 1);
        AtomicFiles.atomicJson(file, ack);
        if (BlockBoxWorldStore.read(file, manifest) != null) throw new AssertionError("空批次不能绕过代次检查");
    }

    private static void verifyLeaves() throws IOException {
        for (var leaves : List.of(Blocks.OAK_LEAVES, Blocks.BIRCH_LEAVES, Blocks.AZALEA_LEAVES)) {
            var expected = leaves.defaultBlockState().setValue(BlockStateProperties.DISTANCE, 3)
                .setValue(BlockStateProperties.PERSISTENT, true);
            var tag = NbtUtils.writeBlockState(expected);
            var properties = tag.getCompound("Properties");
            properties.putString("waterlogged", "false");
            if (BlockBoxMigrator.decode(tag) != expected) throw new AssertionError("干树叶应保留距离和持久属性");
            properties.putString("waterlogged", "true");
            if (expected.hasProperty(BlockStateProperties.WATERLOGGED)) {
                if (!BlockBoxMigrator.decode(tag).getValue(BlockStateProperties.WATERLOGGED))
                    throw new AssertionError("目标支持含水时必须保留水源");
            } else expectRejected(tag);
            properties.remove("waterlogged");
            properties.putString("unrecognized", "false");
            expectRejected(tag);
        }
        System.out.println("PASS 方块盒干树叶兼容、含水保护和未知属性拒绝");
    }

    private static void expectRejected(net.minecraft.nbt.CompoundTag tag) throws IOException {
        try {
            BlockBoxMigrator.decode(tag);
            throw new AssertionError("迁移不能静默丢失方块状态 " + tag);
        } catch (IOException expected) {
            if (!expected.getMessage().contains("缺少原生方块属性")) throw expected;
        }
    }

    private static void verifyPendingTransfer(Path world, BlockBoxManifest box) throws Exception {
        var b = box.bounds();
        var source = new Endpoint(box.targetInstanceId(), b.minX, b.minY, b.minZ);
        var target = new Endpoint(box.mainInstanceId(), b.minX, b.minY, b.minZ);
        var tx = new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
            source, target, new Resource(Kind.ITEM, "minecraft:oak_button", 1, ""));
        var path = box.directory(world).resolve("pending-test.jsonl");
        try (var ledger = BoundaryTransferLedger.open(path)) { ledger.begin(tx); }
        class Port implements BlockBoxCapabilityBridge.Port {
            volatile Receipt saved;
            public CompletableFuture<Observation> observe(Transfer transfer) {
                return CompletableFuture.completedFuture(saved == null ? Observation.absent() : Observation.confirmed(saved));
            }
            public CompletableFuture<Receipt> execute(Transfer transfer, Next action, Receipt proof) {
                if (action == Next.REJECT_TARGET && proof == null) saved = new Receipt(transfer, ReceiptState.REJECTED);
                else if (action == Next.ROLLBACK_SOURCE && proof != null && proof.state() == ReceiptState.REJECTED)
                    saved = new Receipt(transfer, ReceiptState.ROLLED_BACK);
                else throw new AssertionError("无扣款回执的旧请求不能重新扣款");
                return CompletableFuture.completedFuture(saved);
            }
        }
        var local = new Port();
        var remote = new Port();
        try (var host = new BlockBoxCapabilityLink(world, box, false, ignored -> local);
             var peer = new BlockBoxCapabilityLink(world, box, true, ignored -> remote);
             var bridge = new BlockBoxCapabilityBridge(path, box, host::port)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (long tick = 0; !bridge.idle() && System.nanoTime() < deadline; tick += 4) {
                bridge.tick(tick);
                peer.tick(tick);
                Thread.sleep(10);
            }
            if (!bridge.idle() || remote.saved == null || remote.saved.state() != ReceiptState.ROLLED_BACK)
                throw new AssertionError("空动作和空回执必须通过实际文件往返，恢复后解除变更阻塞", bridge.failure());
            bridge.closeAsync().get(2, TimeUnit.SECONDS);
        }
        System.out.println("PASS 文件信箱恢复未扣款的旧转运并解除时区变更阻塞");
    }

    private static void verifyReopen(BlockBoxManifest box) {
        var saved = new BlockBoxManifest(box.zoneId(), ZoneBounds.blockBox(80, 151, 14, 82, 156, 16),
            box.mainInstanceId(), box.targetInstanceId(), box.targetVersion(), BlockBoxManifest.State.DEGRADED, 25, 1);
        var loads = new BlockBoxWorldStore.LoadedColumns(saved);
        var expected = java.util.Set.of(new ChunkPos(4, 0), new ChunkPos(4, 1), new ChunkPos(5, 0), new ChunkPos(5, 1));
        for (var column : expected) {
            loads.mark(column);
            loads.mark(column);
        }
        loads.mark(new ChunkPos(6, 0));
        var late = new ChunkPos(4, 1);
        var reconciled = new java.util.ArrayList<ChunkPos>();
        loads.drain(column -> !column.equals(late) && reconciled.add(column));
        if (reconciled.size() != 3 || reconciled.contains(late)) throw new AssertionError("加载中的区块不得被强制读取");
        loads.drain(reconciled::add);
        loads.drain(reconciled::add);
        if (reconciled.size() != 4 || !java.util.Set.copyOf(reconciled).equals(expected))
            throw new AssertionError("跨区块旧方块盒和外沿应在区块就绪后各恢复一次");
        loads.mark(late);
        loads.drain(reconciled::add);
        if (reconciled.size() != 5 || !reconciled.get(4).equals(late)) throw new AssertionError("重新加载的区块需要再次恢复");
    }
}
