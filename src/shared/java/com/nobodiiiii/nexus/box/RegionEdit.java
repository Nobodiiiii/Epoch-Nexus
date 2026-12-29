package com.nobodiiiii.nexus.box;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import com.nobodiiiii.nexus.box.VirtualPorts.EditArea;
import com.nobodiiiii.nexus.box.VirtualPorts.Custody;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import static com.nobodiiiii.nexus.box.MountRecords.Slot.EDIT;

/** Stop at the two outer native tick boundaries before replacing a regional
 * projection. The mount serializes the guest receipt with the layout CAS.
 * This is transient control traffic and never starts a save. */
final class RegionEdit {
    // The directory carries the size and version of each stage. The peer
    // needs no extra read to distinguish a drain, a probe and a held receipt.
    private static final byte[] DRAIN=new byte[0], PROBE={1}, HELD={1,1}, NEED_AREA={1,1,1};
    private static final byte[] HELD_BALANCE={1,1,1,1};
    private static final int AREA=4*Integer.BYTES+1+2*Long.BYTES;
    private static final String BALANCE="变更涉及尚未取回的跨版本接口余额";
    private static final long TIMEOUT=3_000_000_000L;

    /** Both native sides reached the held boundary. No layout was published. */
    static final class RetainedBalance extends IOException {
        RetainedBalance() { super(BALANCE); }
    }

    // Only a guest holding stock requests this record. A full release never
    // gets a scope, and its custody barrier therefore cannot be narrowed.
    private static byte[] encode(EditArea area) {
        var out=ByteBuffer.allocate(AREA);
        out.putInt(area.minX()).putInt(area.maxX()).putInt(area.minZ()).putInt(area.maxZ());
        if (area.plot()!=null) out.put((byte)1).putLong(area.plot().getMostSignificantBits()).putLong(area.plot().getLeastSignificantBits());
        return out.array();
    }

    private static EditArea decode(byte[] data) throws IOException {
        if (data==null || data.length!=AREA) throw new IOException("时区变更范围已失效");
        var in=ByteBuffer.wrap(data);
        int x=in.getInt(), right=in.getInt(), z=in.getInt(), bottom=in.getInt(), plot=in.get();
        int limit=ChunkKey.LIMIT*16;
        if (x>=right || z>=bottom || x< -limit || z< -limit || right>limit || bottom>limit || plot<0 || plot>1)
            throw new IOException("时区变更范围无效");
        return new EditArea(x,right,z,bottom,plot==0 ? null : new UUID(in.getLong(),in.getLong()));
    }

    private static byte[] refusal(String reason) {
        // Keep refusal sizes disjoint from every handshake stage. Only the
        // human-readable diagnostic is bounded, never a control record.
        byte[] bytes=reason.getBytes(StandardCharsets.UTF_8);
        return Arrays.copyOf(bytes,Math.max(AREA+1,Math.min(EDIT.limit,bytes.length)));
    }

    private static byte[] confirm(MountRecords records,int stage,VirtualPorts<?> ports) {
        if (ports==null) return HELD;
        if (stage==PROBE.length) return ports.editCustody(null)!=Custody.NONE ? NEED_AREA : HELD;
        try {
            return switch (ports.editCustody(decode(records.value(EDIT).data()))) {
                case NONE -> HELD;
                case AFFECTED -> HELD_BALANCE;
                case BLOCKED -> refusal(BALANCE);
            };
        } catch (IOException failed) { return refusal(failed.toString()); }
    }

    private static void publish(MountRecords records,byte[] stage) {
        records.change(EDIT,stage);
        records.publish(null);
    }

    static boolean accepts(byte[] old,byte[] reply) {
        if (old==null || reply==null) return false;
        boolean probe=old.length==PROBE.length || old.length==AREA;
        return probe && Arrays.equals(reply,HELD)
            || old.length==PROBE.length && Arrays.equals(reply,NEED_AREA)
            || old.length==AREA && Arrays.equals(reply,HELD_BALANCE)
            || (probe || old.length==DRAIN.length) && reply.length>AREA;
    }

