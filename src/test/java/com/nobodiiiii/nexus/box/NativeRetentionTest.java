package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZonePanelState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static com.nobodiiiii.nexus.box.BlockBoxManifest.State.*;

/** The source never exports private contents. The receiver can additionally reject individual terrain states. */
public final class NativeRetentionTest {
    private static final long MACHINE = ZoneCells.pack(0, 64, 0);
    private static final long MISSING = ZoneCells.pack(1, 64, 0);
    private static final long BUILD = ZoneCells.pack(2, 64, 0);
    private static final ZoneCells ORIGINALS = ZoneCells.EMPTY.with(MACHINE, true).with(MISSING, true);

    private static final class Side implements BoxMigration.Side {
        final Path world;
        final boolean guest;
        BlockBoxManifest manifest;
        int saves, installs, seeds, retired;
        boolean reject, failWrite, failSave, installed, omit;
        String registry = "fixture-one";

        Side(Path world, boolean guest, BlockBoxManifest manifest) {
            this.world = world;
            this.guest = guest;
            this.manifest = manifest;
        }
        public BlockBoxManifest manifest() { return manifest; }
        public Path mainWorld() { return world; }
        public boolean special() { return guest; }
        public boolean transfersIdle() { return true; }
        public void requireThread() {}
        public void refresh(BlockBoxManifest next) { manifest = next; }
        public void saveRegion() throws IOException {
            if (failSave) throw new IOException("fixture save failure");
            saves++;
        }
        public com.nobodiiiii.nexus.bridge.GameVersion.Height mainHeight() { return com.nobodiiiii.nexus.bridge.GameVersion.height("1.20.1"); }
        public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) { retired++; }

        public byte[] captureRegion() throws IOException {
            var excluded = new BoxMigration.Exclusions(manifest);
            if (reject) throw new BoxMigration.Declined("private machine");
            if (guest) {
                check(excluded.skips(MACHINE) && excluded.skips(MISSING));
                excluded.preserve(BUILD, "local machine");
            } else excluded.preserve(MACHINE, "private machine");
            return excluded.finish().encode().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        }

        public BoxMigration.Exclusions verifyRegion(byte[] bytes) throws IOException {
            check(java.util.Arrays.equals(bytes, captureRegion()));
            var excluded = new BoxMigration.Exclusions(manifest);
            excluded.read(new String(bytes, java.nio.charset.StandardCharsets.US_ASCII));
            return excluded;
        }

