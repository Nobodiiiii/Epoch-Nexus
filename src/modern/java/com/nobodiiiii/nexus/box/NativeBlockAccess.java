package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.ModernTerrain;
import com.nobodiiiii.nexus.MovingPlots;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;

import static com.nobodiiiii.nexus.box.BlockCall.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.box.BlockCall.Status.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** Server-thread access to an individual native cell. Internal storage reads must bypass
 * the terrain page: a page is neither proof of ownership nor an up-to-date write receipt. */
public final class NativeBlockAccess extends BlockExchange<BlockPos,BlockState> {
    private final BlockBoxWorldStore.Session box;
    private final SpaceBlocks.Batch moves;

    NativeBlockAccess(BlockBoxWorldStore.Session box) {
        super(box,box.projection);
        this.box=box;
        moves=new SpaceBlocks.Batch(box);
    }

    public void notifyMoved() { moves.notifyMoved(); }

    @Override public boolean readable(BlockPos pos) {
        return readDenial(pos)==null;
    }

    /** The spatial host can pick its own loaded material on a private grid
     * outside the projection tickets. A pick never opens a read/write window. */
    public boolean readablePick(BlockPos pos,TargetItem.Block request) {
        if (pos.asLong()!=request.position() || !box.owns(pos) || !box.nativeStorage(pos)) return false;
        var hit=request.hit();
        if (hit==null || hit.space()==null) return readable(pos);
        var column=new ChunkPos(BlockPos.of(hit.cell()));
        var actual=box.spatialHost() ? MovingPlots.id(box.level(),column) : box.materialColumn(column.x,column.z);
        if (!hit.matches(box.manifest(),actual,box.spatialHost())) return false;
        var space=request.space();
        if (space==null) return readable(pos);
        if (!box.owns(pos,space)) return false;
        if (!box.spatialHost()) return space.equals(box.manifest().boundSpace(pos.asLong())) && readable(pos);
        var bound=box.storageSpace(column);
        if (bound!=null) return space.equals(bound) && readable(pos);
        return !box.manifest().claimed(pos.asLong()) && !box.manifest().bounds().ownsColumn(column.x,column.z)
            && storageDenial(pos)==null;
    }

    @Override protected String readDenial(BlockPos pos) {
        var denial=storageDenial(pos);
        if (denial!=null) return denial;
        int cx=pos.getX()>>4, cz=pos.getZ()>>4;
        var space=box.manifest().spaces().get(pos.asLong());
        if (space!=null) return box.owns(pos) || space.equals(MovingPlots.id(box.level(),new ChunkPos(cx,cz))) ? null : "SPACE";
        if (!box.bound(cx,cz)) return "UNBOUND";
        // A released plot remains within the engine's storage range. Its coordinates
        // must never be interpreted as an ordinary column in the peer overworld.
        if (box.special() && MovingPlots.enabled()) {
            var column=new ChunkPos(cx,cz);
            if (MovingPlots.reserved(box.level(),column)) {
                var expected=box.storageSpace(column);
                return expected!=null && expected.equals(MovingPlots.id(box.level(),column)) ? null : "RESERVED_SPACE";
            }
        }
        return null;
    }

    private String storageDenial(BlockPos pos) {
        var cells=box.singleBlocks();
        if (!box.live()) return "OFFLINE";
        if (box.manifest().change()!=null) return "MIGRATION";
        if (!cells.available(pos.asLong())) return "CELL_UNAVAILABLE";
        if (!cells.loaded(pos.asLong())) return "NOT_LOADED";
        return null;
    }

    @Override protected boolean available(BlockPos pos) {
        var cells=box.singleBlocks();
        long key=pos.asLong();
        return readable(pos) && !box.saving() && !cells.reserved(pos)
            && !cells.waitingForReceipt() && !cells.placing() && !cells.holdsResources(key);
    }

    @Override protected State describe(BlockState state) {
        if (state==Blocks.AIR.defaultBlockState()) return AIR_STATE;
        var id=ModernTerrain.identity(state);
        return id.exact() && ModernTerrain.resolve(id).orElse(null)==state ? id : ANONYMOUS;
    }

    @Override protected BlockState decode(State id) {
        return id.equals(AIR_STATE) ? Blocks.AIR.defaultBlockState() : ModernTerrain.resolve(id).orElse(null);
    }

