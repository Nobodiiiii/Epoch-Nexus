package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.Features;
import com.nobodiiiii.nexus.bridge.RuntimeDiagnostics.Count;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.terrain.TerrainCell.State;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;

import java.io.IOException;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** A placement commits its actual writes together. Each resulting cell retires independently. */
public final class SingleCellLedger {
    public interface World {
        boolean live();
        default boolean hostsSpace() { return false; }
        boolean available(long at);
        boolean loaded(long at);
        void load(long at);
        boolean air(long at);
        default Runnable replacement(long at,State expected) { return null; }
        boolean proxy(long at);
        boolean holdsResources(long at);
        boolean peerRetains(long at);
        default void evacuateDrops(long at, BlockBoxManifest next) throws IOException {}
        void project(long at, int flags);
        Runnable snapshot(long at);
    }

    private final BoxMigration.Side side;
    private final World world;
    private final LinkedHashSet<Long> checkAir = new LinkedHashSet<>();
    private final LinkedHashSet<Long> deferred = new LinkedHashSet<>();
    private final ArrayDeque<ZoneSpatialIndex.Section> recovery = new ArrayDeque<>();
    private static final int RETIRE_BATCH = 128;
    private UUID loan;
    private final LinkedHashSet<Long> reserved = new LinkedHashSet<>();
    private final LinkedHashMap<Long,Runnable> replacements = new LinkedHashMap<>();
    private Placement placing;
    private static final class Placement {
        final BlockBoxManifest base;
        final UUID space;
        final LongPredicate authorize;
        final LinkedHashMap<Long, Runnable> undo = new LinkedHashMap<>();
        final LinkedHashSet<Long> acquired = new LinkedHashSet<>();
        final LinkedHashMap<Long,State> observed = new LinkedHashMap<>();
        final ArrayList<Runnable> notifications = new ArrayList<>();
        boolean failed, rollingBack;
        Placement(BlockBoxManifest base, UUID space, LongPredicate authorize) {
            this.base = base;
            this.space = space;
            this.authorize = authorize;
        }
    }
    private String issue;

    public SingleCellLedger(BoxMigration.Side side, World world) {
        this.side = side;
        this.world = world;
        recoverPages(side.manifest());
    }

    // A saved claim or a completed region transfer may already cover empty
    // storage. Neither produces a new block change on the current owner.
    private void recoverPages(BlockBoxManifest layout) {
        var pages = new LinkedHashSet<>(layout.bounds().cells().sections());
        pages.addAll(layout.aligned().sections());
        recovery.clear();
        recovery.addAll(pages);
    }

    public String issue() { return issue; }
    public boolean reserved(long at) { return loan != null && reserved.contains(at); }
    public boolean waitingForReceipt() { return loan != null; }

    private boolean owns(long at, UUID space) {
        return side.manifest().ownsCell(at, side.special(), world.hostsSpace(), space);
    }

    private boolean matchesSpace(long at, UUID space) {
        var layout = side.manifest();
        var bound = layout.spaces().get(at);
        if (bound != null) return bound.equals(space);
        if (space == null) return true;
        var area = layout.bounds().storageSpace(ZoneCells.x(at)>>4,ZoneCells.z(at)>>4);
        return area==null ? !layout.claimed(at) : area.equals(space);
    }

    private boolean current(long revision) {
        var before = side.manifest();
        return world.live() && (!side.saving() || loan != null || placing != null)
            && before.state() == BlockBoxManifest.State.ACTIVE && before.layoutRevision() == revision;
    }

    private boolean eligible(long at, int count) {
        var before = side.manifest();
        return count < ZoneCells.LIMIT && !before.claimed(at)
            && GameVersion.height(before.targetVersion()).includes(ZoneCells.y(at) >> 4) && world.available(at);
    }

    // Only an actual foreign write requires a grant. The support callback and
    // writes to cells already owned by the executor retain their native result.
    private static boolean mayAcquire(UUID space) {
        return Features.ITEM_PLACEMENT && (space == null || Features.SPACE_PLACEMENT);
    }

    /** Keep the source layout stable, but do not preselect or freeze any position. */
    public boolean begin(UUID id, long revision) {
        side.requireThread();
        if (id == null || loan != null || placing != null || !current(revision)) return false;
        loan = id;
        return true;
    }

    public boolean reserve(UUID id, long at, long revision) {
        return reserve(id, at, revision, null);
    }

    public boolean reserve(UUID id, long at, long revision, UUID space) {
        return reserve(id,at,revision,space,null);
    }

