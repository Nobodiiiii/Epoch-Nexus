package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.*;
import java.util.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

/** Scheduled updates retain their absolute simulation tick, priority, position and domain. */
final class NativeTicks {
    private static WorldObjects.Tick value(String type,String domain,int x,int y,int z,long due,int priority,long order) {
        WorldObjects.Tick tick=new WorldObjects.Tick();tick.type=type;tick.domain=domain;
        tick.x=x;tick.y=y;tick.z=z;tick.due=due;tick.priority=priority;tick.order=order;
        return tick;
    }
    // Only streaming column mirrors are excluded. The live ticket bounds can change
    // during handoff, and empty local coverage does not mean an absent stored page.
    private static ChunkKey tickColumn(ServerLevel world,LevelChunk chunk) {
        var pos=chunk.getPos();
        if (ZoneTicketManager.hasZone(world) && !WorldAccess.closing()
                && !ZoneTicketManager.canTick(world,pos.toLong())) return null;
        return new ChunkKey(pos.x,pos.z);
    }
    static void capture(ServerLevel world,LevelChunk chunk,WorldObjects objects,ChunkStore.Lease lease) throws Exception {
        ChunkKey key=tickColumn(world,chunk);
        if (key==null) return;
        if(objects.tickCoverage.contains(key) && !objects.activeTicks.contains(key)
                && ForgeWorldAdapter.emptyTickLists(chunk)) return;
        List<WorldObjects.Tick> result=snapshot(world,chunk);
        if (!result.isEmpty() || objects.activeTicks.contains(key) || !objects.tickCoverage.contains(key)) {
            objects.ticks(key,result,lease);
            objects.tickCoverage.add(key);
        }
    }
    static List<WorldObjects.Tick> snapshot(ServerLevel world,LevelChunk chunk) {
        List<WorldObjects.Tick> result=new ArrayList<>();
        long now=world.getGameTime();
        net.minecraft.world.level.chunk.ChunkAccess.TicksToSave ticks=chunk.getTicksForSerialization();
        collect(result,(net.minecraft.nbt.ListTag)ticks.blocks().save(now,b->ForgeWorldAdapter.BLOCKS.getKey(b).toString()),"block",now);
        collect(result,(net.minecraft.nbt.ListTag)ticks.fluids().save(now,f->ForgeWorldAdapter.FLUIDS.getKey(f).toString()),"fluid",now);
        return result;
    }
    private static void collect(List<WorldObjects.Tick> out,net.minecraft.nbt.ListTag tags,String domain,long now) {
        for(int i=0;i<tags.size();i++) {
            net.minecraft.nbt.CompoundTag t=tags.getCompound(i);
            out.add(value(t.getString("i"),domain,t.getInt("x"),t.getInt("y"),t.getInt("z"),now+t.getInt("t"),t.getInt("p"),out.size()));
        }
    }
    private static boolean supported(WorldObjects.Tick tick,ServerLevel world) {
        if(tick.y<world.getMinBuildHeight() || tick.y>=world.getMaxBuildHeight()) return false;

        return ("fluid".equals(tick.domain)?ForgeWorldAdapter.FLUIDS:ForgeWorldAdapter.BLOCKS).containsKey(net.minecraft.resources.ResourceLocation.tryParse(tick.type));
    }
    static void nativeTags(ServerLevel world,WorldObjects objects,ChunkKey key,net.minecraft.nbt.CompoundTag tag) throws Exception {
        List<WorldObjects.Tick> page=objects.ticks(key);
        if (page==null) return;
        net.minecraft.nbt.ListTag blocks=new net.minecraft.nbt.ListTag();
        net.minecraft.nbt.ListTag fluids=new net.minecraft.nbt.ListTag();
        List<WorldObjects.Tick> hidden=new ArrayList<>();
        for(WorldObjects.Tick tick:page) {
            if(!supported(tick,world)) { hidden.add(tick); continue; }
            net.minecraft.nbt.CompoundTag data=new net.minecraft.nbt.CompoundTag();
            data.putString("i",tick.type);
            data.putInt("t",delay(tick.due,world.getGameTime())); data.putInt("p",tick.priority);
            data.putInt("x",tick.x);data.putInt("y",tick.y);data.putInt("z",tick.z);
            (tick.domain.equals("fluid")?fluids:blocks).add(data);
        }
        tag.put("block_ticks",blocks);
        tag.put("fluid_ticks",fluids);
        objects.suspendTicks(key,hidden);
        if(!page.isEmpty()) objects.activeTicks.add(key);
    }
    static void apply(ServerLevel world,LevelChunk chunk,WorldObjects objects) throws Exception {
        apply(world,chunk,objects,world.getGameTime());
    }
    static void apply(ServerLevel world,LevelChunk chunk,WorldObjects objects,long sourceTime) throws Exception {
        ChunkKey key=tickColumn(world,chunk);
        if (key==null) return;
        List<WorldObjects.Tick> page=objects.ticks(key);
        if(page==null) return;
        List<WorldObjects.Tick> hidden=new ArrayList<>();
        clear(world,key);
        for(WorldObjects.Tick tick:page) {
            if (!supported(tick,world)) { hidden.add(tick); continue; }
            int delay=delay(tick.due,sourceTime);
            net.minecraft.resources.ResourceLocation type=net.minecraft.resources.ResourceLocation.tryParse(tick.type);
            net.minecraft.core.BlockPos pos=new net.minecraft.core.BlockPos(tick.x,tick.y,tick.z);
            net.minecraft.world.ticks.TickPriority priority=net.minecraft.world.ticks.TickPriority.byValue(tick.priority);
            if (tick.domain.equals("fluid")) world.scheduleTick(pos,ForgeWorldAdapter.FLUIDS.get(type),delay,priority);
            else world.scheduleTick(pos,ForgeWorldAdapter.BLOCKS.get(type),delay,priority);
        }
        objects.suspendTicks(key,hidden);
        if(!page.isEmpty()) objects.activeTicks.add(key);
        objects.tickCoverage.add(key);
    }

    static void clear(ServerLevel world,ChunkKey key) {
        int x=key.x*16, z=key.z*16;
        var box=new net.minecraft.world.level.levelgen.structure.BoundingBox(
            x,world.getMinBuildHeight(),z,x+15,world.getMaxBuildHeight()-1,z+15);
        world.getBlockTicks().clearArea(box);
        world.getFluidTicks().clearArea(box);
    }

    private static int delay(long due,long now) { return (int)Math.min(Integer.MAX_VALUE,Math.max(0L,due-now)); }
}