    @Override protected long key(BlockPos pos) { return pos.asLong(); }
    @Override protected boolean permits(BlockPos pos) { return box.permitsWrite(pos); }
    @Override protected boolean loaded(BlockPos pos) { return box.singleBlocks().loaded(pos.asLong()); }
    @Override protected boolean capturing() { return box.level().captureBlockSnapshots; }
    @Override protected boolean restoring() { return box.level().restoringBlockSnapshots; }
    @Override protected boolean proxy(BlockState state) { return state.getBlock() instanceof ZoneProxyBlock; }
    @Override protected boolean air(BlockState state) { return state.isAir(); }
    @Override protected boolean material(BlockPos pos,BlockState state) {
        return BlockBoxMigrator.material(box.level(),pos,state);
    }
    @Override protected boolean replaceable(BlockPos pos,BlockState state) {
        return !proxy(state) && !state.hasBlockEntity() && ModernTerrain.replaceable(state);
    }
    @Override protected BlockState stored(BlockPos pos) { return box.proxySync().stored(pos); }
    @Override protected BlockState shape(int flags) { return box.proxySync().shape(flags,false); }
    @Override protected void refused(Method method,BlockPos pos,Status reason) { ModernTerrain.refused(method,pos,reason); }
    @Override protected void changed(BlockPos pos) { box.changed(pos); }
    @Override protected int flags(BlockPos pos,BlockState state) {
        return ProxyFlagsExtractor.extract(box.level(),pos,box.manifest().bounds(),state).pack();
    }
    @Override protected void retire(BlockPos pos,int flags) {
        box.proxySync().retire(pos,ProxyBlockFlags.unpack(flags));
    }

    @Override protected boolean transferable(BlockPos pos, boolean directChunk) {
        var level=box.level();
        if (level.restoringBlockSnapshots || level.captureBlockSnapshots &&
                (!directChunk || !level.capturedBlockSnapshots.isEmpty())) return false;
        if (level.getBlockEntity(pos)!=null || !box.projection.canClaim(pos.asLong())) return false;
        var column=new ChunkPos(pos);
        return MovingPlots.id(level,column)==null && !MovingPlots.reserved(level,column)
            && !BlockBoxMigrator.Events.pending(level,pos) && !ModernTerrain.pendingTick(level,pos);
    }

    public static Reply signal(net.minecraft.server.level.ServerLevel level,BlockPos pos,BlockCall call) {
        return switch (call.method()) {
            case SIGNAL -> new Reply(ANONYMOUS,level.getSignal(pos,Direction.from3DDataValue(call.flags())),0);
            case DIRECT_SIGNAL -> new Reply(ANONYMOUS,level.getDirectSignal(pos,Direction.from3DDataValue(call.flags())),0);
            case ANALOG -> new Reply(ANONYMOUS,level.getBlockState(pos).getAnalogOutputSignal(level,pos),0);
            default -> Reply.DENIED;
        };
    }

    @Override protected Reply inspect(BlockPos pos, BlockCall call) {
        var level=box.level();
        var method=call.method();
        int x=pos.getX()&15, y=pos.getY()&15, z=pos.getZ()&15;
        BlockState state;
        switch (method) {
            case SPACE_VIEW -> {
                if (!box.manifest().spaces().containsKey(pos.asLong())) return Reply.DENIED;
                return SpaceBlocks.view(level,pos,level.getBlockState(pos),0);
            }
            case READ -> state=level.getBlockState(pos);
            case CHUNK_READ -> state=level.getChunkAt(pos).getBlockState(pos);
            case SECTION_READ, PALETTE_READ, SECTION_FLUID -> {
                var section=level.getChunkAt(pos).getSection(level.getSectionIndex(pos.getY()));
                if (method==SECTION_FLUID) return fluid(section.getFluidState(x,y,z));
                state=method==PALETTE_READ ? section.getStates().get(x,y,z) : section.getBlockState(x,y,z);
            }
            case FLUID -> { return fluid(level.getFluidState(pos)); }
            case CHUNK_FLUID -> { return fluid(level.getChunkAt(pos).getFluidState(pos)); }
            case SIGNAL, DIRECT_SIGNAL, ANALOG -> { return signal(level,pos,call); }
            case LIGHT -> { return new Reply(ANONYMOUS,level.getBrightness(call.flags()==0 ? LightLayer.BLOCK : LightLayer.SKY,pos),0); }
            case RAW_LIGHT -> { return new Reply(ANONYMOUS,level.getRawBrightness(pos,call.flags()),0); }
            case HARDNESS -> {
                var actual=level.getBlockState(pos);
                return new Reply(ANONYMOUS,Float.floatToRawIntBits(actual.getDestroySpeed(level,pos)),0);
            }
            default -> throw new IllegalArgumentException("Unexpected block read "+method);
        }
        var id=describe(state);
        return new Reply(id,0,id.exact() ? 0 : ProxyFlagsExtractor.extract(level,pos,box.manifest().bounds(),state).pack());
    }

