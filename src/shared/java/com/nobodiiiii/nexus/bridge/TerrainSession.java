package com.nobodiiiii.nexus.bridge;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One server-thread writer, a bounded unload cache and revision acknowledgements shared by all Forge versions. */
public abstract class TerrainSession<C> {
    public static final int MAX_LOADED = 8192;
    public static final class Projection {
        public String worldId, format, cacheStamp;
        public long revision;
        public WorldExtras.BiomeResidual residual;
    }
    public static final class Resident<C> {
        public final C chunk;
        public final Projection projection;
        public Resident(C chunk, Projection projection) { this.chunk=chunk; this.projection=projection; }
    }

    public volatile ChunkStore store;
    public final Map<ChunkKey,Resident<C>> loaded = new LinkedHashMap<>();
    public final Map<ChunkKey,ChunkSnapshot> detached = new LinkedHashMap<>();
    public final Map<C,Projection> projections = Collections.synchronizedMap(new WeakHashMap<C,Projection>());
    public final Set<ChunkKey> changed = ConcurrentHashMap.newKeySet();
    public final IncomingChunks incoming = new IncomingChunks();
    public final AuthorityReads reads = new AuthorityReads();
    public final SavedWorld.Publisher saves = new SavedWorld.Publisher();
    public volatile ChunkStore.Lease lease;
    public volatile Throwable failure;
    public ChunkWriteQueue writes;
    public long detachedBytes;
    public int peakDetached;
    // Sparse writes are read back as a single column. Bound its aggregate size
    // with the last acknowledged capture plus all replacement sections. A full
    // capture below resolves any overcount from replaced data or shared states.
    private record Baseline(SectionEvidence sections,long revision,long palette,long payload) {
        static Baseline measure(ChunkSnapshot capture,long revision,Baseline prior) {
            long states=capture.parts==null ? 0 : prior.palette;
            long entities=capture.parts==null ? 0 : prior.payload;
            for (ChunkSnapshot part : capture.parts==null ? Collections.singletonList(capture) : capture.parts) {
                for (String value:part.palette) states+=value.length();
                for (String value:part.blockEntities.values()) entities+=value.length();
            }
            return new Baseline(capture.nativeEvidence,revision,states,entities);
        }
        boolean fits() {
            return palette<=ChunkSnapshot.MAX_PALETTE_CHARS && payload<=ChunkSnapshot.MAX_PAYLOAD_CHARS;
        }
    }
    private final LinkedHashMap<ChunkKey,Baseline> evidence=new LinkedHashMap<>(32,.75f,true);
    private final Set<ChunkKey> runtimeTerrainChanges = new HashSet<>();
    private long evidenceBytes;
    private long nextHandoffCapture;
    protected abstract ChunkSnapshot captureSection(C chunk,Projection projection,int section) throws Exception;
    private void remember(ChunkKey key,long revision,ChunkSnapshot capture) {
        Baseline old=evidence.remove(key);
        if(old!=null) evidenceBytes-=old.sections.bytes;
        var value=capture.nativeEvidence;
        if(value==null || value.bytes>8L*1024*1024 || capture.parts!=null && old==null) return;
        Iterator<Baseline> rest=evidence.values().iterator();
        while(rest.hasNext() && (evidence.size()>=128 || evidenceBytes+value.bytes>16L*1024*1024)) {
            evidenceBytes-=rest.next().sections.bytes;rest.remove();
        }
        evidence.put(key,Baseline.measure(capture,revision,old)); evidenceBytes+=value.bytes;
    }

    protected abstract ChunkKey key(C chunk);
    protected abstract ChunkSnapshot captureNative(C chunk, Projection projection) throws Exception;
    /** Adapter may prove a generic native dirtiness hint still represents the identical admitted revision. */
    protected boolean matchesImportedTerrain(ChunkKey key,Resident<C> resident) { return false; }
    public abstract void saveFailed(Exception error);

    public final void becomeWriter(ChunkStore.Lease next) {
        lease = next;
        writes = new ChunkWriteQueue(store, lease, MAX_LOADED, (key, revision, capture) -> {
            remember(key,revision,capture);
            Resident<C> resident = loaded.get(key);
            if (resident != null) resident.projection.revision = revision;
            if (!writes.isPending(key)) {
                ChunkSnapshot released = detached.remove(key);
                if (released != null) detachedBytes -= released.retainedBytes();
            }
        });
    }

    /** Called at a native tick boundary while the old lease is still current. */
    public final void pausePublication(WorldObjects objects) throws Exception {
        if (writes == null) return;
        saves.await();
        objects.flush(lease);
        flush();
        writes.close();
        writes = null;
    }

    public final void replaceStore(ChunkStore replacement, WorldObjects objects) throws IOException {
        if (writes != null) throw new IOException("Retire the old terrain queue before changing scope");
        if (!store.worldId().equals(replacement.worldId()) || !store.dimension().equals(replacement.dimension()))
            throw new IOException("Terrain cannot move to a different native projection");
        objects.rebind(replacement);
        lease = null;
        store = replacement;
    }

    public final ChunkSnapshot capture(ChunkKey key) throws Exception {
        ChunkSnapshot held = detached.get(key);
        if (held != null) return held;
        Resident<C> resident = loaded.get(key);
        if (resident == null) throw new IOException("Dirty chunk was unloaded before persistence: " + key);
        return captureNative(resident.chunk, resident.projection);
    }

