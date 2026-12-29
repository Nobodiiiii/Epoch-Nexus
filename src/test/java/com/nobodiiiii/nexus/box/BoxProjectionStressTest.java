package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Differential checks against cell sets and two independent native-world models. */
public final class BoxProjectionStressTest {
    private record Cell(int x, int y, int z) {
        static Cell at(Section section, int local) {
            return new Cell(section.blockX(local), section.blockY(local), section.blockZ(local));
        }
    }

    private static final int[][] FACES = {{-1,0,0}, {1,0,0}, {0,-1,0}, {0,1,0}, {0,0,-1}, {0,0,1}};

    public static void main(String[] args) throws Exception {
        checkGeometry();
        new LinkTest().run();
    }

    private static Set<Cell> cells(ZoneBounds shape) {
        Set<Cell> result = new HashSet<>();
        for (var b : shape.parts()) for (int x = b.minX; x < b.maxX; x++)
            for (int y = b.minY; y < b.maxY; y++) for (int z = b.minZ; z < b.maxZ; z++)
                if (!result.add(new Cell(x, y, z))) throw new AssertionError("Overlapping generator input");
        return result;
    }

    private static Set<Cell> exterior(Set<Cell> inside) {
        Set<Cell> result = new HashSet<>();
        for (var p : inside) for (var d : FACES) {
            var neighbor = new Cell(p.x + d[0], p.y + d[1], p.z + d[2]);
            if (neighbor.y >= -64 && neighbor.y < 320 && !inside.contains(neighbor)) result.add(neighbor);
        }
        return result;
    }

    private static void checkGeometry() {
        var rng = new Random(142_635_854_849L);
        long checked = 0, retiredCount = 0;
        for (int trial = 0; trial < 512; trial++) {
            int x0 = rng.nextInt(49) - 30, z0 = rng.nextInt(49) - 30;
            int y0 = switch (trial % 4) { case 0 -> -64; case 1 -> 304; default -> rng.nextInt(360) - 60; };
            var parts = new ArrayList<ZoneBounds>();
            int count = 2 + rng.nextInt(19);
            for (int k = 0; k < count; k++) {
                int x = x0 + (k % 5) * 6, z = z0 + (k / 5) * 6;
                int y = y0 + rng.nextInt(5), high = trial % 4 == 1 ? 319 : y + rng.nextInt(12);
                parts.add(ZoneBounds.blockBox(x, y, z, x + (4 + rng.nextInt(2)), high, z + (4 + rng.nextInt(2))));
            }
            var shape = ZoneBounds.union(parts);
            var index = shape.spatial();
            var removed = parts.remove(rng.nextInt(parts.size()));
            var reduced = ZoneBounds.union(parts);
            var before = cells(shape);
            var after = cells(reduced);
            var outside = exterior(before);
            var retired = new HashSet<>(outside);
            retired.removeAll(exterior(after));
            retired.removeAll(after);
            retiredCount += retired.size();
            for (var slice : removed.spatial().sections()) {
                var mask = slice.retiredExterior(reduced.spatial());
                for (int i = mask.nextSetBit(0); i >= 0; i = mask.nextSetBit(i + 1))
                    if (!retired.remove(Cell.at(slice.section, i)))
                        throw new AssertionError("Removed an active proxy at trial " + trial);
            }
            if (!retired.isEmpty()) throw new AssertionError("Stale proxies at trial " + trial);
            for (var slice : index.sections()) for (boolean special : new boolean[]{true, false}) {
                var expected = special ? before : outside;
                for (int i = slice.next(special, 0); i >= 0; i = slice.next(special, i + 1)) {
                    Cell p = Cell.at(slice.section, i);
                    if (!expected.remove(p) || index.owns(p.x, p.y, p.z) != special
                        || shape.ownsBlock(p.x, p.y, p.z) != special || !index.projects(p.x >> 4, p.z >> 4))
                        throw new AssertionError("Incorrect ownership at " + p);
                    checked++;
                }
            }
            if (!before.isEmpty() || !outside.isEmpty()) throw new AssertionError("Missing cells at trial " + trial);
        }
        System.out.printf("PASS 512 partial removals, %d interior/face cells and %d retired proxies%n", checked, retiredCount);
    }

