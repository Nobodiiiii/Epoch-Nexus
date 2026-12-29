package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.runtime.MountChannel.Op;
import com.nobodiiiii.nexus.bridge.TerrainMetrics;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;

/**
 * The host collects two native receipts for a fixed lease and layout. The final directory
 * write runs on the host server, after both native writes. Control readers only update bits.
 * A completed closing cut stays fenced until the next mount connection.
 */
final class LiveSave {
    private static final int START=0, STOP=1, READY=2, SAVED=3, OBSERVED=4;
    private static final byte REBASE=1;
    private static final int BOTH=3, PENDING=0, PUBLISHED=1, COMPLETE=2;
    private static final UUID NONE=new UUID(0,0);
    static final int BYTES=52;

    record Cut(UUID id,UUID zone,long epoch,long layout,int ready,int saved,int closing,int phase) {
        boolean matches(BlockBoxManifest m) {
            return zone.equals(m.zoneId()) && epoch==m.scopeEpoch() && layout==m.layoutRevision();
        }
        boolean gated() { return phase!=COMPLETE || closing!=0; }
    }
    private final LiveMount mount;
    private final MountRecords records;
    private final int bit;
    private volatile Cut current;
    private UUID preparing,nativeWritten,written;
    private long preparationStart;
    private boolean writing;
    private String failure;

    LiveSave(LiveMount mount,MountRecords records,boolean peer) {
        this.mount=mount;
        this.records=records;
        bit=peer ? 2 : 1;
    }
    boolean pending() { var cut=current; return cut!=null && cut.phase!=COMPLETE; }
    boolean preparing() { var cut=current; return cut!=null && cut.ready!=BOTH; }
    boolean closingPending() {
        var cut=current;
        return cut!=null && cut.closing!=0 && cut.phase!=COMPLETE;
    }
    boolean peerCloseComplete() {
        var cut=current;
        return bit==1 && cut!=null && cut.phase==COMPLETE && (cut.closing&2)!=0 && cut.matches(mount.snapshot());
    }
    boolean saving() { var cut=current; return cut!=null && cut.gated(); }
    boolean writing() { return writing; }
    String issue() {
        var cut=current;
        if (cut==null || cut.phase==COMPLETE) return null;
        var m=mount.snapshot();
        String stage;
        int missing;
        if (cut.ready!=BOTH) { stage="准备"; missing=BOTH^cut.ready; }
        else if (cut.saved!=BOTH) { stage="原生保存"; missing=BOTH^cut.saved; }
        else if (cut.phase==PENDING) { stage="提交归属和玩家"; missing=1; }
        else { stage="确认完成"; missing=2; }
        return "保存批次 "+cut.id+" 修订 "+cut.layout+" 等待"+stage+" "
            +(missing==BOTH ? m.mainInstanceId()+" / "+m.targetInstanceId()
                : missing==1 ? m.mainInstanceId() : m.targetInstanceId())+(failure==null ? "" : " "+failure);
    }

