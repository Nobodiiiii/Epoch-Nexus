package com.nobodiiiii.nexus.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.LiveMount;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.PortableItem;
import com.nobodiiiii.nexus.bridge.SnbtFields;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCrossingSweep;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

/**
 * A durable mailbox in each direction. The native world lease admits one writer per side.
 * Only the source writes DEBIT and READY. Only the destination consumes READY, after
 * saving its UUIDs. A newer committed layout can send the remaining UUIDs back to
 * their original writer as RETURN. Silence or an unloaded chunk never returns stock.
 */
public final class DropLedger {
    public static final int LIMIT = 64;
    private static final int MAX_EVACUATION = 4096;
    public record Drop(UUID id, Point from, Point at, Point velocity, String item, int age, int lifespan,
                       int delay, int health, String owner, String thrower) {
        public Drop {
            if (id == null || !valid(from) || !valid(at) || velocity == null || item == null || item.length() > 524288
                || age != (short) age || delay < 0 || delay > Short.MAX_VALUE || health < 1 || health > 255
                || owner == null || thrower == null || owner.length() > 64 || thrower.length() > 64)
                throw new IllegalArgumentException("无效掉落物数据");
        }
        private static boolean valid(Point pos) {
            return pos != null && Math.abs(pos.x()) < 30000000 && Math.abs(pos.z()) < 30000000;
        }
        public PortableItem stack() throws IOException {
            try {
                var stack=PortableItem.read(SnbtFields.parse(item));
                if (stack.slot()!=null) throw new IOException("掉落物不能携带库存槽位");
                return stack;
            } catch (IllegalArgumentException malformed) { throw new IOException("无效掉落物数据",malformed); }
        }
        public int count() throws IOException { return stack().count(); }
        public Drop withVelocity(Point speed) {
            return new Drop(id,from,at,speed,item,age,lifespan,delay,health,owner,thrower);
        }
        public void verify(String source, String target) throws IOException {
            count();
            if (!GameVersion.runnable(source) || !GameVersion.runnable(target) || source.equals(target))
                throw new IOException("掉落物交接版本无效");
            if (("1.7.10".equals(source) || "1.7.10".equals(target)) && (delay == Short.MAX_VALUE || age == Short.MIN_VALUE))
                throw new IOException("无法无损交接永久存在或禁止拾取的掉落物");
            if (!owner.isEmpty() && GameVersion.persistentPickupOwner(source) != GameVersion.persistentPickupOwner(target))
                throw new IOException("物品所有者的拾取限制在两端不同");
            if (named(source) != named(target) && (!portable(owner) || !portable(thrower)))
                throw new IOException("无法确认掉落物的玩家身份");
        }
        private static boolean portable(String value) { return value.isEmpty() || value.equals("@player"); }
        private static boolean named(String version) { return "1.7.10".equals(version) || "1.12.2".equals(version); }
        JsonObject json() {
            return objectOf("id", id.toString(), "fx", from.x(), "fy", from.y(), "fz", from.z(),
                "x", at.x(), "y", at.y(), "z", at.z(), "vx", velocity.x(), "vy", velocity.y(), "vz", velocity.z(),
                "item", item, "age", age, "life", lifespan, "delay", delay, "health", health, "owner", owner, "thrower", thrower);
        }
        static Drop read(JsonObject j) {
            return new Drop(UUID.fromString(j.get("id").getAsString()), Point.read(j, "f"), Point.read(j, ""), Point.read(j, "v"),
                j.get("item").getAsString(), j.get("age").getAsInt(), j.get("life").getAsInt(), j.get("delay").getAsInt(),
                j.get("health").getAsInt(), j.get("owner").getAsString(), j.get("thrower").getAsString());
        }
    }

    public interface Native {
        /** Replaying either operation must check the UUID in the loaded native entity store. */
        void remove(Drop drop) throws Exception;
        void install(Drop drop) throws Exception;
        default void changed(List<Drop> batch,boolean arriving) throws Exception {}
        void save(List<Drop> batch, boolean arriving) throws Exception;
    }