    private static final class LinkTest {
        final Random random = new Random(97072);
        final ZoneBounds shape = ZoneBounds.union(List.of(ZoneBounds.blockBox(-18, -2, -1, 13, 11, 3),
            ZoneBounds.blockBox(14, -2, -1, 17, 5, 3), ZoneBounds.blockBox(-6, 17, 2, 23, 19, 9)));
        final BlockBoxManifest box = BoxProjectionTest.manifest(shape);
        final Side main = new Side(false), guest = new Side(true);
        boolean intermittent;
        long now, sent, lost, resets, edits;

        private final class Side implements ProxySections.Access {
            final boolean special;
            final List<Cell> editable = new ArrayList<>();
            final Map<Cell, Integer> source = new HashMap<>(), installed = new HashMap<>();
            final ArrayDeque<byte[]> queued = new ArrayDeque<>();
            final ProxySections cache;
            BoxExchange exchange;

            Side(boolean special) {
                this.special = special;
                cache = new ProxySections(shape.spatial(), special, null);
                for (var slice : shape.spatial().sections()) {
                    for (int i = slice.next(special, 0); i >= 0; i = slice.next(special, i + 1)) {
                        var p = Cell.at(slice.section, i);
                        editable.add(p);
                        if (random.nextBoolean()) source.put(p, 19);
                    }
                }
                connect();
            }

            void connect() {
                lost += queued.size();
                queued.clear();
                exchange = new BoxExchange(cache, this, message -> {
                    if (intermittent && (random.nextInt(100) < 25 || queued.size() >= 12)) return false;
                    if (message instanceof BoxWire.Delta) sent++;
                    queued.add(BoxWire.encode(box, message));
                    return true;
                });
            }

            void change() {
                for (int i = random.nextInt(10); i > 0; i--) {
                    var p = editable.get(random.nextInt(editable.size()));
                    if (random.nextBoolean()) source.remove(p);
                    else source.put(p, 3 + (random.nextInt(15) << 5));
                    cache.changed(p.x, p.y, p.z);
                    edits++;
                }
            }

            void deliver(Side target) throws IOException {
                int count = intermittent ? random.nextInt(5) : Integer.MAX_VALUE;
                while (count-- > 0 && !queued.isEmpty()) {
                    var message = BoxWire.decode(box, queued.remove());
                    target.exchange.receive(message, now, unexpected -> { throw new AssertionError(unexpected); });
                }
            }

            @Override public boolean loaded(Section s) { return !intermittent || random.nextInt(100) >= 3; }
            @Override public int read(boolean authoritative, int x, int y, int z) {
                return (authoritative ? source : installed).getOrDefault(new Cell(x, y, z), 0);
            }
            @Override public boolean canInstall(int x, int y, int z, int value) {
                return !intermittent || random.nextInt(1000) > 0;
            }
            @Override public void install(int x, int y, int z, int value) {
                if (shape.ownsBlock(x, y, z) == special) throw new AssertionError("Overwrote an authoritative cell");
                var p = new Cell(x, y, z);
                if (value == 0) installed.remove(p);
                else installed.put(p, value);
            }
        }

        void tick() throws IOException {
            now += TimeUnit.MILLISECONDS.toNanos(50);
            main.exchange.tick(true, now);
            guest.exchange.tick(true, now);
            main.deliver(guest);
            guest.deliver(main);
        }

        void run() throws IOException {
            for (int trial = 0; trial < 50; trial++) {
                intermittent = true;
                for (int i = 0; i < 150; i++) {
                    main.change();
                    guest.change();
                    if (random.nextInt(75) == 0) {
                        main.connect();
                        guest.connect();
                        resets++;
                    }
                    tick();
                }
                intermittent = false;
                for (int i = 0; i < 100; i++) tick();
                if (!main.exchange.ready(now) || !guest.exchange.ready(now)
                    || !main.source.equals(guest.installed) || !guest.source.equals(main.installed))
                    throw new AssertionError("Diverged after reconnect at trial " + trial);
                long before = sent;
                main.connect();
                guest.connect();
                for (int i = 0; i < 12; i++) tick();
                if (sent != before || !main.exchange.ready(now) || !guest.exchange.ready(now))
                    throw new AssertionError("Unchanged data resent at trial " + trial);
            }
            if (lost == 0 || resets == 0) throw new AssertionError("Missing interrupted traffic");
            System.out.printf("PASS 50 convergence checks, %d edits, %d frames lost on %d reconnects%n", edits, lost, resets);
        }
    }
}