    /** On the server thread, coalesce loaded tick data until the next save boundary. */
    public final void runtimeTerrainChanged(ChunkKey key) {
        if (writes != null && loaded.containsKey(key)) runtimeTerrainChanges.add(key);
    }

    private void queueRuntimeTerrain(ChunkKey key) throws IOException {
        if (!runtimeTerrainChanges.contains(key)) return;
        Resident<C> resident = loaded.get(key);
        if (resident != null) writes.mark(key, resident.projection.revision);
        runtimeTerrainChanges.remove(key);
    }

    public final void nativeSaved(C chunk, Projection projection,SectionEvidence.Capture proof) throws Exception {
        if (writes == null) return;
        ChunkKey key = key(chunk);
        if (projection.revision == 0) store.markGenerated(key,lease);
        if (!loaded.containsKey(key)) {
            if (loaded.size() >= MAX_LOADED) throw new IOException("Native resident chunk budget exhausted");
            loaded.put(key, new Resident<>(chunk, projection));
        }
        writes.retry();
        drainChanges();
        boolean runtimeChanged = runtimeTerrainChanges.contains(key);
        if (runtimeChanged) writes.mark(key, projection.revision);
        // A previously acknowledged clean chunk only needs its native cache stamp refreshed.
        if (projection.revision > 0 && !writes.isPending(key)) return;
        // Legacy derived block shapes depend on adjacent columns as well as their serialized section.
        SectionEvidence current = proof == null ? null : proof.get();
        Baseline base=evidence.get(key);
        BitSet dirty=runtimeChanged || current==null || writes.hasCapture(key) || projection.revision==0
                || base==null || base.revision!=projection.revision ? null : current.changed(base.sections);
        if (dirty != null && projection.residual != null)
            projection.residual.includeEditedSections(dirty, current.first, current.end);
        writes.saved(key,projection.revision,selected -> {
            ChunkSnapshot captured;
            if(dirty==null || dirty.cardinality()==current.end-current.first) captured=captureNative(chunk,projection);
            else {
                captured=new ChunkSnapshot();captured.chunkX=key.x;captured.chunkZ=key.z;
                captured.dimension=store.dimension();captured.version=System.getProperty("nexus.adapterVersion");
                captured.sourceInstance=System.getProperty("nexus.instanceId","");
                captured.parts=new ArrayList<>();
                for(int i=dirty.nextSetBit(0);i>=0;i=dirty.nextSetBit(i+1)) captured.parts.add(captureSection(chunk,projection,current.first+i));
                if (!Baseline.measure(captured,projection.revision,base).fits()) captured=captureNative(chunk,projection);
            }
            captured.nativeEvidence=current;
            return captured;
        });
        if (runtimeChanged) runtimeTerrainChanges.remove(key);
    }

    public final void drainChanges() throws IOException {
        if (failure != null) throw new IOException("Streaming world stopped", failure);
        if (writes == null) return;
        writes.drain();
        for (ChunkKey key : new ArrayList<>(changed)) {
            Resident<C> resident = loaded.get(key);
            if (resident != null && (writes.isPending(key) || !matchesImportedTerrain(key,resident)))
                writes.mark(key, resident.projection.revision);
            changed.remove(key);
        }
    }

    public final void publishTick(String worldId) throws Exception {
        drainChanges();
        if (writes == null) return;
        writes.tickSaved();
        long now = System.nanoTime();
        if (writes.pendingCount() > 0 && now >= nextHandoffCapture) {
            nextHandoffCapture = now + 100_000_000L;
            writes.tick(this::capture, 1, 1_000_000L);
        }
    }

    public final void flush() throws Exception {
        if (writes != null) writes.retry();
        drainChanges();
        if (writes != null) {
            for (ChunkKey key : new ArrayList<>(runtimeTerrainChanges)) queueRuntimeTerrain(key);
            writes.flush(this::capture, 30000);
        }
    }

    public final void flushKey(ChunkKey key) throws Exception {
        if (writes != null) writes.retry();
        drainChanges();
        if (writes != null) {
            queueRuntimeTerrain(key);
            writes.flushKey(key, this::capture, 30000);
        }
    }

    public final void detach(ChunkKey key) throws Exception {
        if (writes != null) writes.retry();
        try { drainChanges(); }
        catch (IOException error) { saveFailed(error); drainChanges(); }
        if (writes != null) queueRuntimeTerrain(key);
        if (detached.containsKey(key)) return;
        if (writes == null || !writes.isPending(key)) { loaded.remove(key); return; }
        ChunkSnapshot snapshot = capture(key);
        long revision = loaded.get(key).projection.revision;
        long bytes = snapshot.retainedBytes();
        // Backpressure only when the bounded detached cache cannot retain another snapshot.
        while (!detached.isEmpty() && (detached.size() >= 32 || detachedBytes + bytes > 32L * 1024 * 1024)) {
            // Amortize journal/publication costs using only existing detached snapshots.
            List<ChunkKey> oldest = new ArrayList<>(detached.keySet());
            writes.flushKeys(oldest.subList(0, Math.min(16, oldest.size())), this::capture, 30000);
        }
        if (bytes > 32L * 1024 * 1024) { flushKey(key); loaded.remove(key); return; }
        detached.put(key, snapshot); detachedBytes += bytes;
        writes.prioritize(key);
        peakDetached = Math.max(peakDetached, detached.size());
        loaded.remove(key);
        writes.saved(key, revision, selected -> snapshot);
    }


}
