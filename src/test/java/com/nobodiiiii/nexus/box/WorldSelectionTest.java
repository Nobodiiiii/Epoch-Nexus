package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A refused selection must leave the next integrated-server attempt usable. */
public final class WorldSelectionTest {
    public static void main(String[] args) throws Exception {
        var home = Files.createTempDirectory("nexus-select-").toRealPath();
        int tested = 0;
        try {
            for (String version : GameVersion.ACTIVE) for (String other : GameVersion.targets(version)) {
                verify(Files.createDirectory(home.resolve("world-"+tested++)),version,other);
            }
        } finally { TestFiles.deleteTree(home); }
        System.out.println("PASS "+tested+" world selection pairs, old formats, corrupt pages, inventory, current and fresh worlds");
    }

    private static void verify(Path main,String version,String target) throws Exception {
        var fresh = main.resolveSibling("fresh");
        check(BlockBoxMounts.checkMain(fresh,version,"host")==null && Files.notExists(fresh));
        check(BlockBoxMounts.checkMain(main,version,"host")==null && Files.notExists(main.resolve("nexus")));
        WorldBinding.open(main,version,"host");
        check(BlockBoxMounts.checkMain(main,version,"host")==null);
        var single = ZoneCells.EMPTY.with(ZoneCells.pack(2,73,4),true);
        var m = new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.blockBox(0,63,0,4,75,5).withCells(single,single),
            "host","guest",target,BlockBoxManifest.State.DEGRADED,4,1);
        m.save(main);
        var id = AtomicFiles.objectOf("zone",m.zoneId(),"peer",false);
        var marker = main.resolve(BlockBoxMounts.MARKER);
        var loan = main.resolve(BlockBoxMounts.INVENTORY);
        AtomicFiles.atomicJson(marker,id);
        reject(main,version,"host","版本表");
        WorldOwners.enroll(main,m,version,GameVersion.loaders(version).get(0),GameVersion.loaders(target).get(0));
        var manifest = m.manifestPath(main);
        var current = Files.readAllBytes(manifest);
        var binding = main.resolve("nexus/main-binding.json");
        var before = Files.readAllBytes(binding);
        int mounts = BlockBoxMounts.MOUNTS.size();
        for (var file : List.of(marker,loan)) {
            Files.deleteIfExists(marker);
            AtomicFiles.atomicJson(file,id);
            for (int old : new int[]{1,2,3,4,6}) {
                var raw = m.json();
                raw.addProperty("schema",old);
                if (old%2==0) raw.getAsJsonObject("geometry").remove("singleBlocks");
                AtomicFiles.atomicJson(manifest,raw);
                var original = Files.readAllBytes(manifest);
                reject(main,version,"host","格式 "+old);
                check(Arrays.equals(original,Files.readAllBytes(manifest)));
                check(Arrays.equals(before,Files.readAllBytes(binding)) && Files.exists(file));
                check(BlockBoxMounts.checkMain(fresh,version,"host")==null && Files.notExists(fresh));
                check(BlockBoxMounts.MOUNTS.size()==mounts);
            }
            // Inline cell geometry is never valid on disk for the current format.
            AtomicFiles.atomicJson(manifest,m.json());
            reject(main,version,"host","归属页");
            AtomicFiles.atomicBytes(manifest,current);
            reject(main,version,"different","其他主实例");
            reject(main,target,"host","original Minecraft version");
            var restored = BlockBoxMounts.checkMain(main,version,"host");
            check(m.json().equals(restored.json()) && BlockBoxMounts.MOUNTS.size()==mounts);
        }
        AtomicFiles.atomicJson(marker,AtomicFiles.objectOf("zone",m.zoneId(),"peer","false"));
        reject(main,version,"host","角色");
        AtomicFiles.atomicJson(marker,AtomicFiles.objectOf("zone",m.zoneId(),"peer",true));
        reject(main,version,"host","客端");
    }

    private static void reject(Path main,String version,String instance,String expected) throws Exception {
        try {
            BlockBoxMounts.checkMain(main,version,instance);
            throw new AssertionError("Accepted invalid world, expected "+expected);
        } catch (IOException refused) {
            if (!refused.getMessage().contains(expected)) throw refused;
        }
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
