package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;

public final class SingleBlockZoneTest {
    private static final long A = ZoneCells.pack(-1, 70, 0);
    private static final long B = ZoneCells.pack(0, 70, 0);

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "sparse-box-");
        try {
            placement(root);
            regionalEdits();
            geometry();
            codec();
            patches();
        } finally { TestFiles.deleteTree(root); }
        System.out.println("PASS single-block persistence, CAS, inverse ownership, native neighbours, independent player sweep and sparse rendering");
    }

    private static void patches() {
        var left = ZoneCells.EMPTY.with(A, true);
        var right = ZoneCells.EMPTY.with(B, true);
        var changes = left.changesTo(right);
        check(left.apply(changes).equals(right) && right.apply(right.changesTo(left)).equals(left));
        check(left.changesTo(left.with(B, true).with(B, false)).isEmpty());
        rejected(() -> right.apply(changes));
        rejected(() -> left.apply(java.util.List.of(changes.get(0), changes.get(0))));
        rejected(() -> new BoxWire.CellDelta(1, 2, 0, changes));
        rejected(() -> new BoxWire.CellDelta(1, 3, 0, java.util.List.of(changes.get(1), changes.get(0))));
        var builder = new java.util.ArrayList<ZoneCells.Change>();
        for (int i = 0; i < ZoneCells.LIMIT; i++) builder.add(new ZoneCells.Change(ZoneCells.pack(i, 70, 0), true));
        var full = ZoneCells.EMPTY.apply(builder);
        var swap = java.util.List.of(new ZoneCells.Change(A, true), new ZoneCells.Change(B, false));
        var swapped = full.apply(swap);
        check(swapped.size() == ZoneCells.LIMIT && swapped.contains(A) && !swapped.contains(B));
        check(full.apply(swap.subList(0, 1)).size() == 4097);
    }

    private static void placement(Path root) throws Exception {
        var empty = BoxProjectionTest.manifest(ZoneBounds.emptyBox(0, 70, 0));
        empty.save(root);
        check(empty.bounds().empty() && empty.bounds().columns().isEmpty() && !empty.bounds().ownsBlock(0, 70, 0));
        check(empty.bounds().spatial().sections().isEmpty() && !empty.bounds().ownsColumn(0, 0));
        check(!ZoneInteractionRules.reachesPeer(empty.bounds(), false, -2, 70.5, .5, 1, 0, 0, 5, 6));
        var first = empty.single(A, true);
        first.replace(root, empty);
        check(first.reload(root) == first && empty.reload(root).bounds().cells().contains(A));
        var invalid = first.json();
        invalid.addProperty("schema", 1);
        rejected(() -> BlockBoxManifest.read(invalid));
        check(first.single(A, true) == first && first.geometryRevision() == empty.geometryRevision()
            && first.layoutRevision() == empty.layoutRevision() + 1 && first.scopeEpoch() == empty.scopeEpoch());
        check(first.bounds().ownsBlock(-1, 70, 0) && !first.bounds().ownsBlock(0, 70, 0) && first.bounds().terrain().empty());
        check(ZoneInteractionRules.reachesPeer(first.bounds(), false, -2, 70.5, .5, 1, 0, 0, 5, 6));
        check(sweep(first.bounds(), ZoneProtocol.MAIN, new Point(-2, 70.5, .5), new Point(1, 70.5, .5)) == null);
        try { empty.single(B, true).replace(root, empty); throw new AssertionError("lost concurrent placement"); }
        catch (IOException expected) { check(expected.getMessage().contains("归属")); }
        var second = first.single(B, true);
        second.replace(root, first);
        var saved = BlockBoxManifest.load(root, empty.zoneId());
        check(saved.json().equals(second.json()) && saved.peerWorld(root).equals(first.peerWorld(root)));
        check(saved.bounds().columns().size() == 2 && saved.bounds().ownsBlock(0, 70, 0));
        for (var p : new long[]{A, B}) {
            var x = ZoneCells.x(p);
            var slice = saved.bounds().spatial().slice(x >> 4, 4, 0);
            var local = ZoneSpatialIndex.local(x, 70, 0);
            check(slice.includes(true, local) && !slice.includes(false, local));
        }
        var retired = second.single(A, false).single(B, false);
        retired.replace(root, second);
        check(BlockBoxManifest.load(root, empty.zoneId()).bounds().empty());
    }

    private static ZoneMotionSignal sweep(ZoneBounds bounds, String scope, Point a, Point b) {
        return ZoneMotionSignal.sweep(UUID.randomUUID(), UUID.randomUUID(), scope, 1, 1, bounds, a, b);
    }

    private static void regionalEdits() {
        var part = ZoneBounds.blockBox(-6, 68, -6, 6, 75, 6).identified(UUID.randomUUID(), false);
        var manual = BoxProjectionTest.manifest(part);
        var inverse = manual.single(B, true);
        check(!inverse.bounds().contains(.5, 70.5, .5) && inverse.bounds().terrain().contains(.5, 70.5, .5));
        check(inverse.bounds().terrain().partId().equals(part.partId()) && inverse.bounds().spatial().volume(0, 0) == 7 * 7 * 8 - 1);
        check(sweep(inverse.bounds(), ZoneProtocol.scope(manual.zoneId()), new Point(-3, 70.5, .5), new Point(3, 70.5, .5)) == null);
        check(sweep(inverse.bounds(), ZoneProtocol.MAIN, new Point(-8, 70.5, .5), new Point(3, 70.5, .5)) != null);
        var returned = inverse.edit(part, false).returned(ZoneCells.EMPTY,ZoneCells.EMPTY);
        check(returned.claimed(B) && returned.aligned().contains(B) && !returned.bounds().ownsBlock(0,70,0));
        var reclaim = BlockBoxManifest.read(returned.json()).edit(part,true).activate(ZoneCells.EMPTY);
        check(!reclaim.bounds().ownsBlock(0,70,0) && reclaim.bounds().cells().contains(B));
        check(!returned.single(B,false).claimed(B));
        rejected(() -> inverse.transition(BlockBoxManifest.State.ARCHIVED));
        long away = ZoneCells.pack(40, 70, -1);
        var outside = inverse.single(B, false).single(away, true);
        var without = outside.edit(part, false).transition(BlockBoxManifest.State.ARCHIVED);
        check(without.bounds().terrain().empty() && without.bounds().cells().contains(away));
        var again = without.edit(part, true).transition(BlockBoxManifest.State.ACTIVE);
        check(again.bounds().terrain().writeGeometry().equals(part.writeGeometry()) && again.bounds().cells().contains(away));
        var factory = without.single(B,true);
        var covered = factory.edit(part,true);
        check(covered.aligned().contains(B) && covered.bounds().cells().size() == 1 && covered.bounds().ownsBlock(0,70,0));
        var cancel = covered.transition(BlockBoxManifest.State.ARCHIVED);
        check(cancel.bounds().cells().equals(factory.bounds().cells()) && cancel.aligned().isEmpty());
        var ready = BlockBoxManifest.read(covered.json()).activate(ZoneCells.EMPTY);
        var release = ready.edit(part,false).returned(ZoneCells.EMPTY,ZoneCells.EMPTY);
        check(release.bounds().cells().equals(factory.bounds().cells()) && release.aligned().isEmpty());
        var refusal = manual.transition(BlockBoxManifest.State.UNLOCKING).returned(ZoneCells.EMPTY.with(A,true),ZoneCells.EMPTY);
        check(refusal.state() == BlockBoxManifest.State.ACTIVE && refusal.bounds().terrain().empty()
            && refusal.bounds().retained().contains(A) && refusal.bounds().ownsBlock(-1,70,0));
        var reclaimGuest = refusal.edit(part,true);
        check(reclaimGuest.alignedRetained().contains(A));
        check(BlockBoxManifest.read(reclaimGuest.json()).transition(BlockBoxManifest.State.ARCHIVED).bounds().retained().contains(A));
        check(!reclaimGuest.activate(ZoneCells.EMPTY).claimed(A));
        var small = BoxProjectionTest.manifest(ZoneBounds.blockBox(0, 70, 0, 0, 70, 0)).single(B, true);
        check(small.bounds().empty() && !small.bounds().terrain().empty() && small.bounds().spatial().sections().isEmpty());
        check(!small.bounds().ownsBlock(0, 70, 0) && small.single(B, false).bounds().ownsBlock(0, 70, 0));
    }

    private static void geometry() {
        var start = ZoneBounds.blockBox(-8, 64, -8, 7, 79, 7);
        var random = new Random(31637);
        var cells = ZoneCells.EMPTY;
        for (int i = 0; i < 768; i++) cells = cells.with(ZoneCells.pack(random.nextInt(24) - 12,
            60 + random.nextInt(24), random.nextInt(24) - 12), true);
        var bounds = ZoneBounds.readGeometry(start.withCells(cells).writeGeometry());
        var tree = new ZonePartTree(bounds.parts());
        var data = tree.data();
        for (int x = -12; x < 12; x++) for (int y = 60; y < 84; y++) for (int z = -12; z < 12; z++) {
            boolean owner = start.ownsBlock(x, y, z) ^ cells.contains(ZoneCells.pack(x, y, z));
            check(bounds.ownsBlock(x, y, z) == owner && bounds.spatial().owns(x, y, z) == owner);
            int matches = 0;
            for (int i = 0; i < tree.size(); i++) {
                int index = i * 8, skip = data[index + 3];
                boolean hit = x >= data[index] && y >= data[index + 1] && z >= data[index + 2]
                    && x < data[index + 4] && y < data[index + 5] && z < data[index + 6];
                if (skip == 0 && hit) matches++;
                else if (skip != 0 && !hit) i = skip - 1;
            }
            check(matches == (owner ? 1 : 0));
        }
    }

    private static void codec() {
        var cells = ZoneCells.EMPTY;
        for (int i : new int[]{-29_999_999, -1, 0, 2, 29_999_999}) for (int y : new int[]{-64, 0, 319}) {
            long p = ZoneCells.pack(i, y, -i);
            check(ZoneCells.x(p) == i && ZoneCells.y(p) == y && ZoneCells.z(p) == -i);
            cells = cells.with(p, true);
        }
        check(Arrays.equals(ZoneCells.decode(cells.encode()).positions(), cells.positions()));
        rejected(() -> ZoneCells.pack(1, 320, 1));
        rejected(() -> ZoneCells.decode("AAAA"));
        rejected(() -> ZoneCells.decode("A".repeat(64)));
        var full = ZoneCells.EMPTY;
        for (int i = 0; i < ZoneCells.LIMIT; i++) full = full.with(ZoneCells.pack(i & 15, i >> 8, (i >> 4) & 15), true);
        var max = ZoneCells.decode(full.encode());
        check(max.size() == ZoneCells.LIMIT && ZoneBounds.emptyBox(0, 70, 0).withCells(max).spatial().volume(0, 0) == ZoneCells.LIMIT);
        check(max.with(A, true).size() == 4097);
        var builder = new ZoneCells.Builder();
        for (int i = 0; i < 16_384; i++) builder.set(ZoneCells.pack(i&15,i>>8,i>>4&15),true);
        var bank = builder.build();
        check(bank.encode().length() < 100 && ZoneCells.decode(bank.encode()).equals(bank));
        var host = BoxProjectionTest.manifest(ZoneBounds.emptyBox(0,70,0));
        var placed = host.placed(bank);
        var cut = bank.intersect(max);
        check(bank.exceedsChanges(cut,8192) && !bank.exceedsChanges(cut,12288));
        var released = placed.released(cut);
        check(released.layoutRevision() == placed.layoutRevision() + 4096);
        check(released.bounds().cells().size() == 12288 && released.bounds().spatial().volume(0,0) == 12288);
        check(BlockBoxManifest.read(released.json()).json().equals(released.json()));
        rejected(() -> released.released(cut));
    }

    private static void rejected(Runnable op) {
        try { op.run(); throw new AssertionError("expected rejection"); }
        catch (IllegalStateException | IllegalArgumentException expected) { /* invalid operation */ }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("single-block zone invariant");
    }
}
