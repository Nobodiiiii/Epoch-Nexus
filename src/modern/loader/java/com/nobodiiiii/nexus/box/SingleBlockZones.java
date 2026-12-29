package com.nobodiiiii.nexus.box;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.util.BlockSnapshot;
import com.nobodiiiii.nexus.ModernPlatform;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;

import java.io.IOException;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** Native permission and chunk access for the common single-block lifecycle. */
public final class SingleBlockZones implements SingleCellLedger.World {
    private final BlockBoxWorldStore.Session session;
    private final SingleCellLedger ledger;
    private ServerPlayer placing;
    private UUID space;
    private long support;
    private int supportFlags;

    SingleBlockZones(BlockBoxWorldStore.Session session) {
        this.session = session;
        ledger = new SingleCellLedger(session, this);
    }

    public String issue() { return ledger.issue(); }
    boolean reserved(BlockPos at) { return ledger.reserved(at.asLong()); }
    boolean waitingForReceipt() { return ledger.waitingForReceipt(); }
    void layoutChanged(BlockBoxManifest previous) { ledger.layoutChanged(previous); }
    public SingleCellLedger capture() { return ledger.placing() ? ledger : null; }
    public State observed(long at) { return ledger.observed(at); }
    @Override public Runnable replacement(long at,State expected) {
        var blocks=session.blocks();
        return blocks==null ? null : blocks.replacement(BlockPos.of(at),expected);
    }
    boolean placing() {
        return ledger.active() && (session.level().captureBlockSnapshots
            || session.level().restoringBlockSnapshots || ledger.hasWrites());
    }
    void tick() { ledger.tick(); }
    void changed(BlockPos at) { ledger.changed(at.asLong()); }
    boolean releaseMoved(com.nobodiiiii.nexus.zone.ZoneCells at) throws IOException { return ledger.releaseMoved(at); }
    public void release(UUID id) throws IOException { ledger.release(id); }
    public boolean begin(UUID id, long revision) { return ledger.begin(id, revision); }
    public boolean failed() { return ledger.failed(); }
    public boolean hasWrites() { return ledger.hasWrites(); }
    void neighbor(NeighborUpdates queue,NeighborUpdates.Update call) { ledger.neighbor(queue,call); }
    boolean acquired(BlockPos pos) {
        return ledger.active() && session.level().getServer().isSameThread() && ledger.acquired(pos.asLong());
    }

    public boolean reserve(UUID id, ServerPlayer player, BlockPos at, long revision) {
        return reserve(id,player,at,revision,null);
    }

    public boolean reserve(UUID id, ServerPlayer player, BlockPos at, long revision, UUID space) {
        return reserve(id,player,at,revision,space,null);
    }

    public boolean reserve(UUID id, ServerPlayer player, BlockPos at, long revision, UUID space,State expected) {
        return session.permitsWrite(at) && session.level().mayInteract(player, at)
            && ledger.reserve(id, at.asLong(), revision, space,expected);
    }

    public boolean accepts(BlockPos support, long revision, int flags) {
        return accepts(support,revision,flags,null);
    }

    public boolean accepts(BlockPos support, long revision, int flags, UUID space) {
        return ledger.accepts(support.asLong(), revision, flags, space);
    }

    public boolean place(ServerPlayer player, BlockPos support, long revision, int flags,
                         LongPredicate authorize, BooleanSupplier nativeUse) throws IOException {
        return place(player,support,revision,flags,null,authorize,nativeUse);
    }

    public boolean place(ServerPlayer player, BlockPos support, long revision, int flags, UUID space,
                         LongPredicate authorize, BooleanSupplier nativeUse) throws IOException {
        var level = session.level();
        if (level.captureBlockSnapshots || level.restoringBlockSnapshots || placing != null
                || !level.capturedBlockSnapshots.isEmpty()) return false;
        return ledger.place(support.asLong(), revision, flags, space, authorize, () -> {
            placing = player;
            this.space = space;
            this.support = support.asLong();
            try { return nativeUse.getAsBoolean(); }
            finally {
                placing = null;
                this.space = null;
                supportFlags = 0;
                level.captureBlockSnapshots = level.restoringBlockSnapshots = false;
                level.capturedBlockSnapshots.clear();
            }
        });
    }

    /** Only the chunk write belonging to a Forge item snapshot can acquire new authority. */
    public boolean canMutate(BlockPos pos, BlockState state) {
        var level = session.level();
        if (placing != null && level.captureBlockSnapshots && !level.restoringBlockSnapshots
                && level.getServer().isSameThread()) {
            var snapshots = level.capturedBlockSnapshots;
            if (!snapshots.isEmpty() && snapshots.get(snapshots.size() - 1).getPos().equals(pos)
                    && ModernPlatform.previous(snapshots.get(snapshots.size() - 1)) != state)
                return level.mayInteract(placing, pos)
                    && (!session.spatialHost() || MovingPlots.allowPlacement(level,space,BlockPos.of(support),pos))
                    ? ledger.write(pos.asLong()) : ledger.reject();
        }
        return session.permitsWrite(pos);
    }

    @Override public Runnable snapshot(long at) {
        var level = session.level();
        var snapshots = level.capturedBlockSnapshots;
        BlockSnapshot before = snapshots.get(snapshots.size() - 1);
        return () -> {
            level.restoringBlockSnapshots = true;
            try {
                if (session.proxySync().stored(before.getPos()) != ModernPlatform.previous(before)) ModernPlatform.restore(before);
            } finally { level.restoringBlockSnapshots = false; }
        };
    }

    @Override public boolean live() { return session.live(); }
    @Override public boolean hostsSpace() { return session.spatialHost(); }
    @Override public boolean available(long at) {
        var pos = BlockPos.of(at);
        return !session.level().isOutsideBuildHeight(pos) && session.level().getWorldBorder().isWithinBounds(pos)
            && (session.owns(pos) && session.manifest().bounds().wholeAt(pos.getX(), pos.getZ())
                || com.nobodiiiii.nexus.bridge.GameVersion.height(session.peerVersion()).includes(pos.getY() >> 4));
    }
    @Override public boolean loaded(long at) { return session.level().hasChunkAt(BlockPos.of(at)); }
    @Override public void load(long at) { session.level().getChunk(BlockPos.of(at)); }
    @Override public boolean air(long at) { return session.proxySync().stored(BlockPos.of(at)).isAir(); }
    @Override public boolean proxy(long at) {
        var pos = BlockPos.of(at);
        return !session.nativeStorage(pos) && session.proxySync().view(pos) != null
            || session.proxySync().stored(pos).getBlock() instanceof ZoneProxyBlock;
    }
    @Override public boolean holdsResources(long at) {
        return session.ports().holds(at) || session.level().getBlockEntity(BlockPos.of(at)) instanceof ZoneProxyBlockEntity proxy && proxy.hasCustody();
    }
    @Override public boolean peerRetains(long at) { return session.peerRetains(BlockPos.of(at)); }
    @Override public void evacuateDrops(long at, BlockBoxManifest next) throws IOException {
        session.drops().evacuateCell(at, next);
    }
    // The owner supplies the hit support. Make it visible to the native item
    // callback only, without a temporary placement or a second block update.
    boolean hasSupport() { return supportFlags!=0; }
    public int support(BlockPos pos) { return supportFlags != 0 && support == pos.asLong() ? supportFlags : 0; }
    @Override public void project(long at, int flags) {
        if (flags != 0) {
            support = at;
            supportFlags = flags;
        } else if (support == at) supportFlags = 0;
    }
}
