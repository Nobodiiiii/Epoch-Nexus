package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/**
 * Server-thread dirty tracking with one bounded background commit. Captures are made on the
 * caller's server thread; compression and disk writes happen exclusively on the worker.
 * Native unload must retain a capturable chunk or immutable snapshot until isPending(key) is false.
 */
public final class ChunkWriteQueue implements AutoCloseable {
    public interface Capture { ChunkSnapshot capture(ChunkKey key) throws Exception; }
    public interface Committed { void accept(ChunkKey key, long revision, ChunkSnapshot capture); }
    private static final class Dirty {
        long revision, generation;
        Dirty(long revision) { this.revision = revision; }
    }
    private static final class Captured {
        final ChunkKey key;
        final long generation;
        final ChunkSnapshot chunk;
        Captured(ChunkKey key, long generation, ChunkSnapshot chunk) {
            this.key = key; this.generation = generation; this.chunk = chunk;
        }
    }
    private static final class Batch {
        final List<Captured> captures;
        final ChunkStore.Commit commit;
        Batch(List<Captured> captures, ChunkStore.Commit commit) {
            this.captures = captures; this.commit = commit;
        }
    }
    private final Thread owner = Thread.currentThread();
    private final ChunkStore store;
    private final ChunkStore.Lease lease;
    private final int capacity, batchColumns;
    private final Committed committed;
    private final ExecutorService worker;
    private final Map<ChunkKey, Dirty> dirty = new LinkedHashMap<ChunkKey, Dirty>();
    private final Set<ChunkKey> priority = new LinkedHashSet<ChunkKey>();
    private static final int SAVED_LIMIT = 32;
    private static final long SAVED_BYTES = 32L * 1024 * 1024;
    private final Map<ChunkKey, Captured> saved = new LinkedHashMap<ChunkKey, Captured>();
    private long savedBytes;
    private Batch inFlight;
    private Future<Long> saving;
    private IOException failure;
    private boolean closed;
    private int portalCursor;