    public static boolean owns(ZoneBounds bounds, boolean guest, Point p) {
        return DropLayout.owns(bounds, guest, p);
    }

    /** The native tick has already integrated the displacement. Keep its end unless it tunnels
     * through another face, in which case land just inside the first region and resume there. */
    public static Point crossing(ZoneBounds bounds, boolean guest, Point from, Point to) {
        boolean starts = owns(bounds, guest, from), ends = owns(bounds, guest, to);
        if (!starts) return ends ? null : to;
        if (ends && Math.floor(from.x()) == Math.floor(to.x()) && Math.floor(from.y()) == Math.floor(to.y())
            && Math.floor(from.z()) == Math.floor(to.z())) return null;
        var hits = ZoneCrossingSweep.crossings(bounds, from.x(), from.y(), from.z(), to.x(), to.y(), to.z());
        if (hits.size() < 2) return ends ? null : to;
        double t = hits.get(0).time + Math.min(1e-5, (hits.get(1).time - hits.get(0).time) / 2);
        Point first = new Point(from.x() + (to.x()-from.x())*t, from.y() + (to.y()-from.y())*t, from.z() + (to.z()-from.z())*t);
        return !owns(bounds, guest, first) ? first : ends ? null : to;
    }

    private final Path out, in;
    private final String zone, local, peer;
    private long epoch;
    private boolean columnLease;
    private Path mainWorld;
    private Supplier<BlockBoxManifest> manifest;
    private final boolean guest;
    private final Native world;
    private record Reservation(LiveMount mount,long version,UUID tx) {}
    private Reservation unconfirmed;
    private record Admission(LiveMount mount, boolean sender, long version, UUID tx, byte[] reply) {}
    private Admission admission;

    public DropLedger(Path directory, UUID zone, long epoch, boolean guest, String local, String peer, Native world) {
        this.zone = zone.toString();
        this.epoch = epoch;
        this.guest = guest;
        this.local = local;
        this.peer = peer;
        this.world = world;
        out = directory.resolve(guest ? "guest-drops.json" : "main-drops.json");
        in = directory.resolve(guest ? "main-drops.json" : "guest-drops.json");
    }
    /** Column leases advance on activation, edits and reopen. A prior durable escrow belongs
     * to this same zone UUID. It can only be drained by the current writer, at a position
     * it still owns. A newer peer must never be consumed by a stale writer. */
    public void bindColumnLease(long current) {
        if (current < epoch) throw new IllegalArgumentException("时区列写权代次回退");
        columnLease = true;
        epoch = current;
    }

    public void bindBox(Path root, Supplier<BlockBoxManifest> current) {
        if (columnLease || manifest != null || !current.get().directory(root).equals(out.getParent()))
            throw new IllegalArgumentException("掉落物交接目录与原生挂载不符");
        mainWorld = root;
        manifest = current;
    }

    private LiveMount live() { return manifest==null ? null : LiveMount.find(mainWorld,manifest.get().zoneId()); }
    public boolean idle() {
        if (admission!=null || unconfirmed!=null) return false;
        var mount=live();
        return mount==null ? !Files.exists(in) && !Files.exists(out) : !mount.dropsPending(guest) && !mount.dropsPending(!guest);
    }
    public boolean canSend() {
        if (admission!=null || unconfirmed!=null) return false;
        var mount=live();
        return mount==null ? !Files.exists(out) : !mount.saving() && !mount.dropsPending(guest);
    }
    private JsonObject pending(Path path) throws IOException {
        var mount=live();
        return mount==null ? DropLayout.disk(path) : mount.drops(path==out ? guest : !guest);
    }
    private void publish(Path path,JsonObject job,boolean complete) throws IOException {
        var mount=live();
        byte[] bytes=complete ? null : job.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (mount!=null) mount.changeDrops(path==out ? guest : !guest,manifest.get(),
            UUID.fromString(job.get("tx").getAsString()),bytes);
        else if (complete) Files.delete(path);
        else AtomicFiles.atomicBytes(path,bytes);
    }

