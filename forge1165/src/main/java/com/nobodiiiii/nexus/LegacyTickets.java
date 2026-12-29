package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NativeField;
import com.nobodiiiii.nexus.terrain.ColumnDemand;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap.Entry;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.util.SortedArraySet;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.server.ServerChunkProvider;
import net.minecraft.world.server.ServerWorld;
import net.minecraft.world.server.Ticket;
import net.minecraft.world.server.TicketManager;
import net.minecraft.world.server.TicketType;
import java.lang.reflect.Field;
import java.util.*;

/** Transient level-31 tickets keep both terrain and boundary handlers ticking. */
final class LegacyTickets implements AutoCloseable {
    private static final TicketType<Long> TYPE = TicketType.create("epoch_nexus", Long::compare);
    private static final TicketType<Long> COLLISION = TicketType.create("nexus_collision", Long::compare);
    private static final TicketType<Long> FORCED = TicketType.create("nexus_forced_collision", Long::compare);
    private static final Field MANAGER=NativeField.find("区域票追踪器",ServerChunkProvider.class,"distanceManager","field_217240_d");
    private static final Field TICKETS=NativeField.find("区域票来源",TicketManager.class,"tickets","field_219377_e");
    // Unlike pre-1.13 Forge there is no ticket quota for addRegionTicket.
    static final class Shortage extends IllegalStateException {}
    private final Set<ChunkKey> pinned = new HashSet<>();
    private final ServerWorld world;
    LegacyTickets(ServerWorld world) { this.world = world; }

    @SuppressWarnings("unchecked")
    static void collect(LegacyBox box,Map<ChunkKey,ColumnDemand> tickets) {
        box.requireThread();
        if (MANAGER==null || TICKETS==null) throw new IllegalStateException("无法绑定原生区域票来源");
        Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> sources;
        try {
            Object manager=MANAGER.get(box.world.getChunkSource());
            sources=(Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>>)TICKETS.get(manager);
        } catch (IllegalAccessException failed) { throw new IllegalStateException("无法读取原生区域票来源",failed); }
        // Forge 36 stores transient lookup and lighting tickets alongside persistent sources.
        ObjectIterator<Entry<SortedArraySet<Ticket<?>>>> entries=sources.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            Entry<SortedArraySet<Ticket<?>>> entry=entries.next();
            SortedArraySet<Ticket<?>> set=entry.getValue();
            if (set.isEmpty() || set.size()==1 && !independent(set.first().getType())) continue;
            long at=entry.getLongKey();
            int x=ChunkPos.getX(at),z=ChunkPos.getZ(at);
            if (x < -ChunkKey.LIMIT || x>=ChunkKey.LIMIT || z < -ChunkKey.LIMIT || z>=ChunkKey.LIMIT) continue;
            for (Ticket<?> ticket:set) {
                if (!independent(ticket.getType())) continue;
                int radius=33-ticket.getTicketLevel();
                if (radius>=0) tickets.merge(new ChunkKey(x,z),ColumnDemand.of(radius,ticket.isForceTicks()),ColumnDemand::merge);
            }
        }
    }

    private static boolean independent(TicketType<?> type) {
        return type!=TYPE && type!=COLLISION && type!=FORCED && type!=TicketType.PLAYER
            && type!=TicketType.LIGHT && type!=TicketType.UNKNOWN;
    }

    static void change(LegacyBox box,Map<ChunkKey,ColumnDemand> previous,Map<ChunkKey,ColumnDemand> next) {
        ServerChunkProvider cache=box.world.getChunkSource();
        change(cache,next,previous,true);
        change(cache,previous,next,false);
    }

    private static void change(ServerChunkProvider cache,Map<ChunkKey,ColumnDemand> demand,
                               Map<ChunkKey,ColumnDemand> other,boolean add) {
        demand.forEach((key,request)->{
            ColumnDemand prior=other.get(key);
            if (request.equals(prior)) return;
            ChunkPos pos=new ChunkPos(key.x,key.z);
            if (request.resident()>=0 && (prior==null || request.resident()!=prior.resident())) {
                if (add) cache.addRegionTicket(COLLISION,pos,request.resident(),pos.toLong());
                else cache.removeRegionTicket(COLLISION,pos,request.resident(),pos.toLong());
            }
            if (request.forced()>=0 && (prior==null || request.forced()!=prior.forced())) {
                if (add) cache.registerTickingTicket(FORCED,pos,request.forced(),pos.toLong());
                else cache.releaseTickingTicket(FORCED,pos,request.forced(),pos.toLong());
            }
        });
    }

    void update(Collection<ChunkKey> projection, Collection<ChunkKey> terrain) {
        Set<ChunkKey> required = new LinkedHashSet<>(projection);
        required.addAll(terrain);
        Set<ChunkKey> acquired=new HashSet<>();
        try {
            for (ChunkKey key : required) if (pinned.add(key)) {
                acquired.add(key);
                ChunkPos pos = new ChunkPos(key.x, key.z);
                world.getChunkSource().addRegionTicket(TYPE, pos, 2, pos.toLong());
                world.getChunk(key.x, key.z);
            }
        } catch (RuntimeException failed) {
            for (ChunkKey key:acquired) try { release(key); }
            catch (RuntimeException rollback) { failed.addSuppressed(rollback); }
            throw failed;
        }
        for (ChunkKey key : new HashSet<>(pinned)) if (!required.contains(key)) release(key);
    }
    private void release(ChunkKey key) {
        ChunkPos pos = new ChunkPos(key.x, key.z);
        world.getChunkSource().removeRegionTicket(TYPE, pos, 2, pos.toLong());
        pinned.remove(key);
    }
    boolean loaded() {
        for (ChunkKey key : pinned) if (!LegacyBlocks.loaded(world, key.x, key.z)) return false;
        return true;
    }
    @Override public void close() { for (ChunkKey key : new HashSet<>(pinned)) release(key); }
}
