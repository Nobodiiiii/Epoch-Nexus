package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernPlatform;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.ModernTerrain;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import com.nobodiiiii.nexus.box.SpaceTransfer.Reason;
import java.util.*;
import com.nobodiiiii.nexus.zone.ZoneCells;

import static com.nobodiiiii.nexus.box.BlockCall.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.box.BlockCall.Status.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.ANONYMOUS;

/** A change of address within the material owner's native level. Only the transform
 * and the address of the moving grid cross the connection. */
public final class SpaceBlocks {
    private SpaceBlocks() {}

    private static boolean available(BlockBoxWorldStore.Session box, BlockPos pos) {
        var cells=box.singleBlocks();
        return box.live() && !box.saving() && !cells.waitingForReceipt() && !cells.placing()
            && !cells.reserved(pos) && cells.available(pos.asLong()) && !cells.holdsResources(pos.asLong())
            && !box.level().restoringBlockSnapshots && !box.level().captureBlockSnapshots;
    }

    private static boolean matches(ServerLevel level,BlockPos at,UUID space) {
        var column=new ChunkPos(at);
        return space==null ? !MovingPlots.reserved(level,column) : space.equals(MovingPlots.id(level,column));
    }

    public record Cell(BlockPos from,BlockPos to,Move operation) {}
    private record Landing(Cell cell,BlockExchange.Offer<BlockState> offer) {}
    public record Prepared(BlockBoxManifest before,BlockBoxManifest next,long window,List<Cell> cells,
                           List<Landing> landings,ZoneCells release) {}
    private static Reply refused(BlockPos from,BlockPos to,Reason reason) {
        String message=from.toShortString()+" -> "+to.toShortString()+" "+reason;
        ModernTerrain.moveRefused(message);
        return new Reply(DENIED,ANONYMOUS,-1-reason.ordinal(),0);
    }

    public static String reason(Reply reply) {
        int code=-1-reply.value();
        return code>=0 && code<Reason.values().length ? Reason.values()[code].name() : reply.status().name();
    }

    private static Reason blocked(BlockBoxWorldStore.Session box,BlockPos to,Move move,BlockState state) {
        if (state.hasBlockEntity() || box.level().getChunkAt(to).getBlockEntities().containsKey(to))
            return Reason.target_be;
        if (state.isAir()) return null;
        if (move.targetSpace()!=null || !ModernTerrain.replaceable(state) || state.getBlock() instanceof ZoneProxyBlock)
            return Reason.target_occupied;
        return box.owns(to) && box.permitsWrite(to) ? null : Reason.owner_mismatch;
    }

    /** Dependency order is explicit. Only an earlier source can vacate a later destination. */
    private static List<Cell> ordered(List<Cell> cells) {
        var pending=new LinkedHashMap<BlockPos,Cell>();
        var targets=new HashSet<BlockPos>();
        for (var cell:cells) {
            if (cell.from.equals(cell.to)) throw new IllegalArgumentException("same_pos "+cell.from);
            if (pending.put(cell.from,cell)!=null || !targets.add(cell.to))
                throw new IllegalArgumentException("batch_mismatch "+cell);
        }
        var result=new ArrayList<Cell>();
        for (var cell:cells) {
            var chain=new ArrayDeque<Cell>();
            var next=cell;
            while (next!=null && pending.remove(next.from)!=null) {
                chain.push(next);
                next=pending.get(next.to);
            }
            if (!chain.isEmpty() && chain.peek().to.equals(cell.from))
                throw new IllegalArgumentException("target_occupied cyclic batch "+chain);
            while (!chain.isEmpty()) result.add(chain.pop());
        }
        return result;
    }

