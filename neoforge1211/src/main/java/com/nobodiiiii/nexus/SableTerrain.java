package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.terrain.TerrainSection;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.lang.reflect.Method;
import java.lang.invoke.MethodHandle;
import java.util.*;

import static com.nobodiiiii.nexus.SablePlots.call;
import static com.nobodiiiii.nexus.SablePlots.type;
import static com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count.*;

/** One per Sable physics system. Sable owns ticket creation, expiry and integration. */
public final class SableTerrain {
    public interface Tickets {
        Map<SectionPos,?> nexus$physicsChunks();
        boolean nexus$forcedColumn(int x,int z);
    }

    private static final class Api {
        final MethodHandle manager, inhabited, pipeline;
        final Method remove, add, change, wake;

        Api() throws ReflectiveOperationException {
            var system = type("sublevel.system.SubLevelPhysicsSystem");
            var engine = type("api.physics.PhysicsPipeline");
            manager = SablePlots.handle(system,"getTicketManager");
            inhabited = SablePlots.handle(type("sublevel.system.ticket.PhysicsChunkTicket"),"lastInhabitedTick");
            pipeline = SablePlots.handle(system,"getPipeline");
            remove = engine.getMethod("handleChunkSectionRemoval",int.class,int.class,int.class);
            add = engine.getMethod("handleChunkSectionAddition",LevelChunkSection.class,
                int.class,int.class,int.class,boolean.class);
            change = engine.getMethod("handleBlockChange",SectionPos.class,LevelChunkSection.class,
                int.class,int.class,int.class,BlockState.class,BlockState.class);
            wake = system.getMethod("wakeUpObjectsAt",int.class,int.class,int.class);
        }

        long lastInhabitedTick(Object ticket) {
            try { return (long)inhabited.invoke(ticket); }
            catch (RuntimeException | Error failure) { throw failure; }
            catch (Throwable failure) { throw new IllegalStateException(failure); }
        }
    }

    private static volatile Api api;
    static void bind() throws ReflectiveOperationException { api = new Api(); }

    /** Sable registers local storage, then replaces mixed colliders in prepare().
     * Never negotiate an individual material transfer while building the raw collider. */
    public static void registerSection(Level level, Runnable register) {
        var world = ZoneWorld.of(level);
        if (world == null) {
            register.run();
            return;
        }
        world.raw++;
        try { register.run(); }
        finally { world.raw--; }
    }

    private record Installed(Object ticket, TerrainSection page, BitSet overwritten) {}
    private record Update(SectionPos pos, LevelChunkSection storage, Object ticket,
                          TerrainSection page, Installed previous) {}

    private final Map<SectionPos,Installed> installed = new HashMap<>();
    private final Map<Section,TerrainSection> pages = new HashMap<>();
    private final List<Update> updates = new ArrayList<>();
    private String waiting;
    private long waitingSince;

    /** A native write can also replace the six neighbouring colliders using raw storage.
     * Repair those cells even when the foreign page itself hasn't changed. */
    public void changed(SectionPos pos, int x, int y, int z) {
        if (installed.isEmpty()) return;
        x += pos.minBlockX();
        y += pos.minBlockY();
        z += pos.minBlockZ();
        overwritten(x,y,z);
        for (var face : Direction.values())
            overwritten(x+face.getStepX(),y+face.getStepY(),z+face.getStepZ());
    }

    private void overwritten(int x,int y,int z) {
        var previous = installed.get(SectionPos.of(x>>4,y>>4,z>>4));
        if (previous == null) return;
        int index = ZoneSpatialIndex.local(x,y,z);
        if (previous.page.get(index) != null) previous.overwritten.set(index);
    }

