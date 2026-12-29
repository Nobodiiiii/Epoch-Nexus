package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.NexusLog;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.runtime.LoopbackHub;
import com.nobodiiiii.nexus.runtime.MountChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static com.nobodiiiii.nexus.box.MountRecords.Slot.*;
import static com.nobodiiiii.nexus.box.TerrainMemory.*;
import static com.nobodiiiii.nexus.runtime.MountChannel.Op.GENERATION_TURN;

/**
 * The save coordinator alone changes the turn. Both native requesters can
 * register a verified miss for that same owner in the single anonymous log.
 * Switching owners seals this log before draining it. No game
 * callback or RPC runs in a shared-memory transaction.
 *
 * All methods except pending() and the client half of connect() are called
 * under the local mount directory monitor. The shared gate also carries the
 * minimum directory version needed to consider a local decision.
 */
final class TerrainTurn {
    static volatile TerrainMemory binding;
    static final int MAX=16384;
    private static final byte READY=1, PUBLISH=2;
    private final LiveMount mount;
    private final boolean peer;
    private final Set<ChunkKey> early=ConcurrentHashMap.newKeySet();
    private TerrainOccupancy index;
    private TerrainMemory api;
    private MountChannel channel;
    private long id;
    private long gate;
    private long earlyGeometry;
    private boolean localReady,remoteReady,notified;
    private int handoffs;
    private ByteBuffer queue;
    private final Set<ChunkKey> received=new LinkedHashSet<>();

    TerrainTurn(LiveMount mount,boolean peer) { this.mount=mount; this.peer=peer; }

    void attach(MountChannel link,LoopbackHub.Peer identity) {
        channel=link;
        api=binding;
        if (peer) return;
        link.bind(GENERATION_TURN,packet->{
            synchronized (mount.records) {
                if (channel!=link || link!=mount.records.channel()) throw new IOException("过期的地形生成通道");
                if (packet.length==1 && id>0) {
                    if (packet[0]==READY) remoteReady=true;
                    else if (packet[0]!=PUBLISH) throw new IOException("无效的地形索引通知");
                    service();
                    return new byte[0];
                }
                if (packet.length!=8 || id!=0) throw new IOException("无效的地形索引请求");
                long created=ByteBuffer.wrap(packet).getLong();
                if (api==null || identity==null || !identity.matchesGpu(identity.pid(),created))
                    return new byte[0];
                long opened=api.open();
                if (opened<=OPEN_FAILED) return new byte[0];
                byte[] offer=api.share(opened,identity.pid(),created);
                if (offer==null) { api.close(opened); return new byte[0]; }
                id=opened;
                queue=ByteBuffer.allocateDirect(MAX*8).order(ByteOrder.LITTLE_ENDIAN);
                return offer;
            }
        });
    }

    // An optional handshake on the already authenticated mount, before the
    // guest opens its world. Neither side can claim until BOTH indexes exist.
    void connect(MountChannel link) throws IOException {
        var backend=api;
        if (backend!=null) {
            byte[] offer=link.ask(GENERATION_TURN,ByteBuffer.allocate(8).putLong(backend.created()).array(),5000);
            if (offer.length!=0) {
                long joined=backend.join(offer);
                if (joined>OPEN_FAILED) {
                    synchronized (mount.records) {
                        if (channel!=link || !link.open()) {
                            backend.close(joined);
                            throw new IOException("地形生成挂载在初始化期间关闭");
                        }
                        id=joined;
                    }
                    return;
                }
            }
        }
        NexusLog.WARNING.log("未建立匿名地形索引，使用原生逐列核验");
    }

    void occupancy(TerrainOccupancy next) {
        if (next==index) return;
        if (index!=null && id!=0) {
            api.apply(id,DISABLE,0,0,0,null);
            index.detach(id);
            localReady=false;
        }
        index=next;
    }

    boolean mapped() { return id!=0; }
    void disable() {
        if (id!=0) api.apply(id,DISABLE,0,0,0,null);
    }
    boolean pending(int x,int z) {
        return !early.isEmpty() && x>=-ChunkKey.LIMIT && z>=-ChunkKey.LIMIT
            && x<ChunkKey.LIMIT && z<ChunkKey.LIMIT && early.contains(new ChunkKey(x,z));
    }
    void occupy(ChunkKey key) { if (index!=null) index.occupy(key.x,key.z); }
    void confirmed(Collection<ChunkKey> keys) { early.removeAll(keys); }
    void reconcile(BlockBoxManifest image) {
        if (!peer || early.isEmpty()) return;
        if (image.geometryRevision()!=earlyGeometry) early.clear();
        else early.removeIf(key->image.bounds().generated().contains(key.x,key.z));
    }

