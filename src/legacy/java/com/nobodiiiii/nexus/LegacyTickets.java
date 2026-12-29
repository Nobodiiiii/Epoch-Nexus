package com.nobodiiiii.nexus;

import com.google.common.collect.ImmutableSetMultimap;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.terrain.ColumnDemand;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.ForgeChunkManager;
import net.minecraftforge.common.ForgeChunkManager.Ticket;
import java.util.*;
import java.util.function.Function;

/** Ticket ownership follows the native world, including when the observer is far away. */
final class LegacyTickets implements AutoCloseable {
    private final Map<ChunkKey, Ticket> pinned = new HashMap<>();
    private final WorldServer world;
    private boolean matched;
    private Set<ChunkKey> updating;
    private RuntimeException rollbackFailure;

    static final class Shortage extends IllegalStateException {
        Shortage(ChunkKey key) { super("Forge 区块加载票据不足 " + key); }
    }

    private static Function<Object,ChunkKey> position;
    private final Set<ChunkKey> independent = new HashSet<>();
    private ImmutableSetMultimap<?,Ticket> lastForced;

    LegacyTickets(WorldServer world) { this.world = world; }

    static void register(Object mod, Function<Object,ChunkKey> location) {
        position=location;
        register(mod);
    }

    static void register(Object mod) {
        ForgeChunkManager.setForcedChunkLoadingCallback(mod, (tickets, world) -> {
            // Never revive tickets from an earlier relay. The validated manifest owns the new set.
            for (Ticket ticket : new ArrayList<>(tickets)) ForgeChunkManager.releaseTicket(ticket);
        });
    }

    // Forge replaces this immutable map after force/unforce events and any
    // depth eviction. A column can have both a projection and a native ticket.
    private Set<ChunkKey> independentColumns() {
        if (position==null) return Collections.emptySet();
        ImmutableSetMultimap<?,Ticket> forced=world.getPersistentChunks();
        if (forced!=lastForced) {
            independent.clear();
            for (Map.Entry<?,Ticket> entry:forced.entries()) {
                ChunkKey key=position.apply(entry.getKey());
                Ticket ticket=entry.getValue();
                if (key!=null && ticket.world==world && ticket!=pinned.get(key)) independent.add(key);
            }
            lastForced=forced;
        }
        return independent;
    }

    static void collect(LegacyBox box,Map<ChunkKey,ColumnDemand> tickets) {
        for (ChunkKey key:box.tickets.independentColumns()) tickets.merge(key,ColumnDemand.TICKING,ColumnDemand::merge);
    }

    static void change(LegacyBox box,Map<ChunkKey,ColumnDemand> previous,Map<ChunkKey,ColumnDemand> next) {
        box.collisionColumns(next.keySet());
    }

    void update(Collection<ChunkKey> projection, Collection<ChunkKey> terrain) {
        Set<ChunkKey> required = new LinkedHashSet<>(projection);
        required.addAll(terrain);
        // A synchronous provideChunk may publish a generation layout and
        // re-enter updateTickets. The outer call still owns this exact plan.
        if (updating!=null) {
            if (!updating.equals(required)) throw new IllegalStateException("加载期间区块票需求发生变化");
            return;
        }
        if (rollbackFailure!=null) throw new IllegalStateException("旧版区块加载票未能恢复",rollbackFailure);
        matched=required.equals(pinned.keySet());
        if (matched) return;
        updating=required;
        try { replace(required); }
        finally { updating=null; lastForced=null; }
    }

    private void replace(Set<ChunkKey> required) {
        // Reserve only the deficit. A slot vacated by this edit can be reused
        // even when Forge has no more tickets available for the world.
        Map<Ticket,Integer> free=new LinkedHashMap<>();
        Map<ChunkKey,Ticket> removed=new LinkedHashMap<>(), added=new LinkedHashMap<>();
        for (Map.Entry<ChunkKey,Ticket> entry:pinned.entrySet()) {
            Ticket ticket=entry.getValue();
            free.computeIfAbsent(ticket,LegacyTickets::capacity);
            if (!required.contains(entry.getKey())) {
                removed.put(entry.getKey(),ticket);
                free.put(ticket,free.get(ticket)+1);
            }
        }
        List<Ticket> issued=new ArrayList<>();
        int released=0, forced=0;
        try {
            Iterator<Ticket> slots=free.keySet().iterator();
            Ticket slot=null;
            int remaining=0;
            for (ChunkKey key:required) {
                if (pinned.containsKey(key)) continue;
                while (remaining<=0 && slots.hasNext()) {
                    slot=slots.next();
                    remaining=free.get(slot);
                }
                if (remaining<=0) {
                    slot=ForgeChunkManager.requestTicket(LegacyNexus.mod,world,ForgeChunkManager.Type.NORMAL);
                    if (slot==null) throw new Shortage(key);
                    issued.add(slot);
                    remaining=capacity(slot);
                }
                added.put(key,slot);
                remaining--;
            }
            for (Map.Entry<ChunkKey,Ticket> entry:removed.entrySet()) {
                released++;
                LegacyBindings.pin(entry.getValue(),entry.getKey(),false);
            }
            for (Map.Entry<ChunkKey,Ticket> entry:added.entrySet()) {
                ChunkKey key=entry.getKey();
                forced++;
                LegacyBindings.pin(entry.getValue(),key,true);
                LegacyBlocks.chunk(world,key.x,key.z);
            }
        } catch (RuntimeException failed) {
            // Forge can throw from a notification after changing the ticket.
            // Undo only the attempted delta, never replay a native chunk load.
            restore(added,forced,false,failed);
            restore(removed,released,true,failed);
            for (Ticket ticket:issued) {
                try { ForgeChunkManager.releaseTicket(ticket); }
                catch (RuntimeException cleanup) { failed.addSuppressed(cleanup); rollbackFailure=failed; }
            }
            throw failed;
        }
        pinned.keySet().removeAll(removed.keySet());
        pinned.putAll(added);
        for (Ticket retained:pinned.values()) free.remove(retained);
        for (Ticket retired:free.keySet()) ForgeChunkManager.releaseTicket(retired);
        matched=true;
    }

    private static int capacity(Ticket ticket) {
        int depth=ticket.getChunkListDepth();
        return (depth<=0 ? Integer.MAX_VALUE : depth)-ticket.getChunkList().size();
    }

    private void restore(Map<ChunkKey,Ticket> changes,int count,boolean keep,RuntimeException failure) {
        for (Map.Entry<ChunkKey,Ticket> entry:changes.entrySet()) {
            if (count--==0) break;
            try { LegacyBindings.pin(entry.getValue(),entry.getKey(),keep); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); rollbackFailure=failure; }
        }
    }

    boolean loaded() {
        if (!matched) return false;
        for (ChunkKey key : pinned.keySet()) if (!LegacyBlocks.loaded(world, key.x, key.z)) return false;
        return true;
    }

    @Override public void close() {
        matched=false;
        for (Ticket ticket : new LinkedHashSet<>(pinned.values())) ForgeChunkManager.releaseTicket(ticket);
        pinned.clear();
        independent.clear();
        lastForced=null;
    }
}
