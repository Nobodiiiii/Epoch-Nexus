package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BlockBoxWorldStore;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.box.TerrainOccupancy;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.bridge.WorldAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.*;
import java.util.concurrent.*;

/** Admission at ChunkMap.scheduleChunkLoad, before Minecraft starts the generation pyramid.
 * An occupied native column (including a saved ProtoChunk) is never reinterpreted as a miss.
 * Empty local projections are not a source of terrain. */
public final class TerrainGeneration {
    @Retention(RetentionPolicy.RUNTIME) public @interface Store {}
    private static volatile TerrainGeneration active;
    private final ServerLevel level;
    private final IOWorker worker;
    private final TerrainOccupancy occupancy;
    private final Map<Long,BitSet> admitted=new HashMap<>();
    private volatile Executor queue;
    private volatile LiveMount mount;
    private volatile BlockBoxWorldStore.Session session;
    private volatile LiveMount published;

    private TerrainGeneration(ServerLevel level,IOWorker worker,TerrainOccupancy occupancy,Executor queue) {
        this.level=level;
        this.worker=worker;
        this.occupancy=occupancy;
        this.queue=queue;
    }

    // Called immediately after ChunkStorage.<init>. The save lock is held and
    // no chunk request has escaped this map, even for an initially unmounted save.
    public static void openStorage(ChunkMap map,ServerLevel level,LevelStorageSource.LevelStorageAccess access,Executor queue) {
        if (!Features.SESSION || level.dimension()!=Level.OVERWORLD || level.getServer().isDedicatedServer()) return;
        var index=TerrainOccupancy.scan(access.getDimensionPath(Level.OVERWORLD).resolve("region"));
        var worker=map.chunkScanner() instanceof IOWorker io ? io : null;
        active=new TerrainGeneration(level,worker,index,queue);
    }

    // IOWorker also serves entity and POI data. Only this map's writer can
    // invalidate a disk absence, before its task becomes visible to any reader.
    public static void storing(IOWorker worker,ChunkPos pos) {
        var state=active;
        if (state!=null && worker==state.worker) state.occupancy.occupy(pos.x,pos.z);
    }

    private static synchronized TerrainGeneration open(ServerLevel level) {
        if (active==null || active.level!=level) {
            // A late scan cannot establish what was already admitted in memory.
            NexusLog.ERROR.log("未观测到原生区块存储初始化，不能在打开世界后补建地形索引");
            active=new TerrainGeneration(level,null,null,null);
        }
        return active;
    }

    static void close(ServerLevel level) {
        if (active!=null && active.level==level) active=null;
    }

    static void tick(BlockBoxWorldStore.Session box) {
        var state=active;
        if (state==null || state.level!=box.level() || !ModernGeneration.enabled(box.level())) return;
        var memory=LiveMount.find(box.mainWorld(),box.manifest().zoneId());
        if (box!=state.session || memory!=state.mount) state.bind(box,memory);
        if (memory!=null) {
            if (state.published!=memory) state.publish(box,memory);
            refresh(box,memory.terrain.current());
        }
    }

    private static void refresh(BlockBoxWorldStore.Session box,BlockBoxManifest current) {
        if (current.layoutRevision()>box.manifest().layoutRevision()
                && current.geometryRevision()==box.manifest().geometryRevision()
                && current.bounds().generated()!=box.manifest().bounds().generated()) box.generationLayout(current);
    }

    private static void applyGrant(BlockBoxWorldStore.Session box,LiveMount memory,ChunkPos pos) {
        if (box.manifest().bounds().generated().contains(pos.x,pos.z)) return;
        if (memory!=null && memory.terrain.pending(pos.x,pos.z)) {
            // The exclusive publisher has already committed this column. A
            // native load may consume it before the ordered layout arrives.
            box.generationPublished(pos);
            return;
        }
        var current=memory==null ? box.manifest() : memory.terrain.current();
        if (!current.bounds().generated().contains(pos.x,pos.z)
                || box.waitingForReceipt() && current.geometryRevision()!=box.manifest().geometryRevision()
                || current.layoutRevision()<=box.manifest().layoutRevision())
            throw new IllegalStateException("区块生成归属尚未生效 "+pos);
        box.generationLayout(current);
    }

