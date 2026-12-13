package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Native tickets own requests. Only the admitted window may retain decoded authority data. */
public final class AuthorityReads implements AutoCloseable {
    private static final int WINDOW = 128;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Epoch Nexus authority reads");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<ChunkKey, Request<?>> pending = new HashMap<>();
    private final ArrayDeque<Request<?>> waiting = new ArrayDeque<>();
    private int active;
    private boolean closed;

    private static final class Request<T> {
        final ChunkKey key;
        final CompletableFuture<T> result = new CompletableFuture<>();
        Runnable start;
        Request(ChunkKey key) { this.key = key; }
    }

    public ChunkStore.Versioned read(ChunkStore store, ChunkKey key) throws Exception {
        return this.<Void,ChunkStore.Versioned>submit(key, CompletableFuture.completedFuture(null), ignored -> {
            try { return store.read(key); }
            catch (IOException error) { throw new CompletionException(error); }
        }).get(30, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    public synchronized <N,T> CompletableFuture<T> submit(ChunkKey key, CompletableFuture<N> nativeRead,
                                                           Function<N,T> conversion) {
        Request<?> existing = pending.get(key);
        if (existing != null) return (CompletableFuture<T>) existing.result;
        Request<T> request = new Request<>(key);
        if (closed) {
            request.result.completeExceptionally(new CancellationException("World session closed"));
            return request.result;
        }
        request.start = () -> nativeRead.whenComplete((value, error) -> {
            if (request.result.isDone()) { finish(request); return; }
            try {
                worker.execute(() -> {
                    try {
                        if (error != null) request.result.completeExceptionally(error);
                        else if (!request.result.isDone()) request.result.complete(conversion.apply(value));
                    } catch (Throwable failure) { request.result.completeExceptionally(failure); }
                    finally { finish(request); }
                });
            } catch (RejectedExecutionException stopped) {
                request.result.completeExceptionally(stopped);
                finish(request);
            }
        });
        pending.put(key, request);
        waiting.addLast(request);
        admit();
        return request.result;
    }

    private void admit() {
        while (!closed && active < WINDOW && !waiting.isEmpty()) {
            Request<?> request = waiting.removeFirst();
            active++;
            Runnable start = request.start;
            request.start = null;
            start.run();
        }
    }

    private synchronized void finish(Request<?> request) {
        pending.remove(request.key, request);
        active--;
        admit();
    }

    @Override public void close() {
        synchronized (this) {
            closed = true;
            for (Request<?> request : new ArrayList<>(pending.values()))
                request.result.completeExceptionally(new CancellationException("World session closed"));
            pending.clear();
            waiting.clear();
            worker.shutdownNow();
        }
        boolean interrupted=false;
        while (!worker.isTerminated()) try {
            worker.awaitTermination(1,TimeUnit.SECONDS);
        } catch (InterruptedException retry) { interrupted=true; }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