    private Reply fluid(net.minecraft.world.level.material.FluidState liquid) {
        var state=liquid.createLegacyBlock();
        var id=describe(state);
        return id.exact() && state.getFluidState()==liquid ? new Reply(id,0,0) : new Reply(UNMAPPED);
    }

    public record ChunkResult(BlockState previous) {}

    public ChunkResult storage(CapabilitySession channel,BlockPos pos,BlockState state,Method method,boolean flag) {
        var reply=exchange(channel,pos,state,method,flag);
        return reply==null ? null : new ChunkResult(reply.previous());
    }

    public Reply perform(BlockCall call) throws IOException {
        var pos=BlockPos.of(call.position());
        if (call.method()==CHECK_MOVE || call.method()==MOVE) return moves.apply(call);
        if (call.method()==RELEASE_SPACE) return moves.release(pos);
        return perform(pos,call);
    }

    @Override protected Reply mutate(BlockPos pos,BlockState old,BlockCall call) throws IOException {
        var level=box.level();
        var before=box.manifest();
        switch (call.method()) {
            case CHUNK_SET, SECTION_SET, PALETTE_SET, PALETTE_EXCHANGE, PALETTE_UNCHECKED: {
                var target=decode(call.state());
                if (target==null) return new Reply(UNMAPPED);
                if (!describe(old).exact() || level.getBlockEntity(pos)!=null) return Reply.DENIED;
                var chunk=level.getChunkAt(pos);
                BlockState previous;
                if (call.method()==CHUNK_SET) {
                    previous=chunk.setBlockState(pos,target,call.flags()!=0);
                } else {
                    var section=chunk.getSection(level.getSectionIndex(pos.getY()));
                    int x=pos.getX()&15,y=pos.getY()&15,z=pos.getZ()&15;
                    previous=switch (call.method()) {
                        case SECTION_SET -> section.setBlockState(x,y,z,target,call.flags()!=0);
                        case PALETTE_EXCHANGE -> section.getStates().getAndSet(x,y,z,target);
                        case PALETTE_UNCHECKED -> section.getStates().getAndSetUnchecked(x,y,z,target);
                        case PALETTE_SET -> {
                            section.getStates().set(x,y,z,target);
                            yield null;
                        }
                        default -> throw new IOException("Unknown storage method");
                    };
                    box.changed(pos);
                }
                Count.BLOCK_EXECUTED.hit();
                return new Reply(previous==null ? ANONYMOUS : describe(previous),previous==null ? 0 : 1,
                    ProxyFlagsExtractor.extract(level,pos,before.bounds()).pack());
            }
            case SET:
            case DESTROY:
                boolean changed;
                if (call.method()==SET) {
                    var target=decode(call.state());
                    if (target==null) return new Reply(UNMAPPED);
                    if (!describe(old).exact() || level.getBlockEntity(pos)!=null) return Reply.DENIED;
                    changed=level.setBlock(pos,target,call.flags(),call.depth());
                } else {
                    changed=level.destroyBlock(pos,call.flags()!=0,null,call.depth());
                }
                Count.BLOCK_EXECUTED.hit();
                return new Reply(ANONYMOUS,changed ? 1 : 0,ProxyFlagsExtractor.extract(level,pos,before.bounds()).pack());
            default:
                throw new IOException("Unexpected native operation");
        }
    }

    @Override protected void stage(BlockPos pos, BlockState state, boolean directChunk) {
        var level=box.level();
        box.writeProjection(pos,()->{
            if (directChunk) {
                // Already inside LevelChunk.setBlockState. Re-entering it resets the
                // outer mutation's position in chunk listeners. Only exchange the
                // empty cell for its exact, BE-free material in the section.
                // The original chunk call owns notifications and snapshot capture.
                var section=level.getChunkAt(pos).getSection(level.getSectionIndex(pos.getY()));
                section.setBlockState(pos.getX()&15,pos.getY()&15,pos.getZ()&15,state);
            } else if (!level.setBlock(pos,state,BlockBoxMigrator.FLAGS)) {
                throw new IllegalStateException("Cannot stage block at "+pos);
            }
            if (level.getBlockState(pos)!=state) throw new IllegalStateException("Block staging mismatch at "+pos);
        });
    }
}