    public static Prepared prepare(BlockBoxWorldStore.Session box,CapabilitySession channel,List<Cell> input,
                                   List<Cell> local) throws IOException {
        var cells=ordered(input);
        var before=box.manifest();
        if (!box.live() || before.change()!=null) throw new IOException("Space layout unavailable");
        var landings=new ArrayList<Landing>();
        var destinations=targets(cells);
        var claims=new ZoneCells.Builder();
        for (var cell:local) {
            var to=cell.to;
            if (destinations.containsKey(to.asLong()) || !box.permitsWrite(cell.from) || box.owns(to)
                    || !matches(box.level(),cell.from,cell.operation.sourceSpace()) || !matches(box.level(),to,null)
                    || !available(box,cell.from) || !available(box,to))
                throw new IOException("Invalid native landing "+cell);
            // The native mover ignores the return of its chunk write, then clears the
            // source in a separate pass. Establish ownership even for mappable states.
            if (!box.level().hasChunkAt(to)) box.level().getChunkAt(to);
            var blocks=box.blocks();
            var offer=blocks!=null && blocks.available(to) ? blocks.landing(channel,to) : null;
            if (offer==null) throw new IOException("Cannot acquire native landing "+cell);
            claims.set(to.asLong(),true);
            landings.add(new Landing(cell,offer));
        }
        var added=claims.build();
        if (added.size()!=landings.size()) throw new IOException("Duplicate native landing");
        var next=(added.isEmpty() ? before : before.placed(added)).placeInSpace(destinations,!box.special());
        if (next!=before) box.projection.requireRelayout(next);
        // Destinations and vacated sources have separate ordered markers. The
        // material guest must also send silent pins in its release request.
        var release=releases(cells,destinations);
        var changes=box.special() ? release.subtract(before.aligned()) : release;
        if (changes.size()>BoxWire.MAX_CELL_CHANGES) throw new IOException("移动空间原址释放超过单次归属变更上限");
        if (next==before && !release.isEmpty()) box.projection.requireRelayout(before.released(release));
        for (int i=0;i<cells.size();i++) {
            var cell=cells.get(i);
            var result=request(box,channel,cell,i,cells.size());
            if (result.status()!=VALUE)
                throw new IOException("CHECK_MOVE "+cell.from.toShortString()+" -> "+cell.to.toShortString()+" "+reason(result));
        }
        return new Prepared(before,next,channel.blockWindow(),cells,landings,release);
    }

    private static Reply request(BlockBoxWorldStore.Session box, CapabilitySession channel,Cell cell,
                                int index,int count) throws IOException {
        var before=box.manifest();
        var level=box.level();
        var from=cell.from;
        var to=cell.to;
        var move=cell.operation;
        if (from.equals(to)) return refused(from,to,Reason.same_pos);
        if (box.owns(from)) return refused(from,to,Reason.owner_mismatch);
        if (!available(box,from) || !available(box,to)) return refused(from,to,Reason.unavailable_state);
        if (!matches(level,from,move.sourceSpace()) || !matches(level,to,move.targetSpace())
                || !Objects.equals(move.sourceSpace(),before.spaces().get(from.asLong())))
            return refused(from,to,Reason.space_mismatch);
        if (move.targetSpace()!=null && !MovingPlots.ensure(level,new ChunkPos(to),move.targetSpace()))
            return refused(from,to,Reason.ensure_plot_failed);
        var obstacle=blocked(box,to,move,box.proxySync().stored(to));
        if (obstacle!=null) return refused(from,to,obstacle);
        if (box.peerRetains(from)) return refused(from,to,Reason.peer_retains);
        if (!before.claimed(move.to()) && !box.projection.canClaim(move.to())) return refused(from,to,Reason.cannot_claim);
        return channel.block(new BlockCall(before,from.asLong(),CHECK_MOVE,move,index,count));
    }

    private static Map<Long,UUID> targets(List<Cell> cells) {
        var result=new LinkedHashMap<Long,UUID>();
        for (var cell:cells) result.put(cell.operation.to(),cell.operation.targetSpace());
        return result;
    }

    private static ZoneCells releases(List<Cell> cells,Map<Long,UUID> targets) {
        var release=new ZoneCells.Builder();
        for (var cell:cells) if (cell.operation.sourceSpace()!=null && !targets.containsKey(cell.from.asLong()))
            release.set(cell.from.asLong(),true);
        return release.build();
    }