    private static long region(int x,int z) { return ((long)(x>>5)<<32) | ((z>>5)&0xffffffffL); }
    private static int bit(int x,int z) { return (x&31)+((z&31)<<5); }
    // Disk absence alone cannot disprove an in-flight native generation or an unsaved resident.
    private void remember(ChunkPos pos) { remember(pos.x,pos.z); }
    private void remember(int x,int z) {
        if (occupancy!=null) occupancy.occupy(x,z);
        synchronized (admitted) {
            admitted.computeIfAbsent(region(x,z),ignored->new BitSet(1024)).set(bit(x,z));
        }
    }
    private boolean known(ChunkPos pos) {
        synchronized (admitted) {
            var bits=admitted.get(region(pos.x,pos.z));
            return bits!=null && bits.get(bit(pos.x,pos.z));
        }
    }

    static void unloaded(ServerLevel level,ChunkPos pos) {
        var state=active;
        if (state==null || state.level!=level || (state.session!=null ? !state.session.special() : !ModernGeneration.enabled(level))) return;
        // A projection by itself never reserves new terrain for the lifetime of the world.
        synchronized (state.admitted) {
            long key=region(pos.x,pos.z);
            var bits=state.admitted.get(key);
            if (bits!=null) {
                bits.clear(bit(pos.x,pos.z));
                if (bits.isEmpty()) state.admitted.remove(key);
            }
        }
    }

    private synchronized void bind(BlockBoxWorldStore.Session box,LiveMount memory) {
        if (session==box && mount==memory) return;
        session=box;
        mount=memory;
        published=null;
        // The coordinator records a local main decision before returning it.
        // A reverse probe can arrive before the chunk queue consumes the reply.
        if (memory!=null) {
            memory.terrain.bind(key->probe(box,memory,new ChunkPos(key.x,key.z)),key->remember(key.x,key.z));
            if (level.getServer().isSameThread()) publish(box,memory);
        }
    }

    private synchronized void publish(BlockBoxWorldStore.Session box,LiveMount memory) {
        if (published==memory || occupancy==null || box.inventoryOnly() || session!=box || memory!=mount) return;
        // A moving-space container can be installed after the storage constructor.
        // Read its immutable reservation only from the server thread, before export.
        if (!MovingPlots.excludeReserved(level,occupancy)) return;
        if (worker==null || worker!=level.getChunkSource().chunkMap.chunkScanner()
                || !ZoneTicketManager.hasFence(IOWorker.class,Store.class)) {
            occupancy.disable();
            NexusLog.ERROR.log("原生区块写入队列未绑定，无法证明地形索引完整");
        }
        memory.terrain.occupancy(occupancy);
        published=memory;
    }

    private CompletableFuture<Boolean> probe(BlockBoxWorldStore.Session box,LiveMount memory,ChunkPos pos) {
        // ChunkStorage.read only submits to the native IOWorker. A synchronous peer
        // must not pay a server tick per lookup. Live plot access stays on the chunk queue.
        if (!MovingPlots.enabled()) return storage(box,memory,pos);
        return CompletableFuture.completedFuture(pos).thenComposeAsync(column->{
            checkSession(box,memory);
            return MovingPlots.reserved(level,column) ? CompletableFuture.completedFuture(false)
                : storage(box,memory,column);
        },queue);
    }

    private CompletableFuture<Boolean> storage(BlockBoxWorldStore.Session box,LiveMount memory,ChunkPos pos) {
        checkSession(box,memory);
        if (known(pos)) return CompletableFuture.completedFuture(false);
        return ForgeWorldAdapter.readColumn(level,pos).thenApply(tag->{
            checkSession(box,memory);
            return !known(pos) && (tag.isEmpty() || box.special() && ModernGeneration.pristine(tag.get(),pos));
        });
    }

    private void checkSession(BlockBoxWorldStore.Session box,LiveMount memory) {
        if (active!=this || session!=box || memory!=mount)
            throw new IllegalStateException("地形授权所属世界已关闭");
    }

