package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** Keep due work in its original native queue across a mount or migration fence. A
 * suspended entry never leaves this scheduler call or crosses a save boundary. */
public final class NativeTickFence {
    private NativeTickFence() {}
    record Held<T>(LevelChunkTicks<T> queue, ScheduledTick<T> tick) {
        void restore() { queue.schedule(tick); }
    }

    static <T> void hold(LevelChunkTicks<T> queue, long now, BlockBoxManifest m, List<Held<T>> held) {
        hold(queue,now,p -> m.frozen(p.getX(),p.getY(),p.getZ()),held);
    }

    private static <T> void hold(LevelChunkTicks<T> queue, long now, Predicate<BlockPos> blocked, List<Held<T>> held) {
        var first = queue.peek();
        if (first == null || first.triggerTick() > now) return;
        queue.removeIf(tick -> {
            var pos = tick.pos();
            if (tick.triggerTick() > now || !blocked.test(pos)) return false;
            held.add(new Held<>(queue,tick));
            return true;
        });
    }

    /** Keep the native LevelTicks.tick invocation intact in ServerLevel.tick for downstream mixins. */
    public static final class Call {
        private final LevelTicks<?> scheduler;
        private final long now;
        private final int count;
        private final BiConsumer<?, ?> task;
        private final List<Held<?>> held;

        Call(LevelTicks<?> scheduler, long now, int count, BiConsumer<?, ?> task, List<Held<?>> held) {
            this.scheduler = scheduler;
            this.now = now;
            this.count = count;
            this.task = task;
            this.held = held;
        }

        public LevelTicks<?> scheduler() { return scheduler; }
        public long now() { return now; }
        public int count() { return count; }
        public BiConsumer<?, ?> task() { return task; }
        public void finish() {
            if (held != null) for (var saved : held) saved.restore();
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> Call prepare(LevelTicks<T> scheduler, long now, int count, BiConsumer<BlockPos, T> task, ServerLevel level) {
        var box = BlockBoxWorldStore.hasSessions() ? BlockBoxWorldStore.session(level) : null;
        var m = box == null ? null : box.manifest();
        if (m != null && m.state() == BlockBoxManifest.State.ACTIVE && ZoneWorld.of(level) != null) {
            // Keep all queries of one native update together, never the whole due queue.
            var nativeTask=task;
            task = (pos, type) -> {
                var scope = box.owns(pos) ? ZoneWorld.enterMachine(level) : null;
                try { nativeTask.accept(pos, type); }
                finally { ZoneWorld.exitMachine(scope); }
            };
        }
        boolean migration=m!=null && (m.state()==BlockBoxManifest.State.CREATING || m.state()==BlockBoxManifest.State.UNLOCKING);
        boolean live=box!=null && box.live(), saving=box!=null && box.saving();
        boolean waiting=m!=null && (m.state()==BlockBoxManifest.State.ACTIVE || m.state()==BlockBoxManifest.State.DEGRADED)
            && (!live || saving);
        boolean storage=box!=null && !box.archived() && !box.spatialHost() && !box.spaceColumns().isEmpty();
        if (!migration && !waiting && !storage)
            return new Call(scheduler, now, count, task, null);
        var held = new ArrayList<Held<?>>();
        var saved=(List<Held<T>>) (List<?>) held;
        try {
            boolean block = scheduler == level.getBlockTicks();
            if (block || scheduler == level.getFluidTicks()) {
                if (migration || waiting) {
                    var columns=migration ? m.transferBounds().columns() : m.bounds().spatial().projectionColumns();
                    Predicate<BlockPos> blocked=p -> box.owns(p)
                        && m.holdScheduled(box.special(),live,saving,p.getX(),p.getY(),p.getZ());
                    for (var key:columns) {
                        LevelChunkTicks<T> queue=queue(level,block,key);
                        if (queue==null) continue;
                        if (migration) hold(queue,now,m,saved);
                        else hold(queue,now,blocked,saved);
                    }
                }
                // A material ticket also exposes any older terrain at the same
                // coordinates. Only ticks of the actual local cells may run.
                if (storage) for (var key:box.spaceColumns().keySet()) {
                    LevelChunkTicks<T> queue=queue(level,block,key);
                    if (queue!=null) hold(queue,now,p -> !box.owns(p),saved);
                }
            }
            return new Call(scheduler, now, count, task, held);
        } catch (Throwable failure) {
            for (var entry : held) entry.restore();
            throw failure;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> LevelChunkTicks<T> queue(ServerLevel level,boolean block,ChunkKey key) {
        var chunk=level.getChunkSource().getChunkNow(key.x,key.z);
        if (chunk==null) return null;
        Object queue=block ? chunk.getBlockTicks() : chunk.getFluidTicks();
        return queue instanceof LevelChunkTicks<?> q ? (LevelChunkTicks<T>)q : null;
    }
}
