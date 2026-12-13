package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** One-shot copy. The source stays frozen and intact until the destination forces its native save. */
public final class BlockBoxMigrator {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private static final int MAX_TRANSFER_BYTES = 64 << 20;
    private BlockBoxMigrator() {}

    public static List<BlockPos> positions(ZoneBounds box) {
        if (!box.isBlockBox()) throw new IllegalArgumentException("原生搬迁需要 BLOCK_BOX");
        var positions = new ArrayList<BlockPos>();
        for (var part : box.parts()) append(positions, part);
        return positions;
    }

    private static void append(List<BlockPos> positions, ZoneBounds box) {
        for (int y = box.minY; y < box.maxY; y++)
            for (int z = box.minZ; z < box.maxZ; z++)
                for (int x = box.minX; x < box.maxX; x++) positions.add(new BlockPos(x, y, z));
    }

    public static CompoundTag captureBoxRegion(BlockBoxWorldStore.Session source) throws IOException {
        source.requireThread();
        boolean returning = migration(source);
        if (returning != source.special()) throw new IllegalStateException("只能从对应的原生权威端封存");
        var manifest = source.manifest();
        if (returning) requireEmptyPeerProxies(source);
        ListTag cells = new ListTag();
        for (var pos : positions(manifest.transferBounds())) {
            requireLoaded(source, pos);
            var level = source.level();
            var record = new CompoundTag();
            record.put("state", NbtUtils.writeBlockState(level.getBlockState(pos)));
            var tile = level.getBlockEntity(pos);
            if (tile != null) record.put("tile", tile.saveWithFullMetadata());
            record.putInt("proxy", ProxyFlagsExtractor.extract(level, pos, manifest.bounds()).pack());
            cells.add(record);
        }
        var region = new CompoundTag();
        region.putString("zone", manifest.zoneId().toString());
        region.putLong("scope", manifest.scopeEpoch());
        region.putLong("geometry", manifest.geometryRevision());
        region.putBoolean("returning", returning);
        region.put("cells", cells);
        return region;
    }

    public static void installBoxRegion(BlockBoxWorldStore.Session target, CompoundTag region) throws IOException {
        target.requireThread();
        boolean returning = migration(target);
        if (returning == target.special()) throw new IllegalStateException("原生搬迁目标不符");
        var positions = positions(target.manifest().transferBounds());
        ListTag cells = validate(target, region, positions.size());
        var prepared = new ArrayList<Install>(positions.size());
        for (int i = 0; i < cells.size(); i++) {
            var pos = positions.get(i);
            requireLoaded(target, pos);
            if (target.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy && proxy.hasCustody())
                throw new IOException("迁移范围仍有代理资源，须先取回");
            var record = cells.getCompound(i);
            var state = decode(record.getCompound("state"));
            BlockEntity tile = null;
            if (record.contains("tile", 10)) {
                var encodedTile = record.getCompound("tile");
                tile = BlockEntity.loadStatic(pos, state, encodedTile.copy());
                if (tile == null || !tile.getType().isValid(state) || !tile.saveWithFullMetadata().equals(encodedTile))
                    throw new IOException("目标版本无法完整还原方块实体 " + pos);
            }
            prepared.add(new Install(pos, state, tile));
        }
        for (var entry : prepared) {
            target.writeProjection(entry.pos, () -> {
                var level = target.level();
                level.removeBlockEntity(entry.pos);
                if (level.getBlockState(entry.pos) != entry.state && !level.setBlock(entry.pos, entry.state, FLAGS))
                    throw new IllegalStateException("无法安装原生方块 " + entry.pos);
                if (entry.tile != null) level.setBlockEntity(entry.tile);
            });
        }
    }

    private record Install(BlockPos pos, BlockState state, BlockEntity tile) {}

    /** Preserve the first sealed batch through retries and process restarts. */
    public static void seal(BlockBoxWorldStore.Session source) throws IOException {
        refresh(source);
        Path stage = transferFile(source);
        if (Files.isRegularFile(stage)) {
            validate(source, unpack(read(stage)), positions(source.manifest().transferBounds()).size());
            return;
        }
        var compressed = new ByteArrayOutputStream();
        NbtIo.writeCompressed(captureBoxRegion(source), compressed);
        if (compressed.size() > MAX_TRANSFER_BYTES) throw new IOException("一次性原生搬迁超出暂存预算");
        AtomicFiles.atomicBytes(stage, compressed.toByteArray());
    }

