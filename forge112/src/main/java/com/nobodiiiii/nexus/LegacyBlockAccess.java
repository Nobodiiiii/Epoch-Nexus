package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockCall;
import com.nobodiiiii.nexus.box.BlockExchange;
import com.nobodiiiii.nexus.box.CapabilitySession;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import com.nobodiiiii.nexus.zone.ZoneCells;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEventData;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.NextTickListEntry;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.io.IOException;
import java.util.List;

import static com.nobodiiiii.nexus.box.BlockCall.*;
import static com.nobodiiiii.nexus.box.BlockCall.Method.*;
import static com.nobodiiiii.nexus.box.BlockCall.Status.*;
import static com.nobodiiiii.nexus.terrain.TerrainCell.*;

/** The legacy palette and BlockPos encoding are local to this process. */
final class LegacyBlockAccess extends BlockExchange<BlockPos,IBlockState> {
    private final LegacyBox box;
    private final WorldServer world;

    LegacyBlockAccess(LegacyBox box) {
        super(box,box.projection);
        this.box=box;
        world=box.world;
    }

    static BlockPos position(long key) {
        return new BlockPos(ZoneCells.x(key),ZoneCells.y(key),ZoneCells.z(key));
    }
    static long address(BlockPos pos) {
        return ZoneCells.pack(pos.getX(),pos.getY(),pos.getZ());
    }
    @Override protected long key(BlockPos pos) { return address(pos); }
    com.nobodiiiii.nexus.box.SingleCellLedger capture() { return box.cells.placing() ? box.cells : null; }
    @Override protected boolean loaded(BlockPos pos) {
        return LegacyBlocks.loaded(world,pos.getX()>>4,pos.getZ()>>4);
    }
    @Override protected boolean readable(BlockPos pos) {
        return readDenial(pos)==null;
    }
    @Override protected String readDenial(BlockPos pos) {
        if (!box.live()) return "OFFLINE";
        if (box.manifest().change()!=null) return "MIGRATION";
        if (!box.available(key(pos))) return "CELL_UNAVAILABLE";
        return loaded(pos) ? null : "NOT_LOADED";
    }
    @Override protected boolean available(BlockPos pos) {
        return readable(pos) && !box.saving() && !box.cells.waitingForReceipt() && !box.placing()
            && !box.holdsResources(key(pos));
    }
    @Override protected boolean permits(BlockPos pos) {
        return box.permits(pos.getX(),pos.getY(),pos.getZ());
    }
    @Override protected boolean capturing() { return world.captureBlockSnapshots; }
    @Override protected boolean restoring() { return world.restoringBlockSnapshots; }
    @Override protected boolean proxy(IBlockState state) { return state.getBlock()==LegacyContent.PROXY; }
    @Override protected boolean air(IBlockState state) { return state==LegacyBlocks.AIR.getDefaultState(); }
    @Override protected IBlockState stored(BlockPos pos) { return LegacyBlocks.stored(world,pos); }
    @Override protected boolean replaceable(BlockPos pos,IBlockState state) {
        return !proxy(state) && !state.getBlock().hasTileEntity(state) && state.getBlock().isReplaceable(world,pos);
    }
    @Override protected IBlockState shape(int flags) { return LegacyTerrainAccess.shape(flags); }
    @Override protected void refused(Method method,BlockPos pos,Status reason) {
        box.owner.runtime.bridge().diagnostics.put("lastBlockRefusal",method+" "+pos+" "+reason);
    }
    @Override protected void changed(BlockPos pos) {
        LegacyHooks.changed(world,pos.getX(),pos.getY(),pos.getZ());
    }
    @Override protected State describe(IBlockState state) {
        if (air(state)) return AIR_STATE;
        Block block=state.getBlock();
        if (proxy(state) || block.hasTileEntity(state) || !LegacyBlocks.name(block).startsWith("minecraft:"))
            return ANONYMOUS;
        int meta=block.getMetaFromState(state);
        if (block.getStateFromMeta(meta)!=state) return ANONYMOUS;
        State id=((LegacyMobTerrain)ZoneWorld.of(world)).identity(block,meta);
        return id.exact() && decode(id)==state ? id : ANONYMOUS;
    }
    @Override protected IBlockState decode(State id) {
        if (AIR_STATE.equals(id)) return LegacyBlocks.AIR.getDefaultState();
        int code=((LegacyMobTerrain)ZoneWorld.of(world)).resolve(id);
        return code<0 ? null : Block.getBlockById(code>>4).getStateFromMeta(code&15);
    }
    @Override protected boolean material(BlockPos pos,IBlockState state) {
        State id=describe(state);
        if (!id.exact()) return false;
        return LegacyBlocks.material(world,pos.getX(),pos.getY(),pos.getZ(),
            ((LegacyMobTerrain)ZoneWorld.of(world)).resolve(id));
    }

