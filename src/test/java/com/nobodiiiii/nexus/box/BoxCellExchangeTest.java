package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.nobodiiiii.nexus.zone.ZoneCells.pack;

/** Two server ticks with the real binary codec. The durable receipt can lag the peer's marker. */
public final class BoxCellExchangeTest {
    private static final class Side implements ProxySections.Access {
        final boolean special;
        final ProxySections pages;
        final Map<Long, Integer> blocks = new HashMap<>(), proxies = new HashMap<>();
        final ArrayDeque<byte[]> outgoing = new ArrayDeque<>();
        BoxExchange exchange;
        BlockBoxManifest box;
        int reads, writes, cells, markers, hellos;
        boolean busy, stalled, holdEdit, unloaded;
        final java.util.Set<Long> occupied = new java.util.HashSet<>();

        Side(BlockBoxManifest first, boolean special) {
            box = first;
            this.special = special;
            pages = new ProxySections(first.bounds().spatial(), special, null);
            connect();
        }

        void connect() {
            outgoing.clear();
            exchange = new BoxExchange(pages, this, message -> {
                if (message instanceof BoxWire.Hello) hellos++;
                if (message instanceof BoxWire.Delta data) {
                    if (stalled) return false;
                    for (var page : data.pages()) cells += page.size();
                }
                if (message instanceof BoxWire.CellDelta) {
                    if (holdEdit) return false;
                    markers++;
                }
                outgoing.add(BoxWire.encode(box, message));
                return true;
            }, box);
        }

        void deliver(Side peer, long now) throws IOException {
            while (!outgoing.isEmpty()) {
                var msg = BoxWire.decode(peer.box, outgoing.removeFirst());
                if (msg != null) peer.exchange.receive(msg, now, unused -> { throw new AssertionError(); });
            }
        }

        void edit(BlockBoxManifest next) {
            exchange.relayout(next, next.bounds().spatial());
            box = next;
        }

        void write(long p, int value) {
            blocks.put(p, value);
            pages.changed(ZoneCells.x(p), ZoneCells.y(p), ZoneCells.z(p));
        }

        @Override public boolean loaded(Section key) { return !unloaded; }
        @Override public int read(boolean source, int x, int y, int z) {
            reads++;
            check(box.bounds().ownsBlock(x, y, z) == (special == source), "read ownership");
            return (source ? blocks : proxies).getOrDefault(pack(x, y, z), 0);
        }
        @Override public boolean canInstall(int x, int y, int z, int flags) {
            return !busy && (flags >>> 9 != 0 || !occupied.contains(pack(x, y, z)));
        }
        @Override public int retain(int x, int y, int z, int flags) {
            long p = pack(x, y, z);
            check(occupied.contains(p), "only an occupied proxy can remain");
            int shape = (flags == 0 ? 1 : flags) | (proxies.get(p) & ~511);
            proxies.put(p, shape);
            return shape;
        }
        @Override public void install(int x, int y, int z, int flags) {
            check(box.bounds().ownsBlock(x, y, z) != special && canInstall(x, y, z, flags), "overwrote native or occupied cell");
            writes++;
            proxies.put(pack(x, y, z), flags);
        }
    }

    private final Side host, guest;
    private long now;
    private boolean live;
    private int hellos;

    private BoxCellExchangeTest(ZoneBounds shape) throws Exception {
        var first = BoxProjectionTest.manifest(shape);
        host = new Side(first, false);
        guest = new Side(first, true);
        settle();
    }

    private void tick() throws Exception {
        now += TimeUnit.MILLISECONDS.toNanos(50);
        host.exchange.tick(true, now);
        guest.exchange.tick(true, now);
        host.deliver(guest, now);
        guest.deliver(host, now);
        if (live) {
            check(host.exchange.ready(now) && guest.exchange.ready(now), "sparse edit blanked the projection");
            check(hellos == host.hellos + guest.hellos, "sparse edit triggered full negotiation");
        }
    }

    private void settle() throws Exception {
        for (int i = 0; i < 64; i++) {
            tick();
            if (host.exchange.ready(now) && guest.exchange.ready(now) && host.exchange.drained() && guest.exchange.drained()) {
                check(host.exchange.sent() == guest.exchange.received() && guest.exchange.sent() == host.exchange.received(),
                    "lost acknowledgements");
                hellos = host.hellos + guest.hellos;
                live = true;
                return;
            }
        }
        throw new AssertionError("live projection did not converge");
    }

    public static void main(String[] args) throws Exception {
        new BoxCellExchangeTest(ZoneBounds.emptyBox(0, 64, 0)).firstPlacement();
        new BoxCellExchangeTest(ZoneBounds.blockBox(0, 48, 0, 31, 79, 31)).inFlight();
        new BoxCellExchangeTest(ZoneBounds.emptyBox(0, 64, 0)).edits();
        new BoxCellExchangeTest(ZoneBounds.emptyBox(0, 64, 0)).occupiedRemoval();
        System.out.println("PASS live cell patches across delayed receipts, full queues, busy proxies, inverse cells and reconnect");
    }

