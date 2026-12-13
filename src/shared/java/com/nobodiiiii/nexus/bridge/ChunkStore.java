package com.nobodiiiii.nexus.bridge;

import com.google.gson.*;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Version adapters submit immutable captures. The local world service serializes ownership and publication. */
public final class ChunkStore {
    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    final WorldService service;
    final Path root;
    private final String worldId, dimension;
    private final String scopeId, scopeInstance;
    private final int minSection, maxSection;
    private final LinkedHashMap<ChunkKey,Versioned> cache = new LinkedHashMap<>(16, .75f, true);
    // A store is scoped to a single exclusive native mount. Only its own acknowledged writes can invalidate these entries.
    private final Map<ChunkKey,Long> known = new LinkedHashMap<ChunkKey,Long>(256,.75f,true) {
        protected boolean removeEldestEntry(Map.Entry<ChunkKey,Long> eldest) { return size()>16384; }
    };
    private long generation, bytes, hits, misses;
    private static final long CACHE_BYTES = 32L << 20;

    public ChunkStore(Path root, String worldId) throws IOException {
        this(root, worldId, "minecraft:overworld", 0, 16);
    }
    public ChunkStore(Path root, String worldId, String dimension, int min, int max) throws IOException {
        this(root, worldId, dimension, min, max, null, null);
    }

