package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.bridge.WorldBinding;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex;
import com.nobodiiiii.nexus.zone.ZoneSpatialIndex.Section;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import static com.nobodiiiii.nexus.box.OwnerAtlas.Use.*;

public final class OwnerAtlasTest {
    private static final Section CENTER = new Section(-1,4,-1);
    private static final Section EAST = new Section(0,4,-1);
    private static final String DIM = "minecraft:overworld";
    private static final int A=0,B=1,C=2,D=3;
    private static final long MACHINE = ZoneCells.pack(-12,67,-2);
    private static final long HOST = ZoneCells.pack(-5,71,-7);

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("multi-owner").toRealPath();
        try {
            WorldBinding.open(root,"1.20.1","host");
            var b = zone(root,"1.7.10","classic",ZoneBounds.nativeColumn(new ChunkKey(-1,-1),"1.7.10",UUID.randomUUID()));
            var c = zone(root,"1.12.2","color",ZoneBounds.union(List.of(
                ZoneBounds.blockBox(0,64,-16,15,79,-1),
                ZoneBounds.blockBox(-12,64,-16,-9,79,-1).asWorkArea())));
            var d = zone(root,"1.18.2","caves",ZoneBounds.blockBox(16,64,-16,31,79,-1));
            var one = enroll(root,b);
            var dual = OwnerAtlas.load(root);
            check(dual.members() == 3 && dual.visible(List.of(CENTER),A,3) == 2);
            check(dual.player(-3,-512,-1) == B && dual.route(BLOCK,-3,-1,-1,3,dual.revision()) == -1);
            var first = b.single(HOST,true);
            var changed = dual.update(first,dual.revision());
            check(changed.player(-5,71,-7) == B && changed.block(-5,71,-7) == A);
            check(changed.blocks(CENTER).count(A) == 1 && changed.blocks(CENTER).count(B) == 4095);
            check(changed.route(BLOCK,-5,71,-7,3,dual.revision()) == -1 && changed.route(MENU,-5,71,-7,3,changed.revision()) == A);
            first.replace(root,b);
            var three = enroll(root,c);
            var middle = OwnerAtlas.load(root);
            check(middle.player(-12,67,-2) == B && middle.block(-12,67,-2) == C);
            int x = 20_480_008;
            var moving = ZoneBounds.blockBox(x,64,x,x+2,68,x+2).onPlot(UUID.randomUUID());
            var plots = new OwnerAtlas(three,DIM,List.of(first,new BlockBoxManifest(c.zoneId(),moving,
                c.mainInstanceId(),c.targetInstanceId(),c.targetVersion(),BlockBoxManifest.State.ACTIVE,1,1)));
            check(plots.block(x,65,x) == C && plots.player(x,65,x) == A);
            check(plots.origin(x,65,x).equals("子世界区域"));
            check(plots.route(MENU,x,65,x,7,plots.revision()) == C && plots.route(RESOURCE,x,65,x,3,plots.revision()) == -1);
            check(middle.members() == 7 && middle.visible(List.of(CENTER),B,7) == 5);
            var all = enroll(root,d);
            var placed = d.single(MACHINE,true);
            placed.replace(root,d);
            var four = OwnerAtlas.load(root);
            check(four.members() == 15 && four.visible(List.of(CENTER),A,15) == 14);
            check(four.visible(List.of(CENTER),B,7) == 5 && four.visible(List.of(EAST),C,15) == 0);
            check(four.player(-12,67,-2) == B && four.block(-12,67,-2) == D);
            check(four.blocks(CENTER).ownerMask() == 15 && four.blocks(CENTER).payloadBytes() == 1024);
            for (var op : List.of(BLOCK,MENU,RESOURCE,DROP)) {
                check(four.route(op,-12,67,-2,15,four.revision()) == D);
                check(four.route(op,-12,67,-2,7,four.revision()) == -1);
            }
            check(four.route(PLAYER,-12,67,-2,7,four.revision()) == B);
            int[] travel = {-17,-12,8,32};
            int[] sequence = {A,B,C,A};
            for (int i=0;i<travel.length;i++) check(four.route(PLAYER,travel[i],67,-2,15,four.revision()) == sequence[i]);
            check(MappingControl.run(root,"1.20.1",first,"inspect -12 67 -2").contains("玩家 1.7.10  方块 1.18.2  手动放置"));
            var reduced = four.update(placed.single(MACHINE,false),four.revision());
            check(reduced.block(-12,67,-2) == C && four.block(-12,67,-2) == D);
            check(reduced.blocks(EAST) == four.blocks(EAST) && reduced.blocks(CENTER).ownerMask() == 7);
            var offline = four.update(placed.transition(BlockBoxManifest.State.DEGRADED),four.revision());
            check(offline.available() == 7 && offline.route(BLOCK,-12,67,-2,15,offline.revision()) == -1);
            check(offline.route(PLAYER,-12,67,-2,15,offline.revision()) == B);
            reject(() -> new OwnerAtlas(all,DIM,List.of(first,c.single(MACHINE,true),placed)));
            reject(() -> new OwnerAtlas(all,DIM,List.of(first,c)));
            reject(() -> new OwnerAtlas(all,DIM,List.of(first,first,placed)));
            reject(() -> four.update(first,middle.revision()));
            check(one.slots().size() == 2 && three.slots().size() == 3);
            randomized(all,b,c,d);
        } finally { TestFiles.deleteTree(root); }
        int[] counts = new int[5];
        permutations(new ArrayList<>(),counts);
        int expected = GameVersion.CODECS.size();
        for (int n=2;n<=4;n++) {
            expected *= GameVersion.CODECS.size()-n+1;
            check(counts[n]==expected);
        }
        System.out.println("PASS ordered version routes for " + counts[2] + " pairs, " + counts[3]
            + " triples, " + counts[4] + " quartets, every online subset");
        System.out.println("PASS A-B-C-A, four writers, same-page work/placement, stale, offline and 131072 randomized blocks");
    }

    private static void permutations(List<String> versions,int[] counts) throws IOException {
        int n = versions.size();
        if (n>=2) {
            verifyRoutes(versions);
            counts[n]++;
        }
        if (n==4) return;
        for (var v : GameVersion.CODECS) if (!versions.contains(v)) {
            versions.add(v);
            permutations(versions,counts);
            versions.remove(n);
        }
    }

    /** One whole column, its host exception, a third party work area and a
     * fourth party single block all intersect the same physical section. */
    private static void verifyRoutes(List<String> versions) throws IOException {
        int n = versions.size(), mask = (1<<n)-1;
        var owners = new ArrayList<WorldOwners.Owner>();
        var zones = new ArrayList<BlockBoxManifest>();
        for (int i=0;i<n;i++) {
            String version = versions.get(i);
            var lease = i==0 ? null : UUID.randomUUID();
            var owner = new WorldOwners.Owner(i,version,"owner"+i,GameVersion.loaders(version).get(0),lease);
            owners.add(owner);
            if (i==0) continue;
            var home = ZoneCells.EMPTY.with(HOST,true);
            var area = i==B ? ZoneBounds.nativeColumn(new ChunkKey(-1,-1),version,UUID.randomUUID()).withCells(home,home)
                : i==C ? ZoneBounds.blockBox(-12,64,-16,-9,79,-1).asWorkArea()
                : ZoneBounds.emptyBox(0,64,0).withCells(ZoneCells.EMPTY.with(MACHINE,true));
            zones.add(new BlockBoxManifest(lease,area,"owner0",owner.instance(),version,BlockBoxManifest.State.ACTIVE,1,1));
        }
        Collections.reverse(zones);
        var atlas = new OwnerAtlas(new WorldOwners(UUID.randomUUID(),3,owners),DIM,zones);
        var revision = atlas.revision();
        check(atlas.members()==mask && atlas.blocks(CENTER).ownerMask()==mask);
        for (int online=0;online<=mask;online++) {
            for (var use : OwnerAtlas.Use.values()) {
                int writer = use==PLAYER ? B : n-1;
                int home = use==PLAYER ? B : A;
                check(atlas.route(use,-12,67,-2,online,revision)==((online & (1<<writer))==0 ? -1 : writer));
                check(atlas.route(use,-5,71,-7,online,revision)==((online & (1<<home))==0 ? -1 : home));
            }
            for (int viewer=0;viewer<n;viewer++)
                check(atlas.visible(List.of(CENTER),viewer,online)==(online & ~(1<<viewer)));
        }
        for (int y : new int[]{-65,-64,-1,0,255,256,319,320}) {
            check(atlas.route(PLAYER,-1,y,-1,mask,revision)==B);
            check(atlas.route(BLOCK,-1,y,-1,mask,revision)==(GameVersion.height(versions.get(B)).includes(y>>4) ? B : -1));
            check(atlas.route(RESOURCE,1,y,1,mask,revision)==(GameVersion.height(versions.get(A)).includes(y>>4) ? A : -1));
        }
    }

    private static void randomized(WorldOwners table,BlockBoxManifest b,BlockBoxManifest c,BlockBoxManifest d) throws Exception {
        var random = new Random(2004096);
        for (int t=0;t<32;t++) {
            int[] expected = new int[4096];
            var flips = new ZoneCells.Builder[]{null,new ZoneCells.Builder(),new ZoneCells.Builder(),new ZoneCells.Builder()};
            var alignedB = new ZoneCells.Builder();
            for (int i=0;i<4096;i++) {
                int x = CENTER.blockX(i), y=CENTER.blockY(i), z=CENTER.blockZ(i);
                long p = ZoneCells.pack(x,y,z);
                int writer = expected[i] = random.nextInt(4);
                int normal = x >= -12 && x < -8 ? C : B;
                if (writer == normal) continue;
                if (writer == A) flips[B].set(p,true);
                else if (writer == B) alignedB.set(p,true);
                else flips[writer].set(p,true);
            }
            var home = new BlockBoxManifest(b.zoneId(),b.bounds().withCells(flips[B].build()),"host","classic","1.7.10",
                BlockBoxManifest.State.ACTIVE,1,1,null,2,alignedB.build(),ZoneCells.EMPTY);
            var atlas = new OwnerAtlas(table,DIM,List.of(d.placed(flips[D].build()),home,c.placed(flips[C].build())));
            var decoded = atlas.blocks(CENTER);
            for (int i=0;i<4096;i++) {
                int x = CENTER.blockX(i), y=CENTER.blockY(i), z=CENTER.blockZ(i);
                check(ZoneSpatialIndex.local(x,y,z) == i && atlas.player(x,y,z) == B);
                check(decoded.get(i) == expected[i] && atlas.block(x,y,z) == expected[i]);
            }
        }
    }
    private static BlockBoxManifest zone(Path main,String version,String instance,ZoneBounds bounds) throws IOException {
        var m = new BlockBoxManifest(UUID.randomUUID(),bounds,"host",instance,version,BlockBoxManifest.State.ACTIVE,1,1);
        m.save(main);
        return m;
    }
    private static WorldOwners enroll(Path root,BlockBoxManifest m) throws IOException {
        return WorldOwners.enroll(root,m,"1.20.1","Forge","Forge");
    }
    private interface Action { void run() throws IOException; }
    private static void reject(Action a) throws IOException {
        try { a.run(); throw new AssertionError("invalid snapshot accepted"); } catch (IOException expected) {}
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