    public static void commit(BlockBoxWorldStore.Session box,CapabilitySession channel,Prepared plan,
                              java.util.function.BiConsumer<Cell,Reply> moved) throws IOException {
        var before=box.manifest();
        if (before!=plan.before || plan.window==0 || channel.blockWindow()!=plan.window)
            throw new IOException("Space move grant changed after preflight");
        var cells=plan.cells;
        var targets=targets(cells);
        var next=plan.next;
        // A replaceable on the spatial host must be cleared while it still has the write grant.
        var replaceable=new ArrayList<BlockPos>();
        for (var cell:cells) {
            if (!matches(box.level(),cell.from,cell.operation.sourceSpace())
                    || !matches(box.level(),cell.to,cell.operation.targetSpace()))
                throw new IOException("Space identity changed after preflight at "+cell);
            var state=box.proxySync().stored(cell.to);
            var obstacle=blocked(box,cell.to,cell.operation,state);
            if (obstacle!=null) throw new IOException(cell+" "+reason(refused(cell.from,cell.to,obstacle)));
            if (!state.isAir()) replaceable.add(cell.to);
        }
        for (var landing:plan.landings) {
            var cell=landing.cell;
            var blocks=box.blocks();
            if (blocks==null || !box.permitsWrite(cell.from) || box.owns(cell.to)
                    || !matches(box.level(),cell.from,cell.operation.sourceSpace()) || !matches(box.level(),cell.to,null)
                    || !blocks.available(cell.to) || !blocks.transferable(cell.to,false)
                    || blocks.stored(cell.to)!=landing.offer.prior() || !blocks.acquire(channel,cell.to,false,landing.offer))
                throw new IOException("Native landing changed after preflight "+cell);
        }
        if (cells.isEmpty()) return;
        if (!plan.landings.isEmpty()) {
            before=box.manifest();
            next=before.placeInSpace(targets,!box.special());
        }
        for (var pos:replaceable) clear(box.level(),pos);
        if (!box.special()) SpaceTransfer.install(box.projection,box.special(),before,next,targets);
        for (int i=0;i<cells.size();i++) {
            var cell=cells.get(i);
            var result=channel.block(new BlockCall(i==0 ? before : box.manifest(),
                cell.from.asLong(),MOVE,cell.operation,i,cells.size()));
            if (result.status()!=VALUE) throw new IOException("MOVE "+cell+" "+reason(result));
            if (i==0 && box.special()) SpaceTransfer.install(box.projection,box.special(),before,next,targets);
            channel.changedBlock(cell.from.asLong());
            channel.changedBlock(cell.to.asLong());
            moved.accept(cell,result);
            Count.BLOCK_RECEIPT.hit();
        }
        var release=plan.release;
        long anchor=cells.get(0).from.asLong();
        if (!release.isEmpty()) {
            var current=box.manifest();
            var reply=channel.block(new BlockCall(current,anchor,RELEASE_SPACE,ANONYMOUS,0,0));
            if (reply.status()!=RETIRED) throw new IOException("RELEASE_SPACE "+reason(reply));
            box.projection.receiveLayout(current,current.released(release));
        }
        if (box.manifest()!=before) {
            box.projection.awaitLayout();
            if (channel.block(new BlockCall(box.manifest(),anchor,SYNC_MOVE,ANONYMOUS,0,0)).status()!=SYNCED)
                throw new IOException("Unconfirmed space batch");
        }
    }

    static final class Batch extends SpaceTransfer<BlockPos,BlockState,BlockEntity,CompoundTag> {
        private final BlockBoxWorldStore.Session box;
        Batch(BlockBoxWorldStore.Session box) {
            super(box,box.projection);
            this.box=box;
        }

