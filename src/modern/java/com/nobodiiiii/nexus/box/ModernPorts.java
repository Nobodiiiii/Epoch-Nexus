package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.Nexus;
import com.nobodiiiii.nexus.ZoneWorld;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

/** Minecraft bindings for world-scoped capabilities. Never call Level#getBlockEntity here:
 * that would re-enter the lookup hook and could also load a missing column. */
public final class ModernPorts extends VirtualPorts<ZoneProxyBlockEntity> {
    public interface Host extends WorldResources.Host {
        ServerLevel level();
        WorldResources resources();
        ModernPorts ports();
        boolean owns(BlockPos pos);

        @Override default long gameTime() { return level().getGameTime(); }
        @Override default boolean owns(long pos) { return owns(BlockPos.of(pos)); }
        @Override default ZoneProxyBlockEntity proxyAt(long pos) { return ports().find(pos); }
        @Override default BoxWire.Stock inspect(BoxWire.Stock request) {
            var pos = BlockPos.of(request.position());
            var column = ports().chunk(request.position());
            if (column == null || !owns(pos)) return BoxCapabilities.answer(request, null);
            return BoxCapabilities.inspect(level(), pos, provider(column,pos,column.getBlockState(pos)), request);
        }
    }

    private final Host host;
    private final java.util.Set<Long> unavailable = new java.util.HashSet<>();
    private final java.util.Set<Long> absent = new java.util.HashSet<>();
    // Independent listeners can cache different answers at the same position.
    // Only a position invalidation reaches all of them, even on the same face.
    public void absent(long pos) { absent.add(pos); }
    public void defer(long pos) { unavailable.add(pos); }
    private boolean takeMiss(long pos) {
        boolean missed=absent.remove(pos);
        return unavailable.remove(pos) || missed;
    }
    public boolean revoke(long pos,long through) {
        var outcome=retire(pos,through);
        if (outcome==Retirement.REMOVED) return false; // setRemoved already notified the loader.
        boolean missed=takeMiss(pos);
        if (outcome==Retirement.NEWER && !missed) {
            Count.PORT_SUPERSEDED.hit(pos,null);
            return false;
        }
        return true;
    }
    @Override public void clear() {
        // A native negative cache has no facade to retire when the peer is replaced.
        unavailable.addAll(absent);
        absent.clear();
        super.clear();
    }
    public void resume(java.util.function.LongConsumer notify) {
        if (unavailable.isEmpty()) return;
        var pending=unavailable.toArray(Long[]::new);
        for (long pos:pending) if (unavailable.contains(pos)) {
            takeMiss(pos);
            Count.PORT_RESUMED.hit(pos,null);
            notify.accept(pos);
        }
    }
    @Override public void unload(int x,int z) {
        unavailable.removeIf(pos -> BlockPos.getX(pos)>>4==x && BlockPos.getZ(pos)>>4==z);
        absent.removeIf(pos -> BlockPos.getX(pos)>>4==x && BlockPos.getZ(pos)>>4==z);
        super.unload(x,z);
    }
    ModernPorts(Host host) {
        super(host);
        this.host = host;
    }

    private LevelChunk chunk(long pos) {
        return host.level().getChunkSource().getChunkNow(BlockPos.getX(pos) >> 4,BlockPos.getZ(pos) >> 4);
    }

    BlockEntity resident(BlockPos pos) {
        var column = chunk(pos.asLong());
        return column == null ? null : column.getBlockEntities().get(pos);
    }

    /** The owner has already obtained a loaded column. Match Level's native lookup
     * without acquiring a ticket. The chunk hook still checks permission to create. */
    static BlockEntity provider(LevelChunk column, BlockPos pos, net.minecraft.world.level.block.state.BlockState state) {
        if (!state.hasBlockEntity() || state.getBlock() instanceof ZoneProxyBlock) return null;
        var box=BlockBoxWorldStore.session((ServerLevel)column.getLevel());
        if (box!=null && !box.permitsWrite(pos)) return column.getBlockEntities().get(pos);
        return column.getBlockEntity(pos, LevelChunk.EntityCreationType.IMMEDIATE);
    }

    public boolean hasBalance(BlockPos pos) {
        return holds(pos.asLong()) || resident(pos) instanceof ZoneProxyBlockEntity proxy && proxy.hasCustody();
    }

    private ZoneProxyBlockEntity find(long pos) {
        if (!host.level().getServer().isSameThread() || host.owns(pos)) return null;
        var tile = resident(BlockPos.of(pos));
        if (tile instanceof ZoneProxyBlockEntity proxy && !proxy.isRemoved()
            && (proxy.hasCustody() || Features.PORTS && !ZoneWorld.calling(host.level()))) return proxy;
        return Features.PORTS || holds(pos) ? lookup(pos) : null;
    }

    @Override protected PortStorage storage(long pos) {
        var column = chunk(pos);
        var page = column == null ? null : BlockBoxChunkReceipts.of(column);
        return page == null ? null : page.ports;
    }
    @Override protected void dirty(long pos) {
        var column = chunk(pos);
        if (column != null) column.setUnsaved(true);
    }
    @Override protected int discover(long pos) { return ZoneWorld.ports(host.level(),pos); }
    @Override protected boolean machineTick() { return ZoneWorld.machineTick(host.level()); }
    @Override protected boolean query(long pos,long device,BoundaryTransferLedger.Kind kind,int face,boolean presence) {
        var result=ZoneWorld.lookup(host.level(),pos,device,kind,face,presence);
        return result!=null && result.result().value()!=0;
    }
    @Override protected PortCall.Result invoke(long pos,long device,PortCall.Query query) {
        return ZoneWorld.invoke(host.level(),pos,device,query);
    }
    @Override protected WorldResources resources() { return host.resources(); }
    @Override protected ZoneProxyBlockEntity create(Lease lease, PortStorage.Balance saved) {
        var state = Nexus.ZONE_PROXY.get().defaultBlockState()
            .setValue(ZoneProxyBlock.HAS_CAP,true).setValue(ZoneProxyBlock.DORMANT,false);
        var tile = new ZoneProxyBlockEntity(BlockPos.of(lease.position()),state);
        tile.setLevel(host.level());
        tile.virtual(lease,saved);
        return tile;
    }
    @Override protected void invalidate(ZoneProxyBlockEntity view) {
        long pos=view.getBlockPos().asLong();
        takeMiss(pos);
        Count.PORT_RETIRED.hit(pos,null);
        view.setRemoved();
    }
}