    void service() throws IOException {
        if (id==0) return;
        if (channel==null || !channel.open()) { retire(); return; }
        if (!localReady && index!=null) {
            long start=TerrainMetrics.start();
            if (!index.publish(api,id)) {
                api.apply(id,DISABLE,0,0,0,null);
                NexusLog.WARNING.log("地形占用索引不足，未证明的列保留原生检查");
                index.detach(id);
                index=null;
                return;
            }
            localReady=true;
            TerrainMetrics.finish("generationIndexPublished",start);
            if (peer) channel.publish(GENERATION_TURN,new byte[]{READY});
        }
        if (peer) {
            if (!early.isEmpty() && !notified && channel.generationWritable()) {
                notified=true;
                channel.publish(GENERATION_TURN,new byte[]{PUBLISH});
            }
            return;
        }
        if (gate>1 && (gate&1)==0 && channel.generationWritable()) drain();
        if (gate!=0 && api.apply(id,OWNER,0,0,0,null)==0) {
            seal();
            remoteReady=false;
            NexusLog.WARNING.log("共享地形索引已失效，继续原生逐列核验");
        }
        resume();
    }

    private void resume() throws IOException {
        if (peer || id==0 || !localReady || !remoteReady || gate!=0 || handoffs!=0 || !channel.open()
                || mount.saving() || mount.generationReserved() || !mount.layoutCurrent()
                || mount.records.has(LOAN) || mount.records.has(PEER_DROPS) || mount.records.has(HOST_DROPS)
                || mount.snapshot().state()!=BlockBoxManifest.State.ACTIVE) return;
        long token=((mount.records.version(LAYOUT)+1)<<1) | (mount.choosePeer() ? 0 : 1);
        if (api.apply(id,SELECT,0,0,token,null)==1) gate=token;
        else {
            remoteReady=false;
            NexusLog.WARNING.log("共享地形索引已失效，继续原生逐列核验");
        }
    }

    /** Null means unknown, not main-owned. Never infer a miss from a timeout. */
    Boolean decide(ChunkKey key,boolean protectedColumn) throws IOException {
        if (id==0 || !localReady || !channel.open() || !mount.layoutCurrent()) return null;
        long token=peer ? api.apply(id,OWNER,0,0,0,null) : gate;
        if (token<=0 || (token>>>1)>mount.records.version(LAYOUT)+1) return null;
        if ((token&1)!=0) {
            if (peer && api.apply(id,CARRIER,key.x,key.z,token,null)==1) return false;
            return null;
        }
        if (protectedColumn) return null;
        long start=TerrainMetrics.start();
        long result=api.apply(id,CLAIM,key.x,key.z,token,null);
        if (result!=1 && result!=2) return null;
        earlyGeometry=mount.snapshot().geometryRevision();
        early.add(key);
        notified=false;
        TerrainMetrics.finish(result==1 ? "generationLocalClaim" : "generationJoined",start);
        return true;
    }

    // A directory update can overtake a prepared player ticket. Finish
    // earlier appends before selecting it and keep service() from reopening
    // the gate mid-transfer. No monitor spans the native player calls.
    AutoCloseable handoff() throws IOException {
        synchronized (mount.records) {
            seal();
            ++handoffs;
        }
        return ()->{ synchronized (mount.records) { --handoffs; } };
    }

    void seal() throws IOException {
        if (peer || id==0) return;
        if (gate!=0) {
            if (api.apply(id,SELECT,0,0,0,null)!=1) throw new IOException("不能封闭原生生成权");
            gate=0;
        }
        drain();
    }

    void drain() throws IOException {
        if (id==0 || peer) return;
        // Keep a failed prefix in memory. Never consume it twice or allow a
        // replacement lease to overtake a previously successful local claim.
        long n=api.apply(id,DRAIN,0,0,MAX,queue);
        if (n<0 || n>MAX) throw new IOException("共享地形登记序列不可读");
        if (n==0 && received.isEmpty()) return;
        queue.clear();
        for (int i=0;i<n;i++) received.add(new ChunkKey(queue.getInt(),queue.getInt()));
        var assigned=mount.snapshot().bounds().generated();
        early.removeIf(k->assigned.contains(k.x,k.z));
        received.removeIf(k->assigned.contains(k.x,k.z));
        if (!received.isEmpty()) {
            long start=TerrainMetrics.start();
            mount.acceptGenerated(new ArrayList<>(received));
            TerrainMetrics.finish("generationAppend",start);
        }
        confirmed(received);
        received.clear();
    }

    void retire() throws IOException {
        if (id!=0) {
            seal();
            if (index!=null) index.detach(id);
            api.close(id);
        }
        channel=null;
        id=gate=0;
        queue=null;
        localReady=remoteReady=notified=false;
    }
}
