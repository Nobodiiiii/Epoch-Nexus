package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernPlatform;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.bridge.NativeField;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.Level;

import static com.nobodiiiii.nexus.box.BoxMigration.migration;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import com.nobodiiiii.nexus.NativeTerrainRegistry;
import com.nobodiiiii.nexus.bridge.CompatibilityRules;
import com.nobodiiiii.nexus.bridge.CanonicalBlockState;
import com.nobodiiiii.nexus.bridge.MigrationRules;
import com.nobodiiiii.nexus.Nexus;
import net.minecraft.world.level.block.state.BlockState;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import com.nobodiiiii.nexus.TerrainTickPositions;

/** One-shot copy. The source stays frozen and intact until the destination confirms the import. */
public final class BlockBoxMigrator {
    static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private BlockBoxMigrator() {}

    static final class Events {
        static final java.lang.reflect.Field QUEUE = NativeField.find("block events", ServerLevel.class,"blockEvents","f_8556_");
        static final java.lang.reflect.Field DEFERRED = NativeField.find("deferred block events", ServerLevel.class,
            "blockEventsToReschedule","f_184048_");

        static boolean pending(ServerLevel level, BlockPos pos) {
            try {
                return contains(QUEUE.get(level),pos) || contains(DEFERRED.get(level),pos);
            } catch (IllegalAccessException error) {
                throw new IllegalStateException("Cannot inspect pending native block events",error);
            }
        }

        private static boolean contains(Object events, BlockPos pos) {
            for (Object event : (Iterable<?>)events)
                if (((BlockEventData)event).pos().equals(pos)) return true;
            return false;
        }
    }

    private static void checkEvents(BlockBoxWorldStore.Session side) throws IOException {
        var manifest = side.manifest();
        if (!manifest.transferBounds().takesMaterials()) return;
        PendingBlockEvents.check(side.level(),Events.QUEUE,BlockEventData.class,e -> e.pos().asLong(),manifest);
        PendingBlockEvents.check(side.level(),Events.DEFERRED,BlockEventData.class,e -> e.pos().asLong(),manifest);
    }

    public static MigrationGrid.Positions<BlockPos> positions(ZoneBounds box) {
        return BoxMigration.positions(box, BlockPos::new);
    }

    private static MigrationGrid.Positions<BlockPos> positions(BlockBoxWorldStore.Session session) {
        return BoxMigration.volume(session).positions(BlockPos::new);
    }