    static void replace(LiveMount mount,BoxMigration.Side main,BlockBoxManifest next) throws IOException {
        var before=main.manifest();
        var area=EditArea.of(next.change());
        var records=mount.records;
        var channel=records.channel();
        long until=System.nanoTime()+TIMEOUT;
        synchronized (records) {
            mount.terrain.turn.seal();
            mount.require(before);
            if (mount.saving() || records.has(EDIT)) throw new IOException("正在保存或变更时区");
            publish(records,DRAIN);
        }
        try {
            for (;;) {
                String wait=main.drainForEdit();
                int checked=records.size(EDIT);
                boolean held=checked==HELD.length || checked==HELD_BALANCE.length;
                var ports=main.editPorts();
                var custody=wait==null && (checked==DRAIN.length || held) && ports!=null
                    ? ports.editCustody(area) : Custody.NONE;
                if (custody==Custody.BLOCKED) throw new IOException(BALANCE);
                synchronized (records) {
                    if (channel!=records.channel() || mount.saving() || !records.has(EDIT) || !mount.matches(before))
                        throw new IOException("变更期间时区连接、保存状态或归属已变化");
                    int stage=records.size(EDIT);
                    if (stage>AREA)
                        throw new IOException("客端未能结清时区操作 "+new String(records.value(EDIT).data(),StandardCharsets.UTF_8).trim());
                    if (System.nanoTime()>=until || Thread.currentThread().isInterrupted())
                        throw new IOException("时区变更等待超时 "+(wait==null ? "客端确认" : "主端"+wait));
                    if (stage!=checked) continue; // recheck custody outside the record lock at the held boundary
                    if (stage==DRAIN.length && wait==null) publish(records,PROBE);
                    if (stage==NEED_AREA.length) {
                        if (area==null) throw new IOException("客端仍有跨版本接口余额，须先取回");
                        publish(records,wait==null ? encode(area) : DRAIN);
                    }
                    if (held) {
                        if (wait==null) {
                            if (!mount.settled()) throw new IOException("玩家或掉落物交接尚未结清");
                            if (custody==Custody.AFFECTED || stage==HELD_BALANCE.length) {
                                if (BoxMigration.returningGenerated(next)) throw new RetainedBalance();
                                throw new IOException(BALANCE);
                            }
                            mount.replace(before,next,() -> {
                                if (!channel.open() || System.nanoTime()>=until)
                                    throw new IOException("主端提交时区变更时客端确认已过期");
                            });
                            return;
                        }
                        // A final native callback can send more work after the
                        // guest became idle. Release it to drain that suffix.
                        publish(records,DRAIN);
                    }
                }
                LockSupport.parkNanos(1_000_000L);
            }
        } finally {
            synchronized (records) {
                if (records.has(EDIT)) publish(records,null);
            }
        }
    }

    static void join(LiveMount mount,BoxProjection.Host guest) throws IOException {
        var records=mount.records;
        var before=guest.manifest();
        long layout=mount.require(before);
        var channel=records.channel();
        long start=System.nanoTime();
        long offered=-1;
        while (channel.open() && !mount.saving()) {
            long version;
            int stage;
            synchronized (records) {
                if (!records.has(EDIT) || !mount.matches(before) || records.channel()!=channel) break;
                version=records.version(EDIT);
                stage=records.size(EDIT);
            }
            if (version!=offered && (stage<=PROBE.length || stage==AREA)) {
                String wait;
                try { wait=guest.drainForEdit(); }
                catch (IOException failed) { wait=failed.toString(); }
                if (wait==null ? stage!=DRAIN.length : System.nanoTime()-start>=TIMEOUT-500_000_000L) {
                    byte[] reply=wait==null ? confirm(records,stage,guest.editPorts()) : refusal(wait);
                    offered=version;
                    try { records.replace(EDIT,version,layout,reply); }
                    catch (IOException lost) {
                        // Even a lost reply can follow an accepted hold. Only a
                        // newer index or the end of the host's commit window releases it.
                        if (!channel.open()) throw lost;
                    }
                }
            }
            // A held guest performs no more calls until the host reopens
            // the drain, aborts, or publishes the replacement in the same index.
            if (System.nanoTime()-start>TIMEOUT+1_000_000_000L)
                throw new IOException("等待主端提交时区范围超时");
            LockSupport.parkNanos(1_000_000L);
        }
        if (channel.open() && !guest.waitingForReceipt() && !mount.matches(before)) BoxMigration.refresh(guest);
    }
}