    private static void uuid(ByteBuffer buf,UUID id) { buf.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()); }
    private static UUID uuid(ByteBuffer buf) { return new UUID(buf.getLong(),buf.getLong()); }

    void encode(ByteBuffer out) {
        var cut=current;
        if (cut==null) { out.position(out.position()+BYTES); return; }
        uuid(out,cut.id);
        uuid(out,cut.zone);
        out.putLong(cut.epoch).putLong(cut.layout).put((byte)cut.ready).put((byte)cut.saved)
            .put((byte)cut.closing).put((byte)cut.phase);
    }
    void decode(ByteBuffer in) throws IOException {
        var cut=new Cut(uuid(in),uuid(in),in.getLong(),in.getLong(),in.get()&255,in.get()&255,in.get()&255,in.get()&255);
        if (cut.id.equals(NONE)) { current=null; return; }
        if (!mount.zone().equals(cut.zone) || cut.epoch<1 || cut.layout<0 || cut.ready>BOTH || cut.saved>BOTH
            || cut.closing>BOTH || cut.phase>COMPLETE || cut.saved!=0 && cut.ready!=BOTH
            || cut.phase!=PENDING && cut.saved!=BOTH) throw new IOException("Invalid native save cut");
        current=cut;
    }

    void connected() {
        var cut=current;
        if (bit==1 && cut!=null && cut.closing!=0) {
            // A reconnect can precede the final save receipt. Keep the same
            // pending cut gated, but retire the previous connection's stop
            // intent so it cannot leave the replacement fenced after COMPLETE.
            current=cut.phase==COMPLETE ? null :
                new Cut(cut.id,cut.zone,cut.epoch,cut.layout,cut.ready,cut.saved,0,cut.phase);
            records.publish(null);
        }
    }

    private byte[] request(int action,UUID id,BlockBoxManifest m) {
        var buf=ByteBuffer.allocate(49).put((byte)action);
        uuid(buf,id);
        uuid(buf,m.zoneId());
        return buf.putLong(m.scopeEpoch()).putLong(m.layoutRevision()).array();
    }
    byte[] receive(byte[] packet) throws IOException {
        if (packet.length!=49) throw new IOException("Invalid save request");
        var buf=ByteBuffer.wrap(packet);
        int action=buf.get()&255;
        UUID id=uuid(buf), zone=uuid(buf);
        var m=mount.snapshot();
        long epoch=buf.getLong(),layout=buf.getLong();
        if (!zone.equals(m.zoneId()) || epoch!=m.scopeEpoch())
            throw new IOException("Native save revision changed");
        if ((action==START || action==STOP) && layout<m.layoutRevision()) return new byte[]{REBASE};
        if (layout!=m.layoutRevision()) throw new IOException("Native save revision changed");
        advance(2,action,id,m);
        return new byte[0];
    }

    private boolean change(int action,UUID id,BlockBoxManifest m) throws IOException {
        if (bit==1) {
            synchronized (records) {
                if ((action==START || action==STOP) && m.layoutRevision()<mount.snapshot().layoutRevision()) return false;
                advance(1,action,id,m);
            }
        } else {
            byte[] reply=records.ask(Op.SAVE,request(action,id,m));
            if ((action==START || action==STOP) && reply.length==1 && reply[0]==REBASE) return false;
            if (reply.length!=0) throw new IOException("无效的原生保存回执");
        }
        return true;
    }

    /** The authenticated connection supplies the participant bit. Every receipt names its exact cut. */
    private void advance(int member,int action,UUID id,BlockBoxManifest m) throws IOException {
        var previous=current;
        if (m.state()!=BlockBoxManifest.State.ACTIVE || !mount.matches(m))
            throw new IOException("保存期间挂载修订已变化");
        var cut=previous;
        if (action==START || action==STOP) {
            mount.terrain.turn.seal();
            m=mount.snapshot();
            if (previous==null || previous.phase==COMPLETE && previous.closing==0) {
                if (!id.equals(previous==null ? NONE : previous.id)) throw new IOException("旧保存请求已过期");
                cut=new Cut(UUID.randomUUID(),m.zoneId(),m.scopeEpoch(),m.layoutRevision(),0,0,0,PENDING);
            }
        } else if (cut==null || !cut.id.equals(id)) throw new IOException("原生保存批次不匹配");
        if (!cut.matches(m)) throw new IOException("原生保存修订不匹配");
        int ready=cut.ready, saved=cut.saved, closing=cut.closing, phase=cut.phase;
        switch (action) {
            case START -> {}
            case STOP -> closing|=member;
            case READY -> {
                if (!mount.settled()) throw new IOException("等待玩家和掉落物交接结清");
                ready|=member;
            }
            case SAVED -> {
                if (ready!=BOTH) throw new IOException("未完成准备的保存回执");
                saved|=member;
            }
            case OBSERVED -> {
                if (member!=2 || phase==PENDING || saved!=BOTH) throw new IOException("提前确认保存");
                phase=COMPLETE;
            }
            default -> throw new IOException("未知的原生保存阶段");
        }
        var next=new Cut(cut.id,cut.zone,cut.epoch,cut.layout,ready,saved,closing,phase);
        if (next.equals(previous)) return;
        current=next;
        records.publish(null);
    }

    void start(BoxMigration.Side side,boolean stopping) throws IOException {
        side.requireThread();
        if (writing || side.manifest().state()!=BlockBoxManifest.State.ACTIVE) return;
        var cut=current;
        if (cut!=null && cut.phase==COMPLETE && cut.closing!=0) return;
        if (!mount.matches(side.manifest())) BoxMigration.refresh(side);
        var link=records.channel();
        var basis=side.manifest();
        long until=System.nanoTime()+2_000_000_000L;
        while (!change(stopping ? STOP : START,cut==null ? NONE : cut.id,basis)) {
            // PUBLISH can precede STOP on the wire while the guest still
            // has the preceding image. Retry only a refused start on a pure
            // generation append. A write or a receipt is never replayed.
            var next=mount.read(basis);
            var before=basis.bounds().generated();
            var after=next.bounds().generated();
            int added=after.size()-before.size();
            if (link!=records.channel() || System.nanoTime()>=until || added<=0
                    || next.state()!=BlockBoxManifest.State.ACTIVE || !basis.zoneId().equals(next.zoneId())
                    || basis.scopeEpoch()!=next.scopeEpoch() || basis.geometryRevision()!=next.geometryRevision()
                    || next.layoutRevision()-basis.layoutRevision()!=2L*added || before.xor(after).size()!=added)
                throw new IOException("保存期间挂载修订已变化");
            side.refresh(next);
            basis=next;
        }
    }

    void step(BoxMigration.Side side,boolean idle) throws IOException {
        side.requireThread();
        var cut=current;
        if (writing || cut==null || cut.phase==COMPLETE) return;
        if (!cut.id.equals(preparing)) {
            preparing=cut.id;
            preparationStart=TerrainMetrics.start();
        }
        if (!cut.matches(side.manifest())) {
            BoxMigration.refresh(side);
            if (!cut.matches(side.manifest())) throw new IOException("原生保存等待归属修订 "+cut.layout);
            return;
        }
        if (cut.phase==PUBLISHED) {
            if (bit==2) {
                try { change(OBSERVED,cut.id,side.manifest()); }
                catch (IOException lost) {
                    // The host publishes COMPLETE before replying. It may close the
                    // link between those messages. Only that exact receipt suffices.
                    var last=current;
                    if (last==null || !last.id.equals(cut.id) || last.phase!=COMPLETE || !last.matches(side.manifest()))
                        throw lost;
                }
            }
            return;
        }
        if (!idle) return;
        if (!mount.settled()) {
            Count.WORLD_SAVE_WAIT.event("MOUNT","MOUNT");
            return;
        }
        if ((cut.ready&bit)==0) {
            change(READY,cut.id,side.manifest());
            return;
        }
        if (cut.ready!=BOTH) {
            Count.WORLD_SAVE_WAIT.event("PEER_READY","PEER_READY");
            return;
        }
        if (preparationStart!=0) {
            TerrainMetrics.finish("savePrepare",preparationStart);
            preparationStart=0;
        }
        try {
            if ((cut.saved&bit)==0) {
                if (!cut.id.equals(written)) {
                    writing=true;
                    try {
                        // A retry of the frozen cut's local metadata must not repeat
                        // a successful native write. Never share receipts across cuts.
                        if (!cut.id.equals(nativeWritten)) {
                            long start=TerrainMetrics.start();
                            try { side.saveCheckpoint(); }
                            finally { TerrainMetrics.finish("saveNative",start); }
                            nativeWritten=cut.id;
                        }
                        long start=TerrainMetrics.start();
                        try { mount.flushLocal(); }
                        finally { TerrainMetrics.finish("saveLocal",start); }
                        written=cut.id;
                    } finally { writing=false; }
                }
                // A lost SAVED reply may retry the receipt, never the completed native write.
                change(SAVED,cut.id,side.manifest());
            }
            if (bit==1 && current.saved==BOTH) {
                long start=TerrainMetrics.start();
                try { mount.persist(); }
                finally { TerrainMetrics.finish("saveMount",start); }
                synchronized (records) {
                    var last=current;
                    if (!last.id.equals(cut.id) || !last.matches(mount.snapshot())) throw new IOException("保存批次已变化");
                    current=new Cut(last.id,last.zone,last.epoch,last.layout,BOTH,BOTH,last.closing,PUBLISHED);
                    records.publish(null);
                }
            }
            failure=null;
        } catch (IOException | RuntimeException failed) {
            failure=failed.toString();
            throw failed;
        }
    }
}