    @Override protected boolean transferable(BlockPos pos,boolean directChunk) {
        if (restoring() || capturing() && (!directChunk || !world.capturedBlockSnapshots.isEmpty())
                || !canClaim(pos) || world.getTileEntity(pos)!=null
                || box.spaces.column(pos.getX(),pos.getZ())!=null
                || box.manifest().bounds().storageSpace(pos.getX()>>4,pos.getZ()>>4)!=null) return false;
        List<NextTickListEntry> ticks=world.getPendingBlockUpdates(world.getChunk(pos),false);
        if (ticks!=null) for (NextTickListEntry tick:ticks) if (pos.equals(tick.position)) return false;
        if (LegacyBlocks.Events.QUEUE==null) return false;
        try {
            for (Object buffer:(Object[])LegacyBlocks.Events.QUEUE.get(world))
                for (Object event:(Iterable<?>)buffer)
                    if (pos.equals(((BlockEventData)event).getPosition())) return false;
        } catch (IllegalAccessException | RuntimeException unavailable) {
            NativeField.warn("native block event queue",unavailable);
            return false;
        }
        return true;
    }

    @Override protected int flags(BlockPos pos,IBlockState state) {
        return box.read(true,pos.getX(),pos.getY(),pos.getZ());
    }
    @Override protected void retire(BlockPos pos,int flags) throws IOException {
        box.retire(pos.getX(),pos.getY(),pos.getZ(),flags);
    }

    private ExtendedBlockStorage section(BlockPos pos,boolean allocate) {
        Chunk chunk=world.getChunk(pos);
        ExtendedBlockStorage[] sections=chunk.getBlockStorageArray();
        int index=pos.getY()>>4;
        if (sections[index]==Chunk.NULL_BLOCK_STORAGE && allocate) {
            sections[index]=new ExtendedBlockStorage(index<<4,world.provider.hasSkyLight());
            ZoneWorld.of(world).sections.refresh(new com.nobodiiiii.nexus.bridge.ChunkKey(chunk.x,chunk.z),chunk,index);
        }
        return sections[index];
    }

    @Override protected void stage(BlockPos pos,IBlockState state,boolean directChunk) {
        box.projection.write(key(pos),()->{
            if (directChunk) section(pos,true).set(pos.getX()&15,pos.getY()&15,pos.getZ()&15,state);
            else if (!world.setBlockState(pos,state,2|16|32))
                throw new IllegalStateException("Cannot stage native block at "+pos);
            if (stored(pos)!=state) throw new IllegalStateException("Block staging mismatch at "+pos);
        });
    }

    Previous<IBlockState> storage(CapabilitySession channel,BlockPos pos,IBlockState state,Method method) {
        return exchange(channel,pos,state,method,false);
    }

    Reply perform(BlockCall call) throws IOException {
        BlockPos pos=position(call.position());
        if (!LegacyTerrainAccess.valid(pos)) return new Reply(UNLOADED);
        if (call.method()==CHECK_MOVE || call.method()==MOVE) return box.spaces.apply(call);
        if (call.method()==RELEASE_SPACE) return box.spaces.release(pos);
        return perform(pos,call);
    }

