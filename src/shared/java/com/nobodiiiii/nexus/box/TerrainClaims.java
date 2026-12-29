package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.runtime.MountChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Both native loaders submit actual, locally verified misses here. Admission
 * is ordered either by the shared turn or by the coordinator's strict path.
 * A reverse probe never adds a ticket or starts a native load.
 *
 * The stream carries individual receipts. Batching changes only the framing;
 * neither a slow storage read nor an unrelated save RPC owns a generation lane.
 */
public final class TerrainClaims implements AutoCloseable {
    static final int BATCH=512;
    private static final int WINDOW=2*BATCH;
    private static final byte ASK=1, REPLY=2, CONSULT=3, RESERVATION=4, MAIN=0, GUEST=1, FAILED=2;
    private final LiveMount mount;
    final TerrainTurn turn;
    private final boolean peer;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(task->{
        var thread=new Thread(task,"Nexus terrain admission");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Function<ChunkKey,CompletableFuture<Boolean>> probe;
    private Consumer<ChunkKey> started;
    private final Map<ChunkKey,Request> pending=new HashMap<>();
    private final ArrayDeque<Request> outbound=new ArrayDeque<>(), ready=new ArrayDeque<>();
    private final Map<Long,Request> sent=new HashMap<>();
    private final ArrayDeque<Receipt> replies=new ArrayDeque<>();
    private final ArrayDeque<Request> awaitingLayout=new ArrayDeque<>();
    private ExecutorService layoutReader;
    private final Map<Long,BitSet> main=new HashMap<>();
    private MountChannel connection;
    private volatile TerrainOccupancy.Reservation guestStorage;
    private boolean consult;
    private long sequence;
    private boolean scheduled, watching, closed;

    private record Receipt(long id,byte result) {}
    private static final class Request {
        final ChunkKey key;
        final MountChannel channel;
        final CompletableFuture<Boolean> answer=new CompletableFuture<>();
        final long expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        long id;
        boolean local, remote, synchronous, ready;
        Request(ChunkKey key,MountChannel channel) { this.key=key; this.channel=channel; }
    }

    TerrainClaims(LiveMount mount,boolean peer) {
        this.mount=mount; this.peer=peer;
        turn=new TerrainTurn(mount,peer);
    }

    public void occupancy(TerrainOccupancy index) {
        synchronized (mount.records) {
            if (closed) return;
            if (peer) {
                guestStorage=index.reservation();
                publishReservation();
            }
            turn.occupancy(index);
            for (var key:pending.keySet()) turn.occupy(key);
        }
    }

    // MAIN also covers coordinates excluded from guest terrain generation.
    // The main loader needs the actual grid before the first cell can be claimed,
    // including when the optional shared occupancy index is unavailable.
    private void publishReservation() {
        var grid=guestStorage;
        if (connection!=null && grid!=null)
            connection.publish(MountChannel.Op.GENERATE,ByteBuffer.allocate(17).put(RESERVATION)
                .putInt(grid.left()).putInt(grid.top()).putInt(grid.right()).putInt(grid.bottom()).array());
    }

    public boolean remoteStorage(int x,int z) {
        var grid=guestStorage;
        return !peer && grid!=null && grid.contains(x,z);
    }
    public boolean pending(int x,int z) { return turn.pending(x,z); }
    public boolean assigned(int x,int z) {
        return pending(x,z) || current().bounds().generated().contains(x,z);
    }
    // The connection can close after an initial layout lookup. Seal and
    // recheck at the actual offline admission, including during server stop.
    public boolean offline(int x,int z) {
        synchronized (mount.records) {
            pause();
            if (assigned(x,z)) return true;
            if (x>=-ChunkKey.LIMIT && z>=-ChunkKey.LIMIT && x<ChunkKey.LIMIT && z<ChunkKey.LIMIT) {
                var key=new ChunkKey(x,z);
                if (peer) turn.disable();
                markLocal(key);
            }
            return false;
        }
    }
    void service() {
        synchronized (mount.records) {
            if (closed) return;
            try { turn.service(); }
            catch (IOException failed) { throw new IllegalStateException("地形生成登记同步失败",failed); }
        }
    }
    void pause() {
        try { turn.seal(); }
        catch (IOException failed) { throw new IllegalStateException("未能结清已生效的地形生成权",failed); }
    }

    // The consumer marks only the local admission bitmap. It must never invoke
    // Minecraft or wait for a server task while the directory is locked.
    public void bind(Function<ChunkKey,CompletableFuture<Boolean>> probe,Consumer<ChunkKey> started) {
        synchronized (mount.records) {
            this.started=started;
            this.probe=probe;
        }
    }
    public BlockBoxManifest current() { return mount.snapshot(); }
    public AutoCloseable handoff() throws IOException { return turn.handoff(); }

    // New connections always start in main mode. Before the first possible
    // guest grant, order the consultation fence ahead of all reverse probes.
    // It never grants a column, even if the player changes sides.
    void enable(MountChannel link) throws IOException {
        if (consult) return;
        link.publish(MountChannel.Op.GENERATE,new byte[]{CONSULT});
        if (!link.open()) throw new IOException("地形授权通道已断开");
        consult=true;
    }

    // A validated directory append is itself the authoritative receipt. In
    // particular it can arrive before our local request leaves the queue.
    void granted(List<ChunkKey> columns) {
        turn.confirmed(columns);
        for (var key:columns) {
            var item=pending.get(key);
            if (item!=null) checked(item,true,null);
        }
        wake();
    }

    private static long region(ChunkKey k) { return ((long)(k.x>>5)<<32) | ((k.z>>5)&0xffffffffL); }
    private static int bit(ChunkKey k) { return (k.z&31)*32+(k.x&31); }
    private void markLocal(ChunkKey k) {
        turn.occupy(k);
        if (!peer) main.computeIfAbsent(region(k),r->new BitSet(1024)).set(bit(k));
        started.accept(k);
    }

    private boolean protectedColumn(ChunkKey k) {
        var m=current();
        var known=main.get(region(k));
        if (known!=null && known.get(bit(k)) || m.bounds().ownsColumn(k.x,k.z)
                || m.bounds().spatial().projects(k.x,k.z)) return true;
        for (var section:m.aligned().sections()) if (section.x()==k.x && section.z()==k.z) return true;
        return false;
    }

    void attach(MountChannel link) {
        // A reconnect retains only committed columns and real local starts.
        abandon("地形挂载已替换");
        connection=link;
        consult=false;
        if (!peer) guestStorage=null;
        link.bind(MountChannel.Op.GENERATE,packet->{
            if (peer && packet.length==1 && packet[0]==CONSULT) {
                synchronized (mount.records) {
                    if (closed || link!=mount.records.channel()) throw new IOException("地形授权会话已替换");
                    consult=true;
                }
                return new byte[0];
            }
            if (packet.length<2) throw new IOException("空地形授权消息");
            var in=ByteBuffer.wrap(packet);
            int kind=in.get();
            if (!peer && kind==RESERVATION && in.remaining()==16) {
                int left=in.getInt(),top=in.getInt(),right=in.getInt(),bottom=in.getInt();
                if (left < -ChunkKey.LIMIT || top < -ChunkKey.LIMIT || right>ChunkKey.LIMIT
                        || bottom>ChunkKey.LIMIT || left>=right || top>=bottom)
                    throw new IOException("无效的移动空间保留范围");
                synchronized (mount.records) {
                    if (closed || link!=mount.records.channel()) throw new IOException("过期的移动空间保留范围");
                    guestStorage=new TerrainOccupancy.Reservation(left,top,right,bottom);
                }
                return new byte[0];
            }
            int width=kind==ASK ? 16 : kind==REPLY ? 9 : 0;
            if (width==0 || in.remaining()%width!=0 || in.remaining()>BATCH*width)
                throw new IOException("无效地形授权消息");
            synchronized (mount.records) {
                if (closed || link!=mount.records.channel()) throw new IOException("过期的地形授权消息");
                while (in.hasRemaining()) {
                    long id=in.getLong();
                    if (id<=0) throw new IOException("无效地形请求序号");
                    if (kind==REPLY) {
                        byte value=in.get();
                        if (value<MAIN || value>FAILED) throw new IOException("无效生成回执");
                        var item=sent.remove(id);
                        if (item!=null) checked(item,value==GUEST,value==FAILED
                            ? new IOException("对端原生区块检查失败 "+item.key) : null);
                    } else {
                        int x=in.getInt(), z=in.getInt();
                        if (x < -ChunkKey.LIMIT || z < -ChunkKey.LIMIT || x>=ChunkKey.LIMIT || z>=ChunkKey.LIMIT)
                            throw new IOException("无效生成列");
                        var key=new ChunkKey(x,z);
                        worker.execute(()->receive(link,id,key));
                    }
                }
                wake();
            }
            return new byte[0];
        });
        if (peer) publishReservation();
    }

    private void receive(MountChannel link,long id,ChunkKey key) {
        CompletableFuture<Boolean> result;
        if (peer) {
            synchronized (mount.records) {
                if (closed || link!=connection || !link.open()) return;
                // An actual pending admission has already validated storage,
                // carrier provenance and reserved space on the native thread.
                result=pending.containsKey(key) ? CompletableFuture.completedFuture(true) : null;
            }
            if (result==null) result=inspect(key);
        } else {
            result=request(key,link,GameVersion.supports(current().targetVersion(),GameVersion.Feature.SYNC_TERRAIN));
        }
        result.whenComplete((ok,error)->{
            synchronized (mount.records) {
                if (closed || link!=connection || !link.open()) return;
                replies.addLast(new Receipt(id,error!=null ? FAILED : Boolean.TRUE.equals(ok) ? GUEST : MAIN));
                wake();
            }
        });
    }

    private CompletableFuture<Boolean> inspect(ChunkKey key) {
        long start=TerrainMetrics.start();
        try {
            var check=probe;
            if (check==null) return CompletableFuture.failedFuture(new IOException("尚未绑定原生区块读取"));
            return check.apply(key).whenComplete((ok,error)->TerrainMetrics.finish("generationProbe",start));
        } catch (RuntimeException failed) { return CompletableFuture.failedFuture(failed); }
    }

    public CompletableFuture<Boolean> request(ChunkKey key) { return admit(key,false); }

    private CompletableFuture<Boolean> admit(ChunkKey key,boolean synchronous) {
        long start=TerrainMetrics.start();
        var result=request(key,null,synchronous);
        if (start!=0) {
            boolean immediate=result.isDone();
            result.whenComplete((ok,error)->{
                TerrainMetrics.finish(error==null ? "generationAdmission" : "generationFailed",start);
                if (error==null && immediate) TerrainMetrics.finish("generationImmediate",start);
            });
        }
        return result;
    }

    /** A synchronous native generator supplies one actual missing column at a time. */
    public boolean synchronous(ChunkKey key,BoxProjection projection) {
        var answer=admit(key,true);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(16);
        try {
            for (;;) {
                try { return answer.get(20,TimeUnit.MILLISECONDS); }
                catch (TimeoutException waiting) {
                    if (System.nanoTime()>=until) throw waiting;
                    // Allow normal save receipts without a nested world tick.
                    if (mount.savePending() && !mount.closingSavePending() && !mount.save.writing())
                        projection.checkpoint();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待地形授权被中断 "+key,interrupted);
        } catch (ExecutionException | TimeoutException | IOException failed) {
            throw new IllegalStateException("原生区块生成授权失败 "+key,failed);
        } finally {
            if (!answer.isDone()) synchronized (mount.records) {
                var item=pending.get(key);
                if (item!=null && item.answer==answer) finish(item,false,new IOException("同步生成请求已撤销"));
            }
        }
    }

    private CompletableFuture<Boolean> request(ChunkKey key,MountChannel source,boolean synchronous) {
        Request work;
        synchronized (mount.records) {
            try {
                if (closed || current()==null) throw new IOException("地形挂载已关闭");
                var channel=mount.records.channel();
                if (source!=null && channel!=source) throw new IOException("地形生成请求来自过期会话");
                // A strict remote reply must follow its directory append.
                if (source!=null) turn.drain();
                if (assigned(key.x,key.z)) return CompletableFuture.completedFuture(true);
                if (peer && !consult && !turn.mapped() && mount.layoutCurrent()) {
                    // No guest assignment can arrive before CONSULT. Stamp this
                    // actual carrier under the same lock used by that fence.
                    markLocal(key);
                    return CompletableFuture.completedFuture(false);
                }
                boolean local=source==null;
                var prior=pending.get(key);
                if (prior!=null) {
                    prior.local|=local;
                    prior.remote|=!local;
                    prior.synchronous|=synchronous;
                    if (prior.local && prior.remote) checked(prior,true,null);
                    return prior.answer;
                }
                if (local) {
                    var result=turn.decide(key,protectedColumn(key));
                    if (result!=null) {
                        if (!result) markLocal(key);
                        return CompletableFuture.completedFuture(result);
                    }
                    // A slow probe must exclude a concurrent fast claim of
                    // this column before draining earlier successful appends.
                    // This is not a decision or a native start.
                    turn.occupy(key);
                }
                if (local && !peer) {
                    // The occupied bit may belong to an append the guest
                    // published just before our lookup. Observe it first.
                    turn.drain();
                    if (assigned(key.x,key.z)) return CompletableFuture.completedFuture(true);
                }
                if (!peer && (current().state()!=BlockBoxManifest.State.ACTIVE || !mount.choosePeer() || protectedColumn(key))) {
                    // A guest-only miss can create a carrier but does not reserve
                    // this column as native terrain on the coordinator.
                    if (local) markLocal(key);
                    return CompletableFuture.completedFuture(false);
                }
                work=new Request(key,channel);
                work.local=local;
                work.remote=!local;
                work.synchronous=synchronous;
                pending.put(key,work);
                if (!watching) {
                    watching=true;
                    worker.schedule(this::expire,100,TimeUnit.MILLISECONDS);
                }
                if (local) {
                    outbound.addLast(work);
                    wake();
                    return work.answer;
                }
            } catch (IOException failed) { return CompletableFuture.failedFuture(failed); }
        }
        inspect(key).whenComplete((ok,error)->{
            synchronized (mount.records) { checked(work,Boolean.TRUE.equals(ok),error); }
        });
        return work.answer;
    }

    // Only the first completed proof for an admission can put it on the commit
    // queue. Never cache a negative storage observation across admissions.
    private void checked(Request item,boolean ok,Throwable error) {
        if (pending.get(item.key)!=item || item.ready) return;
        if (error==null && (!item.channel.open() || System.nanoTime()>=item.expires))
            error=new IOException("地形授权已超时或断开 "+item.key);
        if (error==null && !peer && ok) {
            item.ready=true;
            ready.addLast(item);
            wake();
            return;
        }
        if (error==null && peer && ok!=current().bounds().generated().contains(item.key.x,item.key.z)) {
            // A full (non-delta) edit can advance INDEX without supplying the
            // image. Never grant from a reply alone, or block the socket reader.
            if (ok && !mount.layoutCurrent()) {
                if (awaitingLayout.isEmpty()) readLayout(item.channel);
                awaitingLayout.addLast(item);
                return;
            }
            error=new IOException("生成授权与已发布的区块归属不一致");
        }
        finish(item,ok,error);
    }

    // A full directory read may wait on several control fragments. Keep the
    // generation worker free to send other receipts and expire requests.
    // One read serves every waiting column. Ordinary delta traffic needs no reader.
    private void readLayout(MountChannel link) {
        if (layoutReader==null) layoutReader=new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),task->{
                var thread=new Thread(task,"Nexus terrain layout");
                thread.setDaemon(true);
                return thread;
            });
        layoutReader.execute(()->catchUp(link));
    }

    private void catchUp(MountChannel link) {
        long version;
        synchronized (mount.records) {
            if (closed || connection!=link || awaitingLayout.isEmpty()) return;
            version=mount.records.version(MountRecords.Slot.LAYOUT);
        }
        Throwable error=null;
        try { mount.read(null); }
        catch (IOException | RuntimeException failed) { error=failed; }
        synchronized (mount.records) {
            if (closed || connection!=link) return;
            if (link.open() && version!=mount.records.version(MountRecords.Slot.LAYOUT)) error=null;
            var batch=new ArrayList<>(awaitingLayout);
            awaitingLayout.clear();
            for (var item:batch) checked(item,true,error);
        }
    }

    private void finish(Request item,boolean guest,Throwable error) {
        pending.remove(item.key);
        if (item.id!=0) sent.remove(item.id);
        if (error==null) {
            if (!guest && item.local) markLocal(item.key);
            item.answer.complete(guest);
        } else item.answer.completeExceptionally(error);
    }

    private void wake() {
        if (!closed && !scheduled && (!ready.isEmpty() || !replies.isEmpty()
                || !outbound.isEmpty() && sent.size()<WINDOW)) {
            scheduled=true;
            worker.execute(this::drain);
        }
    }

    private void drain() {
        synchronized (mount.records) {
            scheduled=false;
            if (closed) return;
            MountChannel link;
            try { link=mount.records.channel(); }
            catch (IOException gone) { abandon("生成控制连接已断开"); return; }
            if (!replies.isEmpty() && link.generationWritable()) {
                int n=Math.min(BATCH,replies.size());
                var data=ByteBuffer.allocate(1+9*n).put(REPLY);
                while (n-->0) {
                    var receipt=replies.removeFirst();
                    data.putLong(receipt.id()).put(receipt.result());
                }
                link.publish(MountChannel.Op.GENERATE,data.array());
            }
            // A new reverse probe must never overtake a previous MAIN receipt.
            // That receipt marks the local carrier before any later probe.
            if (replies.isEmpty() && !outbound.isEmpty() && sent.size()<WINDOW && link.generationWritable()) {
                int limit=Math.min(BATCH,WINDOW-sent.size());
                var data=ByteBuffer.allocate(1+16*Math.min(limit,outbound.size())).put(ASK);
                while (limit-->0 && !outbound.isEmpty()) {
                    var item=outbound.removeFirst();
                    if (pending.get(item.key)!=item || item.ready) continue;
                    item.id=++sequence;
                    sent.put(item.id,item);
                    data.putLong(item.id).putInt(item.key.x).putInt(item.key.z);
                }
                if (data.position()>1) link.publish(MountChannel.Op.GENERATE,
                    data.hasRemaining() ? Arrays.copyOf(data.array(),data.position()) : data.array());
            }
            boolean blocked=false;
            if (!ready.isEmpty() && link.generationWritable()) blocked=!publish();
            if (!scheduled && (blocked || !link.generationWritable()) &&
                    (!ready.isEmpty() || !outbound.isEmpty() || !replies.isEmpty())) {
                scheduled=true;
                worker.schedule(this::drain,1,TimeUnit.MILLISECONDS);
            } else wake();
        }
    }

    private boolean publish() {
        var batch=new ArrayList<Request>();
        var keys=new ArrayList<ChunkKey>();
        long start=TerrainMetrics.start();
        Throwable error=null;
        while (!ready.isEmpty() && batch.size()<BATCH) {
            var item=ready.removeFirst();
            if (pending.get(item.key)!=item) continue;
            if (System.nanoTime()>=item.expires) finish(item,false,new IOException("区块生成提交超时 "+item.key));
            else batch.add(item);
        }
        if (batch.isEmpty()) return true;
        try {
            // Policy changes and player handoffs use this same directory lock.
            // A probe carries no grant across a switch. Decide on the current
            // owner here, not the owner at enqueue time.
            boolean guest=mount.choosePeer();
            boolean reserved=mount.generationReserved();
            boolean deferred=false;
            for (var it=batch.iterator();it.hasNext();) {
                var item=it.next();
                if (item.channel!=mount.records.channel()) throw new IOException("地形挂载已替换");
                if (!guest || protectedColumn(item.key)) {
                    it.remove();
                    finish(item,current().bounds().generated().contains(item.key.x,item.key.z),null);
                } else if (reserved && !item.synchronous) {
                    // A synchronous call may have to drain its own edit stack.
                    // This exception must never carry unrelated async columns.
                    it.remove();
                    ready.addLast(item);
                    deferred=true;
                } else keys.add(item.key);
            }
            if (keys.isEmpty()) return !deferred;
            if (!mount.generate(keys,batch.stream().allMatch(item->item.synchronous))) {
                ready.addAll(batch);
                return false;
            }
        } catch (IOException | RuntimeException failed) { error=failed; }
        for (var item:batch) finish(item,current().bounds().generated().contains(item.key.x,item.key.z),error);
        if (error==null && !keys.isEmpty()) TerrainMetrics.finish("generationCommit",start);
        return true;
    }

    private void expire() {
        synchronized (mount.records) {
            if (closed) return;
            long now=System.nanoTime();
            for (var item:new ArrayList<>(pending.values())) {
                if (!item.channel.open() || now>=item.expires)
                    finish(item,false,new IOException("缺少有效的区块生成回执 "+item.key));
            }
            watching=!pending.isEmpty();
            if (watching) worker.schedule(this::expire,100,TimeUnit.MILLISECONDS);
            wake();
        }
    }

    private void abandon(String message) {
        var abandoned=new ArrayList<>(pending.values());
        pending.clear();
        outbound.clear();
        ready.clear();
        sent.clear();
        replies.clear();
        awaitingLayout.clear();
        if (layoutReader!=null) {
            layoutReader.shutdownNow();
            layoutReader=null;
        }
        for (var item:abandoned) item.answer.completeExceptionally(new IOException(message));
    }

    @Override public void close() {
        synchronized (mount.records) {
            try { turn.retire(); }
            catch (IOException failed) { throw new IllegalStateException("未能关闭地形生成权",failed); }
            closed=true;
            abandon("地形挂载已关闭");
        }
        worker.shutdownNow();
    }
}
