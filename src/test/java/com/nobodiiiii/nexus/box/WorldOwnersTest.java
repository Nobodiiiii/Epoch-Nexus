package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.MigrationRules.Environment;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class WorldOwnersTest {
    public static void main(String[] args) throws Exception {
        var main = Files.createTempDirectory("owners").toRealPath();
        try {
            WorldOwners.verifyNative(main,null,false,() -> { throw new AssertionError("unbound native save queried a registry"); });
            var binding = WorldBinding.open(main,"1.20.1","host");
            var a = zone(main,"1.7.10","classic");
            var one = enroll(main,a);
            check(one.worldId().toString().equals(binding.worldId) && one.revision() == 1 && one.mask() == 3);
            check(one.equals(enroll(main,a)) && one.slots().get(0).nativeRoot(main).equals(main));
            check(one.peer(a).nativeRoot(main).equals(a.peerWorld(main)) && one.peer(a).slot() == 1);
            var old = new Environment("1.7.10","Forge",Map.of("a","1.0"));
            WorldOwners.verifyNative(main,a,true,() -> old);
            var other = new Environment("1.7.10","Forge",Map.of("a","1.1"));
            reject(() -> WorldOwners.verifyNative(main,a,true,() -> other));
            var home = new Environment("1.20.1","Forge",Map.of());
            WorldOwners.verifyNative(main,a,false,() -> home);
            var second = zone(main,"1.7.10","classic");
            var clone = zone(main,"1.7.10","another");
            reject(() -> enroll(main,second));
            reject(() -> enroll(main,clone));
            reject(() -> enroll(main,zone(main,"1.18.2","classic")));
            var b = zone(main,"1.12.2","color");
            var c = zone(main,"1.18.2","caves");
            var d = zone(main,"1.16.5","nether");
            check(enroll(main,b).peer(b).slot() == 2);
            var full = enroll(main,c);
            check(full.mask() == 15 && WorldOwners.peerSlot(main,c) == 3 && full.equals(WorldOwners.load(main)));
            reject(() -> WorldOwners.enroll(main,b,"1.20.1","Forge","Cleanroom"));
            reject(() -> enroll(main,d));
            try (var first = BlockBoxMounts.prepare(main,a.zoneId(),true)) {
                Files.writeString(first.world().resolve("native-sentinel"),"keep");
                reject(() -> BlockBoxMounts.prepare(main,second.zoneId(),true));
            }
            a.transition(BlockBoxManifest.State.ARCHIVED).replace(main,a);
            var resumed = enroll(main,second);
            check(resumed.peer(second).slot() == 1 && resumed.revision() == 4);
            reject(() -> resumed.peer(a));
            try (var next = BlockBoxMounts.prepare(main,second.zoneId(),true)) {
                check(next.world().equals(a.peerWorld(main)) && Files.readString(next.world().resolve("native-sentinel")).equals("keep"));
            }
            reject(() -> WorldOwners.verifyNative(main,second,true,() -> other));
            WorldOwners.verifyNative(main,second,true,() -> old);
            b.transition(BlockBoxManifest.State.ARCHIVED).replace(main,b);
            var reused = enroll(main,d);
            check(reused.peer(d).slot() == 2 && reused.peer(c).slot() == 3 && !d.peerWorld(main).equals(b.peerWorld(main)));
            var table = main.resolve("nexus/owners.json");
            var bad = reused.json();
            bad.getAsJsonArray("owners").get(1).getAsJsonObject().addProperty("slot",0);
            AtomicFiles.atomicJson(table,bad);
            reject(() -> WorldOwners.load(main));
            bad = reused.json();
            bad.addProperty("world",UUID.randomUUID().toString());
            AtomicFiles.atomicJson(table,bad);
            reject(() -> WorldOwners.load(main));
            AtomicFiles.atomicJson(table,reused.json());
            for (var m : List.of(second,c,d)) check(WorldOwners.load(main).peer(m).nativeRoot(main).equals(m.peerWorld(main)));
            System.out.println("PASS stable roots, four slot reload, version and profile identity, fifth refusal, archive and safe reuse");
        } finally { TestFiles.deleteTree(main); }
    }
    private static BlockBoxManifest zone(Path main,String version,String instance) throws IOException {
        var zone = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(1,62,1,2,66,2),
            "host",instance,version,BlockBoxManifest.State.ACTIVE,1,1);
        zone.save(main);
        return zone;
    }
    private static WorldOwners enroll(Path main,BlockBoxManifest m) throws IOException {
        return WorldOwners.enroll(main,m,"1.20.1","Forge","Forge");
    }
    private interface Attempt { void run() throws IOException; }
    private static void reject(Attempt a) {
        try { a.run(); throw new AssertionError("invalid owner accepted"); } catch (IOException expected) { }
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
