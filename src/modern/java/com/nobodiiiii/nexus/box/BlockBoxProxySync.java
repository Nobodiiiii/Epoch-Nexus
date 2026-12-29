package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernTerrain;
import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Foreign shapes are ephemeral read views. Only the owner stores a block in a chunk. */
public final class BlockBoxProxySync implements ProxySections.Access {
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;
    private final BlockBoxWorldStore.Session session;
    public final TargetItem.Decoder<net.minecraft.world.item.ItemStack> pickedItems=new TargetItem.Decoder<>();
    private ZoneBounds bounds;
    private final ProxySections sections;
    // A hit can precede delivery of the native client chunk. Publish only
    // immutable state for that interval, never a server tile or chunk.
    private record Material(java.util.UUID space,BlockState state) {}
    private final java.util.Map<Long,Material> materials=new java.util.concurrent.ConcurrentHashMap<>();
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private volatile boolean dormant;
    private int storageReads;

    BlockBoxProxySync(BlockBoxWorldStore.Session session, BlockBoxProxySync previous) {
        this.session = session;
        bounds = session.manifest().bounds();
        sections = new ProxySections(session.sharedIndex(bounds), session.special(), previous == null ? null : previous.sections);
        dormant = previous == null || previous.dormant;
    }

    ProxySections sections() { return sections; }

    void relayout(BlockBoxManifest next, BoxExchange exchange) {
        exchange.relayout(next, session.sharedIndex(next.bounds()));
        bounds = next.bounds();
    }

    void changed(BlockPos pos) {
        if (!materials.isEmpty()) materials.remove(pos.asLong());
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (x < bounds.minX - 2 || x > bounds.maxX + 1 || z < bounds.minZ - 2 || z > bounds.maxZ + 1
            || y < bounds.minY - 2 || y > bounds.maxY + 1) return;
        sections.changed(x, y, z);
        // Neighbour-dependent collision shapes and lighting must be resampled too.
        sections.changed(x - 1, y, z);
        sections.changed(x + 1, y, z);
        sections.changed(x, y - 1, z);
        sections.changed(x, y + 1, z);
        sections.changed(x, y, z - 1);
        sections.changed(x, y, z + 1);
    }

    @Override public boolean loaded(Section key) {
        return session.level().getChunkSource().getChunkNow(key.x(), key.z()) != null;
    }

    /** Storage checks must never mistake the read view for a resident block. */
    BlockState stored(BlockPos pos) {
        storageReads++;
        try { return ModernTerrain.storedBlock(session.level(), pos); }
        finally { storageReads--; }
    }

    public BlockState view(BlockPos pos) {
        if (storageReads != 0 || session.projection.writing() || session.archived()) return null;
        int support = session.singleBlocks().support(pos);
        if (support != 0) return shape(support, false);
        return clientView(pos);
    }

    public BlockState clientView(BlockPos pos) {
        if (!materials.isEmpty() && session.materialColumn(pos.getX()>>4,pos.getZ()>>4)!=null) {
            Long key=pos.asLong();
            var material=materials.get(key);
            if (material!=null && material.space.equals(session.manifest().spaces().get(key))
                    && session.owns(pos)) return material.state;
        }
        return shape(sections.cached(pos.getX(), pos.getY(), pos.getZ()), dormant);
    }

    void publishMaterial(BlockPos pos,BlockState state) {
        long key=pos.asLong();
        var id=session.manifest().spaces().get(key);
        if (id==null || !session.owns(pos)) return;
        var previous=materials.get(key);
        if (previous==null || previous.state!=state || !previous.space.equals(id))
            materials.put(key,new Material(id,state));
    }

    BlockState shape(int packed, boolean asleep) {
        if (packed == 0) return null;
        // Ports live in VirtualPorts. The shape must never invite vanilla to
        // create a block entity in this chunk, including on an immediate lookup.
        return Nexus.ZONE_PROXY.get().projection(ProxyBlockFlags.unpack(packed), false, asleep);
    }

