package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.AtomicFiles;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * A live pair negotiates exclusively on the authenticated control lane. The detached
 * multi-owner tools have their own cut format and cannot participate in that lane.
 */
public final class NativeSaveBarrier {
    private static final String PENDING = "save-pending.json", COMPLETE = "save-complete.json";
    private static final long POLL = TimeUnit.MILLISECONDS.toNanos(100);
    private record Cut(UUID zone,long scope,long layout,int members,String vector) {
        Cut {
            if (scope < 1 || layout < 0 || members < 1 || members > 15 || vector.length() > 512)
                throw new IllegalArgumentException("无效的原生保存范围");
        }
        static Cut pair(BlockBoxManifest m,int members) {
            return new Cut(m.zoneId(),m.scopeEpoch(),m.layoutRevision(),members,"");
        }
        static Cut group(OwnerAtlas atlas) {
            var revision = atlas.revision();
            var leases = new StringBuilder();
            for (var lease : revision.leases()) if ((atlas.members() & (1<<lease.slot())) != 0)
                leases.append(lease.slot()).append('/').append(lease.zone()).append('/').append(lease.epoch())
                    .append('/').append(lease.layout()).append(' ');
            return new Cut(revision.world(),revision.directory(),0,atlas.members(),leases.toString());
        }
    }