    // The committed layout can lead local projection refresh while waiting for a cell receipt.
    static boolean guestColumn(ServerLevel level,ChunkPos pos) {
        var state=active;
        if (state==null || state.level!=level) return false;
        var box=BlockBoxWorldStore.session(level);
        if (box==null) {
            var spec=WorldAccess.zoneProjection();
            return spec!=null && ModernGeneration.enabled(level) && spec.bounds.generated().contains(pos.x,pos.z);
        }
        if (!box.special() || box.archived()) return false;
        var memory=state.session==box ? state.mount : null;
        return memory==null ? box.manifest().bounds().generated().contains(pos.x,pos.z)
            : memory.terrain.assigned(pos.x,pos.z);
    }

    static boolean remoteStorage(BlockBoxWorldStore.Session box,int cx,int cz) {
        var state=active;
        var memory=state==null || state.session!=box ? null : state.mount;
        return memory!=null && memory.terrain.remoteStorage(cx,cz);
    }

    /** Used on native generation workers. No traffic or tickets in the write path. */
    public static boolean permits(ServerLevel level,int x,int y,int z) {
        var state=active;
        if (state==null || level!=state.level) return true;
        var box=state.session;
        if (box==null || box.archived()) return true;
        var memory=state.mount;
        if (memory!=null && memory.terrain.pending(x>>4,z>>4)) return box.special();
        if (box.storageColumn(memory,x>>4,z>>4)) return false;
        var manifest=memory==null ? box.manifest() : memory.terrain.current();
        var shape=manifest.bounds();
        return box.special()==shape.ownsBlock(x,y,z);
    }

    static CompletableFuture<Optional<CompoundTag>> loading(CompletableFuture<Optional<CompoundTag>> read,
            ServerLevel level,ChunkPos pos,Executor executor) {
        if (!Features.SESSION || level.dimension()!=Level.OVERWORLD || level.getServer().isDedicatedServer()) return null;
        var state=active;
        if (state==null || state.level!=level) state=open(level);
        state.queue=executor;
        var box=BlockBoxWorldStore.session(level);
        if (box==null) {
            boolean guest=ModernGeneration.enabled(level);
            var opening=guest ? WorldAccess.zoneProjection().bounds :
                ZoneNativeStorage.opening(level.getServer().getWorldPath(LevelResource.ROOT));
            if (opening==null) {
                state.remember(pos);
                return null;
            }
            var target=state;
            // The mount can attach while this opening read is still in flight.
            boolean allocated=opening.generated().contains(pos.x,pos.z);
            if (!allocated) target.remember(pos);
            return read.thenApply(tag->{
                if (existing(tag,guest,allocated,pos,false)) return tag;
                return target.result(pos,tag,guest,allocated);
            });
        }
        if (box.archived() || !ModernGeneration.enabled(level)) {
            state.remember(pos);
            return null;
        }
        var memory=LiveMount.find(box.mainWorld(),box.manifest().zoneId());
        if (box.inventoryOnly() && !box.storageColumn(memory,pos.x,pos.z)) {
            state.remember(pos);
            return null;
        }
        if (box!=state.session || memory!=state.mount) state.bind(box,memory);
        var target=state;
        return read.thenComposeAsync(tag->target.admit(box,memory,pos,tag),executor)
            .handle((tag,error)->{
                if (error!=null) throw new StreamingWorld.LoadFailure(new IOException("区块 "+pos+" 生成授权失败",error));
                return tag;
            });
    }

