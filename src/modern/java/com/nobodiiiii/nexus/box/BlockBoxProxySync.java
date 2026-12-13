package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A server-thread producer and consumer. Transport owns acknowledgement and retries. */
public final class BlockBoxProxySync {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private final BlockBoxWorldStore.Session session;
    private final ZoneBounds bounds;
    private final Set<BlockPos> changed = new LinkedHashSet<>();
    private final Map<BlockPos, Integer> sent = new HashMap<>();
    private final Scan authority, projection;
    private int scan, dormancyScan;
    private boolean dormant = true;

    BlockBoxProxySync(BlockBoxWorldStore.Session session) {
        this.session = session;
        this.bounds = session.manifest().bounds();
        authority = scan(session.special() ? 0 : 1);
        projection = scan(session.special() ? 1 : 0);
        dormancyScan = projection.size;
    }

    void changed(BlockPos pos) {
        if (session.owns(pos) && (session.special() || bounds.isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ())))
            changed.add(pos.immutable());
    }

    void rescan() {
        sent.clear();
        scan = 0;
    }

    boolean snapshotComplete() { return scan == authority.size && changed.isEmpty(); }

    private Scan scan(int pad) {
        var level = session.level();
        var spans = new ArrayList<Span>();
        int size = 0;
        for (var b : bounds.parts()) {
            int minY = Math.max(level.getMinBuildHeight(), b.minY - pad);
            int width = b.maxX - b.minX + 2 * pad, depth = b.maxZ - b.minZ + 2 * pad;
            int count = width * depth * (Math.min(level.getMaxBuildHeight(), b.maxY + pad) - minY);
            spans.add(new Span(b.minX - pad, minY, b.minZ - pad, width, depth, count));
            size = Math.addExact(size, count);
        }
        return new Scan(spans, size);
    }

    private record Scan(List<Span> spans, int size) {
        BlockPos pos(int index) {
            for (var span : spans) {
                if (index < span.size) return span.pos(index);
                index -= span.size;
            }
            throw new IndexOutOfBoundsException(index);
        }
    }

    private record Span(int x, int y, int z, int width, int depth, int size) {
        BlockPos pos(int index) {
            return new BlockPos(x + index % width, y + index / (width * depth), z + index / width % depth);
        }
    }

    /** The main side exports only the one-block exterior collar. The special side exports the whole interior. */
    ProxyDeltaBatch collect(long sequence, int budget) {
        var level = session.level();
        int scanEnd = Math.min(authority.size, scan + budget);
        for (; scan < scanEnd; scan++) {
            var pos = authority.pos(scan);
            if (pos.getX() < -30_000_000 || pos.getX() >= 30_000_000 || pos.getZ() < -30_000_000 || pos.getZ() >= 30_000_000) continue;
            if (level.hasChunkAt(pos)) changed(pos);
        }
        var out = new ArrayList<ProxyDeltaBatch.Change>();
        var cursor = changed.iterator();
        for (int n = 0; cursor.hasNext() && n < budget; n++) {
            var pos = cursor.next();
            cursor.remove();
            if (!level.hasChunkAt(pos) || !session.owns(pos)) continue;
            var flags = ProxyFlagsExtractor.extract(level, pos, bounds);
            int packed = flags.pack();
            Integer earlier = sent.put(pos, packed);
            if (earlier == null || earlier != packed) out.add(new ProxyDeltaBatch.Change(pos.getX(), pos.getY(), pos.getZ(), packed));
        }
        var manifest = session.manifest();
        return out.isEmpty() ? null : new ProxyDeltaBatch(manifest.zoneId(), manifest.geometryRevision(), manifest.scopeEpoch(), sequence, out);
    }

    /** Returns false for an unloaded chunk or a proxy whose receipts still require retention. */
    public boolean apply(ProxyDeltaBatch batch) {
        session.requireThread();
        batch.validateFor(session.manifest());
        var level = session.level();
        List<Install> installs = new ArrayList<>(batch.changes().size());
        for (var entry : batch.changes()) {
            var pos = new BlockPos(entry.x(), entry.y(), entry.z());
            if (session.owns(pos)) throw new IllegalArgumentException("占位更新试图覆盖本端权威格");
            if (!level.hasChunkAt(pos)) return false;
            var previous = level.getBlockState(pos);
            if (!previous.isAir() && !(previous.getBlock() instanceof ZoneProxyBlock))
                throw new IllegalStateException("异侧已有原生方块，须先完成搬迁");
            var flags = entry.flags();
            if (cannotDiscard(level, pos, flags)) return false;
            installs.add(new Install(pos, flags));
        }
        for (var install : installs) install(install.pos, install.flags);
        return true;
    }

    private record Install(BlockPos pos, ProxyBlockFlags flags) {}

    private static boolean cannotDiscard(ServerLevel level, BlockPos pos, ProxyBlockFlags flags) {
        return level.getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy && proxy.wouldDiscard(flags.capabilityMask());
    }

    void install(BlockPos pos, ProxyBlockFlags flags) {
        boolean air = flags.presence() == ProxyBlockFlags.Presence.AIR;
        BlockState state = air ? Blocks.AIR.defaultBlockState() : Nexus.ZONE_PROXY.get().projection(flags,
            bounds.isBoundaryBlock(pos.getX(), pos.getY(), pos.getZ()), dormant);
        var level = session.level();
        if (cannotDiscard(level, pos, flags)) throw new IllegalStateException("占位缓存尚有资源或转运回执");
        if (air || !state.getValue(ZoneProxyBlock.HAS_CAP)) {
            if (level.getBlockEntity(pos) instanceof ZoneProxyBlockEntity) level.removeBlockEntity(pos);
        }
        replace(pos, state);
        if (!air && state.getValue(ZoneProxyBlock.HAS_CAP)) {
            if (!(level.getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy))
                throw new IllegalStateException("未创建贴界代理方块实体");
            proxy.bind(session.instance(), flags.capabilityMask());
            session.capabilityChanged(pos);
        }
    }

    private void replace(BlockPos pos, BlockState state) {
        if (session.level().getBlockState(pos) == state) return;
        session.writeProjection(pos, () -> {
            if (!session.level().setBlock(pos, state, FLAGS))
                throw new IllegalStateException("无法安装占位块 " + pos);
        });
    }

    void chunkLoaded(LevelChunk chunk) {
        for (var part : bounds.parts()) chunkLoaded(chunk, part);
    }

    private void chunkLoaded(LevelChunk chunk, ZoneBounds bounds) {
        var column = chunk.getPos();
        int minX = Math.max(bounds.minX - 1, column.getMinBlockX()), maxX = Math.min(bounds.maxX + 1, column.getMaxBlockX() + 1);
        int minZ = Math.max(bounds.minZ - 1, column.getMinBlockZ()), maxZ = Math.min(bounds.maxZ + 1, column.getMaxBlockZ() + 1);
        int minY = Math.max(bounds.minY - 1, session.level().getMinBuildHeight());
        int maxY = Math.min(bounds.maxY + 1, session.level().getMaxBuildHeight());
        var cursor = new BlockPos.MutableBlockPos();
        for (int z = minZ; z < maxZ; z++) for (int x = minX; x < maxX; x++) for (int y = minY; y < maxY; y++) {
            cursor.set(x, y, z);
            if (session.owns(cursor)) changed(cursor);
            else {
                var state = chunk.getBlockState(cursor);
                if (state.getBlock() instanceof ZoneProxyBlock) {
                    if (state.getValue(ZoneProxyBlock.HAS_CAP)) session.capabilityChanged(cursor);
                    if (state.getValue(ZoneProxyBlock.DORMANT) != dormant) replace(cursor, state.setValue(ZoneProxyBlock.DORMANT, dormant));
                }
            }
        }
    }

    public static void setDormant(ServerLevel level, ZoneBounds bounds, boolean dormant) {
        var session = BlockBoxWorldStore.session(level);
        if (session == null || !session.manifest().bounds().writeGeometry().equals(bounds.writeGeometry())) return;
        session.proxySync().setDormant(dormant);
    }

    void setDormant(boolean dormant) {
        session.requireThread();
        if (this.dormant == dormant) return;
        this.dormant = dormant;
        dormancyScan = 0;
    }

    void tickDormancy(int budget) {
        var level = session.level();
        int end = Math.min(projection.size, dormancyScan + budget);
        for (; dormancyScan < end; dormancyScan++) {
            var pos = projection.pos(dormancyScan);
            if (!level.hasChunkAt(pos) || session.owns(pos)) continue;
            var state = level.getBlockState(pos);
            if (state.getBlock() instanceof ZoneProxyBlock) {
                replace(pos, state.setValue(ZoneProxyBlock.DORMANT, dormant));
                if (!dormant && state.getValue(ZoneProxyBlock.HAS_CAP)) session.capabilityChanged(pos);
            }
        }
    }
}
