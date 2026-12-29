package com.nobodiiiii.nexus.box;

import com.google.gson.JsonObject;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.runtime.ZonePlayerHandoff;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneProtocol;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Real player journal, handoff state machine and exclusive native file lock.
 * The stand-ins implement only native promotion and snapshot callbacks. */
public final class OwnerHandoffTest {
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static final class Resident implements ZonePlayerHandoff.NativePlayer {
        final BlockBoxPlayerStore store;
        FileChannel lease;
        JsonObject next;
        Action onPrepare;

        Resident(BlockBoxPlayerStore store) { this.store = store; }
        public JsonObject fence(UUID crossing,long input) {
            check(lease != null && lease.isOpen());
            return next.deepCopy();
        }
        public void prepare(UUID crossing,JsonObject snapshot) throws Exception {
            check(lease == null);
            if (onPrepare != null) onPrepare.run();
        }
        public void demote(UUID crossing) throws IOException { check(lease != null); close(); }
        public void promote(UUID crossing,long epoch,JsonObject body) throws IOException {
            check(lease == null && store.read().get("playerEpoch").getAsLong() == epoch);
            lease = store.claimNative();
        }
        public void cancelPreparation(UUID crossing) { check(lease == null); }
        public void resumeFencedSource(UUID crossing,long epoch) throws IOException {
            if (lease == null) lease = store.claimNative();
        }
        void close() throws IOException {
            if (lease != null) lease.close();
            lease = null;
        }
    }

    public static void main(String[] args) throws Exception {
        for (int n=3; n<=4; n++) {
            var root = Files.createTempDirectory("world-writer").toRealPath();
            try { verify(root,n); } finally { TestFiles.deleteTree(root); }
        }
        System.out.println("PASS shared native lease, A-B-C-A and A-B-C-D-A durable transfers, stale group abort and reload");
    }

    private static void verify(Path root,int count) throws Exception {
        var versions = new String[]{"1.20.1","1.7.10","1.12.2","1.18.2"};
        var player = UUID.randomUUID();
        WorldBinding.open(root,versions[0],"main");
        var boxes = new BlockBoxManifest[count];
        for (int slot=1;slot<count;slot++) {
            var area = ZoneBounds.blockBox(16*slot,60,0,16*slot+15,75,15);
            var m = new BlockBoxManifest(UUID.randomUUID(),area,"main","instance"+slot,versions[slot],
                BlockBoxManifest.State.ACTIVE,1,slot+10);
            boxes[slot] = m;
            m.save(root);
            WorldOwners.enroll(root,m,versions[0],"Forge","Forge");
        }
        var pin = boxes[2].single(ZoneCells.pack(16,64,2),true);
        pin.replace(root,boxes[2]);
        boxes[2] = pin;
        var atlas = OwnerAtlas.load(root);
        check(atlas.player(16,64,2) == 1 && atlas.block(16,64,2) == 2);
        var journal = BlockBoxPlayerStore.forOwners(root,atlas,player);
        var driver = new ZonePlayerHandoff(journal,player,"main",atlas.epoch(ZoneProtocol.MAIN));
        var actors = new Resident[count];
        var endpoints = new ZonePlayerHandoff.Endpoint[count];
        for (int i=0;i<count;i++) {
            actors[i] = new Resident(BlockBoxPlayerStore.forOwners(root,atlas,player));
            String scope = atlas.scope(i);
            endpoints[i] = new ZonePlayerHandoff.Endpoint(scope,atlas.epoch(scope),actors[i]);
        }
        try {
            var safe = landing(player,0);
            actors[0].lease = journal.claimNative();
            driver.start(endpoints[0],safe,safe);
            for (int i=1;i<count;i++) {
                var old = new BlockBoxPlayerStore(root,boxes[i],player);
                reject(() -> old.claimNative().close());
            }
            actors[0].next = landing(player,1);
            reject(() -> driver.cross(endpoints[0],endpoints[2],1,safe));
            check(actors[0].lease.isOpen() && driver.authority().playerEpoch == 1);
            var staleTarget = new ZonePlayerHandoff.Endpoint(endpoints[1].scope(),1,actors[1]);
            reject(() -> driver.cross(endpoints[0],staleTarget,1,safe));
            for (int i=0; i<count; i++) {
                int target = (i+1)%count;
                actors[i].next = landing(player,target);
                var next = driver.cross(endpoints[i],endpoints[target],i*2+1,i == 0 ? safe : null);
                check(next.authority().scope.equals(atlas.scope(target)) && next.targetEpoch() == endpoints[target].scopeEpoch());
                for (int j=0;j<count;j++) check((actors[j].lease != null) == (j == target));
                check(!driver.route(atlas.scope(i),i+1,i*2+2));
                driver.acknowledgeNativeInput(atlas.scope(target),i+2,i*2+2);
                var disk = BlockBoxPlayerStore.forOwners(root,OwnerAtlas.load(root),player).read();
                check(disk.get("ownerScope").getAsString().equals(atlas.scope(target))
                    && disk.get("playerEpoch").getAsLong() == i+2 && disk.get("phase").getAsString().equals("READY"));
            }
            actors[0].next = landing(player,1);
            actors[1].onPrepare = () -> pin.single(ZoneCells.pack(-1,65,1),true).replace(root,pin);
            reject(() -> driver.cross(endpoints[0],endpoints[1],count*2+1,safe));
            check(actors[0].lease.isOpen() && driver.authority().scope.equals(ZoneProtocol.MAIN)
                && driver.authority().phase == ZoneProtocol.Phase.READY);
            reject(() -> BlockBoxPlayerStore.forOwners(root,atlas,player));
            check(BlockBoxPlayerStore.forOwners(root,OwnerAtlas.load(root),player).read().get("playerEpoch").getAsLong() == count+1);
            if (count == 3) {
                var fourth = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(48,60,0,63,75,15),
                    "main","instance3",versions[3],BlockBoxManifest.State.ACTIVE,1,13);
                fourth.save(root);
                var directory = WorldOwners.enroll(root,fourth,versions[0],"Forge","Forge");
                var expanded = BlockBoxPlayerStore.forOwners(root,OwnerAtlas.load(root),player);
                var adopted = expanded.read();
                check(adopted.get("targetScopeEpoch").getAsLong() == directory.revision()
                    && adopted.get("playerEpoch").getAsLong() == 4);
                expanded.checkpoint(ZoneProtocol.MAIN,4,safe,safe);
                reject(journal::read);
                reject(() -> expanded.claimNative().close());
            }
        } finally {
            for (var actor : actors) actor.close();
        }
    }

    private static JsonObject landing(UUID player,int slot) {
        return AtomicFiles.objectOf("playerUuid",player,"dimension","minecraft:overworld","x",16*slot+.5,"y",64,"z",2.5);
    }
    private static void reject(Action call) throws Exception {
        try { call.run(); throw new AssertionError("invalid authority accepted"); } catch (IOException expected) {}
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("world writer"); }
}