    /** A saved native entity can reappear before the peers reconnect. Hold it until the
     * corresponding debit or admission has been reconciled on this server thread. */
    public void pendingIds(java.util.Set<UUID> debits, java.util.Set<UUID> arrivals) throws IOException {
        var outgoing = pending(out);
        if (outgoing != null && "DEBIT".equals(outgoing.get("state").getAsString()))
            for (Drop drop : validate(outgoing, false)) debits.add(drop.id());
        if (outgoing != null && "RETURN".equals(outgoing.get("state").getAsString()))
            for (Drop drop : validate(outgoing, false)) arrivals.add(drop.id());
        var incoming = pending(in);
        if (incoming != null && "READY".equals(incoming.get("state").getAsString()))
            for (Drop drop : validate(incoming, true)) arrivals.add(drop.id());
    }

    public boolean incomingAt(int x, int y, int z) throws IOException {
        var incoming = pending(in);
        if (incoming == null || "RETURN".equals(incoming.get("state").getAsString())) return false;
        for (Drop drop : validate(incoming, true)) {
            Point p = drop.at();
            if (Math.floor(p.x()) == x && Math.floor(p.y()) == y && Math.floor(p.z()) == z) return true;
        }
        return false;
    }
    public void check(Drop drop) throws IOException { drop.verify(local, peer); }

    private record Debit(JsonObject job, byte[] encoded) {}

    private Debit prepare(List<Drop> drops, long revision) throws IOException {
        var rows = new JsonArray();
        for (Drop drop : drops) rows.add(drop.json());
        var job = objectOf("tx", UUID.randomUUID().toString(), "zone", zone, "epoch", epoch, "layout", revision,
            "guest", guest, "source", local, "target", peer, "state", "DEBIT", "drops", rows);
        validate(job, false);
        byte[] encoded = job.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (encoded.length > DropLayout.MAX_BYTES) throw new IOException("掉落物批次过大");
        return new Debit(job,encoded);
    }

    public void checkBatch(List<Drop> drops, long revision) throws IOException {
        if (!drops.isEmpty()) prepare(drops,revision);
    }

    public void send(List<Drop> drops, long revision) throws Exception {
        if (drops.isEmpty()) return;
        if (!canSend()) throw new IOException("上一批掉落物尚未接收");
        var debit=prepare(drops,revision);
        var job=debit.job();
        byte[] encoded=debit.encoded();
        if (manifest == null) AtomicFiles.atomicBytes(out, encoded);
        else {
            var basis = manifest.get();
            if (basis.layoutRevision() > revision || !basis.zoneId().toString().equals(zone) || basis.scopeEpoch() != epoch)
                throw new IOException("掉落物交接修订已失效");
            var mount=live();
            long version=mount==null ? 0 : mount.dropVersion(guest);
            try { basis.publishDropDebit(mainWorld, guest, encoded); }
            catch (IOException missing) {
                // No native removal has started. Do not debit an old snapshot
                // after a later tick may already have consumed the ground stack.
                if (mount!=null) unconfirmed=new Reservation(mount,version,UUID.fromString(job.get("tx").getAsString()));
                throw missing;
            }
        }
        debit(job, drops);
    }

    public void recover() throws Exception {
        if (unconfirmed!=null) {
            var mount=live();
            if (mount!=unconfirmed.mount) throw new IOException("掉落物预留挂载已变化");
            mount.cancelDropReservation(guest,manifest.get(),unconfirmed.version,unconfirmed.tx);
            unconfirmed=null;
            return;
        }
        var job=pending(out);
        if (job==null) return;
        if ("DEBIT".equals(job.get("state").getAsString())) debit(job, validate(job, false));
    }

    private void debit(JsonObject job, List<Drop> drops) throws Exception {
        for (var drop : drops) world.remove(drop);
        if (live()==null) world.save(drops,false);
        else world.changed(drops,false);
        job.addProperty("state", "READY");
        publish(out,job,false);
    }

