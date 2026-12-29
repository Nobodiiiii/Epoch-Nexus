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

/** The legacy numeric block+meta encoding and packed cell keys are local to this process. */
final class LegacyBlockAccess extends BlockExchange<Long,Integer> {
    private final LegacyBox box;
    private final WorldServer world;

    LegacyBlockAccess(LegacyBox box) {
        super(box,box.projection);
        this.box=box;
        world=box.world;
    }

    static int pack(Block block,int meta) {
        if (block==LegacyContent.PROXY) return (-1<<4)|(meta&15);
        int id=Block.getIdFromBlock(block==null ? LegacyBlocks.AIR : block);
        return id<0 ? 0 : (id<<4)|(meta&15);
    }
    static Block blockOf(int state) {
        if (state<0) return LegacyContent.PROXY;
        Block block=Block.getBlockById(state>>>4);
        return block==null ? LegacyBlocks.AIR : block;
    }
    static int metaOf(int state) { return state&15; }
    static Long position(long address) { return address; }
    static long address(int x,int y,int z) { return ZoneCells.pack(x,y,z); }

    @Override protected long key(Long pos) { return pos; }
    com.nobodiiiii.nexus.box.SingleCellLedger capture() { return box.cells.placing() ? box.cells : null; }
    @Override protected boolean loaded(Long pos) {
        return LegacyBlocks.loaded(world,ZoneCells.x(pos)>>4,ZoneCells.z(pos)>>4);
    }
    @Override protected boolean readable(Long pos) {
        return readDenial(pos)==null;
    }
    @Override protected String readDenial(Long pos) {
        if (!box.live()) return "OFFLINE";
        if (box.manifest().change()!=null) return "MIGRATION";
        if (!box.available(pos)) return "CELL_UNAVAILABLE";
        return loaded(pos) ? null : "NOT_LOADED";
    }
    @Override protected boolean available(Long pos) {
        return readable(pos) && !box.saving() && !box.cells.waitingForReceipt() && !box.placing()
            && !box.holdsResources(pos);
    }
    @Override protected boolean permits(Long pos) {
        return box.permits(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected boolean capturing() { return world.captureBlockSnapshots; }
    @Override protected boolean restoring() { return world.restoringBlockSnapshots; }
    @Override protected boolean proxy(Integer state) { return blockOf(state)==LegacyContent.PROXY; }
    @Override protected boolean air(Integer state) { return blockOf(state)==LegacyBlocks.AIR; }
    @Override protected Integer stored(Long pos) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        return LegacyBlocks.stored(world,x,y,z);
    }
    @Override protected boolean replaceable(Long pos,Integer state) {
        Block block=blockOf(state);
        return !proxy(state) && !block.hasTileEntity(metaOf(state)) && block.isReplaceable(world,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected Integer shape(int flags) {
        return flags==0 ? null : pack(LegacyContent.PROXY,LegacyTerrainAccess.proxyMeta(flags));
    }
    @Override protected void refused(Method method,Long pos,Status reason) {
        box.owner.runtime.bridge().diagnostics.put("lastBlockRefusal",method+" "
            +ZoneCells.x(pos)+","+ZoneCells.y(pos)+","+ZoneCells.z(pos)+" "+reason);
    }
    @Override protected void changed(Long pos) {
        LegacyHooks.changed(world,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected State describe(Integer state) {
        if (air(state)) return AIR_STATE;
        Block block=blockOf(state);
        int meta=metaOf(state);
        if (proxy(state) || block.hasTileEntity(meta) || !LegacyBlocks.name(block).startsWith("minecraft:"))
            return ANONYMOUS;
        State id=((LegacyMobTerrain)ZoneWorld.of(world)).identity(block,meta);
        return id.exact() && state.equals(decode(id)) ? id : ANONYMOUS;
    }
    @Override protected Integer decode(State id) {
        if (AIR_STATE.equals(id)) return 0;
        int code=((LegacyMobTerrain)ZoneWorld.of(world)).resolve(id);
        return code<0 ? null : code;
    }
    @Override protected boolean material(Long pos,Integer state) {
        State id=describe(state);
        if (!id.exact()) return false;
        return LegacyBlocks.material(world,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos),
            ((LegacyMobTerrain)ZoneWorld.of(world)).resolve(id));
    }

    @Override protected boolean transferable(Long pos,boolean directChunk) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        if (restoring() || capturing() && (!directChunk || !world.capturedBlockSnapshots.isEmpty())
                || !canClaim(pos) || world.getTileEntity(x,y,z)!=null
                || box.spaces.column(x,z)!=null
                || box.manifest().bounds().storageSpace(x>>4,z>>4)!=null) return false;
        List<?> ticks=world.getPendingBlockUpdates(world.getChunkFromChunkCoords(x>>4,z>>4),false);
        if (ticks!=null) for (Object entry:ticks) {
            NextTickListEntry tick=(NextTickListEntry)entry;
            if (tick.xCoord==x && tick.yCoord==y && tick.zCoord==z) return false;
        }
        if (LegacyBlocks.Events.QUEUE==null) return false;
        try {
            for (Object buffer:(Object[])LegacyBlocks.Events.QUEUE.get(world))
                for (Object event:(Iterable<?>)buffer) {
                    BlockEventData data=(BlockEventData)event;
                    if (data.func_151340_a()==x && data.func_151342_b()==y && data.func_151341_c()==z) return false;
                }
        } catch (IllegalAccessException | RuntimeException unavailable) {
            NativeField.warn("native block event queue",unavailable);
            return false;
        }
        return true;
    }

    @Override protected int flags(Long pos,Integer state) {
        return box.read(true,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }
    @Override protected void retire(Long pos,int flags) throws IOException {
        box.retire(ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos),flags);
    }

    private ExtendedBlockStorage section(int x,int y,int z,boolean allocate) {
        Chunk chunk=world.getChunkFromChunkCoords(x>>4,z>>4);
        ExtendedBlockStorage[] sections=chunk.getBlockStorageArray();
        int index=y>>4;
        if (sections[index]==null && allocate) {
            sections[index]=new ExtendedBlockStorage(index<<4,!world.provider.hasNoSky);
            ZoneWorld.of(world).sections.refresh(new com.nobodiiiii.nexus.bridge.ChunkKey(chunk.xPosition,chunk.zPosition),chunk,index);
        }
        return sections[index];
    }

    @Override protected void stage(Long pos,Integer state,boolean directChunk) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        Block block=blockOf(state);
        int meta=metaOf(state);
        box.projection.write(pos,()->{
            if (directChunk) {
                ExtendedBlockStorage storage=section(x,y,z,true);
                storage.func_150818_a(x&15,y&15,z&15,block);
                storage.setExtBlockMetadata(x&15,y&15,z&15,meta);
            } else if (!world.setBlock(x,y,z,block,meta,2) && !stored(pos).equals(state))
                throw new IllegalStateException("Cannot stage native block at "+x+","+y+","+z);
            if (!stored(pos).equals(state)) throw new IllegalStateException("Block staging mismatch at "+x+","+y+","+z);
        });
    }

    Previous<Integer> storage(CapabilitySession channel,Long pos,Integer state,Method method) {
        return exchange(channel,pos,state,method,false);
    }

    Reply perform(BlockCall call) throws IOException {
        long pos=call.position();
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        if (!LegacyTerrainAccess.valid(x,y,z)) return new Reply(UNLOADED);
        if (call.method()==CHECK_MOVE || call.method()==MOVE) return box.spaces.apply(call);
        if (call.method()==RELEASE_SPACE) return box.spaces.release(pos);
        return perform(pos,call);
    }

    @Override protected Reply inspect(Long pos,BlockCall call) {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        int lx=x&15,ly=y&15,lz=z&15;
        Integer state;
        switch (call.method()) {
            case SPACE_VIEW:
                return box.manifest().spaces().containsKey(pos) ? box.spaces.view(pos,stored(pos),0) : Reply.DENIED;
            case READ: case FLUID: state=stored(pos); break;
            case CHUNK_READ: case CHUNK_FLUID: {
                Chunk chunk=world.getChunkFromChunkCoords(x>>4,z>>4);
                state=pack(chunk.getBlock(lx,y,lz),chunk.getBlockMetadata(lx,y,lz));
                break;
            }
            case SECTION_READ: case SECTION_FLUID: case PALETTE_READ: {
                ExtendedBlockStorage storage=section(x,y,z,false);
                state=storage==null ? 0 : pack(storage.getBlockByExtId(lx,ly,lz),storage.getExtBlockMetadata(lx,ly,lz));
                break;
            }
            case SIGNAL: return new Reply(ANONYMOUS,world.getIndirectPowerLevelTo(x,y,z,call.flags()),0);
            case DIRECT_SIGNAL: return new Reply(ANONYMOUS,world.isBlockProvidingPowerTo(x,y,z,call.flags()),0);
            case ANALOG: return new Reply(ANONYMOUS,world.getBlock(x,y,z).getComparatorInputOverride(world,x,y,z,0),0);
            case LIGHT: return new Reply(ANONYMOUS,world.getSavedLightValue(call.flags()==0 ? EnumSkyBlock.Block : EnumSkyBlock.Sky,x,y,z),0);
            case RAW_LIGHT: return new Reply(ANONYMOUS,world.getChunkFromChunkCoords(x>>4,z>>4).getBlockLightValue(lx,y,lz,call.flags()),0);
            case HARDNESS:
                state=stored(pos);
                return new Reply(ANONYMOUS,Float.floatToRawIntBits(blockOf(state).getBlockHardness(world,x,y,z)),0);
            default: return Reply.DENIED;
        }
        State id=describe(state);
        if (call.method()==FLUID || call.method()==CHUNK_FLUID || call.method()==SECTION_FLUID) {
            Material material=blockOf(state).getMaterial();
            if (!material.isLiquid()) return new Reply(AIR_STATE,0,0);
            return id.exact() ? new Reply(id,0,0) : new Reply(UNMAPPED);
        }
        return new Reply(id,0,id.exact() ? 0 : flags(pos,state));
    }

    @Override protected Reply mutate(Long pos,Integer old,BlockCall call) throws IOException {
        int x=ZoneCells.x(pos),y=ZoneCells.y(pos),z=ZoneCells.z(pos);
        int value;
        Integer previous=null;
        if (call.method()==DESTROY) {
            value=world.func_147480_a(x,y,z,call.flags()!=0) ? 1 : 0;
        } else {
            Integer target=decode(call.state());
            if (target==null) return new Reply(UNMAPPED);
            if (!describe(old).exact() || world.getTileEntity(x,y,z)!=null) return Reply.DENIED;
            Block block=blockOf(target);
            int meta=metaOf(target);
            switch (call.method()) {
                case SET:
                    value=world.setBlock(x,y,z,block,meta,call.flags()) ? 1 : 0;
                    break;
                case CHUNK_SET: {
                    previous=old;
                    value=world.getChunkFromChunkCoords(x>>4,z>>4).func_150807_a(x&15,y,z&15,block,meta) ? 1 : 0;
                    break;
                }
                case SECTION_SET: case PALETTE_SET: case PALETTE_EXCHANGE: case PALETTE_UNCHECKED: {
                    ExtendedBlockStorage storage=section(x,y,z,true);
                    int lx=x&15,ly=y&15,lz=z&15;
                    if (call.method()!=PALETTE_SET)
                        previous=pack(storage.getBlockByExtId(lx,ly,lz),storage.getExtBlockMetadata(lx,ly,lz));
                    storage.func_150818_a(lx,ly,lz,block);
                    storage.setExtBlockMetadata(lx,ly,lz,meta);
                    value=previous==null ? 0 : 1;
                    changed(pos);
                    break;
                }
                default: throw new IOException("Unexpected native operation "+call.method());
            }
        }
        Count.BLOCK_EXECUTED.hit();
        return new Reply(previous==null ? ANONYMOUS : describe(previous),value,flags(pos,stored(pos)));
    }
}