    private void firstPlacement() throws Exception {
        long p = pack(-1, 63, 0), support = pack(-1, 62, 0);
        var placed = guest.box.single(p, true);
        guest.edit(placed);
        guest.write(p, 19);
        host.blocks.put(support, 3);
        guest.proxies.put(support, 19);
        long provisional = pack(-1, 63, 1);
        guest.proxies.put(provisional, 19); // A temporary support can be superseded by native air.
        for (int i = 0; i < 3; i++) tick();
        check(host.exchange.peerAhead() && !host.exchange.drained() && host.box.bounds().empty()
            && host.writes == 0 && guest.writes == 0, "marker cannot confer authority");
        host.edit(placed);
        host.unloaded = true;
        for (int i = 0; i < 3; i++) tick();
        check(!guest.exchange.drained(), "missing column was acknowledged");
        host.unloaded = false;
        settle();
        check(host.reads == 7 && guest.reads == 7 && guest.cells == 1 && host.cells == 6
            && host.proxies.get(p) == 19 && guest.proxies.get(support) == 3 && guest.proxies.get(provisional) == 0,
            "first placement projection");
        host.busy = true;
        guest.write(p, 0);
        for (int i = 0; i < 4; i++) tick();
        check(host.proxies.get(p) == 19 && !guest.exchange.drained(), "wait for custody before returning ownership");
        host.busy = false;
        settle();
        check(host.proxies.get(p) == 0, "air installed before retirement");
        var retired = placed.single(p, false);
        host.edit(retired);
        guest.edit(retired);
        settle();
        check(host.markers == 2 && guest.markers == 2 && guest.cells + host.cells == 8, "empty after retirement");
    }

    private void occupiedRemoval() throws Exception {
        // A mined container with a buffered delivery, two new containers in its own section,
        // and a solid block across the Y section boundary. Both links must keep flowing.
        long mined = pack(59, 80, -163), low = pack(59, 80, -161), top = pack(59, 81, -161), ore = pack(60, 79, -162);
        int container = new ProxyBlockFlags(ProxyBlockFlags.Presence.PROXY, ProxyBlockFlags.CollisionShape.FULL,
            false, 0, ProxyBlockFlags.CAP_ITEM).pack();
        var first = guest.box.single(mined, true);
        host.edit(first);
        guest.edit(first);
        guest.write(mined, container);
        settle();
        host.occupied.add(mined);
        guest.write(mined, 0);
        tick(); // Removal is waiting in the receive queue as the next placement arrives.
        var layout = first.single(low, true).single(top, true).single(ore, true);
        guest.edit(layout);
        guest.write(low, container);
        guest.write(top, container);
        guest.write(ore, 19);
        tick();
        host.edit(layout);
        for (int i = 0; i < 12; i++) tick();
        check(host.proxies.getOrDefault(low, 0) == container && host.proxies.getOrDefault(top, 0) == container
            && host.proxies.getOrDefault(ore, 0) == 19, "one held proxy blocked a sibling or a different section");
        var kept = ProxyBlockFlags.unpack(host.proxies.get(mined));
        check(kept.collisionShape() == ProxyBlockFlags.CollisionShape.EMPTY && kept.capabilityMask() == 1
            && guest.exchange.shapesConfirmed() && !guest.exchange.drained() && guest.exchange.peerRetains(mined)
            && !guest.exchange.peerRetains(top), "shape ACK must not return occupied ownership");
        for (int i = 0; i < 9; i++) {
            guest.write(ore, i % 2 == 0 ? 3 : 19);
            tick();
            tick();
            tick();
            check(host.proxies.get(ore).equals(guest.blocks.get(ore)), "held cell exhausted the send window");
        }

        live = false;
        host.connect();
        guest.connect();
        for (int i = 0; i < 16; i++) tick();
        check(host.exchange.ready(now) && guest.exchange.ready(now) && guest.exchange.peerRetains(mined)
            && host.pages.retaining(mined), "reconnect must rediscover the buffer and admit both sides");
        live = true;
        hellos = host.hellos + guest.hellos;
        guest.write(top, 0);
        for (int i = 0; i < 5; i++) tick();
        check(host.proxies.get(top) == 0 && guest.exchange.shapesConfirmed() && !guest.exchange.peerRetains(top),
            "unrelated air must be independently releasable");
        var retired = layout.single(top, false);
        guest.edit(retired);
        host.edit(retired);
        for (int i = 0; i < 5; i++) tick();
        check(guest.exchange.peerRetains(mined), "unrelated layout change released occupied cell");

        guest.write(mined, 19);
        for (int i = 0; i < 6; i++) tick();
        check(ProxyBlockFlags.unpack(host.proxies.get(mined)).collisionShape() == ProxyBlockFlags.CollisionShape.FULL,
            "latest owner shape supersedes queued air");
        host.occupied.clear();
        settle();
        check(host.proxies.get(mined) == 19 && !host.pages.retaining(mined), "old pending air won over a later replacement");
        guest.write(mined, container);
        settle();
        host.occupied.add(mined);
        guest.write(mined, 0);
        for (int i = 0; i < 5; i++) tick();
        check(guest.exchange.peerRetains(mined), "second occupied removal");
        host.occupied.clear();
        settle();
        check(host.proxies.get(mined) == 0 && !guest.exchange.peerRetains(mined), "empty buffer must release the cell");
        System.out.println("PASS blocked removal isolated across sections, nine later packets, cold reconnect and independent retirement");
    }

