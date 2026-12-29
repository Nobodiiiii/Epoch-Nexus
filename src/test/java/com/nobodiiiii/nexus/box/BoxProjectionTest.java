package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class BoxProjectionTest {
    public static void main(String[] args) throws Exception {
        geometry();
        singleBlocks();
        capacity(false);
        capacity(true);
        incremental();
        validation();
        slicedInstallation();
        System.out.println("PASS face masks, 64-column exchange, sparse revisions, edits, stale packets and reconnect digests");
    }

    private static ZoneBounds part(int x, int z) {
        return ZoneBounds.blockBox(x, -64, z, x + 15, 319, z + 15).identified(UUID.randomUUID(), true);
    }

    static BlockBoxManifest manifest(ZoneBounds shape) {
        return new BlockBoxManifest(UUID.randomUUID(), shape, "host", "guest", "1.18.2",
            BlockBoxManifest.State.ACTIVE, 4, 1);
    }

    private static void geometry() {
        var parts = List.of(ZoneBounds.blockBox(-18, -19, -8, 2, -2, 13), ZoneBounds.blockBox(3, -19, 7, 12, 0, 18),
            ZoneBounds.blockBox(-18, 0, -4, -10, 10, 7), ZoneBounds.blockBox(0, -1, -8, 2, 24, 5));
        var shape = ZoneBounds.union(parts);
        var index = shape.spatial();
        int inside = 0, exterior = 0;
        for (int x = -20; x <= 15; x++) for (int z = -10; z <= 21; z++) for (int y = -21; y <= 26; y++) {
            boolean owned = direct(parts, x, y, z);
            boolean outside = !owned && (direct(parts, x+1, y, z) || direct(parts, x-1, y, z)
                || direct(parts, x, y+1, z) || direct(parts, x, y-1, z)
                || direct(parts, x, y, z+1) || direct(parts, x, y, z-1));
            var slice = index.slice(x >> 4, y >> 4, z >> 4);
            int local = ZoneSpatialIndex.local(x, y, z);
            check(owned == index.owns(x,y,z) && owned == shape.contains(x+.2,y+.5,z+.75), "half-open ownership");
            check(outside == (slice != null && slice.includes(false, local)), "exterior mask");
            if (owned) inside++;
            if (outside) exterior++;
        }
        check(total(index, true) == inside && total(index, false) == exterior, "no duplicate faces");
        var sparse = new ZoneBounds(List.of(new com.nobodiiiii.nexus.bridge.ChunkKey(-1, -2),
            new com.nobodiiiii.nexus.bridge.ChunkKey(1, 1)), -64, 320);
        check(total(sparse.spatial(), true) == 2*384*256 && total(sparse.spatial(), false) == 2*384*64, "column masks");
        var single = part(0, 0).spatial();
        check(single.projectionColumns().size() == 5 && single.projects(1, 0) && !single.projects(1, 1),
            "ticket only columns touching a face");
        var one = ZoneBounds.blockBox(0, 64, 0, 0, 64, 0).spatial();
        var adjacent = ZoneBounds.blockBox(1, 64, 0, 1, 64, 0).spatial();
        var gap = ZoneBounds.blockBox(2, 64, 0, 2, 64, 0).spatial();
        var old = one.slice(0, 4, 0);
        int contact = ZoneSpatialIndex.local(1, 64, 0);
        check(!old.retiredExterior(adjacent).get(contact) && !old.retiredExterior(gap).get(contact)
            && old.retiredExterior(gap).get(ZoneSpatialIndex.local(0, 64, 1)), "retain native and shared borders");
        var corner = part(-30_000_000, -30_000_000);
        check(total(corner.spatial(),false) == 384*32, "world edge clipping");
        check(total(corner.spatial(0, 256),true) == 256*256, "dimension clipping");
    }

    private static boolean direct(List<ZoneBounds> parts, int x, int y, int z) {
        for (var b : parts) if (b.ownsBlock(x, y, z)) return true;
        return false;
    }

    private static int total(ZoneSpatialIndex index, boolean special) {
        return index.sections().stream().mapToInt(s -> s.count(special)).sum();
    }

    private static final class Side implements ProxySections.Access {
        final boolean special;
        BlockBoxManifest box;
        ProxySections pages;
        BoxExchange exchange;
        final ArrayDeque<byte[]> sent = new ArrayDeque<>();
        boolean loaded = true, busy, backpressure;
        int reads, writes, deltaCells, changedValue = 19;
        int changedX = 0;
        Side(boolean special) { this.special = special; }

        void mount(BlockBoxManifest next) {
            box = next;
            pages = new ProxySections(next.bounds().spatial(), special, pages);
            connect();
        }

        void connect() {
            reads = writes = deltaCells = 0;
            sent.clear();
            exchange = new BoxExchange(pages, this, msg -> {
                if (backpressure && msg instanceof BoxWire.Delta) return false;
                if (msg instanceof BoxWire.Delta data) for (var p : data.pages()) deltaCells += p.size();
                sent.add(BoxWire.encode(box, msg));
                return true;
            });
        }

        void deliver(Side other, long now) throws IOException {
            while (!sent.isEmpty()) {
                var msg = BoxWire.decode(other.box, sent.removeFirst());
                if (msg != null) other.exchange.receive(msg, now, unused -> { throw new AssertionError(); });
            }
        }

        @Override public boolean loaded(Section s) { return loaded; }
        @Override public int read(boolean local, int x, int y, int z) {
            if (!local) return 0;
            reads++;
            return x == changedX && y == 0 && z == 0 ? changedValue : 19;
        }
        @Override public boolean canInstall(int x, int y, int z, int packed) { return !busy; }
        @Override public void install(int x, int y, int z, int packed) {
            if (box.bounds().ownsBlock(x, y, z) == special) throw new AssertionError("overwrote native cell");
            writes++;
        }
    }

    private static long clock;
    private static void tick(Side host, Side guest) throws Exception {
        clock += TimeUnit.MILLISECONDS.toNanos(50);
        host.exchange.tick(true, clock);
        guest.exchange.tick(true, clock);
        host.deliver(guest, clock);
        guest.deliver(host, clock);
    }

    private static int sync(Side host, Side guest) throws Exception {
        for (int i = 1; i <= 2400; i++) {
            tick(host,guest);
            if (host.exchange.ready(clock) && guest.exchange.ready(clock)) return i;
        }
        throw new AssertionError("projection did not converge");
    }

    private static void singleBlocks() throws Exception {
        var host = new Side(false);
        var guest = new Side(true);
        var empty = manifest(ZoneBounds.emptyBox(7, 64, 4));
        host.mount(empty);
        guest.mount(empty);
        sync(host, guest);
        check(host.reads == 0 && guest.reads == 0 && guest.exchange.drained(), "inventory-only world has no projections");
        var single = empty.single(0, true);
        host.mount(single);
        guest.mount(single);
        sync(host, guest);
        check(host.writes == 1 && guest.writes == 6, "one owned cell and six projected neighbours");
        host.busy = true;
        guest.changedValue = 0;
        guest.pages.changed(0, 0, 0);
        for (int t = 0; t < 6; t++) tick(host, guest);
        check(!guest.exchange.drained(), "cannot retire a block whose proxy still holds resources");
        host.busy = false;
        for (int t = 0; t < 6; t++) tick(host, guest);
        check(guest.exchange.drained() && host.writes == 2, "air received before ownership is returned");
        var retired = single.single(0, false);
        check(BoxWire.decode(retired, BoxWire.encode(single, new BoxWire.State(1, true, true))) == null,
            "stale projection is not accepted on the same manual geometry");
        host.mount(retired);
        guest.mount(retired);
        sync(host, guest);
        check(host.writes == 0 && guest.writes == 0, "empty after removal");
    }

    private static void capacity(boolean dispersed) throws Exception {
        var parts = new ArrayList<ZoneBounds>();
        int step = dispersed ? 32 : 16;
        for (int i = 0; i < 64; i++) parts.add(part((i % 8) * step, (i / 8) * step));
        var box = manifest(ZoneBounds.union(parts));
        int exterior = (dispersed ? 64*64 : 128*4) * 384;
        Side host = new Side(false), guest = new Side(true);
        host.mount(box); guest.mount(box);
        int ticks = sync(host, guest);
        check(host.reads == exterior && guest.reads == 6291456, "scan budget");
        check(host.writes == guest.reads && guest.writes == host.reads, "one install per initial flag");
        System.out.printf("64 columns separated=%s exterior=%d interior=%d model ticks=%d%n", dispersed, host.reads, guest.reads, ticks);
        host.connect(); guest.connect();
        check(sync(host, guest) < 8 && host.reads + guest.reads + host.deltaCells + guest.deltaCells == 0, "warm reconnect");
        check(!guest.exchange.ready(clock + TimeUnit.SECONDS.toNanos(6)), "stale heartbeat");
    }

    private static void incremental() throws Exception {
        var first = manifest(part(0,0));
        Side host = new Side(false), guest = new Side(true);
        host.mount(first); guest.mount(first);
        guest.loaded = false;
        for (int i = 0; i < 4; i++) tick(host, guest);
        check(!host.exchange.ready(clock) && !guest.exchange.ready(clock), "unloaded chunks");
        guest.loaded = true;
        host.busy = true;
        for (int i = 0; i < 18; i++) tick(host, guest);
        check(!host.exchange.ready(clock) && !guest.exchange.ready(clock) && host.writes == 0, "custody held");
        check(host.exchange.negotiated(clock) && guest.exchange.negotiated(clock), "old receipts can settle before first projection");
        check(!host.exchange.negotiated(clock + TimeUnit.SECONDS.toNanos(6)), "settlement requires a fresh heartbeat");
        host.busy = false;
        sync(host, guest);
        int base = guest.deltaCells;
        guest.backpressure = true;
        guest.changedValue = 0;
        guest.pages.changed(0,0,0);
        tick(host, guest);
        check(guest.deltaCells == base, "full queue");
        guest.backpressure = false;
        tick(host,guest); tick(host,guest);
        check(guest.deltaCells == base + 1 && host.writes == base + 1, "sparse delta delivered once");
        guest.pages.changed(0,0,0);
        tick(host,guest);
        check(guest.deltaCells == base + 1, "unchanged flag not resent");
        for (int level : new int[]{0, 3, 8, 15}) {
            guest.changedValue = ProxyBlockFlags.liquid(false, level).pack();
            guest.pages.changed(0,0,0);
            tick(host,guest); tick(host,guest);
        }
        check(guest.deltaCells == base + 4 && host.writes == base + 4,
            "one delta per changed liquid sample, falling levels deduplicated");
        guest.changedValue = 3;
        guest.pages.changed(0,0,0);
        guest.exchange.tick(true, clock);
        // Simulate a socket lost before this frame reaches the other server.
        host.connect(); guest.connect();
        sync(host,guest);
        check(guest.deltaCells == 4096 && host.writes == 1, "only mismatching section on reconnect");
        var next = first.edit(part(96,96), true).transition(BlockBoxManifest.State.ACTIVE);
        host.mount(next); guest.mount(next);
        sync(host,guest);
        check(host.reads == 64*384 && guest.reads == 256*384, "unrelated old pages retained");
        check(host.deltaCells == 64*384 && guest.deltaCells == 256*384, "edit transmits only new pages");
        var removed = next.edit(next.bounds().parts().get(1), false).transition(BlockBoxManifest.State.ARCHIVED);
        host.mount(removed); guest.mount(removed);
        sync(host,guest);
        check(host.reads + guest.reads + host.deltaCells + guest.deltaCells == 0, "no rescan after remote part removal");
        var adjacent = removed.edit(part(16,0), true).transition(BlockBoxManifest.State.ACTIVE);
        host.mount(adjacent); guest.mount(adjacent);
        sync(host,guest);
        check(total(adjacent.bounds().spatial(),false) == 96*384 && guest.reads == 2*256*384,
            "new internal face invalidates both adjacent sections");
    }

    private static void slicedInstallation() {
        var box = manifest(part(0, 0));
        var host = new Side(false);
        host.mount(box);
        while (!host.pages.readyToAnnounce()) host.pages.sample(host, BoxWire.MAX_CELLS, Long.MAX_VALUE);
        var cells = new BitSet();
        cells.set(0, 128);
        var values = new short[128];
        Arrays.fill(values, (short) 19);
        var key = new Section(0, 0, 0);
        var patch = new BoxWire.Delta(1, List.of(new BoxWire.Page(key, 1, cells, values)));
        for (int i = 0; i < 2; i++)
            check(!host.pages.apply(host, patch, Long.MIN_VALUE) && host.writes == 0, "preflight across ticks");
        check(!host.pages.apply(host, patch, Long.MIN_VALUE) && host.writes == 64, "bounded installation");
        host.busy = true;
        check(!host.pages.apply(host, patch) && host.writes == 64, "recovering custody defers ACK");
        host.busy = false;
        var original = host.pages.hello().installed().get(key);
        host.connect();
        while (!host.pages.readyToAnnounce()) host.pages.sample(host, BoxWire.MAX_CELLS, Long.MAX_VALUE);
        check(original.equals(host.pages.hello().installed().get(key)), "interrupted install preserves actual digest");
        check(host.pages.apply(host, patch) && host.writes == 64, "reconnect installs only missing cells");
        check(!original.equals(host.pages.hello().installed().get(key)), "completed digest");
        check(host.pages.nextProjection(key, 127) == 127 && host.pages.nextProjection(key, 128) == -1, "skip known air");
        host.pages.reload(0, 0);
        check(host.pages.nextProjection(key, 128) == 128 && !host.pages.readyToAnnounce(), "reload invalidates known air");
    }

    private static void validation() throws Exception {
        var box = manifest(part(0,0));
        var host = new Side(false);
        host.mount(box);
        while (!host.pages.readyToAnnounce()) host.pages.sample(host, BoxWire.MAX_CELLS, Long.MAX_VALUE);
        var one = new BitSet(); one.set(1);
        var good = new BoxWire.Page(new Section(0,0,0),1,one,new short[]{19});
        var bad = new BoxWire.Page(new Section(1,0,0),1,one,new short[]{19});
        try {
            host.pages.apply(host,new BoxWire.Delta(1,List.of(good,bad)));
            throw new AssertionError("out-of-scope write");
        } catch (IllegalArgumentException expected) { check(host.writes == 0, "reject before write"); }
        host.pages.apply(host,new BoxWire.Delta(1,List.of(good)));
        try {
            host.pages.apply(host,new BoxWire.Delta(2,List.of(good)));
            throw new AssertionError("stale revision");
        } catch (IllegalArgumentException expected) { check(host.writes == 1, "replay rejected"); }
        try {
            host.exchange.receive(new BoxWire.State(1,true,true),clock,m -> {});
            throw new AssertionError("unearned acknowledgement");
        } catch (IOException expected) { }
    }

    private static void check(boolean value, String text) { if (!value) throw new AssertionError(text); }
}