    public boolean reserve(UUID id, long at, long revision, UUID space,State expected) {
        side.requireThread();
        if (loan == null || !loan.equals(id) || !current(revision) || !owns(at,space)) return false;
        if (reserved.contains(at)) return true;
        if (!mayAcquire(space) || !eligible(at, reserved.size()) || !world.loaded(at)) return false;
        Runnable retire=null;
        if (!world.air(at)) {
            if (space!=null || expected==null || world.holdsResources(at)) return false;
            retire=world.replacement(at,expected);
            if (retire==null) return false;
        } else if (expected!=null) return false;
        if (!side.special()) {
            var mount=LiveMount.find(side.mainWorld(),side.manifest().zoneId());
            if (mount!=null && !mount.reserve(id,side.manifest(),at,space)) return false;
        }
        if (retire!=null) replacements.put(at,retire);
        return reserved.add(at);
    }

    /** Run before the new projection samples a cell that just changed owner.
     * A cancelled or partial native use leaves the other original cells intact. */
    public void layoutChanged(BlockBoxManifest previous) {
        var layout = side.manifest();
        if (layout.state() == BlockBoxManifest.State.ACTIVE && previous.state() != layout.state())
            recoverPages(layout);
        if (replacements.isEmpty()) return;
        var it=replacements.entrySet().iterator();
        while (it.hasNext()) {
            var entry=it.next();
            if (owns(entry.getKey(),null)) continue;
            entry.getValue().run();
            it.remove();
        }
    }

    public void release(UUID id) throws IOException {
        if (!id.equals(loan)) return;
        // Read the committed manifest even if projection traffic has not arrived yet.
        BoxMigration.refresh(side);
        if (!side.special()) {
            var mount=LiveMount.find(side.mainWorld(),side.manifest().zoneId());
            if (mount!=null) mount.release(id);
        }
        reserved.clear();
        replacements.clear();
        loan = null;
    }

    public boolean accepts(long support, long revision, int flags) {
        return accepts(support, revision, flags, null);
    }

    public boolean accepts(long support, long revision, int flags, UUID space) {
        if (loan != null || placing != null || !current(revision) || !matchesSpace(support,space)
            || owns(support,space) != (flags == 0)
            || !world.available(support) || ProxyBlockFlags.unpack(flags).capabilityMask() != 0) return false;
        if (!world.loaded(support)) world.load(support);
        return flags == 0 ? !world.air(support) && !world.proxy(support) : world.air(support) || world.proxy(support);
    }

    public boolean active() { return placing != null; }
    public boolean hasWrites() { return placing!=null && !placing.undo.isEmpty(); }
    public boolean placing() { return active() && !placing.rollingBack; }
    public boolean failed() { return placing != null && placing.failed; }
    private boolean reject(long at, Count cause) {
        cause.hit(at, null);
        return reject();
    }
    public boolean reject() {
        if (placing()) placing.failed = true;
        return false;
    }
    public boolean acquired(long at) { return placing != null && placing.acquired.contains(at); }

    /** Forge dispatches notifications before the captured writes have a committed owner. */
    public void neighbor(NeighborUpdates queue, NeighborUpdates.Update call) {
        if (placing==null || placing.undo.isEmpty()) queue.enqueue(call);
        else if (placing()) placing.notifications.add(() -> queue.enqueue(call));
    }

    void observed(long at,State state) {
        if (!placing()) return;
        if (!state.exact() || state.equals(com.nobodiiiii.nexus.terrain.TerrainCell.AIR_STATE)) placing.observed.remove(at);
        else placing.observed.put(at,state);
    }

    public State observed(long at) { return placing==null ? null : placing.observed.get(at); }

    /** Called only for actual block writes in the native item capture, never for a read or a tick. */
    public boolean write(long at) {
        side.requireThread();
        var tx = placing;
        if (tx == null || tx.rollingBack || tx.failed) return false;
        if (tx.undo.containsKey(at)) return true;
        boolean local = owns(at,tx.space);
        if (!local && !mayAcquire(tx.space)) return reject(at, Count.WORLD_NOT_AUTHORIZED);
        if (side.manifest() != tx.base) return reject(at, Count.WORLD_LAYOUT_CHANGED);
        if (!matchesSpace(at,tx.space) || !world.available(at)) return reject(at, Count.WORLD_UNAVAILABLE);
        if (!world.loaded(at)) world.load(at);
        if (!local) {
            if (!eligible(at, tx.acquired.size())) return reject(at, Count.WORLD_NOT_ELIGIBLE);
            if (!world.air(at)) return reject(at, Count.WORLD_OCCUPIED);
            if (!tx.authorize.test(at)) return reject(at, Count.WORLD_NOT_AUTHORIZED);
        }
        tx.undo.put(at, world.snapshot(at));
        if (!local) tx.acquired.add(at);
        return true;
    }