    /** Called only after the target receipt, never on mount or preview. */
    private static void discardLayers(BlockBoxWorldStore.Session source) throws IOException {
        var level = source.level();
        for (var layer : BoxMigration.volume(source).clear()) {
            if (layer.minY < level.getMinBuildHeight() || layer.maxY > level.getMaxBuildHeight())
                throw new IOException("清空范围越出原生高度");
            var area = new net.minecraft.world.level.levelgen.structure.BoundingBox(
                layer.minX,layer.minY,layer.minZ,layer.maxX-1,layer.maxY-1,layer.maxZ-1);
            for (var pos : positions(layer)) {
                var old = level.getBlockState(pos);
                if (old.isAir() && !old.hasBlockEntity()) continue;
                source.writeProjection(pos,() -> {
                    if (old.hasBlockEntity()) level.removeBlockEntity(pos);
                    if (!level.setBlock(pos,net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),FLAGS)
                        && !level.getBlockState(pos).isAir()) throw new IllegalStateException("无法清空高度外方块 " + pos);
                });
            }
            level.getBlockTicks().clearArea(area);
            level.getFluidTicks().clearArea(area);
        }
    }

    static boolean material(net.minecraft.world.level.BlockGetter level, BlockPos pos, BlockState state) {
        if (BoxCapabilities.candidate(state) || state.getBlock() instanceof ZoneProxyBlock) return false;
        if (state.isAir()) return state == net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        return BlockOperation.independent(state.isCollisionShapeFullBlock(level,pos),
            state.getPistonPushReaction() == net.minecraft.world.level.material.PushReaction.NORMAL
                && state.getDestroySpeed(level,pos) >= 0,
            state.getFluidState().isEmpty(), !state.isSignalSource(), state.hasBlockEntity());
    }

    public static CompoundTag captureBoxRegion(BlockBoxWorldStore.Session source) throws IOException {
        source.requireThread();
        boolean returning = migration(source);
        if (returning != source.special()) throw new IllegalStateException("只能从对应的原生权威端封存");
        var manifest = source.manifest();
        if (returning) requireEmptyPeerProxies(source);
        requireLoaded(source);
        checkEvents(source);
        var mapping = TerrainMapping.source(source.mainWorld(),NativeTerrainRegistry.environment(),source.peerVersion());
        var volume = BoxMigration.volume(source);
        var discard = new MigrationImpact.Discard();
        var scheduled = TerrainTickPositions.snapshot(source.level(),volume,discard);
        if (!volume.clear().isEmpty()) {
            var layers = new java.util.ArrayList<>(volume.clear());
            layers.sort(java.util.Comparator.comparingInt((ZoneBounds b) -> b.minX)
                .thenComparingInt(b -> b.minZ).thenComparingInt(b -> b.minY));
            var states = new java.util.IdentityHashMap<BlockState,String>();
            for (var layer : layers) for (var pos : positions(layer)) {
                var state = source.proxySync().stored(pos);
                if (state.isAir() && !state.hasBlockEntity()) continue;
                var name = states.computeIfAbsent(state,v -> net.minecraft.nbt.NbtUtils.writeBlockState(v).toString());
                discard.block(pos.asLong(),name,state.hasBlockEntity());
            }
        }
        var positions = positions(source);
        var cells = new BoxTransferPages.Builder(positions.grid());
        var level = source.level();
        var exclusions = new BoxMigration.Exclusions(manifest);
        var air = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        boolean reserveAir = BlockOperation.reservesOnlyAir(manifest);
        boolean strict = manifest.transferBounds().takesMaterials();
        var tiles = new java.util.HashSet<BlockPos>();
        if (strict) for (var key : manifest.transferBounds().columns())
            tiles.addAll(level.getChunkSource().getChunkNow(key.x,key.z).getBlockEntitiesPos());
        var names = new java.util.IdentityHashMap<Block, ResourceLocation>();
        for (var pos : positions) {
            var state = source.proxySync().stored(pos);
            if (exclusions.skips(pos.asLong())) {
                cells.add(air, 0);
                continue;
            }
            if (state.getBlock() instanceof ZoneProxyBlock) {
                if (strict) throw BlockOperation.conflict(pos.asLong(),"所属端仍有异侧占位方块");
                throw new BoxMigration.Declined("迁移范围内仍有异侧占位方块 " + pos);
            }
            var key = names.computeIfAbsent(state.getBlock(), ModernPlatform.BLOCKS::getKey);
            if (reserveAir && !state.isAir() || scheduled.contains(pos.asLong()) || state.hasBlockEntity()
                    || key == null || !mapping.accepts(key.toString())
                    || strict && (tiles.contains(pos) || !material(level,pos,state))) {
                exclusions.preserve(pos.asLong(), String.valueOf(key));
                cells.add(air, 0);
                continue;
            }
            if (state.isAir()) state = air;
            int proxy = returning ? 0 : ProxyFlagsExtractor.extract(level, pos, manifest.bounds(), state).pack();
            cells.add(state, proxy);
        }
        var region = new CompoundTag();
        region.putString("zone", manifest.zoneId().toString());
        region.putLong("scope", manifest.scopeEpoch());
        region.putLong("geometry", manifest.geometryRevision());
        region.putBoolean("returning", returning);
        region.putByteArray("biomes", BoxBiomes.capture(source));
        region.putByteArray("mapping",mapping.header(discard.result()));
        region.putByteArray("retained",exclusions.bytes());
        var plot = volume.area().plotId();
        if (!returning && plot != null && (!reserveAir || !volume.clear().isEmpty())) {
            var transferable = volume.transferable();
            var required = MovingPlots.requiredRemainder(level,plot,pos -> {
                int x = pos.getX(), y = pos.getY(), z = pos.getZ();
                if (transferable.owns(x,y,z)) return !exclusions.skips(pos.asLong());
                for (var layer : volume.clear()) if (layer.ownsBlock(x,y,z)) return true;
                return false;
            });
            if (required != null) region.putByteArray("requiredRemainder",
                java.util.Base64.getDecoder().decode(required.inside(volume.area()).encode()));
        }
        cells.write(region);
        return region;
    }

    static void installBoxRegion(BlockBoxWorldStore.Session target, CompoundTag region,
                                 BoxMigration.Installation installation) throws IOException {
        target.requireThread();
        boolean returning = migration(target);
        if (returning == target.special()) throw new IllegalStateException("原生搬迁目标不符");
        var positions = positions(target);
        requireLoaded(target);
        if (!installation.retry()) checkEvents(target);
        var mapping = TerrainMapping.receiver(target.mainWorld(),region.getByteArray("mapping"),target.peerVersion(),
            NativeTerrainRegistry.environment(),new NativeTerrainRegistry()).forArea(target.manifest().transferBounds());
        var biomes = BoxBiomes.decode(target.manifest().transferBounds(), returning, region.getByteArray("biomes"));
        var exclusions = new BoxMigration.Exclusions(target.manifest());
        exclusions.read(region.getByteArray("retained"));
        var cells = validate(target,region,positions.grid(),mapping,i -> exclusions.skips(positions.get(i).asLong()));
        // Destination ticks stay in their native queues. ServerLevel checks
        // the block or fluid at dispatch time, including after installation.
        for (int i = 0; i < positions.size(); i++) {
            var pos = positions.get(i);
            if (exclusions.skips(pos.asLong())) continue;
            if (cells.state(i) == null || target.manifest().transferBounds().takesMaterials()
                    && !material(target.level(),pos,cells.state(i))) {
                exclusions.preserve(pos.asLong(), "目标无法安全表示的状态");
                continue;
            }
            var current = target.proxySync().stored(pos);
            if (installation.retry() && current == cells.state(i)) continue;
            boolean empty = target.manifest().transferBounds().takesMaterials()
                ? current == net.minecraft.world.level.block.Blocks.AIR.defaultBlockState() : current.isAir();
            if (!empty && !(current.getBlock() instanceof ZoneProxyBlock))
                throw BlockOperation.occupied(pos.asLong(),String.valueOf(ModernPlatform.BLOCKS.getKey(current.getBlock())));
        }
        var level = target.level();
        boolean held=false;
        for (var key : target.manifest().transferBounds().columns()) {
            var chunk = level.getChunkSource().getChunkNow(key.x, key.z);
            for (var pos : chunk.getBlockEntitiesPos()) {
                if (!target.manifest().transferBounds().ownsBlock(pos.getX(), pos.getY(), pos.getZ())
                        || exclusions.skips(pos.asLong())) continue;
                if (!(level.getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy))
                    throw BoxMigration.Declined.local("目标已有原生方块实体 " + pos);
                if (proxy.hasCustody()) {
                    if (!stableProxy(target,pos,proxy)) throw new BoxMigration.Declined("代理资源仍有预留或绑定待核实");
                    held=true;
                }
            }
        }
        if (held) {
            String reason="迁移范围仍有代理资源，须先取回";
            if (!installation.retry() && BoxMigration.returningGenerated(target.manifest())) throw BoxMigration.Declined.local(reason);
            throw new BoxMigration.Declined(reason);
        }
        mapping.preview(target,exclusions);
        if (region.contains("requiredRemainder", Tag.TAG_BYTE_ARRAY))
            exclusions.requireRemainder(region.getByteArray("requiredRemainder"));
        installation.begin(exclusions,mapping.targetStamp());
        BoxBiomes.install(target, biomes);
        for (int i = 0; i < positions.size(); i++) {
            var pos = positions.get(i);
            if (exclusions.skips(pos.asLong())) continue;
            var state = cells.state(i);
            var old = target.proxySync().stored(pos);
            if (old == state) continue;
            target.projection.write(pos.asLong(), state, () -> {
                if (old.hasBlockEntity()) level.removeBlockEntity(pos);
                boolean changed = level.setBlock(pos, state, FLAGS);
                var stored = target.proxySync().stored(pos);
                if (!changed || stored != state)
                    throw new IllegalStateException("无法安装原生方块 " + pos + " 写入=" + changed
                        + " 预期=" + state + " 实际=" + stored);
            });
        }
    }

    /** Called at LevelChunk's placement dispatch, after native storage, lighting and removal. */
    public static void onPlace(BlockState state, Level level, BlockPos pos, BlockState old, boolean moving) {
        var box = level instanceof ServerLevel server ? BlockBoxWorldStore.session(server) : null;
        if (box != null && box.projection.consumeImport(state,pos.getX(),pos.getY(),pos.getZ())) return;
        state.onPlace(level,pos,old,moving);
    }

    static byte[] capture(BlockBoxWorldStore.Session source) throws IOException {
        var compressed = new ByteArrayOutputStream();
        NbtIo.writeCompressed(captureBoxRegion(source), compressed);
        return compressed.toByteArray();
    }

    static BoxMigration.Exclusions verify(BlockBoxWorldStore.Session source, byte[] bytes) throws IOException {
        var region = unpack(bytes);
        validate(source,region,positions(source).grid(),null,i -> false);
        var exclusions = new BoxMigration.Exclusions(source.manifest());
        exclusions.read(region.getByteArray("retained"));
        return exclusions;
    }

    private static boolean stableProxy(BlockBoxWorldStore.Session side,BlockPos pos,ZoneProxyBlockEntity proxy) {
        if (proxy.virtual() || proxy.isRemoved() || side.ports().resident(pos)!=proxy || side.owns(pos)) return false;
        var scope=side.portScope();
        if (scope.ownsPort(pos.asLong(),side.special()) || scope.portSpace(pos.asLong())!=null) return false;
        var out=proxy.checkpoint(false);
        var in=proxy.checkpoint(true);
        if (out==null || in==null || out.reserved() || in.reserved() || !out.endpoint().equals(in.endpoint())) return false;
        var endpoint=out.endpoint();
        return endpoint.x()==pos.getX() && endpoint.y()==pos.getY() && endpoint.z()==pos.getZ()
            && endpoint.instanceId().equals(side.instance());
    }

    private static void requireEmptyPeerProxies(BlockBoxWorldStore.Session peer) throws IOException {
        var bounds = peer.manifest().transferBounds();
        for (var key : peer.sharedIndex(bounds).projectionColumns()) {
            var chunk = peer.level().getChunkSource().getChunkNow(key.x, key.z);
            if (chunk == null) throw new BoxMigration.Pending("原生搬迁边界区块未就绪 " + key);
            for (var pos : chunk.getBlockEntitiesPos()) {
                if (bounds.isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ())
                    && peer.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy && proxy.hasCustody())
                    throw new BoxMigration.Declined("时区端仍有代理资源，须先取回");
            }
        }
    }

    /** Keep the sealed batch until the receiver and the still-running peer have both saved. */
    static void retire(BlockBoxWorldStore.Session peer, BoxMigration.Exclusions retained, BlockBoxManifest after) throws IOException {
        var positions = positions(peer);
        requireLoaded(peer);
        requireEmptyPeerProxies(peer);
        discardLayers(peer);
        for (var pos : positions) if (!retained.skips(pos.asLong())) peer.writeProjection(pos, () -> {
            var level = peer.level();
            level.removeBlockEntity(pos);
            if (!level.getBlockState(pos).isAir() && !level.setBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), FLAGS))
                throw new IllegalStateException("无法释放客端方块 " + pos);
        });
    }

    static void seed(BlockBoxWorldStore.Session main, byte[] bytes, BoxMigration.Exclusions retained) throws IOException {
        var positions = positions(main);
        var region = unpack(bytes);
        var cells = validate(main,region,positions.grid(),null,i -> false);
        var exclusions = new BoxMigration.Exclusions(main.manifest());
        exclusions.read(region.getByteArray("retained"));
        retained.requireAll(exclusions);
        requireLoaded(main);
        discardLayers(main);
        for (int i = 0; i < positions.size(); i++) {
            var pos = positions.get(i);
            if (retained.skips(pos.asLong())) continue;
            if (main.proxySync().stored(pos).hasBlockEntity()
                && !(main.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity))
                throw new IOException("原生方块实体不在保留列表内 " + pos);
            main.proxySync().retire(pos, ProxyBlockFlags.unpack(cells.proxy(i)));
        }
    }

    private static TerrainPages<BlockState> validate(BlockBoxWorldStore.Session session, CompoundTag data, MigrationGrid grid,
            TerrainMapping<BlockState> mapping, java.util.function.IntPredicate skipped) throws IOException {
        var manifest = session.manifest();
        if (!manifest.zoneId().toString().equals(data.getString("zone")) || data.getLong("scope") != manifest.scopeEpoch()
            || data.getLong("geometry") != manifest.geometryRevision() || data.getBoolean("returning") != migration(session)
            || !data.contains("biomes", Tag.TAG_BYTE_ARRAY) || !data.contains("retained", Tag.TAG_BYTE_ARRAY) || !data.contains("returning", Tag.TAG_BYTE)) throw new IOException("原生搬迁数据与当前几何、阶段或写权不符");
        if (mapping == null) TerrainMapping.verifySource(session,data.getByteArray("mapping"),
            NativeTerrainRegistry.environment(),session.peerVersion());
        return BoxTransferPages.read(data,grid,mapping != null,mapping,skipped);
    }

    private static void requireLoaded(BlockBoxWorldStore.Session session) throws IOException {
        var bounds = session.manifest().transferBounds();
        var level = session.level();
        if (!bounds.fitsHeight(level.getMinBuildHeight(), level.getMaxBuildHeight(), session.special()))
            throw new BoxMigration.Declined("原生搬迁高度超出维度范围");
        for (var column : bounds.columns())
            if (level.getChunkSource().getChunkNow(column.x, column.z) == null)
                throw new BoxMigration.Pending("原生搬迁区块未就绪 " + column);
    }

    static BlockState decode(CompoundTag encoded) throws IOException {
        return decode(encoded,new NativeTerrainRegistry());
    }

    static BlockState decode(CompoundTag encoded,NativeTerrainRegistry nativeRegistry) throws IOException {
        String name = encoded.getString("Name");
        var props = BoxTransferPages.properties(encoded);
        try {
            var exact = nativeRegistry.construct(new MigrationRules.State(name,props));
            if (exact != null) return exact;
            var converted = CompatibilityRules.builtins().resolveAfterNativeMiss(
                new CanonicalBlockState(name,props,false,""),Nexus.VERSION,java.util.Map.of(),nativeRegistry);
            if (converted.compatible()) {
                var state = nativeRegistry.construct(new MigrationRules.State(converted.block,converted.properties));
                if (state != null) return state;
            }
        } catch (IllegalArgumentException bad) { throw new IOException("无效的原生方块状态",bad); }
        var schema = nativeRegistry.schema(name);
        if (schema != null) for (var entry : props.entrySet()) {
            if (!schema.containsKey(entry.getKey())) throw new IOException("目标版本缺少原生方块属性 " + name + " " + entry.getKey());
            if (!schema.get(entry.getKey()).contains(entry.getValue()))
                throw new IOException("目标版本不支持属性值 " + name + " " + entry);
        }
        throw new IOException("原生版本不支持该方块状态 " + name);
    }

    static CompoundTag unpack(byte[] encoded) throws IOException {
        return ModernPlatform.compressed(new ByteArrayInputStream(encoded));
    }

}