    private record Round(UUID id,Cut cut,int ready,int saved,int closing) {
        Round {
            int members = cut.members;
            if ((ready & ~members) != 0 || (saved & ~ready) != 0 || saved != 0 && ready != members
                    || (closing & ~members) != 0) throw new IllegalArgumentException("无效的原生保存回执");
        }
        Round acknowledge(int bit, boolean prepared, boolean written, boolean stopping) {
            // A pending cut can outlive a connection. A rejoined participant
            // clears its own close intent only, never another server's request.
            return new Round(id,cut,ready | (prepared ? bit : 0),saved | (written ? bit : 0),
                stopping ? closing | bit : closing & ~bit);
        }
        JsonObject json() {
            return AtomicFiles.objectOf("schema",2,"id",id,"zone",cut.zone,"scope",cut.scope,"layout",cut.layout,
                "members",cut.members,"leases",cut.vector,"ready",ready,"saved",saved,"closing",closing);
        }
        static Round read(Path path) throws IOException {
            if (Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) return null;
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)>4096)
                throw new IOException("原生保存回执文件无效");
            try {
                var obj = AtomicFiles.readObject(path);
                if (BoxJson.integer(obj.get("schema")) != 2) throw new IOException("原生保存回执格式不符");
                var cut = new Cut(BoxJson.uuid(obj.get("zone")),BoxJson.number(obj.get("scope")),BoxJson.number(obj.get("layout")),
                    BoxJson.integer(obj.get("members")),BoxJson.string(obj.get("leases")));
                return new Round(BoxJson.uuid(obj.get("id")),cut,BoxJson.integer(obj.get("ready")),
                    BoxJson.integer(obj.get("saved")),BoxJson.integer(obj.get("closing")));
            } catch (RuntimeException malformed) { throw new IOException("无效的保存回执",malformed); }
        }
    }

    private final OwnerAtlas group;
    private final LiveSave live;
    private final Cut groupCut;
    private final BoxMigration.Side side;
    private final int bit, members;
    private final Path pending, complete, lock;
    private long pollAt;
    private Round waiting;
    private volatile boolean saving, fenced;
    private boolean writing, stopping, requested, stale;
    private String issue;

    public NativeSaveBarrier(BoxMigration.Side side,int slot,int members) throws IOException {
        this(side,slot,members,null);
    }

    public static NativeSaveBarrier forOwners(BoxMigration.Side side,int slot,OwnerAtlas group) throws IOException {
        if (Integer.bitCount(group.members()) < 3 || group.members() != group.available()
                || !"minecraft:overworld".equals(group.revision().dimension()))
            throw new IOException("多方保存需要所有原生参与实例在线");
        var barrier = new NativeSaveBarrier(side,slot,group.members(),group);
        var m = side.manifest();
        if (side.special() != (slot != 0) || !m.mainInstanceId().equals(group.owner(0).instance())
                || slot != 0 && (!group.owner(slot).lease().equals(m.zoneId())
                    || !group.owner(slot).instance().equals(m.targetInstanceId()))
                || group.epoch(com.nobodiiiii.nexus.zone.ZoneProtocol.scope(m.zoneId())) != m.scopeEpoch())
            throw new IOException("原生保存参与方身份不符");
        return barrier;
    }

    private NativeSaveBarrier(BoxMigration.Side side,int slot,int members,OwnerAtlas group) throws IOException {
        if (slot < 0 || slot >= 4 || members <= 0 || members > 15 || (members & 1) == 0
                || (members & (1<<slot)) == 0 || group == null && Integer.bitCount(members) != 2
                || side.special() != (slot != 0))
            throw new IllegalArgumentException("无效保存参与实例");
        this.side = side;
        this.members = members;
        this.bit = 1<<slot;
        this.group = group;
        var session=group==null ? LiveMount.find(side.mainWorld(),side.manifest().zoneId()) : null;
        live=session==null ? null : session.save;
        groupCut = group == null ? null : Cut.group(group);
        var dir = side.mainWorld().resolve("nexus");
        pending = dir.resolve(PENDING);
        complete = dir.resolve(COMPLETE);
        lock = side.manifest().directory(side.mainWorld()).resolve("manifest.lock");
        for (var path : new Path[]{pending,complete,lock})
            if (!AtomicFiles.inside(path,side.mainWorld()) || Files.isSymbolicLink(path)) throw new IOException("原生保存路径无效");
    }

    public boolean saving() { return live!=null ? live.saving() : saving || fenced; }
    public boolean pending() { return live!=null ? live.pending() : saving; }
    public boolean writing() { return live!=null ? live.writing() : writing; }
    public String issue() { return live!=null ? live.issue() : issue; }
    public boolean pollDue(long now) {
        if (live!=null) return !live.writing() && live.pending();
        if (writing || fenced) return false;
        if (saving) return true;
        if (now-pollAt < 0) return false;
        pollAt = now + POLL;
        return Files.isRegularFile(pending);
    }

    /** Called from the original native save notification. A forced save must not recursively start a new round. */
    public void request(boolean stopping) throws IOException {
        if (live!=null) { live.start(side,stopping); return; }
        side.requireThread();
        if (fenced || writing || side.manifest().state() != BlockBoxManifest.State.ACTIVE) return;
        // The last peer may have finished the cut just before our stop event.
        // Consume it before starting another round on a closing connection.
        if (waiting != null && !Files.exists(pending)) update(false,false,false);
        if (fenced) return;
        this.stopping |= stopping;
        saving = requested = true;
        update(true,false,false);
    }

    /** Advance on this server's own thread. The caller drains previously admitted jobs while the gate is closed. */
    public void step(boolean idle) throws IOException {
        if (live!=null) { live.step(side,idle); return; }
        side.requireThread();
        if (writing || fenced) return;
        if (!saving && !Files.isRegularFile(pending)) return;
        if (stale) {
            // A valid concurrent placement may have won the manifest CAS just
            // before request(). Pull that revision outside the file lock.
            BoxMigration.refresh(side);
            stale = false;
            idle = false;
        }
        boolean admittedBefore = !saving;
        var round = update(requested,idle && !admittedBefore,false);
        if (round == null || !idle || admittedBefore || round.ready != members || (round.saved & bit) != 0) return;
        writing = true;
        try {
            side.saveCheckpoint();
            update(false,false,true);
            issue = null;
        } catch (IOException | RuntimeException failure) {
            issue = failure.toString();
            throw failure;
        } finally { writing = false; }
    }

    private Round update(boolean start,boolean ready,boolean saved) throws IOException {
        if (group != null) {
            var result = new Round[1];
            group.ifCurrent(side.mainWorld(),() -> result[0] = updateLocked(start,ready,saved));
            return result[0];
        }
        synchronized (BlockBoxManifest.class) {
            try (var channel = FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                 var ignored = channel.lock()) {
                return updateLocked(start,ready,saved);
            }
        }
    }

    private Round updateLocked(boolean start,boolean ready,boolean saved) throws IOException {
        var m = side.manifest();
        var old = Round.read(pending);
        if (old == null && !start) {
            if (waiting != null) {
                var last = Round.read(complete);
                if (last == null || !waiting.id.equals(last.id) || !waiting.cut.equals(last.cut) || last.saved != members)
                    throw new IOException("原生保存批次没有完整回执");
                fenced = last.closing != 0;
            }
            waiting = null;
            saving = false;
            return null;
        }
        if (m.state() != BlockBoxManifest.State.ACTIVE || m.reload(side.mainWorld()) != m) {
            if (saved) throw new IOException("保存期间原生归属发生变化");
            stale = true;
            return null;
        }
        var cut = groupCut == null ? Cut.pair(m,members) : groupCut;
        var next = old;
        if (old == null || !old.cut.equals(cut)) {
            if (saved || old != null && (old.ready == old.cut.members || !old.cut.zone.equals(cut.zone)
                    || old.cut.scope != cut.scope || old.cut.members != cut.members))
                throw new IOException("保存版本与待确认的修订不符");
            next = new Round(UUID.randomUUID(),cut,0,0,old == null ? 0 : old.closing);
            ready = false;
        }
        if (saved && (waiting == null || !waiting.id.equals(next.id))) throw new IOException("原生保存批次已变化");
        if (waiting == null || !waiting.id.equals(next.id)) ready = false;
        next = next.acknowledge(bit,ready,saved,stopping);
        if (next.saved == members) {
            AtomicFiles.atomicJson(complete,next.json());
            Files.deleteIfExists(pending);
            saving = false;
            fenced = next.closing != 0;
            waiting = null;
        } else {
            if (!next.equals(old)) AtomicFiles.atomicJson(pending,next.json());
            waiting = next;
            saving = true;
        }
        requested = false;
        return next;
    }

    /** A new connection has its own admission period. Never reuse an old
     * acknowledgement as the result of a newly requested save. */
    public void connected() throws IOException {
        if (live!=null) return;
        if (waiting != null && !Files.exists(pending)) update(false,false,false);
        // Both endpoints can remain mounted after a user-requested disconnect.
        // The initiating endpoint must also reopen its admission gate.
        stopping = false;
        fenced = false;
        pollAt = 0;
    }

    static void beforeEnrollment(Path main) throws IOException {
        if (Round.read(main.resolve("nexus").resolve(PENDING)) != null)
            throw new IOException("保存完成前不能变更参与方");
    }

    static void beforeReplace(Path main,BlockBoxManifest previous,BlockBoxManifest next) throws IOException {
        if (previous.state() != BlockBoxManifest.State.ACTIVE || next.state() == BlockBoxManifest.State.DEGRADED) return;
        var waiting = Round.read(main.resolve("nexus").resolve(PENDING));
        // A placement may have advanced the layout before all peers got ready.
        // The same lease must still finish that save before it can be retired.
        if (waiting != null && (!waiting.cut.vector.isEmpty()
                || waiting.cut.zone.equals(previous.zoneId()) && waiting.cut.scope == previous.scopeEpoch())
                && (waiting.ready == waiting.cut.members || next.state() != BlockBoxManifest.State.ACTIVE))
            throw new IOException("正在保存原生世界，请等待当前批次完成");
    }
}