    public ChunkWriteQueue(ChunkStore store, ChunkStore.Lease lease, int capacity, Committed committed) {
        if (capacity < 1 || committed == null) throw new IllegalArgumentException("Invalid dirty queue configuration");
        this.store = store; this.lease = lease; this.capacity = capacity; this.committed = committed;
        // A scoped write yields after every column, including when draining a save or unload barrier.
        batchColumns = store.scoped() ? 1 : 128;
        worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "Epoch Nexus chunk persistence"); thread.setDaemon(true); return thread;
        });
    }

    /** Coalesces repeated edits without capturing, converting, compressing or doing I/O. */
    public void mark(ChunkKey key, long revision) throws IOException {
        checkThread();
        if (closed || revision < 0) throw new IOException("Invalid/closed chunk write queue");
        Dirty entry = dirty.get(key);
        if (entry == null) {
            if (dirty.size() >= capacity) throw new IOException("Dirty chunk budget exhausted; stop expansion and flush");
            entry = new Dirty(revision); dirty.put(key, entry);
        }
        if (entry.generation == Long.MAX_VALUE) throw new IOException("Dirty generation exhausted");
        entry.generation++;
    }

    /** Already captured unload snapshots should release bounded memory before ordinary residents. */
    public void prioritize(ChunkKey key) {
        checkThread();
        if (dirty.containsKey(key)) priority.add(key);
    }

    public boolean isPending(ChunkKey key) { checkThread(); return dirty.containsKey(key); }
    public boolean hasCapture(ChunkKey key) {
        checkThread();
        if(saved.containsKey(key)) return true;
        if(inFlight!=null) for(Captured capture:inFlight.captures) if(key.equals(capture.key)) return true;
        return false;
    }
    public int pendingCount() { checkThread(); return dirty.size(); }

    /** A new native save or explicit save barrier may retry a previously failed write. */
    public void retry() {
        checkThread();
        if (failure != null && !(failure.getCause() instanceof ChunkStore.Conflict)) failure = null;
    }

    private void requireWritable() throws IOException {
        if (failure != null) throw failure;
    }

    /** Capture at the native save boundary; later ticks only publish this immutable capture. */
    public void saved(ChunkKey key, long revision, Capture capture) throws Exception {
        checkThread(); retry(); requireWritable();
        // The native callback already sampled its revision. Keep an existing entry alive
        // across drain(), so an acknowledgement can advance that base to the preceding commit.
        boolean pending = dirty.containsKey(key);
        if (pending) mark(key, revision);
        drain();
        if (!pending) mark(key, revision);
        Dirty entry = dirty.get(key);
        ChunkSnapshot chunk = capture.capture(key);
        if (chunk == null || !chunk.key().equals(key)) throw new IOException("Capture returned wrong chunk");
        chunk.validate();
        long bytes = chunk.retainedBytes();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!saved.isEmpty()) {
            Captured previous = saved.get(key);
            long previousBytes = previous == null ? 0 : previous.chunk.retainedBytes();
            if ((previous != null || saved.size() < SAVED_LIMIT)
                    && (savedBytes - previousBytes + bytes <= SAVED_BYTES || saved.size() == 1 && previous != null)) break;
            tickSaved();
            long remaining = deadline - System.nanoTime();
            if (saving == null || remaining <= 0) throw new IOException("Shared save queue is full; retry on the next save");
            try { saving.get(remaining, TimeUnit.NANOSECONDS); }
            catch (ExecutionException error) { drain(); }
            catch (TimeoutException error) { throw new IOException("Shared save queue timed out", error); }
            drain();
        }
        Captured next = new Captured(key, entry.generation, chunk);
        Captured previous = saved.put(key, next);
        if (previous != null) savedBytes -= previous.chunk.retainedBytes();
        savedBytes += bytes;
        tickSaved();
    }

    /** No live-world capture here: ordinary persistence follows native save callbacks. */
    public void tickSaved() throws IOException {
        checkThread(); drain();
        if (!readyForCapture() || saved.isEmpty()) return;
        if (saved.size() <= batchColumns) submit(new ArrayList<Captured>(saved.values()));
        else submit(Collections.singletonList(saved.values().iterator().next()));
    }

    /** Publish one watched, dirty resident through the same lease and commit queue as a native save. */
    public void tickPortal(List<ChunkKey> watched, Capture capture) throws Exception {
        checkThread();
        if (!readyForCapture() || dirty.isEmpty() || watched.isEmpty()) return;
        for (int n=0;n<watched.size();n++) {
            if (portalCursor>=watched.size()) portalCursor=0;
            ChunkKey key=watched.get(portalCursor++);
            Dirty entry=dirty.get(key);
            if (entry==null) continue;
            long generation=entry.generation;
            ChunkSnapshot chunk=capture.capture(key);
            if (chunk==null || !chunk.key().equals(key)) throw new IOException("Wrong portal terrain capture");
            chunk.validate();
            submit(Collections.singletonList(new Captured(key,generation,chunk)));
            return;
        }
    }

    /** Drain acknowledgements, then capture up to maxChunks within a soft CPU-time budget. */
    public void tick(Capture capture, int maxChunks, long budgetNanos) throws Exception {
        checkThread();
        if (closed || maxChunks < 1 || maxChunks > 128 || budgetNanos < 1) throw new IOException("Invalid capture budget");
        maxChunks = Math.min(maxChunks, batchColumns);
        drain();
        if (!readyForCapture() || dirty.isEmpty()) return;
        long started = System.nanoTime();
        List<Captured> batch = new ArrayList<Captured>();
        // Only retain keys this tick can capture; do not copy the whole dirty backlog.
        List<ChunkKey> order = new ArrayList<ChunkKey>(maxChunks);
        for (ChunkKey key : priority) {
            order.add(key);
            if (order.size() == maxChunks) break;
        }
        if (order.size() < maxChunks) for (ChunkKey key : dirty.keySet()) {
            if (!priority.contains(key)) order.add(key);
            if (order.size() == maxChunks) break;
        }
        for (ChunkKey key : order) {
            Dirty entry = dirty.get(key);
            long generation = entry.generation;
            ChunkSnapshot chunk = capture.capture(key);
            if (chunk == null || !chunk.key().equals(key)) throw new IOException("Capture returned wrong chunk");
            chunk.validate(); batch.add(new Captured(key, generation, chunk));
            if (batch.size() >= maxChunks || System.nanoTime() - started >= budgetNanos) break;
        }
        if (!batch.isEmpty()) submit(batch);
    }

    private boolean readyForCapture() {
        if (closed || failure != null || saving != null) return false;
        if (inFlight == null) return true;
        launch(inFlight);
        return false;
    }

    private void submit(List<Captured> captures) {
        // A first submission may follow our own acknowledged write. A replay must use its frozen base.
        List<ChunkStore.Write> writes = new ArrayList<>(captures.size());
        for (Captured captured : captures)
            writes.add(new ChunkStore.Write(dirty.get(captured.key).revision, captured.chunk));
        launch(new Batch(captures,new ChunkStore.Commit(lease,writes)));
    }

    private void launch(Batch batch) {
        inFlight = batch;
        saving = worker.submit(() -> store.commit(batch.commit));
    }

    /** Save/unload barrier for one chunk; unrelated dirty chunks remain on the budgeted queue. */
    public void flushKey(ChunkKey key, Capture capture, long timeoutMillis) throws Exception {
        flushKeys(Collections.singletonList(key), capture, timeoutMillis);
    }

    /** Return the final committed capture for a pending key, without reading it back from disk. */
    public ChunkSnapshot flushCaptured(ChunkKey key, Capture capture, long timeoutMillis) throws Exception {
        checkThread();
        final ChunkSnapshot[] latest = new ChunkSnapshot[1];
        if (inFlight != null) for (Captured entry : inFlight.captures)
            if (entry.key.equals(key)) latest[0] = entry.chunk;
        flushKey(key, selected -> {
            ChunkSnapshot snapshot = capture.capture(selected);
            if (selected.equals(key)) latest[0] = snapshot;
            return snapshot;
        }, timeoutMillis);
        if (latest[0] == null) throw new IOException("No pending capture for source chunk: " + key);
        // Callers may read this snapshot after acknowledgement; never mutate shared capture data.
        return latest[0];
    }

    /** Bounded barrier for explicitly selected chunks, such as already captured unload snapshots. */
    public void flushKeys(Collection<ChunkKey> keys, Capture capture, long timeoutMillis) throws Exception {
        checkThread();
        retry();
        if (closed || keys == null || keys.isEmpty() || keys.size() > 128
                || timeoutMillis < 1 || timeoutMillis > 300000)
            throw new IOException("Invalid chunk flush request");
        Set<ChunkKey> selected = new LinkedHashSet<ChunkKey>(keys);
        if (selected.contains(null)) throw new IOException("Invalid chunk flush key");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        drain(); requireWritable();
        selected.retainAll(dirty.keySet());
        while (!selected.isEmpty()) {
            if (saving == null) {
                if (inFlight != null) launch(inFlight);
                else {
                    List<Captured> batch = new ArrayList<Captured>();
                    for (ChunkKey key : selected) {
                        long generation = dirty.get(key).generation;
                        ChunkSnapshot chunk = capture.capture(key);
                        if (chunk == null || !chunk.key().equals(key)) throw new IOException("Capture returned wrong chunk");
                        chunk.validate(); batch.add(new Captured(key, generation, chunk));
                        if (batch.size() == batchColumns) break;
                    }
                    submit(batch);
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Chunk flush timed out; retain native chunk");
            try { saving.get(remaining, TimeUnit.NANOSECONDS); }
            catch (TimeoutException timeout) { throw new IOException("Chunk flush timed out", timeout); }
            catch (ExecutionException error) { drain(); }
            drain();
            selected.retainAll(dirty.keySet());
        }
    }

    public void drain() throws IOException {
        checkThread();
        if (saving == null || !saving.isDone()) return;
        final long revision;
        try { revision = saving.get(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IOException("Interrupted chunk acknowledgement", interrupted);
        } catch (ExecutionException error) {
            saving = null;
            Throwable cause = error.getCause();
            String message = cause instanceof ChunkStore.Conflict
                    ? "Shared chunk save conflicts with authority; remount before retrying: " + cause.getMessage()
                    : "Shared chunk save failed; the next save can replay this batch";
            failure = new IOException(message, cause);
            throw failure;
        }
        List<Captured> finished = inFlight.captures; saving = null; inFlight = null;
        for (Captured captured : finished) {
            Dirty entry = dirty.get(captured.key);
            entry.revision = revision;
            Captured queued = saved.get(captured.key);
            if (queued != null && queued.generation <= captured.generation) {
                saved.remove(captured.key); savedBytes -= queued.chunk.retainedBytes();
            }
            if (entry.generation == captured.generation) { dirty.remove(captured.key); priority.remove(captured.key); }
            else {
                // It changed again during I/O. Keep the new generation, but let older
                // unserved columns through before capturing this busy column again.
                dirty.remove(captured.key);
                dirty.put(captured.key,entry);
            }
        }
        for (Captured captured : finished) committed.accept(captured.key, revision,captured.chunk);
    }

    /** Use only after simulation is frozen, at handoff or normal shutdown. */
    public void flush(Capture capture, long timeoutMillis) throws Exception {
        checkThread();
        retry(); requireWritable();
        if (timeoutMillis < 1 || timeoutMillis > 300000) throw new IOException("Invalid flush deadline");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!dirty.isEmpty()) {
            tickSaved();
            if (saving==null && !dirty.isEmpty()) tick(capture, 16, TimeUnit.MILLISECONDS.toNanos(80));
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Chunk flush timed out; source must remain authoritative");
            if (saving != null) {
                try { saving.get(remaining, TimeUnit.NANOSECONDS); }
                catch (TimeoutException timeout) { throw new IOException("Chunk flush timed out", timeout); }
                catch (ExecutionException error) { drain(); }
            }
            drain(); requireWritable();
        }
    }

    /** Never silently discard dirty data. Call flush while the world is still available first. */
    @Override public void close() throws IOException {
        checkThread();
        try {
            drain();
            if (!dirty.isEmpty()) throw new IOException("Cannot close chunk writer with unsaved changes");
        } finally {
            closed = true; worker.shutdown();
            try {
                if (!worker.awaitTermination(30, TimeUnit.SECONDS)) throw new IOException("Shared save worker did not stop in time");
            } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException(error); }
        }
    }

    private void checkThread() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Chunk queue requires its server thread");
    }
}