    private void inFlight() throws Exception {
        long a = pack(1, 61, 1), b = pack(31, 70, 10), inverse = pack(15, 63, 15);
        host.busy = true;
        guest.write(a, 19);
        tick();
        tick(); // First packet held in receiver preflight.
        long prior = guest.exchange.sent();
        guest.stalled = true;
        guest.write(b, 3);
        tick(); // Second packet held in sender queue.
        var next = host.box.single(inverse, true);
        guest.reads = host.reads = guest.cells = host.cells = 0;
        host.edit(next);
        host.write(inverse, 19);
        host.holdEdit = true;
        guest.edit(next);
        tick();
        check(!host.exchange.drained() && !guest.exchange.drained(), "backpressure on edit marker");
        host.holdEdit = guest.stalled = host.busy = false;
        settle();
        check(guest.exchange.sent() > prior && host.proxies.get(a) == 19 && host.proxies.get(b) == 3
            && guest.proxies.get(inverse) == 19, "bounded replay on a new mask");
        check(guest.reads == 9 && host.reads == 7 && guest.cells + host.cells == 9,
            "only the seven affected cells and two unconfirmed values are resampled");

        long c = pack(16, 63, 15);
        var adjacent = next.single(c, true);
        guest.reads = host.reads = 0;
        host.edit(adjacent);
        guest.edit(adjacent);
        host.write(c, 3);
        settle();
        check(host.reads == 7 && guest.reads == 7 && guest.proxies.get(c) == 3, "section seam");
        int writes = host.writes + guest.writes;
        live = false;
        host.connect();
        guest.connect();
        settle();
        check(host.writes + guest.writes == writes && host.exchange.sent() + guest.exchange.sent() == 0,
            "reconnect must confirm the current digest without replaying the old one");
    }

    private void edits() throws Exception {
        long a = pack(-2, 60, 3), b = pack(16, 70, 63);
        var proposed = guest.box.single(a, true);
        var cancelled = proposed.single(a, false);
        guest.edit(proposed);
        guest.edit(cancelled);
        host.edit(cancelled);
        settle();
        check(guest.markers == 1 && host.markers == 1 && guest.cells + host.cells == 0, "coalesced cancellation");
        var first = cancelled.single(a, true);
        var second = first.single(b, true);
        guest.edit(first);
        guest.write(a, 19);
        tick();
        guest.edit(second);
        guest.write(b, 3);
        tick();
        host.edit(second);
        settle();
        check(host.proxies.get(a) == 19 && host.proxies.get(b) == 3, "catch up over two edits");
        var missing = new BoxWire.CellDelta(second.layoutRevision() + 1, second.layoutRevision() + 2, guest.exchange.sent(),
            List.of(new ZoneCells.Change(a, false)));
        try {
            host.exchange.receive(missing, now, ignored -> {});
            throw new AssertionError("skipped marker accepted");
        } catch (IOException expected) {}
        var corrupt = new BoxWire.CellDelta(second.layoutRevision(), second.layoutRevision() + 1, guest.exchange.sent(),
            List.of(new ZoneCells.Change(a, true)));
        try {
            host.exchange.receive(corrupt, now, ignored -> {});
            throw new AssertionError("cell patch applied against the wrong base");
        } catch (IOException expected) {}
        check(host.exchange.layoutCurrent() && host.box == second, "label validation is atomic");
        var third = second.single(pack(33, 70, 63), true);
        host.edit(third);
        try {
            host.exchange.receive(new BoxWire.State(guest.exchange.received(), true, true), now, ignored -> {});
            throw new AssertionError("new layout acknowledged without a marker");
        } catch (IOException expected) {}
        var conflicting = new BoxWire.CellDelta(second.layoutRevision(), third.layoutRevision(), guest.exchange.sent(),
            List.of(new ZoneCells.Change(b, false)));
        try {
            host.exchange.receive(conflicting, now, ignored -> {});
            throw new AssertionError("different peer mask superseded the durable save");
        } catch (IOException expected) {}
        guest.edit(third);
        settle();
        check(host.exchange.layoutCurrent() && host.box == third, "invalid marker did not contaminate a valid retry");
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}
