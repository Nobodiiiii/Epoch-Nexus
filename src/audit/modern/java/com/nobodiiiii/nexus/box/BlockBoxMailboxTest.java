package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.ZoneBoxLink;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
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
    public static void terrainExchange(String version) throws Exception {
        if (BlockBoxMigrator.Events.QUEUE == null || BlockBoxMigrator.Events.DEFERRED == null)
            throw new AssertionError("Native block event queues");
        var world = net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
        var at = new BlockPos(9,69,182);
        for (var block : List.of(Blocks.AIR,Blocks.GRASS_BLOCK,Blocks.STONE)) {
            if (!BlockBoxMigrator.material(world,at,block.defaultBlockState())) throw new AssertionError(block);
        }
        for (var block : List.of(Blocks.CHEST,Blocks.BEDROCK,Blocks.WATER,Blocks.LAVA,Blocks.REDSTONE_BLOCK,Blocks.OAK_DOOR)) {
            if (BlockBoxMigrator.material(world,at,block.defaultBlockState())) throw new AssertionError(block);
        }
        System.out.println("PASS " + version + " native material admission");
        var builder = new BoxTransferPages.Builder(TerrainSample.GRID);
        var registry = com.nobodiiiii.nexus.ModernPlatform.BLOCKS;
        for (int i = 0; i < TerrainSample.COUNT; i++) {
            var id = net.minecraft.resources.ResourceLocation.tryParse(TerrainSample.name(i,version));
            builder.add(registry.get(id).defaultBlockState(), TerrainSample.flags(i));
        }
        var region = new CompoundTag();
        builder.write(region);
        var bytes = new java.io.ByteArrayOutputStream();
        NbtIo.writeCompressed(region, bytes);
        TerrainSample.exchange(version, bytes.toByteArray(), (from,encoded) -> {
            var mapping=TerrainSample.receiver(from,version,new com.nobodiiiii.nexus.NativeTerrainRegistry());
            var data = BoxTransferPages.read(BlockBoxMigrator.unpack(encoded),TerrainSample.GRID,false,mapping,i -> false);
            for (int i = 0; i < TerrainSample.COUNT; i++) {
                var state=data.state(i);
                if (state==null) throw new AssertionError("Retained "+from+" cell "+i+" "+TerrainSample.name(i,from));
                String name=registry.getKey(state.getBlock()).toString();
                TerrainSample.check(i,version,name,data.proxy(i));
                if (state.hasProperty(BlockStateProperties.WATERLOGGED) && state.getValue(BlockStateProperties.WATERLOGGED))
                    throw new AssertionError("Created water in "+state);
                if (name.endsWith("_leaves") && (from.equals("1.7.10") || from.equals("1.12.2"))
                    && (state.getValue(BlockStateProperties.DISTANCE)!=1 ||
                        state.getValue(BlockStateProperties.PERSISTENT)!=name.equals("minecraft:birch_leaves")))
                    throw new AssertionError("Changed legacy leaf properties "+state);
            }
        });
    }

    public static void verify(Path world, BlockBoxManifest manifest) throws Exception {
        verifyMemorySettlement(world, manifest.transition(BlockBoxManifest.State.ACTIVE));
        verifyReopen(manifest);
        verifyLeaves();
        verifyAuthorRule(world);
        verifyTransferPages();
        verifyFullHeightTransfer();
        for (boolean interrupted : new boolean[]{false, true})
            verifyPendingTransfer(world, manifest.transition(BlockBoxManifest.State.ACTIVE), interrupted);
        if (Files.exists(manifest.directory(world).resolve("proxy-peer.json")))
            throw new AssertionError("实时投影不应写入文件信箱");
    }

    private static void verifyMemorySettlement(Path world, BlockBoxManifest box) throws Exception {
        var b = box.bounds();
        var source = new Endpoint(box.targetInstanceId(), b.minX, b.minY, b.minZ);
        var target = new Endpoint(box.mainInstanceId(), b.minX, b.minY, b.minZ);
        var slow = new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
            source, target, Resource.energy(45));
        var fast = new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
            source, target, new Resource(Kind.ITEM, "minecraft:stone", 8, ""));
        var delayed = new CompletableFuture<Observation>();
        class Port implements BlockBoxCapabilityBridge.Port {
            final BlockBoxChunkReceipts records = new BlockBoxChunkReceipts();
            int debits, credits, rollbacks;
            boolean loseReply = true;
            public CompletableFuture<Observation> observe(Transfer tx) {
                if (tx == slow && !delayed.isDone()) return delayed;
                var stored = records.read(tx);
                return CompletableFuture.completedFuture(stored == null ? Observation.absent() : Observation.confirmed(stored));
            }
            public CompletableFuture<Receipt> execute(Transfer tx, Next action, Receipt proof) {
                var state = switch (action) {
                    case DEBIT_SOURCE -> { debits++; yield ReceiptState.DEBITED; }
                    case CREDIT_TARGET -> {
                        if (tx == slow) yield ReceiptState.REJECTED;
                        credits++;
                        yield ReceiptState.CREDITED;
                    }
                    case SETTLE_SOURCE -> ReceiptState.SETTLED;
                    case ROLLBACK_SOURCE -> { rollbacks++; yield ReceiptState.ROLLED_BACK; }
                    default -> throw new AssertionError(action);
                };
                var result = new Receipt(tx, state);
                records.record(tx, result);
                if (state == ReceiptState.CREDITED && loseReply) {
                    loseReply = false;
                    return CompletableFuture.completedFuture(null);
                }
                return CompletableFuture.completedFuture(result);
            }
            public void completed(UUID id) { records.completed(id); }
        }
        var from = new Port();
        var to = new Port();
        var path = world.resolve("session-test.json");
        var bridge = new BlockBoxCapabilityBridge(path, box, at -> at.equals(source) ? from : to);
        try {
            var slowResult = bridge.watch(slow);
            var fastResult = bridge.watch(fast);
            long tick = 1;
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!fastResult.isDone() && System.nanoTime() < end) {
                bridge.tick(tick++);
                Thread.sleep(1);
            }
            if (!fastResult.get(1, TimeUnit.SECONDS).settled() || slowResult.isDone() || from.debits != 1 || to.credits != 1)
                throw new AssertionError("A delayed endpoint cannot block another transfer or repeat a lost credit");
            if (!bridge.watch(fast).get(1, TimeUnit.SECONDS).settled() || !from.records.snapshot().isEmpty()
                || !to.records.snapshot().isEmpty() || from.records.read(fast).state() != ReceiptState.SETTLED)
                throw new AssertionError("Recent replies stay in memory and out of the chunk save");
            delayed.complete(Observation.absent());
            if (slowResult.get(1, TimeUnit.SECONDS).phase() != Phase.ROLLED_BACK || from.rollbacks != 1 || !bridge.idle())
                throw new AssertionError("Rejection must roll back immediately without waiting for another tick");
            if (Files.exists(path)) throw new AssertionError("Live settlement wrote a coordinator snapshot");
        } finally {
            bridge.closeAsync().get(2, TimeUnit.SECONDS);
        }
        if (Files.exists(path)) throw new AssertionError("Clean close retained settled history");

        var held = new Receipt(slow, ReceiptState.DEBITED);
        from.records.record(slow, held);
        if (from.records.completed(slow.txId())) throw new AssertionError("A debit cannot be retired early");
        for (int i = 0; i < 1024; i++) {
            var tx = new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
                source, target, Resource.energy(1));
            from.records.record(tx, new Receipt(tx, ReceiptState.SETTLED));
            from.records.completed(tx.txId());
        }
        var saved = from.records.snapshot();
        if (saved.getAllKeys().size() != 1 || !held.equals(new BlockBoxChunkReceipts(saved).read(slow))
            || from.records.read(fast) != null) throw new AssertionError("Bounded history evicted a live debit");
        System.out.println("PASS memory settlement, overlapping jobs, lost reply, refund and save-only pending receipts");
    }

    private static void verifyFullHeightTransfer() throws IOException {
        var parts = new java.util.ArrayList<ZoneBounds>();
        for (int z = -4; z < 4; z++) for (int x = -4; x < 4; x++)
            parts.add(ZoneBounds.fullColumn(new com.nobodiiiii.nexus.bridge.ChunkKey(x, z), -64, 320));
        var positions = BlockBoxMigrator.positions(ZoneBounds.union(parts));
        int count = 64 * 384 * 256;
        if (positions.size() != count || !positions.get(0).equals(new BlockPos(-64, -64, -64))
            || !positions.get(count - 1).equals(new BlockPos(63, 319, 63))) throw new AssertionError("64 列搬迁范围错误");
        var builder = new BoxTransferPages.Builder(positions.grid());
        var stone = Blocks.STONE.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        for (int i = 0; i < count; i++) {
            boolean solid = i % (384 * 256) < 129 * 256;
            builder.add(solid ? stone : air, solid ? 19 : 0);
        }
        var root = new CompoundTag();
        builder.write(root);
        var encoded = new java.io.ByteArrayOutputStream();
        NbtIo.writeCompressed(root, encoded);
        var copy = com.nobodiiiii.nexus.ModernPlatform.compressed(new java.io.ByteArrayInputStream(encoded.toByteArray()));
        var data = BoxTransferPages.read(copy, positions.grid());
        if (copy.getList("pages", 10).size() != 1536)
            throw new AssertionError("整列搬迁未使用定长分页");
        for (int i = 0; i < count; i++) {
            boolean solid = i % (384 * 256) < 129 * 256;
            if (data.state(i) != (solid ? stone : air) || data.proxy(i) != (solid ? 19 : 0))
                throw new AssertionError("整列搬迁跨页读回错误 " + i);
        }
        System.out.println("PASS native transfer 64 columns, " + count + " cells, 1536 pages, stone/air fixture "
            + encoded.size() + " compressed bytes");
    }

    private static void verifyTransferPages() throws IOException {
        var first = ZoneBounds.blockBox(-16, -64, -16, -1, -49, -1);
        var extra = ZoneBounds.blockBox(17, 80, 0, 18, 80, 0);
        var positions = BlockBoxMigrator.positions(ZoneBounds.union(List.of(first, extra)));
        if (positions.size() != 4098 || !positions.get(0).equals(new BlockPos(-16, -64, -16))
            || !positions.get(1).equals(new BlockPos(-15, -64, -16))
            || !positions.get(16).equals(new BlockPos(-16, -64, -15))
            || !positions.get(4095).equals(new BlockPos(-1, -49, -1))
            || !positions.get(4096).equals(new BlockPos(17, 80, 0))) throw new AssertionError("搬迁顺序改变");
        var builder = new BoxTransferPages.Builder(positions.grid());
        var stone = Blocks.STONE.defaultBlockState();
        var planks = Blocks.OAK_PLANKS.defaultBlockState();
        for (int i = 0; i < 4096; i++) builder.add(stone, 19);
        builder.add(planks, 513);
        builder.add(Blocks.AIR.defaultBlockState(), 0);
        var region = new CompoundTag();
        builder.write(region);
        var output = new java.io.ByteArrayOutputStream();
        NbtIo.writeCompressed(region, output);
        var copy = com.nobodiiiii.nexus.ModernPlatform.compressed(new java.io.ByteArrayInputStream(output.toByteArray()));
        var data = BoxTransferPages.read(copy, positions.grid());
        var pages = copy.getList("pages", 10);
        if (pages.size() != 2 || pages.getCompound(0).getList("palette", 10).size() != 1
            || data.state(4095) != stone || data.proxy(0) != 19 || data.proxy(4096) != 513
            || data.state(4096) != planks || !data.state(4097).isAir())
            throw new AssertionError("分页搬迁没有保留方块和占位状态");
        try {
            new BoxTransferPages.Builder(TerrainSample.SINGLE).add(Blocks.CHEST.defaultBlockState(), 513);
            throw new AssertionError("方块实体不得离开所属实例");
        } catch (IOException expected) {}
        rejectPages(copy, MigrationGrid.of(ZoneBounds.union(List.of(first,ZoneBounds.blockBox(17,80,0,17,80,0)))));
        // Same count and page boundaries, but an unrelated section or different selected cells.
        rejectPages(copy, MigrationGrid.of(ZoneBounds.union(List.of(first,ZoneBounds.blockBox(33,80,0,34,80,0)))));
        rejectPages(copy, MigrationGrid.of(ZoneBounds.union(List.of(first,ZoneBounds.blockBox(18,80,0,19,80,0)))));
        var header = pages.getCompound(0);
        header.remove("mask");
        rejectPages(copy,positions.grid());
        header.putByteArray("mask",new byte[0]);
        var last = pages.getCompound(1);
        last.putIntArray("data", new int[]{2 << 12, 0});
        rejectPages(copy, positions.grid());
        last.putIntArray("data", new int[]{2, 0});
        rejectPages(copy, positions.grid());
        last.putIntArray("data", new int[]{513, 1 << 12});
        last.put("tiles", new ListTag());
        rejectPages(copy, positions.grid());
        last.remove("tiles");
        var entry = last.getList("palette", 10).getCompound(0);
        entry.putString("Name", "minecraft:chest");
        rejectPages(copy, positions.grid());
        entry.putString("Name", "example:machine");
        rejectPages(copy, positions.grid());
        entry.putString("Name", "minecraft:absent_state");
        if (BoxTransferPages.read(copy, positions.grid(), true).state(4096) != null)
            throw new AssertionError("没有保留不支持的方块");
        System.out.println("PASS 原生搬迁跨页坐标、方块实体原地保留、损坏页拒绝");
    }

    private static void rejectPages(CompoundTag data, MigrationGrid grid) throws IOException {
        try {
            BoxTransferPages.read(data, grid);
            throw new AssertionError("损坏搬迁页未被拒绝");
        } catch (IOException expected) { }
    }

    private static void verifyAuthorRule(Path world) throws Exception {
        var path = Files.createTempDirectory(world,"mapping-");
        var previous = System.getProperty("nexus.compatibilityDir");
        try {
            String version = com.nobodiiiii.nexus.Nexus.VERSION;
            String pack = """
                {"schema":2,"id":"demo:pack","identities":{"demo:example":[
                  {"version":"1.7.10","block":"demo:rock","meta":3},
                  {"version":"%s","block":"minecraft:stone"}
                ]}}
                """.formatted(version);
            Files.writeString(path.resolve("test.json"),pack);
            System.setProperty("nexus.compatibilityDir",path.toString());
            var source = new com.nobodiiiii.nexus.bridge.MigrationRules.Environment("1.7.10","Forge",java.util.Map.of());
            var target = new com.nobodiiiii.nexus.bridge.MigrationRules.Environment(version,
                com.nobodiiiii.nexus.bridge.GameVersion.loaders(version).get(0),java.util.Map.of());
            var registry = new com.nobodiiiii.nexus.NativeTerrainRegistry();
            var mapping = TerrainMapping.receiver(world,TerrainMapping.source(world,source,version).header(),"1.7.10",target,registry);
            var region = new CompoundTag();
            var writer = new BoxTransferPages.Builder(TerrainSample.SINGLE);
            writer.add(Blocks.AIR.defaultBlockState(),0);
            writer.write(region);
            var entry = region.getList("pages",10).getCompound(0).getList("palette",10).getCompound(0);
            entry.putString("Name","demo:rock");
            entry.putString("NativeName","demo:rock");
            entry.putInt("Meta",3);
            if (BoxTransferPages.read(region,TerrainSample.SINGLE,true,mapping,i -> false).state(0) != Blocks.STONE.defaultBlockState())
                throw new AssertionError("Legacy named metadata did not resolve to a native state");
            entry.putInt("Meta",2);
            if (BoxTransferPages.read(region,TerrainSample.SINGLE,true,mapping,i -> false).state(0) != null)
                throw new AssertionError("Undeclared metadata must remain native");
            if (registry.construct(new com.nobodiiiii.nexus.bridge.MigrationRules.State("minecraft:chest",java.util.Map.of())) != null)
                throw new AssertionError("Private state admitted by mapping");
        } finally {
            if (previous == null) System.clearProperty("nexus.compatibilityDir");
            else System.setProperty("nexus.compatibilityDir",previous);
        }
        System.out.println("PASS native author pack, legacy metadata, unmapped variant and tile protection");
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
            if (BlockBoxMigrator.decode(tag)!=expected) throw new AssertionError("Dry upgrade did not preserve leaf state");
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

    private static void verifyPendingTransfer(Path world, BlockBoxManifest box, boolean interrupted) throws Exception {
        var b = box.bounds();
        var source = new Endpoint(box.targetInstanceId(), b.minX, b.minY, b.minZ);
        var target = new Endpoint(box.mainInstanceId(), b.minX, b.minY, b.minZ);
        var tx = new Transfer(UUID.randomUUID(), box.zoneId(), box.geometryRevision(), box.scopeEpoch(),
            source, target, new Resource(Kind.ITEM, "minecraft:oak_button", 1, ""));
        var path = box.directory(world).resolve(interrupted ? "interrupted-test.jsonl" : "pending-test.jsonl");
        if (!interrupted) try (var ledger = BoundaryTransferLedger.open(path)) { ledger.begin(tx); }
        class Port implements BlockBoxCapabilityBridge.Port {
            volatile Receipt saved;
            CompletableFuture<Observation> delayed;
            public CompletableFuture<Observation> observe(Transfer transfer) {
                if (delayed != null) return delayed;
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
        String previous = System.getProperty("nexus.hubPort");
        try (var reserve = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort", Integer.toString(reserve.getLocalPort()));
        }
        var accepted = new CompletableFuture<ZoneBoxLink>();
        try (var hub = new LoopbackHub("1.20.1", UUID.randomUUID().toString(), (lease, op, args, id) -> {
            throw new AssertionError("Binary projection invoked JSON RPC");
        })) {
            hub.box((lease, link) -> accepted.complete(link));
            var guest = new LoopbackHub.Instance(box.targetInstanceId(), "1.18.2", "Fixture", LoopbackHub.Status.MENU);
            var proof = LoopbackHub.secret();
            LoopbackHub.discover(guest, proof);
            hub.approve(guest.id(), AtomicFiles.objectOf("scope", ZoneProtocol.scope(box.zoneId()),
                "boxNative", world.toString(), "boxWire", ZoneBoxLink.VERSION));
            var grant = LoopbackHub.discover(guest, proof);
            try (var inbound = LoopbackHub.openBox(grant);
                 var outbound = accepted.get(2, TimeUnit.SECONDS);
                 var host = new BlockBoxCapabilityLink(box, false, ignored -> local);
                 var peer = new BlockBoxCapabilityLink(box, true, ignored -> remote);
                 var bridge = new BlockBoxCapabilityBridge(path, box, host::port)) {
                var current = new java.util.concurrent.atomic.AtomicReference<>(box);
                host.connect(message -> outbound.send(BoxWire.encode(current.get(), message)));
                peer.connect(message -> inbound.send(BoxWire.encode(current.get(), message)));
                remote.delayed = new CompletableFuture<>();
                var observation = host.port(source).observe(tx);
                peer.receive(next(inbound, box));
                var edited = box.single(ZoneCells.pack(b.maxX + 4, b.minY, b.minZ), true);
                current.set(edited);
                host.geometry(edited);
                peer.geometry(edited);
                bridge.geometry(edited);
                if (observation.isDone()) throw new AssertionError("单方块变更不能取消无关的转运请求");
                remote.delayed.complete(Observation.absent());
                remote.delayed = null;
                host.receive(next(outbound, edited));
                if (!observation.get(1, TimeUnit.SECONDS).equals(Observation.absent()))
                    throw new AssertionError("新布局仍应接收同一笔转运的回执");
                if (interrupted) bridge.submit(tx).get(2, TimeUnit.SECONDS);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                for (long tick = 0; !bridge.idle() && System.nanoTime() < deadline; tick += 4) {
                    bridge.tick(tick, interrupted);
                    for (var bytes = inbound.poll(); bytes != null; bytes = inbound.poll()) peer.receive(BoxWire.decode(edited, bytes));
                    for (var bytes = outbound.poll(); bytes != null; bytes = outbound.poll()) host.receive(BoxWire.decode(edited, bytes));
                    Thread.sleep(10);
                }
                if (!bridge.idle() || remote.saved == null || remote.saved.state() != ReceiptState.ROLLED_BACK)
                    throw new AssertionError("空动作和空回执必须通过认证连接往返，恢复后解除变更阻塞", bridge.failure());
                bridge.closeAsync().get(2, TimeUnit.SECONDS);
            }
        } finally {
            if (previous == null) System.clearProperty("nexus.hubPort");
            else System.setProperty("nexus.hubPort", previous);
        }
        System.out.println("PASS 二进制通道恢复未扣款的转运并解除时区变更阻塞 interrupted=" + interrupted);
    }

    private static BoxWire.Message next(ZoneBoxLink link, BlockBoxManifest manifest) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            var bytes = link.poll();
            if (bytes != null) return BoxWire.decode(manifest, bytes);
            Thread.sleep(1);
        }
        throw new AssertionError("转运回执超时");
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
        var active = saved.transition(BlockBoxManifest.State.ACTIVE);
        var added = active.single(ZoneCells.pack(133, 100, 3), true);
        var extra = new ChunkPos(8, 0);
        loads.mark(late);
        loads.relayout(added);
        loads.mark(extra);
        if (!loads.pending(late) || !loads.pending(extra)) throw new AssertionError("保留原有加载队列并接收新增区块");
        loads.relayout(added.single(ZoneCells.pack(133, 100, 3), false));
        if (!loads.pending(late) || loads.pending(extra)) throw new AssertionError("回收后仅丢弃已退出范围的区块");
    }
}