    public boolean prepare(ServerLevel level, Object system, boolean paused) {
        var world = (ModernTerrain)ZoneWorld.of(level);
        if (paused) {
            // Block edits and entity queries continue while rigid-body integration is paused.
            if (world!=null) SableStorage.refresh(level);
            return true;
        }
        if (world == null && installed.isEmpty()) {
            var box = BlockBoxWorldStore.session(level);
            // The first integrated-server tick can precede the end-of-tick terrain attachment.
            if (SableStorage.loading(level) || box != null && !box.archived() && box.special()) return pending("attaching terrain");
            return true;
        }
        if (api == null) throw new IllegalStateException("Sable physics API unavailable");
        if (!SableStorage.refresh(level)) return pending("moving cell ownership");
        SPACE_PHYSICS_CHECK.hit();
        var manager = (Tickets)call(api.manager,system);
        var tickets = manager.nexus$physicsChunks();
        installed.entrySet().removeIf(e -> tickets.get(e.getKey()) != e.getValue().ticket);
        if (world != null && !tickets.isEmpty()) world.residency();
        long tick = level.getGameTime();
        String missing = null;
        try {
            for (var entry : tickets.entrySet()) {
                var pos = entry.getKey();
                var ticket = entry.getValue();
                var previous = installed.get(pos);
                // Expiring tickets can linger for 20 ticks. They must not delay a different body.
                if (world != null && api.lastInhabitedTick(ticket) != tick) {
                    // A boundary patch writes its six neighbours, even across a section face.
                    // Keep the cached side consistent until that ticket is renewed or removed.
                    if (previous != null) pages.put(previous.page.address(),previous.page);
                    continue;
                }
                if (previous == null && (world == null || MovingPlots.reserved(level,pos.chunk()))) continue;
                var key = new Section(pos.x(),pos.y(),pos.z());
                var page = world == null ? null : world.view.collisionSection(key,manager.nexus$forcedColumn(pos.x(),pos.z()));
                // Warm the same bounded neighbourhood as other moving bodies. Only
                // Sable's currently inhabited tickets can require an actual collider.
                if (world != null) world.view.prefetch(pos.minBlockX(),pos.minBlockY(),pos.minBlockZ());
                if (page == null && previous == null) continue;
                if (page != null) {
                    if (page.revision() == 0) {
                        missing = "remote " + key;
                        continue;
                    }
                    pages.put(key,page);
                    if (previous != null && previous.page == page && previous.overwritten.isEmpty()) continue;
                }
                var chunk = level.getChunkSource().getChunkNow(pos.x(),pos.z());
                if (chunk == null) {
                    missing = "native " + key;
                    continue;
                }
                var storage = chunk.getSection(level.getSectionIndexFromSectionY(pos.y()));
                if (page != null) {
                    var binding = world.sections.find(storage);
                    if (binding == null || !binding.key.equals(key)) {
                        missing = "unbound " + key;
                        continue;
                    }
                }
                updates.add(new Update(pos,storage,ticket,page,previous));
            }
            // Demand every missing section before deferring. No network wait on the server thread.
            if (missing != null) return pending(missing);
            if (waiting != null) {
                com.nobodiiiii.nexus.bridge.TerrainMetrics.record("physicsWait",System.nanoTime()-waitingSince);
                ZoneLocalSession.platform().bridge().diagnostics.remove("physicsWaiting");
                waiting = null;
            }
            if (updates.isEmpty()) return true;
            var engine = call(api.pipeline,system);
            if (world == null) apply(null,system,engine);
            else world.readCollisions(pages,() -> apply(world,system,engine));
            return true;
        } finally {
            updates.clear();
            pages.clear();
        }
    }

    private boolean pending(String reason) {
        SPACE_PHYSICS_WAIT.hit();
        if (waiting==null) waitingSince=System.nanoTime();
        if (!reason.equals(waiting)) {
            waiting = reason;
            ZoneLocalSession.platform().bridge().diagnostics.put("physicsWaiting",reason);
        }
        return false;
    }

    private void apply(ModernTerrain world, Object system, Object engine) {
        for (var update : updates) {
            var pos = update.pos;
            var previous = update.previous;
            var next = update.page;
            var edits = previous == null || next == null ? null : next.collisionChanges(previous.page);
            if (edits == null) {
                // The ticket manager already inserted the raw section. Replace its static
                // collider before the first substep, without changing the ticket or palette.
                call(api.remove,engine,pos.x(),pos.y(),pos.z());
                call(api.add,engine,update.storage,pos.x(),pos.y(),pos.z(),false);
                if (next == null) {
                    installed.remove(pos);
                    SPACE_COLLIDER_RESTORE.hit();
                    continue;
                }
                SPACE_COLLIDER_BUILD.hit();
            } else {
                edits.or(previous.overwritten);
                for (int i=edits.nextSetBit(0); i>=0; i=edits.nextSetBit(i+1)) {
                    int x=i&15, y=i>>8, z=i>>4&15;
                    call(api.change,engine,pos,update.storage,x,y,z,
                        world.material(previous.page.get(i)),world.material(next.get(i)));
                    call(api.wake,system,pos.minBlockX()+x,pos.minBlockY()+y,pos.minBlockZ()+z);
                    SPACE_COLLIDER_CHANGE.hit();
                }
            }
            installed.put(pos,new Installed(update.ticket,next,new BitSet()));
        }
    }
}