        public void installRegion(byte[] bytes,BoxMigration.Installation installation) throws IOException {
            var excluded = new BoxMigration.Exclusions(manifest);
            if (!omit) excluded.read(new String(bytes, java.nio.charset.StandardCharsets.US_ASCII));
            if (guest) excluded.preserve(MISSING, "unrepresentable state");
            if (!omit) check(excluded.skips(MACHINE) && excluded.skips(MISSING) && excluded.skips(BUILD) != guest);
            if (installed && !installation.retry()) throw new BoxMigration.Declined("fixture target occupied");
            installation.begin(excluded,registry);
            if (!installed) installs++;
            installed = true;
            if (failWrite) throw new IOException("fixture write failure");
        }
        public void seedRegion(byte[] bytes, BoxMigration.Exclusions kept) throws IOException {
            verifyRegion(bytes);
            check(kept.finish().equals(ORIGINALS));
            seeds++;
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "native-home-");
        try {
            run(root, false);
            run(root, true);
            refusal(root);
            faults(root);
        } finally { TestFiles.deleteTree(root); }
        System.out.println("PASS mixed native region keeps private and unavailable blocks, releases only transferred terrain");
    }

    @FunctionalInterface private interface Action { void run() throws IOException; }
    private static void rejected(Action action) throws IOException {
        try { action.run(); throw new AssertionError("expected migration failure"); }
        catch (IOException expected) { }
    }

    private static void faults(Path root) throws Exception {
        var area = ZoneBounds.blockBox(0,64,0,4,68,4);
        var m = new BlockBoxManifest(UUID.randomUUID(),area,"home","peer","1.7.10",CREATING,7,1);
        m.save(root);
        var host = new Side(root,false,m);
        var guest = new Side(root,true,m);
        BoxMigration.seal(host);
        guest.failWrite = true;
        rejected(() -> BoxMigration.receive(guest));
        rejected(() -> BoxMigration.cancelCreating(host));
        check(host.seeds == 0 && guest.installs == 1 && !BoxMigration.destinationSaved(host));
        guest.failWrite = false;
        guest.failSave = true;
        rejected(() -> BoxMigration.receive(guest));
        guest.failSave = false;
        guest.registry = "another registry";
        rejected(() -> BoxMigration.receive(guest));
        check(host.seeds == 0 && guest.saves == 0);
        guest.registry = "fixture-one";
        BoxMigration.receive(guest);
        check(guest.saves == 1 && guest.installs == 1);
        var receipt = m.directory(root).resolve("create-box.ready");
        var ok = Files.readString(receipt);
        Files.writeString(receipt,ok.substring(0,ok.lastIndexOf('\n')+1));
        rejected(() -> BoxMigration.finish(host));
        check(host.seeds == 0 && host.manifest.state() == CREATING);
        Files.writeString(receipt,ok);
        BoxMigration.finish(host);
        check(host.seeds == 1 && !Files.exists(m.directory(root).resolve("create-box.installing")));
        BoxMigration.beginUnlock(host);
        BoxMigration.refresh(guest);
        BoxMigration.seal(guest);
        host.omit = true;
        BoxMigration.receive(host);
        rejected(() -> BoxMigration.clearReturned(guest));
        check(guest.retired == 0 && host.manifest.state() == UNLOCKING);
    }

    private static void refusal(Path root) throws Exception {
        var area = ZoneBounds.blockBox(0, 64, 0, 4, 68, 4).identified(UUID.randomUUID(), false);
        var box = new BlockBoxManifest(UUID.randomUUID(), area, "home", "peer", "1.12.2", ACTIVE, 1, 1);
        box.save(root);
        var host = new Side(root, false, box);
        BoxMigration.beginUnlock(host);
        var guest = new Side(root, true, host.manifest);
        guest.reject = true;
        check(!BoxMigration.advance(guest, false) && BoxMigration.refusal(host).contains("private machine"));
        check(!BoxMigration.advance(host, false) && host.installs == 0);
        BoxMigration.resumeDeclined(host);
        BoxMigration.refresh(guest);
        check(host.manifest.state() == ACTIVE && guest.manifest.state() == ACTIVE);
        check(host.saves == 0 && guest.saves == 0 && host.manifest.bounds().writeGeometry().equals(area.writeGeometry()));
        BoxMigration.beginUnlock(host);
        check(BoxMigration.refusal(host).isEmpty());
    }

    private static void run(Path root, boolean partial) throws Exception {
        ZoneBounds base = ZoneBounds.blockBox(-7, 60, 1, -6, 64, 2).identified(UUID.randomUUID(), false);
        ZoneBounds area = ZoneBounds.blockBox(0, 64, 0, 4, 68, 4).identified(UUID.randomUUID(), false);
        var initial = new BlockBoxManifest(UUID.randomUUID(), partial ? base : area, "home", "peer", "1.7.10",
            partial ? ACTIVE : CREATING, 1, 1);
        initial.save(root);
        var host = new Side(root, false, initial);
        if (partial) BoxMigration.beginEdit(host, initial.edit(area, true));
        var guest = new Side(root, true, host.manifest);
        BoxMigration.seal(host);
        BoxMigration.seal(host);
        check(guest.manifest.bounds().retained().isEmpty());
        BoxMigration.receive(guest);
        BoxMigration.receive(guest);
        check(host.seeds == 0 && guest.installs == 1 && guest.saves == 1);
        BoxMigration.finish(host);
        BoxMigration.refresh(guest);
        var active = guest.manifest;
        check(active.state() == ACTIVE && active.bounds().retained().equals(ORIGINALS));
        check(active.bounds().writeGeometry().equals(host.manifest.bounds().writeGeometry()));
        check(!active.bounds().ownsBlock(0, 64, 0) && !active.bounds().ownsBlock(1, 64, 0));
        check(active.bounds().ownsBlock(2, 64, 0) && active.bounds().terrain().ownsBlock(0, 64, 0));
        check(!active.bounds().hasPlacements() && active.single(BUILD, true).bounds().hasPlacements());
        check(active.single(MACHINE, false).bounds().retained().size() == 1);
        check(active.single(MACHINE, false).single(MACHINE, true).bounds().hasPlacements());

        var panel = new ZonePanelState();
        panel.update(new ZonePanelState.View(java.util.List.of(), java.util.Set.of(), "peer", "gpu", "", true,
            true, new ZonePanelState.Box(active.zoneId(), active.bounds(), "ACTIVE")));
        panel.requestUnlockAll();
        check("unlockBox".equals(panel.confirm().name()));
        if (partial) BoxMigration.beginEdit(host, host.manifest.edit(area, false));
        else BoxMigration.beginUnlock(host);
        BoxMigration.refresh(guest);
        BoxMigration.seal(guest);
        BoxMigration.receive(host);
        BoxMigration.finish(host);
        check(host.manifest.state() == UNLOCKING);
        BoxMigration.advance(guest, true);
        BoxMigration.finish(host);
        check(guest.retired == 1 && host.manifest.state() == ACTIVE);
        check(host.manifest.bounds().cells().size() == 1 && host.manifest.bounds().retained().contains(BUILD));
        check(host.manifest.bounds().ownsBlock(2,64,0) && !host.manifest.bounds().terrain().contains(2,64,0));
        if (partial) check(host.manifest.bounds().terrain().writeGeometry().equals(base.writeGeometry()));
        check(host.saves == 2 && host.seeds == 1);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected native block ownership");
    }
}
