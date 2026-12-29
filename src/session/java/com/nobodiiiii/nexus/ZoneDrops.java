package com.nobodiiiii.nexus;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.bridge.AutoRuntime;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.runtime.DropLedger;
import com.nobodiiiii.nexus.runtime.DropPickup;
import com.nobodiiiii.nexus.runtime.SpaceMotion;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** One coordinator per integrated level. All accesses, including entity callbacks, run on its server thread. */
public abstract class ZoneDrops<E> implements DropLedger.Native, DropPickup.Native {
    private final DropPickup pickup;
    private UUID probe, invitation;
    private Point offered;
    private long nextProbe, expiry, invitedEpoch;
    protected final boolean guest;
    private final Map<E,Point> starts = new IdentityHashMap<>();
    private final Map<E,SpaceMotion.Point> emissions = new IdentityHashMap<>();
    private final Map<UUID,E> nativeSources = new HashMap<>();
    private final Map<UUID,E> arriving = new HashMap<>();
    private final Set<UUID> pendingArrival = new HashSet<>();
    private boolean inspected;
    private final Set<UUID> removing = new HashSet<>();
    protected final DropLedger ledger;
    private boolean recovered;
    private String issue;

    protected ZoneDrops(Path path, UUID zone, long epoch, boolean guest, String local, String peer,boolean nativeMount) {
        this.guest = guest;
        pickup = new DropPickup(path,guest,this,nativeMount);
        ledger = new DropLedger(path, zone, epoch, guest, local, peer, this);
    }

    protected static String peer(BlockBoxManifest manifest, boolean guest) {
        if (!guest) return manifest.targetVersion();
        var lease = AutoRuntime.remote();
        // An unbound native level may still retire an empty placement. No stack may leave it.
        return lease != null && lease.settings().has("hostVersion") ? lease.settings().get("hostVersion").getAsString() : "";
    }

    protected abstract UUID id(E entity);
    protected abstract Point position(E entity);
    protected abstract UUID storageSpace(E entity);
    protected abstract SpaceMotion.Point emission(E entity, UUID space);
    protected abstract boolean place(E entity, SpaceMotion.Point point);
    protected abstract boolean alive(E entity);
    protected abstract void moveBack(E entity, Point from);
    protected abstract Drop capture(E entity, Point from, Point at) throws Exception;
    protected abstract E find(Drop drop, boolean target) throws Exception;
    protected abstract void discard(E entity);
    protected abstract E spawn(Drop drop) throws Exception;

    protected abstract int count(E entity);
    protected abstract void count(E entity, int amount);

    public final boolean idle() { return ledger.idle() && !pickup.pending(); }

    public final void probe(ZoneSessionState.State state, Point at) {
        if (!Features.DROPS_PICKUP || state == null || state.specialOwns() != guest || !ZoneLocalSession.interactions()
            || System.nanoTime() < nextProbe || !state.bounds().nearDrops(!guest,at.x(),at.y(),at.z())) return;
        nextProbe = System.nanoTime() + 250_000_000L;
        probe = UUID.randomUUID();
        ZoneLocalSession.sendInteraction(probe, request("dropProbe", state.epoch(), at, 0));
    }

    public final void invite(UUID id, long epoch, Point at) {
        if (pickup.pending() || invitation != null && System.nanoTime() < expiry) return;
        invitation = id;
        invitedEpoch = epoch;
        offered = at;
        expiry = System.nanoTime() + 1_500_000_000L;
        ZoneLocalSession.sendInteraction(id, AtomicFiles.objectOf("kind", "dropFound", "epoch", epoch));
    }

    public final JsonObject offer(UUID id, long epoch, Point at, int mode) {
        if (!id.equals(probe)) return null;
        probe = null;
        nextProbe = System.nanoTime() + 750_000_000L;
        return request("pickup", epoch, at, mode);
    }

    private static JsonObject request(String kind, long epoch, Point p, int mode) {
        return AtomicFiles.objectOf("kind", kind, "epoch", epoch, "x", p.x(), "y", p.y(), "z", p.z(), "mode", mode);
    }

    public final boolean accepts(UUID id, long epoch, Point point) {
        if (!id.equals(invitation) || epoch != invitedEpoch || System.nanoTime() > expiry || offered.distance(point) > .5) return false;
        invitation = null;
        return true;
    }

    public interface Touch<E> {
        void load(ZoneInventoryLoan.Inventory inventory) throws Exception;
        void touch(E entity) throws Exception;
        ZoneInventoryLoan.Inventory result() throws Exception;
    }