    @Override public int read(boolean authoritative, int x, int y, int z) {
        var pos = cursor.set(x, y, z);
        var state = stored(pos);
        if (authoritative) return ProxyFlagsExtractor.extract(session.level(), pos, bounds, state).pack();
        if (state.isAir()) return sections.cached(x,y,z);
        if (!(state.getBlock() instanceof ZoneProxyBlock))
            throw new IllegalStateException("异侧已有原生方块，须先完成搬迁");
        var port = buffer(pos);
        return ZoneProxyBlock.flags(state, port == null ? 0 : port.capabilityMask()).pack();
    }

    private ZoneProxyBlockEntity buffer(BlockPos pos) {
        if (session.level().getBlockEntity(pos) instanceof ZoneProxyBlockEntity proxy) return proxy;
        return session.ports().holds(pos.asLong()) ? session.ports().lookup(pos.asLong()) : null;
    }

    @Override public boolean canInstall(int x, int y, int z, int packed) {
        var pos = cursor.set(x, y, z);
        if (session.owns(pos) || packed >>> 9 != 0 && !bounds.isBoundaryBlock(x, y, z))
            throw new IllegalArgumentException("远端形状不属于当前边界");
        var state = stored(pos);
        if (!state.isAir() && !(state.getBlock() instanceof ZoneProxyBlock))
            throw new IllegalStateException("异侧已有原生方块，须先完成搬迁");
        if ((sections.cached(x,y,z) >>> 9) == 0) return true;
        var port = buffer(pos);
        return port == null || !port.wouldDiscard(packed >>> 9);
    }

    @Override public int retain(int x, int y, int z, int packed) {
        var proxy = buffer(cursor.set(x, y, z));
        if (proxy == null || !proxy.wouldDiscard(packed >>> 9))
            throw new IllegalStateException("转运缓存状态已变化");
        return retainedShape(ProxyBlockFlags.unpack(packed), proxy.capabilityMask()).pack();
    }

    static ProxyBlockFlags retainedShape(ProxyBlockFlags desired, int mask) {
        // An air projection has neither a collision nor an outline. Pure liquid tags
        // cannot carry a capability mask, so preserve just their light and empty shape.
        var fluid = desired.fluid() == ProxyBlockFlags.Fluid.WATERLOGGED
            ? ProxyBlockFlags.Fluid.WATERLOGGED : ProxyBlockFlags.Fluid.NONE;
        return new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, desired.collisionShape(),
            desired.opaque(), desired.lightLevel(), mask, fluid, 0);
    }

    /** ProxySections publishes the value after this notification. No block is placed. */
    @Override public void install(int x, int y, int z, int packed) {
        int previous = sections.cached(x,y,z);
        if ((previous >>> 9) == (packed >>> 9)) return;
        var pos = new BlockPos(x,y,z);
        if ((previous >>> 9) != 0) {
            if (stored(pos).getBlock() instanceof ZoneProxyBlock) {
                session.writeProjection(pos, () -> session.level().removeBlockEntity(pos));
                clear(pos);
            }
            session.ports().retire(pos.asLong());
        }
        session.capabilityChanged(pos);
    }

    void seed(BlockPos pos, ProxyBlockFlags flags) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        install(x,y,z,flags.pack());
        sections.seeded(x,y,z,flags.pack());
    }

    /** Only after a confirmed transfer may the source relinquish its native value. */
    void retire(BlockPos pos, ProxyBlockFlags flags) {
        if (!stored(pos).isAir()) clear(pos);
        seed(pos,flags);
    }

    private void clear(BlockPos pos) {
        session.writeProjection(pos, () -> {
            if (!session.level().setBlock(pos, Blocks.AIR.defaultBlockState(), FLAGS) || !stored(pos).isAir())
                throw new IllegalStateException("无法释放原生方块 " + pos);
        });
    }

    public static void setDormant(ServerLevel level, ZoneBounds bounds, boolean dormant) {
        var session = BlockBoxWorldStore.session(level);
        if (session == null || !session.manifest().bounds().writeGeometry().equals(bounds.writeGeometry())) return;
        session.proxySync().setDormant(dormant);
    }

    void setDormant(boolean dormant) {
        session.requireThread();
        this.dormant = dormant;
    }
}