    @Override protected Reply inspect(BlockPos pos,BlockCall call) {
        IBlockState state;
        int x=pos.getX()&15,y=pos.getY()&15,z=pos.getZ()&15;
        switch (call.method()) {
            case SPACE_VIEW:
                return box.manifest().spaces().containsKey(call.position()) ? box.spaces.view(pos,stored(pos),0) : Reply.DENIED;
            case READ: case FLUID: state=stored(pos); break;
            case CHUNK_READ: case CHUNK_FLUID: state=world.getChunk(pos).getBlockState(pos); break;
            case SECTION_READ: case SECTION_FLUID: case PALETTE_READ:
                ExtendedBlockStorage section=section(pos,false);
                state=section==Chunk.NULL_BLOCK_STORAGE ? LegacyBlocks.AIR.getDefaultState()
                    : call.method()==PALETTE_READ ? section.getData().get(x,y,z) : section.get(x,y,z);
                break;
            case SIGNAL: return new Reply(ANONYMOUS,world.getRedstonePower(pos,EnumFacing.byIndex(call.flags())),0);
            case DIRECT_SIGNAL: return new Reply(ANONYMOUS,world.getStrongPower(pos,EnumFacing.byIndex(call.flags())),0);
            case ANALOG: return new Reply(ANONYMOUS,stored(pos).getComparatorInputOverride(world,pos),0);
            case LIGHT: return new Reply(ANONYMOUS,world.getLightFor(call.flags()==0 ? EnumSkyBlock.BLOCK : EnumSkyBlock.SKY,pos),0);
            case RAW_LIGHT: return new Reply(ANONYMOUS,world.getChunk(pos).getLightSubtracted(pos,call.flags()),0);
            case HARDNESS:
                state=stored(pos);
                return new Reply(ANONYMOUS,Float.floatToRawIntBits(state.getBlockHardness(world,pos)),0);
            default: return Reply.DENIED;
        }
        State id=describe(state);
        if (call.method()==FLUID || call.method()==CHUNK_FLUID || call.method()==SECTION_FLUID) {
            Material material=state.getMaterial();
            if (!material.isLiquid()) return new Reply(AIR_STATE,0,0);
            return id.exact() ? new Reply(id,0,0) : new Reply(UNMAPPED);
        }
        return new Reply(id,0,id.exact() ? 0 : flags(pos,state));
    }

    @Override protected Reply mutate(BlockPos pos,IBlockState old,BlockCall call) throws IOException {
        int value;
        IBlockState previous=null;
        if (call.method()==DESTROY) {
            value=world.destroyBlock(pos,call.flags()!=0) ? 1 : 0;
        } else {
            IBlockState target=decode(call.state());
            if (target==null) return new Reply(UNMAPPED);
            if (!describe(old).exact() || world.getTileEntity(pos)!=null) return Reply.DENIED;
            switch (call.method()) {
                case SET:
                    value=world.setBlockState(pos,target,call.flags()) ? 1 : 0;
                    break;
                case CHUNK_SET:
                    previous=world.getChunk(pos).setBlockState(pos,target);
                    value=previous==null ? 0 : 1;
                    break;
                case SECTION_SET: case PALETTE_SET: case PALETTE_EXCHANGE: case PALETTE_UNCHECKED:
                    ExtendedBlockStorage section=section(pos,true);
                    int x=pos.getX()&15,y=pos.getY()&15,z=pos.getZ()&15;
                    // Forge 1.12 setters are void. Read their actual old value under this grant.
                    if (call.method()==SECTION_SET) {
                        previous=section.get(x,y,z);
                        section.set(x,y,z,target);
                    } else {
                        if (call.method()!=PALETTE_SET) previous=section.getData().get(x,y,z);
                        section.getData().set(x,y,z,target);
                    }
                    value=previous==null ? 0 : 1;
                    changed(pos);
                    break;
                default: throw new IOException("Unexpected native operation "+call.method());
            }
        }
        Count.BLOCK_EXECUTED.hit();
        return new Reply(previous==null ? ANONYMOUS : describe(previous),value,flags(pos,stored(pos)));
    }
}