    public static void receive(BlockBoxWorldStore.Session target) throws IOException {
        refresh(target);
        byte[] bytes = read(transferFile(target));
        String digest = digest(bytes);
        Path receipt = receiptFile(target);
        if (Files.isRegularFile(receipt) && Files.readString(receipt).equals(digest)) return;
        installBoxRegion(target, unpack(bytes));
        target.level().save(null, true, false);
        AtomicFiles.atomicBytes(receipt, digest.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    public static void beginUnlock(BlockBoxWorldStore.Session main) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.ACTIVE)
            throw new IllegalStateException("只有主端可以开始归档方块盒");
        if (!main.transfersIdle()) throw new IOException("方块盒仍有在途转运，须先结清");
        phase(main, BlockBoxManifest.State.UNLOCKING);
    }

    public static void beginEdit(BlockBoxWorldStore.Session main, BlockBoxManifest next) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.ACTIVE || next.change() == null
            || !main.manifest().edit(next.change(), next.state() == BlockBoxManifest.State.CREATING).json().equals(next.json()))
            throw new IOException("时区范围已变化，请重新选择");
        if (!main.transfersIdle()) throw new IOException("时区仍有在途转运，须先结清");
        next.save(main.mainWorld());
        main.refresh(next);
    }

    public static void cancelCreating(BlockBoxWorldStore.Session main) throws IOException {
        main.requireThread();
        if (main.special() || main.manifest().state() != BlockBoxManifest.State.CREATING)
            throw new IOException("当前方块盒已开始接管");
        if (destinationSaved(main)) throw new IOException("客端已确认搬迁，请完成接管后再迁回");
        phase(main, BlockBoxManifest.State.ARCHIVED);
    }

    private static void requireEmptyPeerProxies(BlockBoxWorldStore.Session peer) throws IOException {
        for (var bounds : peer.manifest().transferBounds().parts()) requireEmptyPeerProxies(peer, bounds);
    }

    private static void requireEmptyPeerProxies(BlockBoxWorldStore.Session peer, ZoneBounds bounds) throws IOException {
        for (int z = (bounds.minZ - 1) >> 4; z <= bounds.maxZ >> 4; z++)
            for (int x = (bounds.minX - 1) >> 4; x <= bounds.maxX >> 4; x++) {
                var chunk = peer.level().getChunkSource().getChunkNow(x, z);
                if (chunk == null) throw new IOException("原生搬迁边界区块未就绪");
                for (var tile : chunk.getBlockEntities().values()) {
                    var p = tile.getBlockPos();
                    if (bounds.isBoundaryBlock(p.getX(), p.getY(), p.getZ()) && tile instanceof ZoneProxyBlockEntity proxy && proxy.hasCustody())
                        throw new IOException("时区端仍有代理资源，须先取回");
                }
            }
    }

    /** Keep the sealed batch until the receiver and the still-running peer have both saved. */
    static void clearReturned(BlockBoxWorldStore.Session peer) throws IOException {
        peer.requireThread();
        if (Files.isRegularFile(clearedFile(peer))) return;
        var bytes = read(transferFile(peer));
        if (!digest(bytes).equals(Files.readString(receiptFile(peer)))) throw new IOException("迁回回执无效");
        var positions = positions(peer.manifest().change());
        for (var pos : positions) requireLoaded(peer, pos);
        for (var pos : positions) peer.writeProjection(pos, () -> {
            var level = peer.level();
            level.removeBlockEntity(pos);
            if (!level.getBlockState(pos).isAir() && !level.setBlock(pos, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), FLAGS))
                throw new IllegalStateException("无法释放客端方块 " + pos);
        });
        peer.level().save(null, true, false);
        AtomicFiles.atomicBytes(clearedFile(peer), digest(bytes).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    public static void finish(BlockBoxWorldStore.Session main) throws IOException {
        main.requireThread();
        refresh(main);
        if (main.special()) throw new IllegalStateException("只有主端可以提交方块盒搬迁");
        boolean returning = migration(main);
        Path cleared = returning && main.manifest().change() != null ? clearedFile(main) : null;
        if (cleared != null && !Files.isRegularFile(cleared)) return;
        byte[] bytes = read(transferFile(main));
        if (cleared != null && !Files.readString(cleared).equals(digest(bytes))) throw new IOException("客端释放回执无效");
        if (!Files.readString(receiptFile(main)).equals(digest(bytes))) throw new IOException("目标原生存档尚未确认搬迁");
        if (!returning) {
            var positions = positions(main.manifest().transferBounds());
            var cells = validate(main, unpack(bytes), positions.size());
            for (var pos : positions) requireLoaded(main, pos);
            for (int i = 0; i < positions.size(); i++) {
                var pos = positions.get(i);
                if (!(main.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity)) main.level().removeBlockEntity(pos);
                main.proxySync().install(pos, ProxyBlockFlags.unpack(cells.getCompound(i).getInt("proxy")));
            }
            main.level().save(null, true, false);
        }
        Path stage = transferFile(main), receipt = receiptFile(main);
        phase(main, returning ? BlockBoxManifest.State.ARCHIVED : BlockBoxManifest.State.ACTIVE);
        Files.deleteIfExists(stage);
        Files.deleteIfExists(receipt);
        if (cleared != null) Files.deleteIfExists(cleared);
    }

    public static void refresh(BlockBoxWorldStore.Session side) throws IOException {
        side.refresh(BlockBoxManifest.load(side.mainWorld(), side.manifest().zoneId()));
    }

    static boolean waitingForSource(BlockBoxWorldStore.Session side) {
        return !Files.isRegularFile(transferFile(side));
    }

    static boolean destinationSaved(BlockBoxWorldStore.Session side) {
        return Files.isRegularFile(receiptFile(side));
    }

    static void phase(BlockBoxWorldStore.Session main, BlockBoxManifest.State state) throws IOException {
        main.requireThread();
        var old = main.manifest();
        var manifest = old.transition(state);
        manifest.save(main.mainWorld());
        main.refresh(manifest);
    }

    private static ListTag validate(BlockBoxWorldStore.Session session, CompoundTag data, int size) throws IOException {
        var manifest = session.manifest();
        var cells = data.getList("cells", 10);
        if (!manifest.zoneId().toString().equals(data.getString("zone")) || data.getLong("scope") != manifest.scopeEpoch()
            || data.getLong("geometry") != manifest.geometryRevision() || data.getBoolean("returning") != migration(session)
            || cells.size() != size) throw new IOException("原生搬迁数据与当前几何、阶段或写权不符");
        return cells;
    }

    private static boolean migration(BlockBoxWorldStore.Session session) {
        return switch (session.manifest().state()) {
            case CREATING -> false;
            case UNLOCKING -> true;
            default -> throw new IllegalStateException("方块盒当前不在原生搬迁阶段");
        };
    }

    private static void requireLoaded(BlockBoxWorldStore.Session session, BlockPos pos) throws IOException {
        if (pos.getY() < session.level().getMinBuildHeight() || pos.getY() >= session.level().getMaxBuildHeight()
            || !session.level().hasChunkAt(pos)) throw new IOException("原生搬迁区块未就绪 " + pos);
    }

    static BlockState decode(CompoundTag encoded) throws IOException {
        var key = ResourceLocation.tryParse(encoded.getString("Name"));
        if (key == null || !ForgeRegistries.BLOCKS.containsKey(key)) throw new IOException("目标版本缺少原生方块 " + key);
        var block = ForgeRegistries.BLOCKS.getValue(key);
        BlockState state = block.defaultBlockState();
        var properties = encoded.getCompound("Properties");
        for (String name : properties.getAllKeys()) {
            var property = block.getStateDefinition().getProperty(name);
            // 1.18.2 leaves are always dry. Drop only the explicit dry default written by
            // 1.20.1, never a water source, an unknown property or a modded block state.
            if (property == null && name.equals("waterlogged") && "false".equals(properties.getString(name))
                && key.getNamespace().equals("minecraft") && block instanceof LeavesBlock) continue;
            if (property == null) throw new IOException("目标版本缺少原生方块属性 " + key + " " + name);
            state = withProperty(state, property, properties.getString(name));
        }
        return state;
    }

    private static <T extends Comparable<T>> BlockState withProperty(BlockState state, Property<T> property, String value) throws IOException {
        return state.setValue(property, property.getValue(value).orElseThrow(() -> new IOException("目标版本不支持属性值 " + value)));
    }

    private static Path file(BlockBoxWorldStore.Session session, String suffix) {
        var manifest = session.manifest();
        var name = migration(session) ? "restore-box" : "create-box";
        if (manifest.change() != null) name += "-" + manifest.geometryRevision();
        return manifest.directory(session.mainWorld()).resolve(name + suffix);
    }

    private static Path transferFile(BlockBoxWorldStore.Session session) { return file(session, ".nbt"); }
    private static Path receiptFile(BlockBoxWorldStore.Session session) { return file(session, ".ready"); }
    private static Path clearedFile(BlockBoxWorldStore.Session session) { return file(session, ".cleared"); }

    private static byte[] read(Path path) throws IOException {
        if (Files.size(path) > MAX_TRANSFER_BYTES) throw new IOException("一次性原生搬迁超出暂存预算");
        return Files.readAllBytes(path);
    }

    private static CompoundTag unpack(byte[] encoded) throws IOException {
        return NbtIo.readCompressed(new ByteArrayInputStream(encoded));
    }

    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }
}
