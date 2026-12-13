package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxCapabilityBridge;
import com.nobodiiiii.nexus.box.BlockBoxGuards;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxMigrator;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.BoundaryBufferState;
import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.box.ProxyBlockFlags;
import com.nobodiiiii.nexus.box.ProxyFlagsExtractor;
import com.nobodiiiii.nexus.box.ZoneProxyBlock;
import com.nobodiiiii.nexus.box.ZoneProxyBlockEntity;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class BlockBoxProxyBridgeTest {
    public static void main(String[] args) throws Exception {
        var dist = FMLLoader.class.getDeclaredField("dist");
        dist.setAccessible(true);
        dist.set(null, Dist.DEDICATED_SERVER);
        RegistryAudit.bootstrap();
        // The standalone fixture bypasses Forge's registry events.
        UnknownNbtPlatform.registerUnknown();
        ZoneProxyBlock block = new ZoneProxyBlock();
        UnknownNbtTest.bind(Nexus.ZONE_PROXY, block);
        UnknownNbtTest.bind(Nexus.ZONE_PROXY_ENTITY, BlockEntityType.Builder.of(ZoneProxyBlockEntity::new, block).build(null));
        var bounds = ZoneBounds.blockBox(-2, 60, 3, 0, 62, 5);
        var manifest = new BlockBoxManifest(UUID.randomUUID(), bounds, "main", "peer", Nexus.VERSION,
            BlockBoxManifest.State.CREATING, 2, 4);
        verifyBlock(bounds, block);

        var world = Files.createTempDirectory(Path.of("."), "nexus-box-audit-");
        try {
            manifest.save(world);
            com.nobodiiiii.nexus.box.BlockBoxMailboxTest.verify(world, manifest);
            var worldGen = new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setLong("seed", 42);
            var mainData = new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setCompound("WorldGenSettings", worldGen)
                .setLong("Time", 123456).setLong("DayTime", 41000).setByte("raining", 1).setInt("rainTime", 2345);
            new com.nobodiiiii.nexus.runtime.LevelNbt.Document(new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setCompound("Data", mainData))
                .write(world.resolve("level.dat"));
            com.nobodiiiii.nexus.runtime.SaveFormat.prepareBox(world.toRealPath(), manifest, "fixture", UUID.randomUUID());
            mainData.setLong("Time", 900000);
            new com.nobodiiiii.nexus.runtime.LevelNbt.Document(new com.nobodiiiii.nexus.runtime.LevelNbt.Compound().setCompound("Data", mainData))
                .write(world.resolve("level.dat"));
            com.nobodiiiii.nexus.runtime.SaveFormat.prepareBox(world.toRealPath(), manifest, "fixture", UUID.randomUUID());
            var saves = net.minecraft.world.level.storage.LevelStorageSource.createDefault(world.resolve("instance-saves"));
            try (var nested = saves.createAccess(manifest.peerWorld(world.toRealPath()).toString())) {
                var nativeRoot = nested.getLevelPath(net.minecraft.world.level.storage.LevelResource.ROOT).toRealPath();
                check(nativeRoot.equals(manifest.peerWorld(world.toRealPath())), "原生加载器直接打开嵌套 Anvil 根");
                var data = net.minecraft.nbt.NbtIo.readCompressed(nativeRoot.resolve("level.dat").toFile()).getCompound("Data");
                check(data.getLong("Time") == 123456 && data.getLong("DayTime") == 41000
                    && data.getBoolean("raining") && data.getInt("rainTime") == 2345, "首次建档继承时间和天气，重开保留本地计时");
                var generator = data.getCompound("WorldGenSettings").getCompound("dimensions").getCompound("minecraft:overworld").getCompound("generator");
                var settings = generator.getCompound("settings");
                check(generator.getString("type").equals("minecraft:flat") && settings.getString("biome").equals("minecraft:the_void")
                    && !settings.getBoolean("features") && settings.getList("layers", 10).getCompound(0).getString("block").equals("minecraft:air"),
                    "双方版本能读取空白超平坦原生存档配置");
            }
            try (var main = BlockBoxWorldStore.prepare(world, manifest.zoneId(), false);
                 var peer = BlockBoxWorldStore.prepare(world, manifest.zoneId(), true)) {
                check(main.world().equals(world.toRealPath()) && peer.world().equals(manifest.peerWorld(main.world())),
                    "原生挂载必须隔离两端目录");
                check(Files.isRegularFile(main.world().resolve("nexus/box-native.json"))
                    && Files.isRegularFile(peer.world().resolve("nexus/box-native.json")), "两端重启标记");
            }
            verifySettlement(manifest, world);
        } finally {
            try (var files = Files.walk(world)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
        System.out.println("PASS " + Nexus.VERSION + " 占位剔面、碰撞/光照、按需 BE、原生目录隔离与异步物/流/电恢复");
    }

    private static void verifyBlock(ZoneBounds bounds, ZoneProxyBlock block) {
        var border = new BlockPos(-2, 61, 4);
        var inside = border.east();
        int caps = ProxyBlockFlags.CAP_ITEM | ProxyBlockFlags.CAP_FLUID | ProxyBlockFlags.CAP_ENERGY;
        var torch = ProxyFlagsExtractor.flags(Blocks.TORCH.defaultBlockState(), Shapes.empty(), true, 0, 14, 0);
        check(torch.collisionShape() == ProxyBlockFlags.CollisionShape.PASSABLE && !torch.opaque() && torch.lightLevel() == 14,
            "透光火把保留光源与可选中状态");
        check(ProxyFlagsExtractor.flags(Blocks.AIR.defaultBlockState(), Shapes.empty(), false, 0, 0, caps).equals(ProxyBlockFlags.AIR),
            "空气跳过占位和能力");
        var slab = ProxyFlagsExtractor.flags(Blocks.STONE_SLAB.defaultBlockState(), Block.box(0, 8, 0, 16, 16, 16),
            true, 15, 7, caps);
        check(slab.collisionShape() == ProxyBlockFlags.CollisionShape.SLAB_TOP, "上半砖碰撞");
        var online = block.projection(slab, bounds.isBoundaryBlock(border.getX(), border.getY(), border.getZ()), false);
        var ordinary = block.projection(slab, bounds.isBoundaryBlock(inside.getX(), inside.getY(), inside.getZ()), false);
        var dormant = online.setValue(ZoneProxyBlock.DORMANT, true);
        check(block.getRenderShape(online) == RenderShape.INVISIBLE && block.getRenderShape(dormant) == RenderShape.MODEL,
            "休眠切换只改变可见外观");
        check(online.getLightEmission() == 7 && online.getLightBlock(view(online), border) == 15
            && online.getCollisionShape(view(online), border, CollisionContext.empty()).min(Direction.Axis.Y) == .5,
            "光照与上半砖碰撞独立于可见性");
        check(Block.shouldRenderFace(Blocks.STONE.defaultBlockState(), view(online), border.west(), Direction.EAST, border)
            && online.getPistonPushReaction() == PushReaction.BLOCK, "在线占位不得剔除相邻真实面或被推动");
        check(online.getValue(ZoneProxyBlock.HAS_CAP) && block.newBlockEntity(border, online) instanceof ZoneProxyBlockEntity
            && !ordinary.getValue(ZoneProxyBlock.HAS_CAP) && block.newBlockEntity(inside, ordinary) == null, "仅贴界能力格创建 BE");

        var cells = BlockBoxMigrator.positions(bounds);
        var exterior = List.of(border.west(), new BlockPos(-1, 59, 4), new BlockPos(-1, 63, 4));
        check(cells.size() == 27 && cells.contains(inside) && exterior.stream().noneMatch(cells::contains)
            && exterior.stream().allMatch(pos -> BlockBoxGuards.owns(bounds, false, pos))
            && cells.stream().allMatch(pos -> BlockBoxGuards.owns(bounds, true, pos)), "原生遮罩不包含同列盒外格");
    }

    private static BlockGetter view(BlockState state) {
        return new BlockGetter() {
            @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
            @Override public BlockState getBlockState(BlockPos pos) { return state; }
            @Override public FluidState getFluidState(BlockPos pos) { return state.getFluidState(); }
            @Override public int getHeight() { return 384; }
            @Override public int getMinBuildHeight() { return -64; }
        };
    }

    private static void verifySettlement(BlockBoxManifest manifest, java.nio.file.Path world) throws Exception {
        var a = new Endpoint("main", -2, 61, 4);
        var b = new Endpoint("peer", -2, 61, 4);
        var resources = List.of(new Resource(Kind.ITEM, "minecraft:iron_ingot", 5, ""),
            new Resource(Kind.FLUID, "minecraft:water", 100, ""), Resource.energy(160));
        var source = new BufferPort(a);
        var target = new BufferPort(b);
        var ledger = manifest.ledgerPath(world);
        var bridge = new BlockBoxCapabilityBridge(ledger, manifest, endpoint -> endpoint.equals(a) ? source : target);
        for (var resource : resources) {
            source.buffer = source.buffer.insert(resource).state();
            var tx = transfer(manifest, a, b, resource);
            var result = settle(bridge, tx);
            check(result.phase() == Phase.CREDITED && result.settled() && stored(source, resource) == 0
                && stored(target, resource) == resource.amount(), "异步转运资源守恒 " + resource.kind());
            check(settle(bridge, tx).equals(result) && stored(target, resource) == resource.amount(), "相同 txId 幂等");
        }
        var unconfirmed = transfer(manifest, b, a, Resource.energy(60));
        source.online = false;
        bridge.submit(unconfirmed).get(2, TimeUnit.SECONDS);
        bridge.tick(20);
        bridge.closeAsync().get(2, TimeUnit.SECONDS);
        source.buffer = BoundaryBufferState.read(source.buffer.json());
        target.buffer = BoundaryBufferState.read(target.buffer.json());
        source.online = true;
        var restarted = new BlockBoxCapabilityBridge(ledger, manifest, endpoint -> endpoint.equals(a) ? source : target);
        try {
            check(settle(restarted, unconfirmed).phase() == Phase.ROLLED_BACK
                && stored(source, unconfirmed.resource()) == 0 && stored(target, unconfirmed.resource()) == 160,
                "进程重启只回滚无源端持久回执的请求");
            var reverse = transfer(manifest, b, a, Resource.energy(60));
            check(settle(restarted, reverse).phase() == Phase.CREDITED
                && stored(source, reverse.resource()) == 60 && stored(target, reverse.resource()) == 100,
                "已恢复链路支持反向资源提交");
        } finally {
            restarted.closeAsync().get(2, TimeUnit.SECONDS);
        }
    }

    private static Transfer transfer(BlockBoxManifest manifest, Endpoint a, Endpoint b, Resource resource) {
        return new Transfer(UUID.randomUUID(), manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(), a, b, resource);
    }

    private static Entry settle(BlockBoxCapabilityBridge bridge, Transfer tx) throws Exception {
        for (int i = 0; i < 80; i++) {
            var entry = bridge.submit(tx).get(2, TimeUnit.SECONDS);
            if (entry.complete()) return entry;
            check(bridge.failure() == null, String.valueOf(bridge.failure()));
            bridge.tick(i * 4L);
        }
        throw new AssertionError("异步资源转运未到终态 " + tx);
    }

    private static long stored(BufferPort port, Resource resource) {
        return switch (resource.kind()) {
            case ITEM -> port.buffer.items().stream().filter(item -> item.id().equals(resource.id())).mapToLong(BoundaryBufferState.Stack::amount).sum();
            case FLUID -> port.buffer.fluid().amount();
            case ENERGY -> port.buffer.energy().stored();
        };
    }

    private static final class BufferPort implements BlockBoxCapabilityBridge.Port {
        private volatile BoundaryBufferState buffer;
        private volatile boolean online = true;

        private BufferPort(Endpoint endpoint) { buffer = new BoundaryBufferState(endpoint, 4, 64, 1000, 10000); }

        @Override public CompletableFuture<Observation> observe(Transfer tx) {
            var receipt = buffer.receipt(tx.txId());
            return CompletableFuture.completedFuture(!online ? Observation.unavailable()
                : receipt == null ? Observation.absent() : Observation.confirmed(receipt));
        }

        @Override public CompletableFuture<Receipt> execute(Transfer tx, Next action, Receipt proof) {
            if (!online) return CompletableFuture.completedFuture(null);
            var update = switch (action) {
                case DEBIT_SOURCE -> buffer.debit(tx);
                case CREDIT_TARGET -> buffer.credit(proof);
                case REJECT_TARGET -> buffer.reject(tx);
                case SETTLE_SOURCE, ROLLBACK_SOURCE -> buffer.finish(proof);
                default -> throw new AssertionError(action);
            };
            buffer = BoundaryBufferState.read(update.state().json());
            return CompletableFuture.completedFuture(update.receipt());
        }
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