    public boolean place(long support, long revision, int flags, LongPredicate authorize,
                         BooleanSupplier nativeUse) throws IOException {
        return place(support, revision, flags, null, authorize, nativeUse);
    }

    public boolean place(long support, long revision, int flags, UUID space, LongPredicate authorize,
                         BooleanSupplier nativeUse) throws IOException {
        side.requireThread();
        if (!accepts(support, revision, flags, space)) {
            Count.WORLD_SUPPORT_CHANGED.hit(support, null);
            return false;
        }
        var before = side.manifest();
        var tx = new Placement(before, space, authorize);
        boolean temporary = flags != 0 && world.air(support);
        boolean committed = false;
        try {
            if (temporary) world.project(support, flags);
            placing = tx;
            if (!nativeUse.getAsBoolean() || tx.failed) return false;
            // A native support callback may itself have moved blocks and committed
            // a layout. With no captured item writes its own result is final.
            if (tx.undo.isEmpty()) {
                committed = true;
                return true;
            }
            if (side.manifest() != before || !current(revision)) {
                Count.WORLD_LAYOUT_CHANGED.hit(support, null);
                return false;
            }
            var edits = new LinkedHashMap<Long,UUID>();
            for (long p : tx.acquired) {
                if (!world.air(p) && !world.proxy(p)) edits.put(p,space);
            }
            if (!tx.acquired.isEmpty() && edits.isEmpty()) {
                Count.WORLD_PLACEMENT_REJECTED.hit(support, null);
                return false;
            }
            BlockBoxManifest next;
            try { next = edits.isEmpty() ? before : before.placeInSpace(edits,side.special()); }
            catch (IllegalArgumentException full) {
                Count.WORLD_PLACEMENT_REJECTED.hit(support, null);
                return false;
            }
            if (next != before) next.replace(side.mainWorld(), before);
            committed = true;
            placing = null;
            if (next != before) side.refresh(next);
            return true;
        } finally {
            try {
                if (!committed) {
                    tx.rollingBack = true;
                    var undo = new ArrayList<>(tx.undo.values());
                    RuntimeException failure = null;
                    for (int i = undo.size() - 1; i >= 0; i--) {
                        try { undo.get(i).run(); }
                        catch (RuntimeException error) {
                            if (failure == null) failure = error;
                            else failure.addSuppressed(error);
                        }
                    }
                    if (failure != null) throw failure;
                }
            } finally {
                placing = null;
                if (committed) for (var notify : tx.notifications) notify.run();
                if (temporary && world.proxy(support) && (!committed || !side.manifest().bounds().isBoundaryBlock(
                        ZoneCells.x(support), ZoneCells.y(support), ZoneCells.z(support)))) world.project(support, 0);
            }
        }
    }

    // Retention records how the claim arose. In either direction only the
    // current writer may release it, after checking native storage at settlement.
    private boolean mayRetire(BlockBoxManifest current, long at) {
        return current.claimed(at) && current.ownsCell(at, side.special(), world.hostsSpace(), null);
    }

    public void changed(long at) {
        if (mayRetire(side.manifest(), at)) {
            if (!deferred.isEmpty()) deferred.remove(at);
            checkAir.add(at);
        }
    }

    /** The native container can unload its last section before the next server tick. */
    public boolean releaseMoved(ZoneCells sources) throws IOException {
        side.requireThread();
        var before=side.manifest();
        var candidates=new ArrayList<Long>(sources.size());
        for (long at:sources.positions()) {
            if (loan!=null || placing!=null || !before.spaces().containsKey(at) || !mayRetire(before,at)
                    || !world.loaded(at) || world.peerRetains(at) || !world.air(at) || world.holdsResources(at)) return false;
            candidates.add(at);
        }
        if (!retire(before,candidates,true)) return false;
        checkAir.removeAll(candidates);
        deferred.removeAll(candidates);
        return true;
    }

    private void checkPage() {
        var key = recovery.pollFirst();
        if (key == null) return;
        var layout = side.manifest();
        var bounds = layout.bounds();
        BitSet bits = bounds.cells().mask(key);
        bits.or(layout.aligned().mask(key));
        // The exterior mask is only a shell. The main side owns the full
        // complement of the guest's mask, including holes inside a region.
        var slice = bounds.spatial().slice(key.x(),key.y(),key.z());
        if (side.special()) {
            if (slice == null) return;
            bits.and(slice.mask(true));
        } else if (slice != null) bits.andNot(slice.mask(true));
        if (bits.isEmpty()) return;
        if (!world.loaded(ZoneCells.pack(key.blockX(0),key.blockY(0),key.blockZ(0)))) {
            recovery.addLast(key);
            return;
        }
        // Keep dense occupied pages out of the queue. The normal retirement
        // pass rechecks ownership and air in case the block was replaced.
        for (int i = bits.nextSetBit(0); i >= 0; i = bits.nextSetBit(i+1)) {
            long at = ZoneCells.pack(key.blockX(i),key.blockY(i),key.blockZ(i));
            if (world.air(at) && (deferred.isEmpty() || !deferred.contains(at))) checkAir.add(at);
        }
    }