    /** A scoped store reads the current view of both sides and carries its own write grant. */
    public ChunkStore(Path root, String worldId, String dimension, int min, int max,
                      String scopeId, String instance) throws IOException {
        if ((scopeId == null) != (instance == null) || instance != null && !instance.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("Invalid scoped terrain instance");
        this.scopeId = scopeId == null ? null : ZoneProtocol.requireScope(scopeId);
        scopeInstance = instance;
        this.root = root.toAbsolutePath().normalize();
        this.worldId = worldId; this.dimension = dimension; minSection = min; maxSection = max;
        service = WorldService.open(this.root, worldId);
        call("state", new JsonObject());
    }

    public static final class Lease {
        public final String owner, scopeId;
        public final long epoch, scopeEpoch;

        Lease(JsonObject state) {
            owner = state.get("owner").getAsString();
            epoch = state.get("epoch").getAsLong();
            scopeId = state.has("scopeId") ? state.get("scopeId").getAsString() : null;
            scopeEpoch = scopeId == null ? -1 : state.get("scopeEpoch").getAsLong();
        }

        public JsonObject args() {
            JsonObject args = new JsonObject();
            args.addProperty("owner", owner);
            args.addProperty("epoch", epoch);
            if (scopeId != null) {
                args.addProperty("scopeId", scopeId);
                args.addProperty("scopeEpoch", scopeEpoch);
                args.addProperty("zoneProtocol", ZoneProtocol.VERSION);
            }
            return args;
        }

        boolean sameGrant(Lease other) {
            return other != null && owner.equals(other.owner) && epoch == other.epoch && scopeEpoch == other.scopeEpoch
                && Objects.equals(scopeId, other.scopeId);
        }
    }
    public static final class Versioned {
        public long revision;
        public ChunkSnapshot chunk;
        Versioned(long revision, ChunkSnapshot chunk) { this.revision=revision; this.chunk=chunk; }
    }
    public static final class Write {
        public final long expectedRevision;
        public final ChunkSnapshot chunk;
        public Write(long expectedRevision, ChunkSnapshot chunk) { this.expectedRevision=expectedRevision; this.chunk=chunk; }
    }
    /** Each background commit owns its CAS bases and receipt identity until acknowledged. */
    static final class Commit {
        final String requestId=UUID.randomUUID().toString();
        final Lease lease;
        final List<Write> writes;
        JsonObject arguments;

        Commit(Lease lease,List<Write> writes) {
            this.lease=lease;
            this.writes=new ArrayList<>(writes);
        }
    }
    public static final class Conflict extends IOException { Conflict(String detail) { super(detail); } }

    public String dimension() { return dimension; }
    public String scopeId() { return scopeId; }
    String worldId() { return worldId; }
    boolean scoped() { return scopeId != null; }

    JsonElement call(String operation, JsonObject args) throws IOException {
        return scoped() ? service.callZone(operation, args, UUID.randomUUID()) : service.call(operation, args);
    }

    void requireStoreLease(Lease lease) throws Conflict {
        if (lease == null || !Objects.equals(scopeId, lease.scopeId) || scoped() && !scopeInstance.equals(lease.owner))
            throw new Conflict("Terrain lease belongs to another projection");
    }

    private void requireWholeWorld() throws Conflict {
        if (scoped()) throw new Conflict("Scoped projections cannot change the whole-world checkpoint or lease");
    }

    JsonObject at(ChunkKey key) {
        JsonObject args=new JsonObject(); args.addProperty("dimension",dimension);
        args.addProperty("x",key.x); args.addProperty("z",key.z); return args;
    }
    public void define(WorldProfile profile,WorldBinding binding) throws IOException {
        requireWholeWorld();
        profile.validate();
        Lease owner=lease();
        if(!owner.owner.equals(System.getProperty("nexus.instanceId",""))) throw new IOException("Cannot define an unowned world");
        JsonObject args=owner.args(); args.add("profile",JSON.toJsonTree(profile)); args.addProperty("source",binding.sourceWorld);
        service.call("definition",args);
    }
    public Lease lease() throws IOException {
        if (!scoped()) return new Lease(service.state());
        JsonObject request = new JsonObject();
        request.addProperty("scopeId", scopeId);
        JsonObject grant = call("zoneScope", request).getAsJsonObject();
        Lease lease = new Lease(grant);
        requireStoreLease(lease);
        String state = grant.get("state").getAsString();
        if (!state.equals("ACTIVE") && !state.equals("UNLOCKING")) throw new Conflict("Terrain scope is not writable: " + state);
        return lease;
    }
    public Lease transfer(long epoch, String owner) throws IOException { return transfer(epoch,owner,""); }
    public Lease transfer(long epoch, String owner, String transaction) throws IOException {
        requireWholeWorld();
        if (owner==null || !owner.matches("[A-Za-z0-9_.-]{1,128}")) throw new IOException("Invalid instance identity");
        JsonObject args=new JsonObject(); args.addProperty("expected",epoch); args.addProperty("owner",owner);
        args.addProperty("transactionId",transaction);
        return new Lease(service.call("transfer",args).getAsJsonObject());
    }
    public String checkpoint(Lease lease) throws IOException {
        requireWholeWorld();
        JsonObject state=service.state();
        if (!lease.owner.equals(state.get("owner").getAsString()) || lease.epoch!=state.get("epoch").getAsLong())
            throw new Conflict("Stale checkpoint writer");
        return state.get("head").getAsString();
    }
    public Map<ChunkKey,Long> revisions(Collection<ChunkKey> keys) throws IOException {
        List<ChunkKey> order=new ArrayList<>(keys);
        JsonObject args=new JsonObject(); args.addProperty("dimension",dimension);
        JsonArray coords=new JsonArray();
        for (ChunkKey key:order) coords.add(JSON.toJsonTree(new int[]{key.x,key.z}));
        args.add("keys",coords);
        JsonArray reply=call("revisions",args).getAsJsonArray();
        if (reply.size()!=order.size()) throw new IOException("Invalid batch revision response");
        Map<ChunkKey,Long> result=new HashMap<>();
        for(int i=0;i<order.size();i++) result.put(order.get(i),reply.get(i).getAsLong());
        return result;
    }

    public static final class RevisionChange {
        public final long revision;
        public final boolean contentChanged, discarded;
        RevisionChange(JsonArray row) {
            revision=row.get(0).getAsLong(); contentChanged=row.get(1).getAsBoolean(); discarded=row.get(2).getAsBoolean();
        }
    }

    /** One snapshot compares every block/biome/payload section and its provenance, across all heights. */
    public Map<ChunkKey,RevisionChange> revisionChanges(Map<ChunkKey,Long> projected) throws IOException {
        List<ChunkKey> order=new ArrayList<>(projected.keySet());
        JsonArray keys=new JsonArray();
        for (ChunkKey key:order) keys.add(JSON.toJsonTree(new long[]{key.x,key.z,projected.get(key)}));
        JsonObject args=new JsonObject(); args.addProperty("dimension",dimension); args.add("keys",keys);
        long before;
        synchronized(cache) { before=generation; }
        JsonArray reply=call("revisionChanges",args).getAsJsonArray();
        if(reply.size()!=order.size()) throw new IOException("Invalid resident revision response");
        Map<ChunkKey,RevisionChange> result=new HashMap<>();
        for(int i=0;i<order.size();i++) result.put(order.get(i),new RevisionChange(reply.get(i).getAsJsonArray()));
        synchronized(cache) {
            if(!scoped() && before==generation) for(Map.Entry<ChunkKey,RevisionChange> pair:result.entrySet())
                known.put(pair.getKey(),pair.getValue().revision);
        }
        return result;
    }
    public long revision(ChunkKey key) throws IOException {
        if (scoped()) return call("revision", at(key)).getAsLong();
        for (;;) {
            long before;
            synchronized(cache) {
                Long value=known.get(key); if(value!=null) return value;
                before=generation;
            }
            long revision=service.call("revision",at(key)).getAsLong();
            synchronized(cache) {
                if(generation==before) { known.put(key,revision); return revision; }
            }
        }
    }
    public void invalidateCachedRevisions() { synchronized(cache) { known.clear(); cache.clear(); bytes=0; generation++; } }
    public void markGenerated(ChunkKey key,Lease lease) throws IOException {
        requireStoreLease(lease);
        JsonObject args=at(key);
        lease.args().entrySet().forEach(field -> args.add(field.getKey(), field.getValue()));
        service.call("mark",args);
    }
    public boolean discarded(ChunkKey key) throws IOException { return call("discarded",at(key)).getAsBoolean(); }

    private Versioned readAuthority(ChunkKey key) throws IOException {
        JsonObject args=at(key); args.addProperty("minSection",minSection); args.addProperty("maxSection",maxSection);
        JsonElement reply=call("read",args);
        if (reply.isJsonNull()) return null;
        Versioned row=JSON.fromJson(reply,Versioned.class);
        row.chunk.validate();
        if (!key.equals(row.chunk.key()) || !dimension.equals(row.chunk.dimension)) throw new IOException("Invalid authority coordinates");
        return row;
    }

    public Versioned read(ChunkKey key) throws IOException {
        if (scoped()) return readAuthority(key);
        Versioned cached; long observed;
        synchronized (cache) { cached=cache.get(key); observed=generation; }
        if (cached!=null && revision(key)==cached.revision) {
            synchronized(cache) { hits++; }
            return new Versioned(cached.revision,cached.chunk.copy());
        }
        Versioned row = WarmTerrain.take(worldId, dimension, minSection, maxSection, key);
        boolean warm = row != null && revision(key) == row.revision;
        if (!warm) {
            row=readAuthority(key);
            if (row == null) return null;
        }
        long size=row.chunk.retainedBytes();
        synchronized(cache) {
            if (warm) hits++; else misses++;
            if(observed!=generation) return row;
            known.put(key,row.revision);
            Versioned old=cache.remove(key); if (old!=null) bytes-=old.chunk.retainedBytes();
            if (size<=CACHE_BYTES) {
                Iterator<Versioned> it=cache.values().iterator();
                while (bytes+size>CACHE_BYTES && it.hasNext()) { bytes-=it.next().chunk.retainedBytes(); it.remove(); }
                cache.put(key,new Versioned(row.revision,row.chunk.copy())); bytes+=size;
            }
        }
        return row;
    }
    public long commit(Lease lease,List<Write> writes) throws IOException {
        return commit(new Commit(lease,writes));
    }

    long commit(Commit commit) throws IOException {
        requireStoreLease(commit.lease);
        try {
            if (commit.arguments==null) {
                if (commit.writes.isEmpty() || commit.writes.size() > (scoped() ? 4 : 128)) throw new IOException("Invalid terrain batch");
                JsonArray batch=new JsonArray();
                for (Write write:commit.writes) {
                    write.chunk.validate();
                    if (!dimension.equals(write.chunk.dimension)) throw new IOException("Capture belongs to a different dimension");
                    JsonObject stage=commit.lease.args(); stage.add("chunk",JSON.toJsonTree(write.chunk));
                    JsonObject entry=new JsonObject(); entry.addProperty("expected",write.expectedRevision);
                    entry.add("stage",service.call("stage",stage)); batch.add(entry);
                }
                commit.arguments=commit.lease.args();
                commit.arguments.add("writes",batch);
            }
            long revision=service.call("commit",commit.arguments,commit.requestId).getAsLong();
            if (scoped()) return revision;
            synchronized(cache) {
                generation++;
                for(Write write:commit.writes) {
                    ChunkKey key=write.chunk.key();
                    known.merge(key,revision,Math::max);
                    Versioned old=cache.remove(key); if(old!=null) bytes-=old.chunk.retainedBytes();
                }
            }
            return revision;
        }
        catch (WorldService.Conflict conflict) { throw new Conflict(conflict.getMessage()); }
    }
    public Map<String,Object> diagnostics() {
        synchronized(cache) {
            Map<String,Object> out=new LinkedHashMap<>(); out.put("decodedCacheHits",hits);
            out.put("decodedCacheMisses",misses); out.put("decodedCacheBytes",bytes); out.put("decodedCacheLimit",CACHE_BYTES);
            return out;
        }
    }
}