    private CompletableFuture<Optional<CompoundTag>> admit(BlockBoxWorldStore.Session box,LiveMount memory,
                                                          ChunkPos pos,Optional<CompoundTag> tag) {
        boolean guest=box.special();
        if (MovingPlots.reserved(level,pos) || pos.x < -ChunkKey.LIMIT || pos.z < -ChunkKey.LIMIT
                || pos.x>=ChunkKey.LIMIT || pos.z>=ChunkKey.LIMIT) {
            if (tag.isEmpty()) remember(pos);
            return CompletableFuture.completedFuture(guest && tag.isEmpty() ? ModernGeneration.carrier(level,pos) : tag);
        }
        boolean allocated=memory==null ? box.manifest().bounds().generated().contains(pos.x,pos.z)
            : memory.terrain.assigned(pos.x,pos.z);
        if (allocated) applyGrant(box,memory,pos);
        else if (box.storageColumn(memory,pos.x,pos.z)) {
            // Preserve existing native storage. Only an actual miss needs a
            // full empty carrier instead of the overworld generation pyramid.
            if (!existing(tag,guest,false,pos,false)) remember(pos);
            return CompletableFuture.completedFuture(tag.isEmpty() ? ModernGeneration.carrier(level,pos) : tag);
        }
        // The selected owner can change between the native read and admission.
        // Even a local main miss must be ordered with that change.
        // Migration can load carriers before activation. It must not retire
        // the shared index that this same connection will use when active.
        boolean offline=memory!=null && (!memory.online() || WorldAccess.closing());
        boolean selecting=!allocated && memory!=null && !offline
            && memory.terrain.current().state()==BlockBoxManifest.State.ACTIVE;
        if (existing(tag,guest,allocated,pos,selecting)) {
            if (guest && !allocated) remember(pos);
            return CompletableFuture.completedFuture(tag);
        }
        if (offline && !allocated) {
            allocated=memory.terrain.offline(pos.x,pos.z);
            if (allocated) applyGrant(box,memory,pos);
        }
        if (!selecting || known(pos)) {
            if (!allocated) remember(pos);
            return CompletableFuture.completedFuture(result(pos,tag,guest,allocated));
        }
        checkSession(box,memory);
        long start=TerrainMetrics.start();
        var decision=memory.terrain.request(new ChunkKey(pos.x,pos.z));
        // An immediate decision already runs on the native chunk queue.
        if (decision.isDone()) return CompletableFuture.completedFuture(
            confirmed(box,memory,pos,tag,decision.join(),start));
        return decision.thenApplyAsync(peer->confirmed(box,memory,pos,tag,peer,start),queue);
    }

    private Optional<CompoundTag> confirmed(BlockBoxWorldStore.Session box,LiveMount memory,ChunkPos pos,
                                           Optional<CompoundTag> tag,boolean peer,long start) {
        checkSession(box,memory);
        if (memory.terrain.assigned(pos.x,pos.z)!=peer)
            throw new IllegalStateException("新地形归属回执已过期");
        if (peer) applyGrant(box,memory,pos);
        else if (tag.isEmpty() && box.storageColumn(memory,pos.x,pos.z)) return ModernGeneration.carrier(level,pos);
        var input=result(pos,tag,box.special(),peer);
        // This is the input to the native decoder. Dependency columns may
        // never reach FULL and ChunkEvent.Load itself precedes that future.
        if (box.special()==peer) TerrainMetrics.finish("generationToDecode",start);
        return input;
    }

    private static boolean existing(Optional<CompoundTag> read,boolean guest,boolean allocated,ChunkPos pos,boolean selecting) {
        if (read.isEmpty()) return false;
        var tag=read.get();
        // The native Optional.filter would otherwise turn malformed data into a generation request.
        if (!tag.contains("Status",net.minecraft.nbt.Tag.TAG_STRING))
            throw new StreamingWorld.LoadFailure(new IOException("原生区块缺少生成状态 "+pos));
        if (guest && (allocated || selecting) && ModernGeneration.carrier(tag)) {
            if (ModernGeneration.pristine(tag,pos)) return false;
            if (allocated) throw new StreamingWorld.LoadFailure(new IOException("已授权列的承载数据已变化，拒绝覆盖 "+pos));
        }
        if (guest!=allocated && !ForgeWorldAdapter.FULL_STATUS.equals(tag.getString("Status")))
            throw new StreamingWorld.LoadFailure(new IOException("异属未完成列含原生数据，不能重新生成 "+pos));
        return true;
    }

    private Optional<CompoundTag> result(ChunkPos pos,Optional<CompoundTag> tag,boolean guest,boolean allocated) {
        if (guest && allocated && occupancy!=null) occupancy.occupy(pos.x,pos.z);
        if (guest==allocated) return guest ? tag.map(ModernGeneration::start) : tag;
        return tag.isPresent() && ForgeWorldAdapter.FULL_STATUS.equals(tag.get().getString("Status"))
            ? tag : ModernGeneration.carrier(level,pos);
    }
}
