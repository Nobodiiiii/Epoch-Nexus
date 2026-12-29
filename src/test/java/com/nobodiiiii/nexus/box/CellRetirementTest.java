package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A busy boundary port and an in-flight drop must not block unrelated air cells. */
public final class CellRetirementTest implements BoxMigration.Side, SingleCellLedger.World {
    private static long at(int index) { return ZoneCells.pack(index & 15,64,index >> 4); }
    private static final long PORT = ZoneCells.pack(0,65,0);
    private final Path root;
    private BlockBoxManifest current;
    private boolean busy = true, retain = true, idle = true, fail, projected = true;
    private int batches, singles;

    private CellRetirementTest(Path root) throws IOException {
        this.root = root;
        var bits = new ZoneCells.Builder();
        for (int i = 0; i < 200; i++) bits.set(at(i), true);
        current = BoxProjectionTest.manifest(ZoneBounds.emptyBox(0,64,0)).placed(bits.build());
        current.save(root);
    }
    public BlockBoxManifest manifest() { return current; }
    public Path mainWorld() { return root; }
    public boolean special() { return true; }
    public boolean transfersIdle() { return idle; }
    public void requireThread() {}
    public void refresh(BlockBoxManifest value) { current = value; }
    public byte[] captureRegion() { throw new AssertionError(); }
    public BoxMigration.Exclusions verifyRegion(byte[] data) { throw new AssertionError(); }
    public void installRegion(byte[] data,BoxMigration.Installation installation) { throw new AssertionError(); }
    public com.nobodiiiii.nexus.bridge.GameVersion.Height mainHeight() { throw new AssertionError(); }
    public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) { throw new AssertionError(); }
    public void seedRegion(byte[] data, BoxMigration.Exclusions kept) { throw new AssertionError(); }
    public void saveRegion() { throw new AssertionError(); }
    public boolean live() { return true; }
    public boolean available(long p) { return true; }
    public boolean loaded(long p) { return true; }
    public void load(long p) { throw new AssertionError(); }
    public boolean air(long p) { return !proxy(p); }
    public boolean proxy(long p) { return p == PORT && projected; }
    public boolean holdsResources(long p) { check(proxy(p)); return busy; }
    public boolean peerRetains(long p) { return p == at(1) && retain; }
    public void project(long p, int flags) {
        check(!busy && proxy(p) && flags == 0);
        projected = false;
    }
    public Runnable snapshot(long p) { throw new AssertionError(); }
    public void evacuateDrops(long p, BlockBoxManifest next) throws IOException {
        check(current.bounds().cells().contains(p) && !next.bounds().cells().contains(p));
        if (fail) throw new IOException("in flight");
        singles++;
    }
    public void departDrops(ZoneBounds area, ZoneBounds after, long revision) {
        check(idle && area.cells().size() > 1 && area.cells().size() <= 128);
        check(current.layoutRevision() + area.cells().size() == revision);
        check(current.bounds().cells().subtract(area.cells()).equals(after.cells()));
        batches++;
    }
    private void run() throws IOException {
        var ledger = new SingleCellLedger(this, this);
        long start = current.layoutRevision();
        ledger.tick();
        check(batches == 1 && current.bounds().cells().size() == 73 && projected);
        ledger.tick();
        check(batches == 2 && current.bounds().cells().size() == 2 && projected);
        check(current.bounds().cells().contains(at(0)) && current.bounds().cells().contains(at(1)));
        idle = busy = retain = false;
        fail = true;
        ledger.tick();
        check(ledger.issue() != null && current.layoutRevision() == start + 198 && projected);
        fail = false;
        ledger.tick();
        check(ledger.issue() == null && current.bounds().cells().size() == 1 && singles == 1);
        ledger.tick();
        check(!projected && singles == 2 && current.layoutRevision() == start + 200);
        var saved = BlockBoxManifest.load(root,current.zoneId());
        check(saved.bounds().cells().isEmpty() && saved.layoutRevision() == start + 200);
    }
    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("cell-retirement-");
        try { new CellRetirementTest(root).run(); }
        finally { TestFiles.deleteTree(root); }
        System.out.println("PASS batch air retirement, custody, drop retry, persisted layout revisions");
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
