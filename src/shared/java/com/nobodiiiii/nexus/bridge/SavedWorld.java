package com.nobodiiiii.nexus.bridge;

import java.io.*;
import java.nio.file.*;
import java.util.concurrent.*;

/** Publishes an immutable restart snapshot before atomically selecting it. */
public final class SavedWorld {
    public static Path latest(WorldBinding binding) throws IOException {
        Path root=Paths.get(binding.authority);
        com.google.gson.JsonElement id=WorldService.open(root,binding.worldId).state().get("selected");
        return id==null || id.isJsonNull() ? null : root.resolve("checkpoints").resolve(id.getAsString());
    }

    private static String publish(Snapshot snapshot, WorldBinding binding, ChunkStore.Lease lease, String terrainRoot,
                                  boolean nativeSave) throws IOException {
        snapshot.validate();
        WorldService service = WorldService.open(Paths.get(binding.authority),binding.worldId);
        com.google.gson.JsonObject args=lease.args();
        args.addProperty("nativeSave", nativeSave);
        args.addProperty("root",terrainRoot); args.add("snapshot",ChunkStore.JSON.toJsonTree(snapshot));
        return service.call("save",args).getAsString();
    }

    /** One running publication and one latest pending capture per world. Never runs on the caller. */
    public static final class Publisher implements AutoCloseable {
        private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), task -> { Thread thread = new Thread(task, "Epoch Nexus saved checkpoint"); thread.setDaemon(true); return thread; },
                new ThreadPoolExecutor.AbortPolicy());
        private final java.util.concurrent.atomic.AtomicReference<IOException> failure =
                new java.util.concurrent.atomic.AtomicReference<IOException>();
        private Future<?> last;
        public synchronized void submit(Snapshot snapshot, WorldBinding binding, ChunkStore.Lease lease, String terrainRoot,
                                        boolean nativeSave) throws IOException {
            if (worker.isShutdown()) throw new IOException("Checkpoint publisher has stopped");
            if (worker.getQueue().remainingCapacity() == 0) worker.getQueue().poll();
            last = worker.submit(() -> { try { publish(snapshot, binding, lease, terrainRoot, nativeSave); } catch (IOException error) { failure.set(error); } });
        }
        private void awaitPending() throws IOException {
            try { if (last != null) last.get(30, TimeUnit.SECONDS); }
            catch (Exception error) { if (error instanceof InterruptedException) Thread.currentThread().interrupt(); throw new IOException("Checkpoint publication failed", error); }
        }
        /** Report an asynchronous failure once, without disabling subsequent native saves. */
        public synchronized void check() throws IOException {
            IOException error = failure.getAndSet(null);
            if (error != null) throw error;
        }
        public synchronized void await() throws IOException {
            awaitPending(); check();
        }
        /** Handoff waits for its worker, but never compresses or hashes terrain on the server. */
        public synchronized void export(Snapshot snapshot, Path file, WorldBinding binding, ChunkStore.Lease lease, String terrainRoot) throws IOException {
            await();
            last = worker.submit(() -> {
                try { StreamCheckpoint.ticket(file, publish(snapshot, binding, lease, terrainRoot, false)); }
                catch (IOException error) { failure.set(error); }
            });
            await();
        }
        private synchronized <T> T readTask(Callable<T> operation) throws IOException {
            // An earlier checkpoint failure must not poison unrelated terrain reads.
            awaitPending();
            Future<T> reading = worker.submit(operation);
            try { return reading.get(30, TimeUnit.SECONDS); }
            catch (InterruptedException error) { reading.cancel(true); Thread.currentThread().interrupt(); throw new IOException(error); }
            catch (ExecutionException error) { throw new IOException("Checkpoint admission failed", error.getCause()); }
            catch (TimeoutException error) { reading.cancel(true); throw new IOException("Checkpoint admission timed out", error); }
        }
        public StreamCheckpoint verify(Path file, WorldBinding binding, ChunkStore store, boolean restarting) throws IOException {
            return readTask(() -> StreamCheckpoint.verify(file, binding, store, restarting));
        }
        public Snapshot read(Path file, ChunkStore store) throws IOException {
            return readTask(() -> {
                com.google.gson.JsonObject id=StreamCheckpoint.key(StreamCheckpoint.id(file, store));
                Snapshot value=ChunkStore.JSON.fromJson(store.service.call("snapshot",id),Snapshot.class);
                value.validate();
                return value;
            });
        }
        public void writeCarry(Path file, WorldExtras.Carry carry) throws IOException {
            readTask(() -> { WorldExtras.writeCarry(file, carry); return null; });
        }
        public ChunkStore openStore(Path authority,String worldId,String dimension,int min,int max) throws IOException {
            return readTask(() -> new ChunkStore(authority,worldId,dimension,min,max));
        }
        public ChunkStore openStore(Path authority,String worldId,String dimension,int min,int max,String scope,String instance) throws IOException {
            return readTask(() -> new ChunkStore(authority,worldId,dimension,min,max,scope,instance));
        }
        public void restore(Path file, WorldBinding binding, ChunkStore store, ChunkStore.Lease lease) throws IOException {
            readTask(() -> {
                com.google.gson.JsonObject args=lease.args();
                args.addProperty("id",StreamCheckpoint.id(file,store));
                return store.service.call("restore",args);
            });
            store.invalidateCachedRevisions();
        }
        @Override public void close() throws IOException {
            worker.shutdown();
            try { if (!worker.awaitTermination(30, TimeUnit.SECONDS)) throw new IOException("Checkpoint publication did not finish before shutdown"); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException(error); }
            check();
        }
    }
}
