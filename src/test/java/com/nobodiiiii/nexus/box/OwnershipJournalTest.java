package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.AtomicFiles;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class OwnershipJournalTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("nexus-paged-");
        try { test(root); }
        finally { TestFiles.deleteTree(root); }
        System.out.println("PASS durable page deltas, CAS, compaction, invalid tails, missing and corrupt generations");
    }
    private static void test(Path root) throws Exception {
        var mask = new ZoneCells.Builder();
        for (int y = 0; y < 256; y++) for (int i = 0; i < 256; i+=2) mask.set(ZoneCells.pack(i & 15,y,i >> 4),true);
        var bits = mask.build();
        var box = ZoneBounds.blockBox(0,0,0,15,255,15);
        var current = BoxProjectionTest.manifest(box.withCells(bits,bits));
        current.save(root);
        var path = current.manifestPath(root);
        var before = journal(path);
        long size = Files.size(before);
        check(size > 8000 && size < 10000 && Files.size(path) < 1500);
        Files.write(before,new byte[20],StandardOpenOption.APPEND);
        check(load(root,current).bounds().cells().equals(bits));
        long p = ZoneCells.pack(32,64,0);
        var stale = current;
        for (int n = 0; n < 130; n++) {
            var next = current.single(p,(n & 1) == 0);
            next.replace(root,current);
            check(next.reload(root) == next);
            if (n == 0) {
                check(Files.size(before) > size && Files.size(before) - size < 100);
                try { stale.single(p,true).replace(root,stale); throw new AssertionError("stale CAS"); }
                catch (IOException expected) { check(expected.getMessage().contains("归属")); }
            }
            current = next;
        }
        check(!journal(path).equals(before) && !Files.exists(before));
        check(load(root,current).json().equals(current.json()) && current.bounds().retained().equals(bits));
        var head = journal(path);
        var bytes = Files.readAllBytes(head);
        bytes[bytes.length - 15] ^= 1;
        Files.write(head,bytes);
        reject(root,current);
        Files.delete(head);
        reject(root,current);
        var legacy = AtomicFiles.readObject(path);
        legacy.addProperty("schema",3);
        legacy.remove("ownership");
        AtomicFiles.atomicJson(path,legacy);
        reject(root,current);
    }
    private static Path journal(Path path) throws Exception {
        var cursor = AtomicFiles.readObject(path).getAsJsonObject("ownership");
        return path.resolveSibling("ownership-" + cursor.get("id").getAsString() + ".bin");
    }
    private static BlockBoxManifest load(Path root, BlockBoxManifest value) throws IOException {
        return BlockBoxManifest.load(root,value.zoneId());
    }
    private static void reject(Path root, BlockBoxManifest value) {
        try { load(root,value); throw new AssertionError("accepted invalid journal"); }
        catch (IOException expected) { /* fail closed */ }
    }
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
}