    public void tick() {
        if (loan != null || placing != null) return;
        if (checkAir.size() < RETIRE_BATCH) {
            // A full batch waiting on unloaded columns or remote custody must
            // not prevent the next recovery page from entering the queue.
            if (!deferred.isEmpty()) {
                var it=deferred.iterator();
                while (checkAir.size()<RETIRE_BATCH && it.hasNext()) {
                    checkAir.add(it.next());
                    it.remove();
                }
            }
            checkPage();
        }
        if (checkAir.isEmpty()) return;
        var before = side.manifest();
        var candidates = new ArrayList<Long>();
        int remaining = Math.min(4096, checkAir.size());
        while (remaining-- > 0 && candidates.size() < RETIRE_BATCH && !checkAir.isEmpty()) {
            // Native reads can enqueue other changes. Do not hold an iterator across them.
            var it=checkAir.iterator();
            Long at = it.next();
            it.remove();
            if (!mayRetire(before, at)) continue;
            if (!world.loaded(at) || world.peerRetains(at)) deferred.add(at);
            else if (world.air(at)) candidates.add(at);
        }
        if (candidates.isEmpty()) return;
        // Only a quiet transfer ledger permits a combined evacuation. In-flight
        // drops still use the per-position admission check, with no global stall.
        if (candidates.size() > 1 && !side.transfersIdle()) {
            checkAir.addAll(candidates.subList(1,candidates.size()));
            candidates.subList(1,candidates.size()).clear();
        }
        try {
            if (!retire(before,candidates)) deferred.addAll(candidates);
        } catch (IOException failed) {
            issue = failed.toString();
            deferred.addAll(candidates);
        }
    }

    private boolean retire(BlockBoxManifest before, ArrayList<Long> candidates) throws IOException {
        return retire(before,candidates,false);
    }

    private boolean retire(BlockBoxManifest before,ArrayList<Long> candidates,boolean together) throws IOException {
        var mask = new ZoneCells.Builder();
        for (long at : candidates) mask.set(at,true);
        var removed = mask.build();
        var next = before.released(removed);
        var retired = new LinkedHashSet<Long>();
        var blocked = new LinkedHashSet<Long>();
        if (side.special()) for (long at : candidates) for (int i = 0; i < 6; i++) {
            int x = ZoneCells.x(at) + (i == 4 ? -1 : i == 5 ? 1 : 0);
            int y = ZoneCells.y(at) + (i == 0 ? -1 : i == 1 ? 1 : 0);
            int z = ZoneCells.z(at) + (i == 2 ? -1 : i == 3 ? 1 : 0);
            if (!exterior(before.bounds(), x, y, z) || exterior(next.bounds(), x, y, z)) continue;
            long near = ZoneCells.pack(x, y, z);
            if (!world.available(near) || !world.proxy(near)) continue;
            if (world.holdsResources(near)) {
                blocked.add(at);
                continue;
            }
            retired.add(near);
        }
        if (!blocked.isEmpty()) {
            if (together) return false;
            deferred.addAll(blocked);
            candidates.removeAll(blocked);
            // A held port may still be on the new exterior. Recheck the reduced
            // batch before removing proxies or committing any drop handoff.
            return candidates.isEmpty() || retire(before, candidates);
        }
        var flipped = removed.subtract(before.aligned());
        if (flipped.size() == 1) world.evacuateDrops(flipped.positions()[0], next);
        else if (!flipped.isEmpty()) {
            var area = ZoneBounds.emptyBox(0,0,0).withCells(flipped);
            side.departDrops(area, next.bounds(), next.layoutRevision());
        }
        next.replace(side.mainWorld(), before);
        for (long p : retired) world.project(p, 0);
        side.refresh(next);
        issue = null;
        return true;
    }

    private static boolean exterior(ZoneBounds bounds, int x, int y, int z) {
        var slice = bounds.spatial().slice(x >> 4, y >> 4, z >> 4);
        return slice != null && slice.includes(false, ZoneSpatialIndex.local(x, y, z));
    }
}
