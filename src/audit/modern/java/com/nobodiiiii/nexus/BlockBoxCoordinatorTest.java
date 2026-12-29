package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.GameVersion;
import java.util.concurrent.*;

/** Run the actual native session protocol against every other target from this modern adapter. */
public final class BlockBoxCoordinatorTest {
    public static void main(String[] args) throws Exception {
        ZoneLocalSession.install(ModernSessionPlatform.INSTANCE);
        verifyChunkAdmission();
        for (String target : GameVersion.targets(Nexus.VERSION)) CoordinatorScenario.checkPair(target);
    }

    /** While a synchronous chunk request pumps the chunk queue, no server
     * tick is available. Neither the generator nor the owner may wait on I/O. */
    private static void verifyChunkAdmission() throws Exception {
        var owner = Thread.currentThread();
        var queue = new LinkedBlockingQueue<Runnable>();
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (boolean early : new boolean[]{true,false}) {
                var disk = new CompletableFuture<Integer>();
                if (early) disk.complete(23);
                var handoff = worker.submit(() -> StreamingWorld.enqueueRead(queue::add, () -> {
                    if (Thread.currentThread()!=owner) throw new AssertionError("Worker touched the session");
                    return disk;
                })).get(3,TimeUnit.SECONDS);
                if (handoff.isDone() || queue.size()!=1) throw new AssertionError("Skipped chunk admission");
                queue.remove().run();
                if (!early) {
                    if (handoff.isDone()) throw new AssertionError("Published before disk completion");
                    worker.submit(() -> disk.complete(23)).get(3,TimeUnit.SECONDS);
                }
                if (handoff.get(3,TimeUnit.SECONDS)!=23 || !queue.isEmpty()) throw new AssertionError("Lost native read");
            }
            var failure = new java.io.IOException("failed native read");
            var read = StreamingWorld.enqueueRead(queue::add, () -> CompletableFuture.failedFuture(failure));
            queue.remove().run();
            try { read.get(3,TimeUnit.SECONDS); throw new AssertionError("Replaced a failed native read"); }
            catch (ExecutionException expected) { if (expected.getCause()!=failure) throw expected; }
            var stopped = StreamingWorld.enqueueRead(task -> { throw new RejectedExecutionException(); },
                () -> { throw new AssertionError("Ran after shutdown"); });
            try { stopped.get(3,TimeUnit.SECONDS); throw new AssertionError("Dropped queue rejection"); }
            catch (ExecutionException expected) {
                if (!(expected.getCause().getCause() instanceof RejectedExecutionException)) throw expected;
            }
        } finally { worker.shutdownNow(); }
        System.out.println("PASS " + Nexus.VERSION + " chunk worker to native queue, early/late disk, failure and shutdown");
    }
}