    public final void pickup(ZoneInventoryLoan loan, List<E> candidates, Touch<E> touch) throws Exception {
        recover();
        if (candidates.isEmpty()) { loan.cancel(); return; }
        var before = new ArrayList<Drop>();
        var left = new ArrayList<Integer>();
        int bytes = 0;
        for (E entity : candidates) {
            if (before.size() == 16 || bytes >= 512 * 1024) break;
            Point at = position(entity);
            Drop drop = capture(entity, at, at);
            drop.count();
            bytes += drop.item().length();
            before.add(drop);
        }
        recovered = false;
        var entry = pickup.begin(loan);
        if (entry == null) return;
        // Reserve space for the actual stacks and a signed byte Slot tag per
        // entry. Never touch a ground entity that cannot fit in this receipt.
        int room = entry.inventory().remainingChars();
        int accepted = 0;
        for (Drop drop : before) {
            room -= drop.item().length() + ",Slot:-106b,".length();
            if (room < 0) break;
            accepted++;
        }
        if (accepted == 0) {
            pickup.commit(loan,entry.inventory(),List.of(),List.of());
            recovered = true;
            throw new IOException("拾取后的库存超出本次背包交接容量");
        }
        before.subList(accepted,before.size()).clear();
        touch.load(entry.inventory());
        try {
            for (int i = 0; i < before.size(); i++) {
                E entity = candidates.get(i);
                if (alive(entity)) touch.touch(entity);
            }
        } finally {
            // A later Forge handler can throw after an earlier stack was already taken.
            for (int i = 0; i < before.size(); i++) {
                E entity = candidates.get(i);
                left.add(alive(entity) ? count(entity) : 0);
            }
            pickup.commit(loan, touch.result(), before, left);
            recovered = true;
        }
    }

    @Override public final void apply(Drop original, int left) throws Exception {
        E entity = find(original, false);
        if (entity == null) {
            if (left > 0) throw new IOException("等待拾取余量所在的实体");
            return;
        }
        if (count(entity) == left) return;
        if (count(entity) != original.count()) throw new IOException("拾取余量与回执冲突");
        if (left == 0) discard(entity);
        else count(entity, left);
    }
    public final boolean frozen(E entity) {
        return storageSpace(entity)!=null || reserved(entity);
    }

    private boolean reserved(E entity) {
        if (!inspected) {
            try {
                ledger.pendingIds(removing, pendingArrival);
                inspected = true;
            } catch (IOException invalid) { issue = invalid.toString(); return true; }
        }
        UUID id = id(entity);
        return removing.contains(id) || arriving.containsKey(id) || pendingArrival.contains(id);
    }

    protected final void checkRetirement(int x, int y, int z) throws IOException {
        if (ledger.incomingAt(x,y,z)) throw new IOException("等待本格掉落物到达");
    }

    /** An item bounding box can overlap two queries. Charge it once to the
     * page containing the actual item position, never to a neighbouring face. */
    protected static boolean inRetiredPage(com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Slice page,
                                            double x,double y,double z) {
        int bx = (int)Math.floor(x), by = (int)Math.floor(y), bz = (int)Math.floor(z);
        return bx >> 4 == page.section.x() && by >> 4 == page.section.y() && bz >> 4 == page.section.z()
            && page.includes(true,com.nobodiiiii.nexus.zone.ZoneSpatialIndex.local(bx,by,bz));
    }

    private static Point point(SpaceMotion.Vector v) { return new Point(v.x(),v.y(),v.z()); }

    /** Called before native insertion and again by the entity tick fence. The moving
     * grid is a storage address, never a starting point for a sweep across terrain.
     * If the pose is temporarily unavailable, keep the native entity and retry. */
    public final boolean watch(E entity, ZoneBounds bounds) {
        if (reserved(entity)) return false;
        UUID space=storageSpace(entity);
        if (space!=null) {
            if (emissions.containsKey(entity)) return false;
            var target=emission(entity,space);
            if (target==null) return false;
            if (!DropLedger.owns(bounds,guest,point(target.physical()))) {
                // The peer owns the landing. Keep the source in its loaded section
                // until the ordinary drop ledger debits it; never create a second copy.
                starts.putIfAbsent(entity,position(entity));
                emissions.put(entity,target);
                return false;
            }
            if (!place(entity,target)) {
                Count.SPACE_DROP_DEFERRED.hit();
                return false;
            }
            Count.SPACE_DROP_TRANSFORMED.hit();
        }
        Point start = position(entity);
        starts.putIfAbsent(entity, start);
        return DropLedger.owns(bounds, guest, start);
    }

    @Override public final void remove(Drop drop) throws Exception {
        removing.add(drop.id());
        E entity = nativeSources.get(drop.id());
        if (entity == null || !alive(entity)) entity = find(drop, false);
        if (entity != null) discard(entity);
    }

    @Override public final void install(Drop drop) throws Exception {
        E entity = find(drop, true);
        if (entity == null) entity = spawn(drop);
        if (entity == null || !alive(entity) || !id(entity).equals(drop.id()))
            throw new IOException("原生端拒绝接收掉落物 " + drop.id());
        arriving.put(drop.id(), entity);
    }

    private void recover() throws Exception {
        if (!recovered) {
            ledger.recover();
            if (pickup.pending()) pickup.recover(Path.of(System.getProperty("nexus.ipcAuthority")));
            removing.clear();
            nativeSources.clear();
            recovered = true;
        }
    }

