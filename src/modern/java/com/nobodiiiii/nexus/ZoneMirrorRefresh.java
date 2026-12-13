package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.ChunkStore;
import net.minecraft.world.level.chunk.LevelChunk;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

/** Refreshes native collision shapes on the read-only ring from committed terrain revisions. */
final class ZoneMirrorRefresh implements AutoCloseable {
    interface Install {
        CompletableFuture<LevelChunk> start(ChunkKey column, long basis, long revision, ChunkStore.Versioned terrain) throws Exception;
    }

    private record Update(ChunkKey column, long basis, long revision, ChunkStore.Versioned terrain) {}

    private final List<ChunkKey> columns;
    private final ExecutorService reader = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Epoch Nexus zone mirror terrain");
        thread.setDaemon(true);
        return thread;
    });
    private CompletableFuture<Update> reading;
    private CompletableFuture<LevelChunk> lighting;
    private int next;
    private ChunkKey focus;

    ZoneMirrorRefresh(List<ChunkKey> columns) {
        this.columns = List.copyOf(columns);
    }

    void prioritize(ChunkKey column) {
        if (column == null || column.equals(focus) || columns.isEmpty()) return;
        focus = column;
        int distance = Integer.MAX_VALUE;
        for (int i = 0; i < columns.size(); i++) {
            var candidate = columns.get(i);
            int blocks = Math.abs(candidate.x - column.x) + Math.abs(candidate.z - column.z);
            if (blocks < distance) { distance = blocks; next = i; }
        }
    }

    void tick(ChunkStore store, ToLongFunction<ChunkKey> revisions, Install install, Consumer<LevelChunk> publish) {
        if (lighting != null) {
            if (!lighting.isDone()) return;
            try {
                LevelChunk column = lighting.join();
                if (column != null) publish.accept(column);
            } catch (CompletionException error) { note(error.getCause()); }
            lighting = null;
        }
        if (reading != null) {
            if (!reading.isDone()) return;
            try {
                Update update = reading.join();
                if (update != null) {
                    lighting = install.start(update.column, update.basis, update.revision, update.terrain);
                    next = (columns.indexOf(update.column) + 1) % columns.size();
                }
            } catch (Exception error) { note(error); }
            reading = null;
        }
        if (lighting != null) return;
        var bases = new LinkedHashMap<ChunkKey, Long>();
        for (int i = 0; i < columns.size(); i++) {
            var column = columns.get((next + i) % columns.size());
            long revision = revisions.applyAsLong(column);
            if (revision >= 0) bases.put(column, revision);
        }
        if (!bases.isEmpty()) reading = CompletableFuture.supplyAsync(() -> read(store, bases), reader);
    }

    private static Update read(ChunkStore store, Map<ChunkKey, Long> bases) {
        try {
            var changes = store.revisionChanges(bases);
            for (var basis : bases.entrySet()) {
                var change = changes.get(basis.getKey());
                if (change.revision <= basis.getValue()) continue;
                if (!change.contentChanged) return new Update(basis.getKey(), basis.getValue(), change.revision, null);
                var column = store.read(basis.getKey());
                if (column != null && column.revision > basis.getValue())
                    return new Update(basis.getKey(), basis.getValue(), column.revision, column);
            }
            return null;
        } catch (IOException error) { throw new CompletionException(error); }
    }

    private static void note(Throwable error) {
        Nexus.bridge().diagnostics.put("zoneMirrorRefreshError", error.toString());
    }

    @Override public void close() { reader.shutdownNow(); }
}
