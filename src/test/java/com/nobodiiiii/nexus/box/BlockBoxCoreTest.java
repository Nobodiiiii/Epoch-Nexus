package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Endpoint;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Kind;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Next;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Observation;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Phase;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.ReceiptState;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Resource;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.Transfer;
import com.nobodiiiii.nexus.box.ProxyBlockFlags.CollisionShape;
import com.nobodiiiii.nexus.box.ProxyBlockFlags.Presence;
import com.nobodiiiii.nexus.zone.ZoneBounds;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class BlockBoxCoreTest {
    private static final Endpoint MAIN = new Endpoint("main120", 0, 5, 1);
    private static final Endpoint PEER = new Endpoint("peer118", 1, 5, 1);
    private static final Resource APPLES = new Resource(Kind.ITEM, "minecraft:apple", 7, "{custom:1}");
    private static final Resource WATER = new Resource(Kind.FLUID, "minecraft:water", 500, "{sample:1}");
    private static final Resource POWER = Resource.energy(120);

    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "block-box-core-");
        try {
            var manifest = manifestAndProxies(directory);
            for (Resource resource : List.of(APPLES, WATER, POWER)) complete(directory, manifest, resource);
            rollback(directory, manifest);
            replayAndBudget(directory, manifest);
        } finally {
            try (var paths = Files.walk(directory)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("PASS 方块盒清单、占位位图、物/流/电预留、断点重放和防重复入账");
    }

    private static BlockBoxManifest manifestAndProxies(Path world) throws Exception {
        var manifest = new BlockBoxManifest(UUID.randomUUID(), ZoneBounds.blockBox(1, 4, 0, 4, 8, 4),
            MAIN.instanceId(), PEER.instanceId(), "1.18.2", BlockBoxManifest.State.CREATING, 1, 1);
        manifest.save(world);
        check(Files.isDirectory(manifest.peerWorld(world)) && manifest.ledgerPath(world).endsWith("transfer-ledger.jsonl"),
            "独立方块盒磁盘布局");
        var active = new BlockBoxManifest(manifest.zoneId(), manifest.bounds(), MAIN.instanceId(), PEER.instanceId(),
            "1.18.2", BlockBoxManifest.State.ACTIVE, 2, 3);
        active.save(world);
        var loaded = BlockBoxManifest.load(world, manifest.zoneId());
        check(loaded.json().equals(active.json()), "持久更新后重开复原全部登记字段");
        expect(IllegalArgumentException.class, () -> new BlockBoxManifest(manifest.zoneId(), new ZoneBounds(0, 1, 0, 1, 0, 16),
            MAIN.instanceId(), PEER.instanceId(), "1.18.2", BlockBoxManifest.State.ACTIVE, 2, 3), "清单只接受方块盒");

        for (var shape : CollisionShape.values()) for (int light = 0; light < 16; light++) for (int mask = 0; mask < 8; mask++) {
            var flags = new ProxyBlockFlags(Presence.PROXY, shape, light % 2 == 0, light, mask);
            check(ProxyBlockFlags.unpack(flags.pack()).equals(flags), "占位位图往返");
        }
        check(ProxyBlockFlags.unpack(0).equals(ProxyBlockFlags.AIR), "清除占位使用规范 AIR");
        expect(IllegalArgumentException.class, () -> ProxyBlockFlags.unpack(4097), "拒绝保留位");
        expect(IllegalArgumentException.class, () -> ProxyBlockFlags.unpack(15), "拒绝未知形状");
        expect(IllegalArgumentException.class, () -> ProxyBlockFlags.unpack(8), "空气不能带形状");
        var proxy = new ProxyBlockFlags(Presence.PROXY, CollisionShape.SLAB_TOP, true, 12,
            ProxyBlockFlags.CAP_ITEM | ProxyBlockFlags.CAP_FLUID | ProxyBlockFlags.CAP_ENERGY);
        check(proxy.needsBlockEntity(true) && !proxy.needsBlockEntity(false) && !ProxyBlockFlags.AIR.needsBlockEntity(true),
            "仅贴面且有能力时需要代理 BE");
        var first = new ProxyDeltaBatch.Change(1, 5, 1, proxy);
        var second = new ProxyDeltaBatch.Change(2, 8, 1, proxy);
        var clear = new ProxyDeltaBatch.Change(1, 5, 1, ProxyBlockFlags.AIR);
        var batch = batch(active, List.of(first, second, clear));
        check(batch.changes().equals(List.of(clear, second)) && ProxyDeltaBatch.read(batch.json()).equals(batch), "同格最后状态覆盖并保持编码往返");
        batch.validateFor(active);
        expect(IllegalArgumentException.class, () -> batch.validateFor(manifest), "旧代次批次失效");
        var interior = batch(active, List.of(new ProxyDeltaBatch.Change(2, 5, 1, proxy)));
        expect(IllegalArgumentException.class, () -> interior.validateFor(active), "盒内部无跨界代理能力");
        return loaded;
    }

    private static ProxyDeltaBatch batch(BlockBoxManifest manifest, List<ProxyDeltaBatch.Change> changes) {
        return new ProxyDeltaBatch(manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(), 7, changes);
    }

    private static void complete(Path directory, BlockBoxManifest manifest, Resource resource) throws Exception {
        Path journal = directory.resolve(resource.kind() + ".jsonl");
        Path sourceFile = directory.resolve(resource.kind() + "-source.json");
        Path targetFile = directory.resolve(resource.kind() + "-target.json");
        var tx = transfer(manifest, resource);
        tx.validateFor(manifest);
        var source = buffer(MAIN).insert(resource).state();
        var target = buffer(PEER);
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            check(ledger.begin(tx).phase() == Phase.PENDING_DEBIT
                && ledger.advance(tx.txId(), observation(source, tx), observation(target, tx)) == Next.DEBIT_SOURCE, "登记后安排源端扣减");
            var debit = source.debit(tx);
            source = debit.state();
            check(source.extract(resource).amount() == 0 && source.debit(tx).receipt().equals(debit.receipt()), "重复预留不产生可取出资源");
            source.save(sourceFile);
        }
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            source = BoundaryBufferState.load(sourceFile);
            check(ledger.recover(tx.txId(), observation(source, tx), Observation.unavailable()) == Next.WAIT
                && ledger.entry(tx.txId()).phase() == Phase.IN_FLIGHT, "源端回执恢复在途阶段，目标离线不会触发退款");
            check(ledger.recover(tx.txId(), observation(source, tx), observation(target, tx)) == Next.CREDIT_TARGET, "可重放目标入账");
            target = target.credit(source.receipt(tx.txId())).state();
            check(target.credit(source.receipt(tx.txId())).state() == target && target.reject(tx).receipt().state() == ReceiptState.CREDITED,
                "重复或交错的目标操作都返回首次持久结论");
            target.save(targetFile);
        }
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            target = BoundaryBufferState.load(targetFile);
            check(ledger.recover(tx.txId(), observation(source, tx), observation(target, tx)) == Next.SETTLE_SOURCE
                && ledger.entry(tx.txId()).phase() == Phase.CREDITED, "目标已入账但丢回执时仅结算预留");
            source = source.finish(target.receipt(tx.txId())).state();
            source.save(sourceFile);
        }
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            source = BoundaryBufferState.load(sourceFile);
            check(ledger.recover(tx.txId(), observation(source, tx), observation(target, tx)) == Next.DONE
                && ledger.entry(tx.txId()).complete() && ledger.work(10).isEmpty(), "复开后确认源端已结算");
            check(source.finish(target.receipt(tx.txId())).state() == source && source.extract(resource).amount() == 0
                && target.extract(resource).amount() == resource.amount(), "每个资源域最终恰好转运一次");
        }
    }

    private static void rollback(Path directory, BlockBoxManifest manifest) throws Exception {
        Path journal = directory.resolve("rollback.jsonl");
        var tx = transfer(manifest, APPLES);
        var source = new BoundaryBufferState(MAIN, 1, 7, 1000, 1000).insert(APPLES).state();
        var target = new BoundaryBufferState(PEER, 1, 4, 1000, 1000);
        try (var ledger = BoundaryTransferLedger.open(journal)) { ledger.begin(tx); }
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            check(ledger.recover(tx.txId(), observation(source, tx), observation(target, tx)) == Next.REJECT_TARGET, "崩溃后无扣减回执需先取消目标");
            var debit = source.debit(tx);
            source = debit.state();
            check(source.items().get(0).amount() == 0 && source.insert(APPLES).amount() == 0, "预留既不可取也不能被新物品挤占");
            var credit = target.credit(debit.receipt());
            check(credit.receipt().state() == ReceiptState.REJECTED && credit.state().items().get(0).amount() == 0,
                "目标容量不足拒绝整笔转运");
            target = credit.state();
            Path targetFile = directory.resolve("rejection.json");
            target.save(targetFile);
            target = BoundaryBufferState.load(targetFile);
            check(target.credit(debit.receipt()).state() == target && ledger.recover(tx.txId(), observation(source, tx),
                observation(target, tx)) == Next.ROLLBACK_SOURCE, "目标持久拒收后迟到的入账不能生效");
            source = source.finish(target.receipt(tx.txId())).state();
            check(source.items().get(0).amount() == 7 && source.finish(target.receipt(tx.txId())).state() == source
                && source.debit(tx).receipt().state() == ReceiptState.ROLLED_BACK, "预留只退回一次，迟到扣减不能重开");
        }
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            check(ledger.recover(tx.txId(), observation(source, tx), observation(target, tx)) == Next.DONE
                && ledger.entry(tx.txId()).phase() == Phase.ROLLED_BACK, "重开确认持久回滚");
            var neverDebited = transfer(manifest, POWER);
            ledger.begin(neverDebited);
            target = target.reject(neverDebited).state();
            source = source.finish(target.receipt(neverDebited.txId())).state();
            check(source.debit(neverDebited).receipt().state() == ReceiptState.ROLLED_BACK && source.energy().stored() == 0,
                "未扣减的撤销仅写墓碑，不会凭空发放资源");
        }
    }

    private static void replayAndBudget(Path directory, BlockBoxManifest manifest) throws Exception {
        Path journal = directory.resolve("budget.jsonl");
        var first = transfer(manifest, POWER);
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            ledger.begin(first);
            check(ledger.begin(first).equals(ledger.entry(first.txId())), "同 ID 重试不重新登记");
            expect(IllegalArgumentException.class, () -> ledger.begin(new Transfer(first.txId(), first.zoneId(), first.geometryRevision(),
                first.scopeEpoch(), MAIN, PEER, APPLES)), "同 ID 不允许不同资源");
            expect(IOException.class, () -> { try (var ignored = BoundaryTransferLedger.open(journal)) {} }, "账本只允许一个写者");
            for (int i = 0; i < BoundaryTransferLedger.MAX_WORK_PER_TICK; i++) ledger.begin(transfer(manifest, POWER));
            var batch = ledger.work(Integer.MAX_VALUE);
            check(batch.size() == BoundaryTransferLedger.MAX_WORK_PER_TICK && batch.get(0).equals(first.txId())
                && !batch.contains(ledger.work(1).get(0)), "按 tick 上限轮换，未处理事务不饿死");
        }
        long committedLength = Files.size(journal);
        Files.writeString(journal, "{\"record\":", StandardOpenOption.APPEND);
        try (var ledger = BoundaryTransferLedger.open(journal)) {
            check(Files.size(journal) == committedLength && ledger.entry(first.txId()) != null, "截断断电尾并保留完整记录");
        }
        Files.writeString(journal, "{\"record\":{},\"crc32c\":0}\n", StandardOpenOption.APPEND);
        expect(IOException.class, () -> { try (var ignored = BoundaryTransferLedger.open(journal)) {} }, "完整但损坏的记录拒绝继续写");
    }

    private static BoundaryBufferState buffer(Endpoint endpoint) {
        return new BoundaryBufferState(endpoint, 2, 64, 1000, 1000);
    }

    private static Transfer transfer(BlockBoxManifest manifest, Resource resource) {
        return new Transfer(UUID.randomUUID(), manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(), MAIN, PEER, resource);
    }

    private static Observation observation(BoundaryBufferState state, Transfer transfer) {
        var receipt = state.receipt(transfer.txId());
        return receipt == null ? Observation.absent() : Observation.confirmed(receipt);
    }

    @FunctionalInterface
    private interface Check { void run() throws Exception; }

    private static void expect(Class<? extends Exception> type, Check action, String label) throws Exception {
        try { action.run(); } catch (Exception expected) {
            if (type.isInstance(expected)) return;
            throw expected;
        }
        throw new AssertionError(label);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
