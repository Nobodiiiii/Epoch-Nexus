package com.nobodiiiii.nexus.bridge;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;

/** World-scoped membership and shared ownership transitions, independent of process identity. */
public final class WorldSession implements AutoCloseable {
    private final Path authority;
    private final String instance;
    private final FileChannel projection;
    private FileChannel writer;
    private static WorldSession active;

    private WorldSession(Path authority,String instance,FileChannel projection,FileChannel writer) {
        this.authority=authority; this.instance=instance; this.projection=projection; this.writer=writer;
    }

    private static Path reservedRoot;
    private static WorldSession reserved;
    static synchronized void reserveZone(Path authority, ZoneMountSpec projection) throws IOException {
        if (reserved != null || active != null) throw new IOException("时区原生投影已经打开或正在打开");
        Path root = AutoRuntime.managed() ? authority.toAbsolutePath().normalize() : authority.toRealPath();
        Path marker = projection.save.resolve("nexus/zone-native.lock");
        if (!marker.getParent().toRealPath().equals(marker.getParent()) || Files.isSymbolicLink(marker))
            throw new IOException("时区原生锁路径无效");
        reserved = new WorldSession(root, projection.instance, acquire(marker), null);
        reservedRoot = root;
    }

    static synchronized void releaseReservation() throws IOException {
        var pending = reserved;
        reserved = null;
        reservedRoot = null;
        if (pending != null) pending.close();
    }

    public static synchronized WorldSession open(Path authority, String instance, boolean joining) throws IOException {
        WorldAccess.requireNative();
        if (active!=null) throw new IOException("Another native projection is still open");
        if (reserved != null) {
            if (!authority.toAbsolutePath().normalize().equals(reservedRoot))
                throw new IOException("Native world differs from its reserved world");
            WorldSession session = reserved;
            reserved = null;
            reservedRoot = null;
            return active=session;
        }
        return active=ordinary(authority,instance);
    }

    private static WorldSession ordinary(Path authority,String instance) throws IOException {
        if (instance == null || !instance.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IOException("Invalid world session instance");
        Files.createDirectories(authority);
        Path root=authority.toRealPath();
        return new WorldSession(root,instance,null,acquire(root.resolve("active-world.lock")));
    }

    private static FileChannel acquire(Path lockFile) throws IOException {
        FileChannel channel=FileChannel.open(lockFile,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        try {
            FileLock lock=tryLock(channel);
            if (lock==null) throw new IOException("Another version still has its native world open");
            return channel;
        } catch (IOException | RuntimeException failure) { channel.close(); throw failure; }
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try { return channel.tryLock(); } catch (OverlappingFileLockException busy) { return null; }
    }

    public static final class Startup {
        public final Path restart;
        public final ChunkStore.Lease writer;
        private Startup(Path restart, ChunkStore.Lease writer) { this.restart = restart; this.writer = writer; }
    }
    /** Must be called while the opening instance holds this world's exclusive membership. */
    public Startup initialize(WorldBinding binding, ChunkStore store, SavedWorld.Publisher saves, String instance, boolean joining) throws IOException {
        if(projection!=null && writer==null) return new Startup(null,null);
        if (com.nobodiiiii.nexus.zone.ZoneProtocol.MAIN.equals(store.scopeId())) {
            ChunkStore.Lease scoped = store.lease();
            if (joining || !instance.equals(scoped.owner)) throw new IOException("只有登记的主区实例可以重开时区世界");
            // The previous coordinator cannot still hold active-world.lock. Fence its guest
            // before installing the main writer so a resident peer must explicitly remount.
            if (writer == null) throw new IOException("重开时区世界需要独占主区所有权");
            var service = WorldService.open(authority, binding.worldId);
            for (var entry : service.zoneCatalogForMount().getAsJsonArray("zones")) {
                var zone = entry.getAsJsonObject();
                String state = zone.get("state").getAsString();
                if (state.equals("ACTIVE") || state.equals("UNLOCKING")) {
                    service.callZoneAsWriter(instance, "zoneDegrade", com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf(
                        "zoneId", zone.get("zoneId"), "scopeEpoch", zone.get("scopeEpoch")), java.util.UUID.randomUUID());
                    return new Startup(null, store.lease());
                }
            }
            return new Startup(null, scoped);
        }
        Path saved = SavedWorld.latest(binding);
        ChunkStore.Lease previous=store.lease();
        if (joining) throw new IOException("A managed child must open a registered chunk zone");
        previous = store.transfer(previous.epoch, instance);
        if (saved!=null) { saves.restore(saved,binding,store,previous); return new Startup(saved,null); }
        return new Startup(null,previous);
    }

    public static void requireWriter(ChunkStore store, ChunkStore.Lease writer, String instance) throws IOException {
        store.requireStoreLease(writer);
        ChunkStore.Lease owner = store.lease();
        if (!owner.sameGrant(writer) || !owner.owner.equals(instance))
            throw new IOException("Writer lease was revoked");
    }
    /** Native adapters prepare and light terrain after this check, before committing ownership. */
    public static long prepareResume(ChunkStore store, ChunkStore.Lease writer, StreamCheckpoint imported, String instance) throws IOException {
        long expected = imported != null ? imported.sourceEpoch : writer == null ? -1 : writer.epoch;
        String previous = imported != null ? imported.sourceInstance : instance;
        ChunkStore.Lease owner = store.lease();
        if (owner.epoch != expected || !owner.owner.equals(previous)) throw new IOException("Handoff ownership changed; refusing a second writer");
        return expected;
    }
    public static ChunkStore.Lease commitResume(ChunkStore store, long expected, String instance) throws IOException {
        ChunkStore.Lease owner=store.lease();
        if (owner.epoch!=expected || !instance.equals(owner.owner)) throw new IOException("Instance does not own the mounted save");
        return owner;
    }
    public void close(SavedWorld.Publisher saves, AuthorityReads reads) throws IOException {
        reads.close();
        try { saves.close(); } finally { close(); }
    }

    @Override public void close() throws IOException {
        synchronized(WorldSession.class) {
            try { if(writer!=null) writer.close(); }
            finally {
                writer=null;
                try { if(projection!=null) projection.close(); }
                finally { if(active==this) active=null; }
            }
        }
    }
}
