package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static com.nobodiiiii.nexus.box.BlockBoxManifest.State.*;

/** A full column uses exactly the same bidirectional protocol as an ordinary box. */
public final class ColumnHomeTest {
    private static final long MACHINE = ZoneCells.pack(-32,51,31), MISSING = ZoneCells.pack(-17,255,31);
    private static final long EXTRA = ZoneCells.pack(-25,90,26);
    private static final class Side implements BoxMigration.Side {
        final Path root;
        final boolean guest;
        final String host;
        final boolean keepGuest;
        int cleared, saves, retired;
        BlockBoxManifest manifest;
        Side(Path root, BlockBoxManifest manifest, boolean guest, String host, boolean keepGuest) {
            this.root = root;
            this.guest = guest;
            this.manifest = manifest;
            this.host = host;
            this.keepGuest = keepGuest;
        }
        public BlockBoxManifest manifest() { return manifest; }
        public Path mainWorld() { return root; }
        public boolean special() { return guest; }
        public boolean transfersIdle() { return true; }
        public void requireThread() {}
        public void refresh(BlockBoxManifest next) { manifest = next; }
        public GameVersion.Height mainHeight() { return GameVersion.height(host); }
        public void saveRegion() { saves++; }
        public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest after) {
            check(guest && excluded.skips(MACHINE) && excluded.skips(MISSING));
            check(excluded.skips(EXTRA) == keepGuest && after.bounds().ownsBlock(-25,90,26) == keepGuest);
            cleared += BoxMigration.volume(this).clearCount();
            retired++;
        }
        public byte[] captureRegion() throws IOException {
            var mask = new BoxMigration.Exclusions(manifest);
            if (manifest.transferBounds().takesMaterials()) {
                if (keepGuest) mask.preserve(MISSING,"scheduled source");
                return mask.bytes();
            }
            if (!guest) {
                for (int y=0; y<64; y++) for (int i=0; i<256; i++)
                    mask.preserve(ZoneCells.pack(-32+(i&15),y,16+(i>>4)),"native");
                check(mask.skips(MACHINE) && mask.finish().size() == 16384);
            } else {
                check(mask.skips(MACHINE) && mask.skips(MISSING));
                if (keepGuest) mask.preserve(EXTRA,"working guest machine");
            }
            return mask.bytes();
        }
        public BoxMigration.Exclusions verifyRegion(byte[] batch) throws IOException {
            check(java.util.Arrays.equals(batch,captureRegion()));
            var mask = new BoxMigration.Exclusions(manifest);
            mask.read(batch);
            return mask;
        }
        public void installRegion(byte[] batch,BoxMigration.Installation installation) throws IOException {
            var mask = new BoxMigration.Exclusions(manifest);
            mask.read(batch);
            if (guest) mask.preserve(MISSING,"unsupported palette");
            check(mask.skips(MACHINE) && mask.skips(MISSING));
            if (MappingControl.pending(root)) throw new BoxMigration.Preview("dry run");
            installation.begin(mask,"same native registry");
        }
        public void seedRegion(byte[] data, BoxMigration.Exclusions retained) throws IOException {
            check(!guest && retained.skips(MACHINE) && retained.skips(MISSING));
            var original = new BoxMigration.Exclusions(manifest);
            original.read(data);
            retained.requireAll(original);
            cleared += BoxMigration.volume(this).clearCount();
        }
    }
    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("nexus-whole-native-");
        try {
            for (boolean source : new boolean[]{true,false}) rejectMaterials(root,source);
            preview(root);
            for (boolean reverse : new boolean[]{true,false}) for (boolean keep : new boolean[]{true,false})
                run(root,reverse ? "1.7.10" : "1.20.1",reverse ? "1.20.1" : "1.7.10",keep);
        } finally { TestFiles.deleteTree(root); }
        System.out.println("PASS dense whole-column ownership, exact height loss, restart and guest-only return");
    }
    private static void rejectMaterials(Path root,boolean source) throws Exception {
        var area = ZoneBounds.blockBox(-18,255,31,-17,255,31).asWorkArea(ZoneBounds.WorkMode.MATERIALS);
        var initial = new BlockBoxManifest(UUID.randomUUID(),area,"host","guest","1.7.10",CREATING,1,1);
        initial.save(root);
        var home = new Side(root,initial,false,"1.20.1",source);
        var guest = new Side(root,initial,true,"1.20.1",source);
        if (!source) BoxMigration.seal(home);
        check(!BoxMigration.advance(source ? home : guest,false));
        check(BoxMigration.refusal(home).contains("-17, 255, 31"));
        check(!BoxMigration.advance(guest,false) && !BoxMigration.advance(home,false));
        BoxMigration.cancelCreating(home);
        check(home.manifest.state()==ARCHIVED && home.manifest.bounds().empty());
        check(home.cleared==0 && guest.cleared==0 && home.saves==0 && guest.saves==0);
    }

    private static void preview(Path root) throws Exception {
        var area = ZoneBounds.nativeColumn(new ChunkKey(-2,1),"1.7.10",UUID.randomUUID());
        var initial = new BlockBoxManifest(UUID.randomUUID(),area,"host","guest","1.7.10",CREATING,1,1);
        initial.save(root);
        var home = new Side(root,initial,false,"1.20.1",true);
        var guest = new Side(root,initial,true,"1.20.1",true);
        MappingControl.run(root,home.host,null,"preview");
        BoxMigration.seal(home);
        check(!BoxMigration.advance(guest,false) && !BoxMigration.advance(guest,false));
        check(BoxMigration.refusal(home).equals(BoxMigration.PREVIEW + "dry run"));
        BoxMigration.cancelCreating(home);
        check(!MappingControl.pending(root) && home.manifest.state() == ARCHIVED);
        check(home.cleared == 0 && home.saves == 0 && guest.saves == 0);
        try (var files = Files.list(initial.directory(root))) {
            check(files.noneMatch(p -> p.toString().endsWith(".nbt") || p.toString().endsWith(".declined")));
        }
    }
    private static void run(Path root,String host,String peer,boolean keep) throws Exception {
        var area = ZoneBounds.nativeColumn(new ChunkKey(-2,1),peer,UUID.randomUUID());
        var initial = new BlockBoxManifest(UUID.randomUUID(),area,"host","guest",peer,CREATING,1,1);
        initial.save(root);
        var home = new Side(root,initial,false,host,keep);
        var guest = new Side(root,initial,true,host,keep);
        BoxMigration.seal(home);
        BoxMigration.receive(guest);
        check(home.cleared == 0 && guest.cleared == 0);
        BoxMigration.finish(home);
        guest.refresh(BlockBoxManifest.load(root,initial.zoneId()));
        var mounted = guest.manifest.bounds();
        check(mounted.retained().size() == 16385 && !mounted.ownsBlock(-32,51,31));
        check(mounted.terrain().contains(-32,51,31) && mounted.ownsBlock(-31,200,17));
        check(!Files.exists(initial.directory(root).resolve("home")));
        MappingControl.run(root,host,home.manifest,"preview");
        BoxMigration.beginUnlock(home);
        BoxMigration.refresh(guest);
        BoxMigration.seal(guest);
        check(!BoxMigration.advance(home,false));
        BoxMigration.resumeDeclined(home);
        check(!MappingControl.pending(root) && home.manifest.bounds().retained().size() == 16385);
        check(guest.retired == 0 && guest.saves == 1 && home.saves == 1);
        BoxMigration.beginUnlock(home);
        BoxMigration.refresh(guest);
        BoxMigration.seal(guest);
        BoxMigration.receive(home);
        BoxMigration.clearReturned(guest);
        BoxMigration.clearReturned(guest);
        BoxMigration.finish(home);
        check(guest.retired == 1 && home.saves == 2 && guest.saves == 2);
        check(guest.cleared + home.cleared == 32768 && (guest.cleared != 0) == host.equals("1.7.10"));
        var result = BlockBoxManifest.load(root,initial.zoneId());
        check(result.state() == (keep ? ACTIVE : ARCHIVED) && result.bounds().terrain().empty());
        check(result.bounds().cells().size() == (keep ? 1 : 0) && result.bounds().retained().contains(EXTRA) == keep);
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
