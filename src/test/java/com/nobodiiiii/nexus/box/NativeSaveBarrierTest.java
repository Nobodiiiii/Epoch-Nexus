package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;

public final class NativeSaveBarrierTest {
    private static final class Side implements BoxMigration.Side {
        final Path root;
        final int slot;
        final NativeSaveBarrier barrier;
        BlockBoxManifest current;
        int writes;
        boolean fail;
        Side(Path root,int slot,int mask,BlockBoxManifest m) throws Exception {
            this.root = root;
            this.slot = slot;
            current = m;
            barrier = new NativeSaveBarrier(this,slot,mask);
        }
        Side(Path root,int slot,OwnerAtlas group,BlockBoxManifest m) throws Exception {
            this.root = root;
            this.slot = slot;
            current = m;
            barrier = NativeSaveBarrier.forOwners(this,slot,group);
        }
        public BlockBoxManifest manifest() { return current; }
        public Path mainWorld() { return root; }
        public boolean special() { return slot != 0; }
        public boolean transfersIdle() { return true; }
        public void requireThread() {}
        public void refresh(BlockBoxManifest next) { current = next; }
        public GameVersion.Height mainHeight() { return GameVersion.height("1.7.10"); }
        public void saveRegion() throws IOException {
            check(barrier.writing());
            barrier.request(false);
            if (fail) throw new IOException("fixture save failed");
            Files.writeString((slot == 0 ? root : current.peerWorld(root)).resolve("fixture-save"),Integer.toString(slot));
            writes++;
        }
        public void retireRegion(BoxMigration.Exclusions excluded, BlockBoxManifest next) { throw new AssertionError(); }
        public void seedRegion(byte[] data,BoxMigration.Exclusions retained) { throw new AssertionError(); }
        public BoxMigration.Exclusions verifyRegion(byte[] bytes) { throw new AssertionError(); }
        public byte[] captureRegion() { throw new AssertionError(); }
        public void installRegion(byte[] bytes,BoxMigration.Installation installation) { throw new AssertionError(); }
    }
    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("native-checkpoint-");
        try {
            for (int peer=1; peer<4; peer++) verify(Files.createDirectory(root.resolve("pair-"+peer)),peer);
            reopenPending(Files.createDirectory(root.resolve("reopen")));
            for (int n=3; n<=4; n++) distinct(Files.createDirectory(root.resolve("group-"+n)),n);
        } finally { TestFiles.deleteTree(root); }
        System.out.println("PASS two to four native save receipts, late placement, withheld participant, reentry, retry and exit");
    }
    private static void reopenPending(Path root) throws Exception {
        var m = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.emptyBox(0,64,0),
            "main","peer","1.21.1",BlockBoxManifest.State.ACTIVE,52,1);
        m.save(root);
        var pending = root.resolve("nexus/save-pending.json");
        new Side(root,0,3,m).barrier.request(true);
        new Side(root,1,3,m).barrier.request(true);
        var before = AtomicFiles.readObject(pending);
        check(before.get("closing").getAsInt()==3 && before.get("ready").getAsInt()==0);
        var host = new Side(root,0,3,m);
        var guest = new Side(root,1,3,m);
        host.barrier.connected();
        guest.barrier.connected();
        host.barrier.step(false);
        check(AtomicFiles.readObject(pending).get("closing").getAsInt()==2);
        guest.barrier.step(false);
        check(AtomicFiles.readObject(pending).get("closing").getAsInt()==0);
        for (int i=0;i<4;i++) {
            host.barrier.step(true);
            guest.barrier.step(true);
        }
        check(!Files.exists(pending) && host.writes == 1 && guest.writes == 1);
        check(!host.barrier.saving() && !guest.barrier.saving());
        check(AtomicFiles.readObject(root.resolve("nexus/save-complete.json")).get("id").equals(before.get("id")));
    }
    private static void verify(Path root,int peer) throws Exception {
        int mask = 1 | (1<<peer);
        var manifest = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.emptyBox(0,64,0),
            "main","peer","1.20.1",BlockBoxManifest.State.ACTIVE,2,1);
        manifest.save(root);
        Path dir = root.resolve("nexus");
        Path pending = dir.resolve("save-pending.json"), complete = dir.resolve("save-complete.json");
        var first = new Side(root,0,mask,manifest);
        var last = new Side(root,peer,mask,manifest);
        Side[] all = {first,last};
        last.barrier.request(false);
        for (var s : all) s.barrier.step(s != first);
        var placed = manifest.single(ZoneCells.pack(9,64,5),true);
        placed.replace(root,manifest);
        try {
            placed.transition(BlockBoxManifest.State.UNLOCKING).replace(root,placed);
            throw new AssertionError("retired a pending lease after a late placement");
        } catch (IOException expected) { check(expected.getMessage().contains("保存")); }
        for (var s : all) s.current = placed;
        for (int i=0; i<3; i++) for (var s : all) s.barrier.step(s != first);
        check(!Files.exists(complete) && Files.exists(pending));
        for (var s : all) check(s.writes == 0 && s.barrier.saving());
        first.barrier.step(true);
        check(first.writes == 1);
        try {
            placed.single(ZoneCells.pack(7,64,4),true).replace(root,placed);
            throw new AssertionError("late owner write after save cut");
        } catch (IOException expected) { check(expected.getMessage().contains("保存")); }
        last.fail = true;
        try { last.barrier.step(true); throw new AssertionError("silent save failure"); }
        catch (IOException expected) { check(last.barrier.pending() && last.barrier.issue() != null); }
        check(!Files.exists(complete));
        last.fail = false;
        for (int i=0; i<3; i++) for (var s : all) s.barrier.step(true);
        var receipt = AtomicFiles.readObject(complete);
        check(!Files.exists(pending) && receipt.get("layout").getAsLong() == placed.layoutRevision()
            && receipt.get("saved").getAsInt() == mask);
        for (var s : all) check(s.writes == 1 && !s.barrier.saving());
        first.barrier.request(true);
        for (int i=0; i<4; i++) for (var s : all) s.barrier.step(true);
        var end = AtomicFiles.readObject(complete);
        check(!end.get("id").equals(receipt.get("id")) && end.get("closing").getAsInt() == 1);
        for (var s : all) check(s.writes == 2 && !s.barrier.pending() && s.barrier.saving());
        for (var s : all) {
            s.barrier.connected();
            check(!s.barrier.saving());
        }
        var reconnected = placed.single(ZoneCells.pack(11,64,5),true);
        reconnected.replace(root,placed);
        for (var s : all) if (s != first) s.current = reconnected;
        // Disk is one placement ahead of the initiating endpoint.
        first.barrier.request(false);
        check(first.barrier.pending() && !Files.exists(pending));
        for (int i=0;i<6;i++) for (var s : all) s.barrier.step(true);
        var fresh = AtomicFiles.readObject(complete);
        check(fresh.get("layout").getAsLong() == reconnected.layoutRevision()
            && fresh.get("closing").getAsInt() == 0 && !fresh.get("id").equals(end.get("id")));
        for (var s : all) check(s.writes == 3 && !s.barrier.saving());
    }
    private static void distinct(Path root,int count) throws Exception {
        com.nobodiiiii.nexus.bridge.WorldBinding.open(root,"1.7.10","main");
        String[] versions = {"1.7.10","1.20.1","1.12.2","1.18.2"};
        var manifests = new BlockBoxManifest[count];
        for (int i=1;i<count;i++) {
            var m = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(i*16,60,0,i*16+15,74,15),
                "main","guest"+i,versions[i],BlockBoxManifest.State.ACTIVE,i+7,i+10);
            m.save(root);
            WorldOwners.enroll(root,m,versions[0],"Forge","Forge");
            manifests[i] = m;
        }
        manifests[0] = manifests[1];
        var atlas = OwnerAtlas.load(root);
        var all = new Side[count];
        for (int i=0;i<count;i++) all[i] = new Side(root,i,atlas,manifests[i]);
        try { new Side(root,1,atlas,manifests[2]); throw new AssertionError("wrong native endpoint"); }
        catch (IOException expected) {}
        var pending = root.resolve("nexus/save-pending.json");
        var complete = root.resolve("nexus/save-complete.json");
        var last = all[count-1];
        last.barrier.request(false);
        for (int t=0; t<3; t++) for (int i=1; i<count; i++) all[i].barrier.step(true);
        for (var s : all) check(s.writes == 0);
        check(!Files.exists(complete) && Files.isRegularFile(pending));
        var before = AtomicFiles.readObject(pending);
        if (count == 3) {
            var extra = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(80,60,0,95,74,15),
                "main","guest3",versions[3],BlockBoxManifest.State.ACTIVE,22,33);
            extra.save(root);
            try {
                WorldOwners.enroll(root,extra,versions[0],"Forge","Forge");
                throw new AssertionError("allowed a new owner during a save");
            } catch (IOException expected) { check(expected.getMessage().contains("保存")); }
            check(WorldOwners.load(root).slots().size() == count);
        }
        var updated = manifests[2].single(ZoneCells.pack(-3,63,-7),true);
        updated.replace(root,manifests[2]);
        manifests[2] = updated;
        try { all[0].barrier.step(true); throw new AssertionError("accepted stale multi-owner cut"); }
        catch (IOException expected) {}
        var fresh = OwnerAtlas.load(root);
        for (int i=0;i<count;i++) all[i] = new Side(root,i,fresh,manifests[i]);
        for (int t=0;t<3;t++) for (var s : all) s.barrier.step(s.slot != 0);
        check(!AtomicFiles.readObject(pending).get("id").equals(before.get("id")));
        all[0].barrier.step(true);
        check(all[0].writes == 1);
        for (int i=1;i<count;i++) {
            var live = manifests[i];
            try {
                live.single(ZoneCells.pack(-4,64,-1),true).replace(root,live);
                throw new AssertionError("a native lease changed after the save cut");
            } catch (IOException expected) { check(expected.getMessage().contains("保存")); }
        }
        last = all[count-1];
        last.fail = true;
        try { last.barrier.step(true); throw new AssertionError("ignored save failure"); }
        catch (IOException expected) { check(last.barrier.issue() != null); }
        for (int i=1;i<count-1;i++) all[i].barrier.step(true);
        check(!Files.exists(complete));
        last.fail = false;
        for (int t=0;t<4;t++) for (var s : all) s.barrier.step(true);
        var done = AtomicFiles.readObject(complete);
        check(!Files.exists(pending) && done.get("saved").getAsInt() == (1<<count)-1);
        for (var s : all) {
            check(s.writes == 1 && !s.barrier.saving());
            check(Files.readString(fresh.owner(s.slot).nativeRoot(root).resolve("fixture-save")).equals(Integer.toString(s.slot)));
            check(done.get("leases").getAsString().contains(s.current.zoneId().toString()));
        }
        last.barrier.request(true);
        for (int t=0;t<5;t++) for (var s : all) s.barrier.step(true);
        check(AtomicFiles.readObject(complete).get("closing").getAsInt() == 1<<(count-1));
        for (var s : all) {
            check(s.writes == 2 && s.barrier.saving() && !s.barrier.pending());
            s.barrier.connected();
            check(!s.barrier.saving());
        }
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