    private void send(List<Drop> batch, long revision) throws Exception {
        recovered = false;
        ledger.send(batch, revision);
        removing.clear();
        nativeSources.clear();
        recovered = true;
    }

    public final void receive(ZoneBounds bounds, long revision) throws IOException {
        try {
            recover();
            if (ledger.receive(bounds, revision)) {
                arriving.clear();
                pendingArrival.clear();
                inspected = false;
            }
        } catch (Exception failure) {
            // A fully installed batch may already have been acknowledged by the
            // owner. Keep it frozen and retry only the receipt on this mount.
            if (ledger.awaitingAdmission()) throw new IOException("掉落物等待接收回执", failure);
            // A partially admitted batch must not be visible to hoppers, merges or native
            // player collision on the next tick. READY still owns every stack in this batch.
            for (E entity : arriving.values()) if (alive(entity)) discard(entity);
            arriving.clear();
            throw new IOException("掉落物等待原生端确认 " + failure.getMessage(), failure);
        }
    }

    private List<Drop> departing(Iterable<E> entities, ZoneBounds after, boolean reserve) throws Exception {
        var batch = new ArrayList<Drop>();
        for (E entity : entities) {
            if (!alive(entity)) continue;
            Point at = position(entity);
            if (DropLedger.owns(after, guest, at)) continue;
            if (reserve && (frozen(entity) || !ledger.canSend())) throw new IOException("正在结算其他掉落物");
            Drop drop = capture(entity, at, at);
            if (reserve) ledger.check(drop);
            batch.add(drop);
            if (reserve) nativeSources.put(drop.id(), entity);
        }
        return batch;
    }

    protected final BoxMigration.DropCheck checkDepartures(List<E> entities) {
        if (entities.isEmpty()) return null;
        return (after,revision) -> {
            if (!ledger.idle()) throw new BoxMigration.Pending("掉落物尚未结清");
            try { ledger.checkBatch(departing(entities,after,false),revision); }
            catch (IOException | IllegalArgumentException invalid) {
                throw new BoxMigration.Declined("选区内的掉落物无法交接，请先取回物品。"+invalid.getMessage());
            } catch (Exception failed) { throw new IOException("掉落物预检失败",failed); }
        };
    }

    /** Called before committing a new layout. The peer cannot admit this batch under the old revision. */
    public final void evacuate(Iterable<E> entities, ZoneBounds after, long revision) throws IOException {
        try {
            recover();
            var batch = departing(entities,after,true);
            if (!batch.isEmpty()) send(batch, revision);
        } catch (Exception failure) { throw new IOException("掉落物尚未交接，保留原归属", failure); }
        finally { if (recovered) nativeSources.clear(); }
    }

    public final void tick(ZoneBounds bounds, long revision, boolean live) {
        tick(bounds,revision,live,true);
    }

    /** Drain acknowledged arrivals while a save cut forbids new ownership changes. */
    public final void tick(ZoneBounds bounds, long revision, boolean live, boolean acceptNew) {
        var diagnostics = ZoneLocalSession.platform().bridge().diagnostics;
        try {
            issue = null;
            recover();
            if (live) receive(bounds, revision);
            // With transfer disabled the ownership fence still needs the
            // previous position. Never strand a frozen stack on the other side.
            boolean sending = Features.DROPS_TRANSFER && live && acceptNew && ledger.canSend();
            var batch = new ArrayList<Drop>();
            int bytes = 0, projected = 0;
            for (var entry : starts.entrySet()) {
                E entity = entry.getKey();
                if (!alive(entity) || reserved(entity)) continue;
                Point from = entry.getValue();
                var emission=emissions.get(entity);
                Point to = emission==null ? DropLedger.crossing(bounds, guest, from, position(entity))
                    : point(emission.physical());
                if (to == null) continue;
                if (emission!=null && (!from.equals(position(entity)) || DropLedger.owns(bounds,guest,to))) continue;
                if (sending && batch.size() < DropLedger.LIMIT && bytes < 512 * 1024) {
                    try {
                        Drop drop = capture(entity, from, to);
                        if (emission!=null) drop=drop.withVelocity(point(emission.velocity()));
                        ledger.check(drop);
                        nativeSources.put(drop.id(), entity);
                        batch.add(drop);
                        if (emission!=null) projected++;
                        bytes += drop.item().length();
                        continue;
                    } catch (Exception unsupported) { issue = unsupported.toString(); }
                }
                // Keep a live stack on the last native side. A foreign spawn has no previous local position.
                if (emission!=null) Count.SPACE_DROP_DEFERRED.hit();
                else if (DropLedger.owns(bounds, guest, from)) moveBack(entity, from);
            }
            if (!batch.isEmpty()) {
                send(batch, revision);
                Count.SPACE_DROP_TRANSFORMED.add(projected);
            }
        } catch (Exception failed) { issue = failed.toString(); }
        finally {
            starts.clear();
            emissions.clear();
            if (recovered) nativeSources.clear();
            if (issue == null) diagnostics.remove("zoneDrops");
            else diagnostics.put("zoneDrops", issue);
        }
    }
}