        @Override protected BlockPos position(long key) { return BlockPos.of(key); }
        @Override protected long key(BlockPos pos) { return pos.asLong(); }
        @Override protected boolean available(BlockPos pos) { return SpaceBlocks.available(box,pos); }
        @Override protected boolean loaded(BlockPos pos) { return box.level().hasChunkAt(pos); }
        @Override protected boolean permits(BlockPos pos) { return box.permitsWrite(pos); }
        @Override protected BlockState state(BlockPos pos) { return box.level().getBlockState(pos); }
        @Override protected boolean air(BlockState state) { return state.isAir(); }
        @Override protected boolean proxy(BlockState state) { return state.getBlock() instanceof ZoneProxyBlock; }
        @Override protected Reason blocked(BlockPos to,Move move,BlockState prior) { return SpaceBlocks.blocked(box,to,move,prior); }
        @Override protected boolean hasTile(BlockState state) { return state.hasBlockEntity(); }
        @Override protected BlockEntity tile(BlockPos pos) { return box.level().getBlockEntity(pos); }
        @Override protected BlockState rotate(BlockState state,int rotation) { return state.rotate(Rotation.values()[rotation]); }
        @Override protected CompoundTag save(BlockEntity tile) { return ModernPlatform.full(tile); }
        @Override protected void put(BlockPos pos,BlockState state,CompoundTag data) { SpaceBlocks.put(box.level(),pos,state,data); }
        @Override protected void restore(BlockPos pos,CompoundTag data) { SpaceBlocks.restore(box.level(),pos,data); }
        @Override protected void clear(BlockPos pos) { SpaceBlocks.clear(box.level(),pos); }
        @Override protected void changed(BlockPos pos) { box.changed(pos); }
        @Override protected void sendRemoval(BlockPos pos,BlockState original) {
            box.level().sendBlockUpdated(pos,original,Blocks.AIR.defaultBlockState(),3);
        }
        @Override protected void notifyPlacement(BlockPos pos,BlockState state) {
            box.level().markAndNotifyBlock(pos,box.level().getChunkAt(pos),Blocks.AIR.defaultBlockState(),state,3,512);
        }
        @Override protected boolean releaseMoved(ZoneCells release) throws IOException { return box.singleBlocks().releaseMoved(release); }
        @Override protected int flags(BlockPos pos,BlockState state) {
            return ProxyFlagsExtractor.extract(box.level(),pos,box.manifest().bounds(),state).pack();
        }
        @Override protected Reply view(BlockPos pos,BlockState state,int result) { return SpaceBlocks.view(box.level(),pos,state,result); }
        @Override protected void refused(String message) { ModernTerrain.moveRefused(message); }
    }

    public static Reply view(ServerLevel level,BlockPos pos,BlockState state,int value) {
        var session=BlockBoxWorldStore.session(level);
        if (session!=null) session.proxySync().publishMaterial(pos,state);
        if (state.isAir()) return new Reply(ANONYMOUS,value,ProxyBlockFlags.AIR.pack());
        if (state.getBlock() instanceof ZoneProxyBlock) return Reply.DENIED;
        var collision=state.getCollisionShape(level,pos);
        var outline=state.getShape(level,pos);
        var flags=ProxyFlagsExtractor.flags(state,collision,!outline.isEmpty(),state.getLightBlock(level,pos),
            state.getLightEmission(level,pos),0);
        // The renderer samples ambient light at the body's physical position.
        int light=flags.lightLevel();
        var model=NbtUtils.writeBlockState(state).toString();
        com.nobodiiiii.nexus.bridge.Appearance.request(java.util.List.of(model));
        var view=new SpaceView(model,ModernTerrain.boxes(collision),
            ModernTerrain.boxes(outline),light);
        var material=ModernTerrain.identity(state);
        return new Reply(VALUE,material.exact() ? material : ANONYMOUS,value,flags.pack(),view);
    }

    private static void put(ServerLevel level,BlockPos pos,BlockState state,CompoundTag tag) {
        var chunk=level.getChunkAt(pos);
        chunk.setBlockState(pos,state,true);
        if (chunk.getBlockState(pos)!=state) throw new IllegalStateException("Failed to place native material at "+pos);
        if (tag!=null) restore(level,pos,tag);
    }

    private static void restore(ServerLevel level,BlockPos pos,CompoundTag tag) {
        var tile=level.getBlockEntity(pos);
        if (tile==null) throw new IllegalStateException("No native block entity at "+pos);
        tag.putInt("x",pos.getX());
        tag.putInt("y",pos.getY());
        tag.putInt("z",pos.getZ());
        ModernPlatform.load(tile,tag);
        tile.setChanged();
    }

    private static void clear(ServerLevel level,BlockPos pos) {
        var chunk=level.getChunkAt(pos);
        if (chunk.getBlockState(pos).hasBlockEntity()) level.removeBlockEntity(pos);
        chunk.setBlockState(pos,Blocks.AIR.defaultBlockState(),true);
        if (!chunk.getBlockState(pos).isAir()) throw new IllegalStateException("Space source not cleared at "+pos);
    }
}