    public boolean awaitingAdmission() { return admission!=null; }

    // Only this receiver may advance READY (or its own RETURN). A newer
    // version of that same mailbox proves acceptance even if the reply was
    // lost and the sender already consumed the remainder or started a new batch.
    private boolean finishAdmission() throws IOException {
        var pending=admission;
        var mount=live();
        if (mount!=pending.mount) throw new IOException("掉落物接收挂载已变化");
        if (mount.dropVersion(pending.sender)==pending.version) {
            try { mount.changeDrops(pending.sender,manifest.get(),pending.tx,pending.reply); }
            catch (IOException missing) {
                if (mount.dropVersion(pending.sender)==pending.version) throw missing;
            }
        }
        admission=null;
        return true;
    }

    public boolean receive(ZoneBounds bounds, long revision) throws Exception {
        if (admission!=null) return finishAdmission();
        // Settle one mailbox at a time. A failure in another batch must never
        // roll back entities whose native save has already been acknowledged.
        var returned = manifest == null ? null : pending(out);
        boolean returning = returned != null && "RETURN".equals(returned.get("state").getAsString());
        var job = returning ? returned : pending(in);
        if (job == null || (!returning && !"READY".equals(job.get("state").getAsString()))) return false;
        long sent = job.get("layout").getAsLong();
        if (sent > revision) return false;
        var drops = validate(job, !returning);
        var mine = new ArrayList<Drop>();
        var remainder = new JsonArray();
        for (var drop : drops) {
            if (owns(bounds, guest, drop.at())) mine.add(drop);
            else remainder.add(drop.json());
        }
        if (remainder.size() != 0) {
            // Only the original receiver may split a READY batch, and only after
            // observing an actual ownership change on the current native mount.
            if (returning || sent >= revision || manifest == null) return false;
            var basis = manifest.get();
            if (basis.state() != BlockBoxManifest.State.ACTIVE || basis.bounds() != bounds
                    || basis.layoutRevision() != revision || basis.reload(mainWorld) != basis) return false;
        }
        var mount=live();
        boolean sender=returning ? guest : !guest;
        long version=mount==null ? 0 : mount.dropVersion(sender);
        if (!mine.isEmpty()) {
            for (var drop : mine) world.install(drop);
            if (mount==null) world.save(mine,true);
            else world.changed(mine,true);
        }
        boolean complete=remainder.size()==0;
        if (!complete) {
            job.addProperty("state","RETURN");
            job.addProperty("layout",revision);
            job.add("drops",remainder);
        }
        if (mount!=null) {
            admission=new Admission(mount,sender,version,UUID.fromString(job.get("tx").getAsString()),
                complete ? null : job.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return finishAdmission();
        }
        publish(returning ? out : in,job,complete);
        return true;
    }

    private List<Drop> validate(JsonObject job, boolean incoming) throws IOException {
        UUID.fromString(job.get("tx").getAsString());
        long stamp = job.get("epoch").getAsLong();
        if (!zone.equals(job.get("zone").getAsString()) || stamp != epoch && !(columnLease && stamp > 0 && stamp < epoch)
            || job.get("layout").getAsLong() < 0 || job.get("guest").getAsBoolean() != (guest != incoming)
            || !(incoming ? peer : local).equals(job.get("source").getAsString())
            || !(incoming ? local : peer).equals(job.get("target").getAsString()))
            throw new IOException("掉落物交接归属已改变");
        var rows = job.getAsJsonArray("drops");
        if (rows.size() < 1 || rows.size() > MAX_EVACUATION) throw new IOException("掉落物批次无效");
        var ids = new HashSet<UUID>();
        var drops = new ArrayList<Drop>();
        for (var row : rows) {
            var drop = Drop.read(row.getAsJsonObject());
            if (!ids.add(drop.id())) throw new IOException("重复的掉落物");
            drop.verify(incoming ? peer : local, incoming ? local : peer);
            drops.add(drop);
        }
        return drops;
    }
}
