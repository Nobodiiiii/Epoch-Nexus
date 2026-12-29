package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.zone.ZoneCameraMath.CameraFramePacket;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Paired layouts for the ownership, interaction and projection paths. No game, GL or file IO. */
public final class ZoneFragmentationTest {
    private static final int EDGE = 16;
    private static volatile int observed;
    private static final boolean BENCH = Boolean.getBoolean("nexus.bench.ownership");

    public static void main(String[] args) {
        var ground = ZoneBounds.emptyBox(0, 64, 0);
        var factory = ZoneBounds.blockBox(0, 64, 0, 15, 79, 15);
        var cube = ground.withCells(cells(true));
        compare(cube, factory);
        check(ZonePartTree.pages(cube).size() == 1, "one solid page should be one GPU leaf");
        check(!crosses(cube) && crosses(factory), "single blocks must not create a player crossing");

        var individual = new ArrayList<ZoneBounds>();
        var points = new ArrayList<ZoneCells.Change>();
        for (int x = 0; x < EDGE; x += 2) for (int y = 64; y < 80; y += 2) {
            points.add(new ZoneCells.Change(ZoneCells.pack(x,y,0), true));
            individual.add(ZoneBounds.blockBox(x,y,0,x,y,0));
        }
        var manual = ZoneBounds.union(individual);
        var placed = ground.withCells(ZoneCells.EMPTY.apply(points));
        compare(manual, placed);
        compositeParts();
        crossings(manual,placed);
        distant();
        check(!crosses(placed) && crosses(manual), "movement follows only manual regions");

        var sparse = cells(false);
        var region = ZoneBounds.blockBox(0, 0, 0, 15, 255, 15);
        var outside = ground.withCells(sparse);
        var inverse = region.withCells(sparse);
        var retained = region.withCells(sparse, sparse);
        compare(inverse, retained);
        check(!retained.hasPlacements() && inverse.hasPlacements(), "retention is independent of placement");
        check(retained.terrain() == region && outside.terrain().empty(), "unchanged player regions");
        for (var layout : List.of(outside, inverse, retained)) verify(layout, sparse);
        incremental();
        maskEdits(ground);
        maskEdits(factory);
        repeatedEdits();
        clippedSamples(outside);
        clippedSamples(inverse);
        if (BENCH) {
            measure("manual", factory);
            measure("cube", cube);
            measure("isolated", outside);
            measure("inverse", inverse);
        }
        System.out.println("PASS 64 regions and 4096 placed, retained and inverse cells");
    }

    private static void maskEdits(ZoneBounds base) {
        var fixed = ZoneCells.EMPTY.with(ZoneCells.pack(0,64,0),true).with(ZoneCells.pack(15,79,15),true);
        var world = base.withCells(fixed);
        var tree = ZonePartTree.pages(world);
        int[] words = tree.data(), uploads = {0};
        var random = new java.util.Random(19);
        for(int i=0; i<1000; i++) {
            long pos = ZoneCells.pack(1+random.nextInt(14),65+random.nextInt(14),1+random.nextInt(14));
            var next = world.withCells(world.cells().with(pos,!world.cells().contains(pos)));
            check(tree.planes().patch(world,next,words,at -> {
                check((at&3)==0 && at+4<=words.length,"unaligned texel");
                uploads[0]++;
            }),"stable page must patch");
            check(Arrays.equals(words,ZonePartTree.pages(next).data()),"patch differs from rebuilt tree");
            world = next;
        }
        check(uploads[0]==1000,"one texel per interior edit");
        int[] saved = words.clone();
        var larger = world.withCells(world.cells().with(ZoneCells.pack(4,65,3),true)
            .with(ZoneCells.pack(22,65,3),true));
        check(!tree.planes().patch(world,larger,words,at -> {throw new AssertionError("partial upload");})
            && Arrays.equals(saved,words),"topology change must not mutate the old tree");
        System.out.println("PASS 1000 sparse GPU edits, one texel each, exact full rebuild and fallback");
    }

    private static void compositeParts() {
        var parts = new ArrayList<ZoneBounds>();
        for (int y=-8; y<8; y+=4) for (int z=-8; z<8; z+=4) for (int x=-8; x<8; x+=4) {
            var part = ZoneBounds.blockBox(x,y,z,x+3,y+3,z+3).identified(UUID.randomUUID(),false);
            parts.add(y<0 ? part.asWorkArea() : part);
        }
        var full = ZoneBounds.union(parts);
        check(full.compositeParts().size()==1 && full.compositeParts()==full.compositeParts(),
            "one cached composite plane set for a complete volume");
        check(full.parts().size()==64 && full.renderParts().size()==64 && full.playerSpace().parts().size()==32,
            "independent selection, outline and work area identities");
        var random = new java.util.Random(179);
        java.util.Collections.shuffle(parts,random);
        for (int n=0;n<12;n++) {
            var removed = parts.remove(random.nextInt(parts.size()));
            var remaining = ZoneBounds.union(parts);
            check(full.partAt(removed.minX,removed.minY,removed.minZ).partId().equals(removed.partId())
                && remaining.partAt(removed.minX,removed.minY,removed.minZ)==null, "independent removal");
            var boxes = remaining.compositeParts();
            check(boxes.size() < parts.size(), "adjacent boxes are still combined around holes");
            for (int y=-9;y<=8;y++) for (int z=-9;z<=8;z++) for (int x=-9;x<=8;x++) {
                int hits = 0;
                for (var box : boxes) if (box.contains(x,y,z)) hits++;
                check(hits == (remaining.ownsBlock(x,y,z) ? 1 : 0), "merged plane changed an ownership boundary");
            }
        }
        var mixed = ZoneBounds.union(List.of(ZoneBounds.nativeColumn(
            new com.nobodiiiii.nexus.bridge.ChunkKey(-1,0),"1.7.10",UUID.randomUUID()),
            ZoneBounds.blockBox(0,0,0,15,127,15),ZoneBounds.blockBox(0,128,0,15,255,15)));
        check(mixed.compositeParts().size()==2, "finite boxes stay separate from a native column");
        for (var box : mixed.compositeParts())
            check(box.contains(-1,-1000,2)==box.isChunkPart() && !box.contains(0,-1000,2), "unbounded faces");
    }

    private static ZoneCells cells(boolean filled) {
        var edits = new ArrayList<ZoneCells.Change>();
        for (int i = 0; i < 4096; i++) {
            int x = filled ? i & 15 : 1 + 2 * (i % 7);
            int z = filled ? i >> 4 & 15 : 1 + 2 * (i / 7 % 7);
            int y = filled ? 64 + (i >> 8) : 2 + 3 * (i / 49);
            edits.add(new ZoneCells.Change(ZoneCells.pack(x, y, z), true));
        }
        edits.sort(java.util.Comparator.comparingLong(ZoneCells.Change::position));
        return ZoneCells.EMPTY.apply(edits);
    }

    private static boolean crosses(ZoneBounds layout) {
        return ZoneMotionSignal.sweep(UUID.randomUUID(), UUID.randomUUID(), ZoneProtocol.MAIN, 1, 1,
            layout, new Point(.5,64.2,-.5), new Point(.5,64.2,.35)) != null;
    }

    private static void crossings(ZoneBounds manual, ZoneBounds sparse) {
        var random = new java.util.Random(1267);
        for (int t = 0; t < 2000; t++) {
            double x = random.nextDouble()*18-1, y = 63+random.nextDouble()*18;
            double ex = random.nextDouble()*18-1, ey = 63+random.nextDouble()*18;
            double z = t % 2 == 0 ? -1 : .25, ez = t % 2 == 0 ? 2 : .75;
            var a = ZoneCrossingSweep.crossings(manual,x,y,z,ex,ey,ez);
            var b = ZoneCrossingSweep.crossings(sparse,x,y,z,ex,ey,ez);
            var longRay = ZoneCrossingSweep.sparseCrossings(sparse,x,y,z,ex-x,ey-y,ez-z,1,sparse.contains(ex,ey,ez));
            check(b.size() == longRay.size(), "sparse bounded cuts");
            check(a.size() == b.size(), "sweep cuts");
            for (int i = 0; i < a.size(); i++) {
                check(a.get(i).time == b.get(i).time && a.get(i).face == b.get(i).face
                    && a.get(i).entering == b.get(i).entering, "sweep order");
                check(longRay.get(i).time == b.get(i).time && longRay.get(i).face == b.get(i).face
                    && longRay.get(i).entering == b.get(i).entering, "infinite and short rays agree");
            }
        }
        var reverse = ZoneCrossingSweep.crossings(sparse,1,64.5,.5,-1,64.5,.5);
        check(reverse.size() == 2 && reverse.get(0).time == 0 && reverse.get(0).entering,"enter from exact upper face");
        check(ZoneCrossingSweep.crossings(sparse,-1,64,.5,0,65,.5).isEmpty(), "tangent vertex");
        check(ZoneCrossingSweep.crossings(sparse,-1,63,.5,0,64,.5).get(0).face == ZoneCrossingSweep.Face.WEST, "corner tie");
    }

    private static void distant() {
        var bits = new ZoneCells.Builder();
        var mask = new java.util.BitSet(4096);
        for (int i=0; i<4096; i++) if (((i ^ i>>>4 ^ i>>>8)&1) == 0) mask.set(i);
        for (int c=0; c<64; c++) for (int sy=-4; sy<20; sy++)
            bits.put(new ZoneSpatialIndex.Section(c*30000-900000,sy,0),mask);
        var laid = ZoneBounds.emptyBox(0,0,0).withCells(bits.build());
        check(!ZonePartTree.pages(laid).indexed(), "do not allocate the empty space between distant columns");
        check(laid.envelopes().length == 64*6 && laid.envelopes() == laid.envelopes(), "one cached run per aligned column");
        check(laid.cells().size() == 3145728 && laid.observerAnchor().minX % 16 == 0, "checkerboard observer");
        var across = ZoneCrossingSweep.crossings(laid,-15000000,.5,.5,16000000,.5,.5);
        check(across.size() == 64*16 && across.get(0).x == -14400000,"distant checkerboard");
        var ray = ZoneCameraMath.intersect(laid,new Vec3(-15000000,.5,.5),new Vec3(2,0,0));
        check(ray.enter == 300000 && ray.exit == 300000.5, "nearest sparse interval");
        check(laid.partAt(0,0,0).minY == 0 && laid.partAt(1,0,0) == null, "selection with holes");
        check(ZoneInteractionRules.clearOfBox(laid,1,0,0,2,1,1)
            && !ZoneInteractionRules.clearOfBox(laid,1,0,0,2.1,1,1), "collision respects open face");
        var column = ZoneBounds.nativeColumn(new com.nobodiiiii.nexus.bridge.ChunkKey(0,0),"1.7.10",UUID.randomUUID());
        var pierced = column.withCells(ZoneCells.EMPTY.with(ZoneCells.pack(3,100,2),true));
        check(pierced.observerAnchor() == column && pierced.partAt(3,100,2) == null, "observer follows player space");
        check(!ZoneInteractionRules.clearOfBox(pierced,1,500,0,2,501,1)
            && ZoneInteractionRules.clearOfBox(pierced,3,100,2,4,101,3),"caps and inverse hole");
        var fall = ZoneCrossingSweep.crossings(pierced,3.5,4000,2.5,3.5,-4000,2.5);
        check(fall.size() == 2 && !fall.get(0).entering && fall.get(0).y == 101 && fall.get(1).y == 100,"unbounded fall");
        ray = ZoneCameraMath.intersect(pierced,new Vec3(3.5,100.5,2.5),new Vec3(0,-1,0));
        check(ray.enter == .5 && ray.exit == Double.POSITIVE_INFINITY, "unbounded vertical ray");
        var gap = new ZoneCells.Builder();
        gap.put(new ZoneSpatialIndex.Section(0,0,0),mask);
        gap.put(new ZoneSpatialIndex.Section(0,2,0),mask);
        check(ZoneBounds.emptyBox(0,0,0).withCells(gap.build()).envelopes().length == 12,"do not merge through an empty page");
        var adjacent = new ZoneCells.Builder();
        for (int x=0; x<8; x++) for (int z=0; z<8; z++) for (int sy=-4; sy<20; sy++)
            adjacent.put(new ZoneSpatialIndex.Section(x,sy,z),mask);
        var cells = adjacent.build();
        var dense = ZoneBounds.emptyBox(0,64,0).withCells(cells,cells);
        verifyDirectory(dense);
        for (var key : dense.columns()) {
            int[] heights = dense.spatial().nearestHeights(key,64);
            for (int i=0;i<256;i++) {
                int x=key.x*16+(i&15), z=key.z*16+(i>>4);
                check(Math.abs(heights[i]-64)==((x^z)&1) && dense.ownsBlock(x,heights[i],z),
                    "dense column nearest surface");
            }
        }
        var solid = ZoneBounds.nativeColumn(new com.nobodiiiii.nexus.bridge.ChunkKey(-2,0),"1.7.10",UUID.randomUUID());
        var both = ZoneBounds.union(List.of(solid,column));
        var mixed = new ZoneCells.Builder(pierced.cells());
        for (int sy=-4;sy<20;sy++) if (sy!=3) mixed.put(new ZoneSpatialIndex.Section(-1,sy,-1),mask);
        verifyDirectory(both.withCells(mixed.build()));
        verifyLayers(both.withCells(pierced.cells()));
        verifyLayers(ZoneBounds.emptyBox(0,0,0).withCells(ZoneCells.EMPTY
            .with(ZoneCells.pack(-14,65,-3),true).with(ZoneCells.pack(-14,63,-3),true)
            .with(ZoneCells.pack(-15,-1,-3),true).with(ZoneCells.pack(-16,300,-3),true)));
        if (BENCH) {
            measure("64-column-checker-near",dense, -12);
            measure("64-column-checker-far",dense, -160);
        }
    }

    /** Compare with the historical volume enumeration only on a small layout. */
    private static void verifyLayers(ZoneBounds layout) {
        for (var column : layout.spatial().projectionColumns()) {
            var heights = layout.spatial().nearestHeights(column,64);
            int[] old = new int[256];
            Arrays.fill(old,Integer.MAX_VALUE);
            for (var part : layout.parts()) {
                int h = Math.max(part.minY,Math.min(64,part.maxY-1));
                for (int z=Math.max(16*column.z,part.minZ);z<Math.min(16*column.z+16,part.maxZ);z++)
                    for (int x=Math.max(16*column.x,part.minX);x<Math.min(16*column.x+16,part.maxX);x++) {
                        int i = 16*(z&15)+(x&15);
                        if (Math.abs(h-64)<Math.abs(old[i]-64)) old[i]=h;
                    }
            }
            for (int i=0;i<256;i++) check(heights[i]==(old[i]==Integer.MAX_VALUE ? 64 : old[i]),
                "one-column sample differs from the geometric projection");
        }
    }

    private static void verifyDirectory(ZoneBounds layout) {
        var tree = ZonePartTree.pages(layout);
        int[] words = tree.data();
        int width = layout.maxChunkX-layout.minChunkX, depth = layout.maxChunkZ-layout.minChunkZ;
        int start = words.length - 24*width*depth;
        check(tree.indexed() && start>=8*tree.size() && words.length<=65536*4, "bounded directory");
        var random = new java.util.Random(871);
        for (int i=0;i<65536;i++) {
            int x = 16*layout.minChunkX+random.nextInt(16*width);
            int z = 16*layout.minChunkZ+random.nextInt(16*depth);
            int y = -64+random.nextInt(384);
            int col = (x>>4)-layout.minChunkX + width*((z>>4)-layout.minChunkZ);
            int leaf = words[start+24*col+(y>>4)+4];
            check(leaf>=0 && leaf<=tree.size(), "page points to an invalid or overlapping leaf");
            boolean found = leaf!=0 && shaderHit(words,leaf-1,leaf,x,y,z);
            check(found==layout.ownsBlock(x,y,z) && found==shaderHit(words,tree.size(),x,y,z),
                "direct section lookup, traversal and native writer disagree");
        }
    }

    private static void compare(ZoneBounds a, ZoneBounds b) {
        var first = a.spatial(0, 256);
        var second = b.spatial(0, 256);
        check(first.sections().size() == second.sections().size(), "projection section count");
        for (var page : first.sections())
            check(page.same(second.slice(page.section)), "ownership or exterior mismatch " + page.section);
    }

    private static void verify(ZoneBounds layout, ZoneCells sparse) {
        var projection = layout.spatial(0, 256);
        var tree = ZonePartTree.pages(layout);
        var words = tree.data();
        check(tree.size() <= 32 && words.length <= 16 * (128 + 16), "unbounded GPU geometry");
        for (int y = 0; y < 256; y++) for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            boolean peer = layout.terrain().ownsBlock(x, y, z) ^ sparse.contains(ZoneCells.pack(x,y,z));
            check(layout.ownsBlock(x,y,z) == peer && projection.owns(x,y,z) == peer, "wrong cell owner");
            check(shaderHit(words,tree.size(),x,y,z) == peer, "CPU/GPU ownership mismatch");
        }
        var copy = ZoneBounds.readGeometry(layout.writeGeometry());
        compare(layout, copy);
        check(copy.retained().equals(layout.retained()), "retention round trip");
    }

    static boolean shaderHit(int[] words, int nodes, int x, int y, int z) {
        return shaderHit(words,0,nodes,x,y,z);
    }

    private static boolean shaderHit(int[] words, int first, int nodes, int x, int y, int z) {
        for (int i = first; i < nodes; i++) {
            int p = 8*i, tag = words[p+3];
            if (x < words[p] || x >= words[p+4] || z < words[p+2] || z >= words[p+6]
                || (words[p+7] & 3) == 0 && y < words[p+1] || (words[p+7] & 5) == 0 && y >= words[p+5]) {
                if (tag > 0) i = tag - 1;
            } else if (tag == 0) return true;
            else if (tag < 0) {
                int cell = ZoneSpatialIndex.local(x,y,z);
                if ((words[-tag * 4 + (cell >>> 5)] & (1 << (cell & 31))) != 0) return true;
            }
        }
        return false;
    }

    private static void incremental() {
        var base = ZoneBounds.blockBox(-12, 2, -11, 13, 24, 18);
        var layout = base;
        var cells = ZoneCells.EMPTY;
        var random = new java.util.Random(4174);
        for (int step = 0; step < 25; step++) {
            var builder = new ZoneCells.Builder(cells);
            for (int t = 0; t < 100; t++) {
                long p = ZoneCells.pack(random.nextInt(36)-18,random.nextInt(40)-8,random.nextInt(38)-18);
                builder.set(p,!builder.contains(p));
            }
            cells = builder.build();
            var previous = layout.spatial(0,26);
            layout = layout.withCells(cells);
            var idx = layout.spatial(0,26);
            if (step % 4 != 0) continue;
            for (int y = 0; y < 26; y++) for (int x = -19; x <= 18; x++) for (int z = -19; z <= 20; z++) {
                int i = ZoneSpatialIndex.local(x,y,z);
                var page = idx.slice(x>>4,y>>4,z>>4);
                boolean inside = base.ownsBlock(x,y,z) ^ cells.contains(ZoneCells.pack(x,y,z));
                boolean neighbor = idx.owns(x+1,y,z) || idx.owns(x-1,y,z) || idx.owns(x,y+1,z)
                    || idx.owns(x,y-1,z) || idx.owns(x,y,z+1) || idx.owns(x,y,z-1);
                check((page != null && page.includes(true,i)) == inside, "page edit");
                check((page != null && page.includes(false,i)) == (!inside && neighbor), "exterior carry");
            }
            check(!previous.owns(0,26,0) && !idx.owns(0,-1,0), "height clipping");
        }
        var copy = base.withCells(cells);
        compare(layout,copy);
        var far = ZoneCells.pack(50, 5, 50);
        var next = layout.withCells(cells.with(far,true));
        check(next.spatial().slice(0,0,0) == layout.spatial().slice(0,0,0), "unchanged pages should be shared");
    }

    private static void repeatedEdits() {
        var initial = new ZoneCells.Builder();
        for (int i=7; i>=0; i--) for (int y=-1; y<6; y++) {
            initial.set(ZoneCells.pack(i*16,y*16,0),true);
            initial.set(ZoneCells.pack(i*16+1,y*16,0),true);
        }
        var root = ZoneBounds.emptyBox(0,64,0);
        var before = root.withCells(initial.build());
        var random = new java.util.Random(73456);
        for (int i=0; i<350; i++) {
            var old = before.cells();
            var original = before.spatial();
            long p = ZoneCells.pack(random.nextInt(8)*16,random.nextInt(7)*16-16,0);
            boolean remove = old.contains(p);
            var next = old.with(p,!remove);
            check(next.modifiedFrom(old).size() == 1 && next.exceedsChanges(old,0)
                && !old.exceedsChanges(next,1) && old.xor(next).size() == 1, "direct parent delta");
            check(old.apply(old.changesTo(next)).equals(next) && next.apply(next.changesTo(old)).equals(old)
                && old.subsetOf(next) != next.subsetOf(old) && old.subsetOf(next) != remove, "two-way immutable edit");
            var changed = before.withCells(next);
            check(original.owns(ZoneCells.x(p),ZoneCells.y(p),0) == remove && before.cells().contains(p) == remove,
                "old snapshot changed in place");
            if (i%7 == 0) {
                var decoded = ZoneCells.decode(next.encode());
                check(decoded.modifiedFrom(old) == null && decoded.equals(next) && decoded.hashCode() == next.hashCode()
                    && decoded.xor(old).equals(next.xor(old)) && old.changesTo(decoded).equals(old.changesTo(next)),
                    "layout order must not affect equality or patches");
                var reference = root.withCells(decoded);
                compare(changed,reference);
                for (var c : changed.spatial().projectionColumns()) check(changed.spatial().volume(c.x,c.z)
                    == reference.spatial().volume(c.x,c.z),"incorrect column volume after edit");
            }
            before = changed;
        }
    }

    private static void clippedSamples(ZoneBounds layout) {
        for (int angle : new int[]{0, 14, -29, 60}) {
            var frame = new CameraFramePacket(1,new Vec3(8,72,-12),angle,0,0,70,.05f,320,1920,1080,.5f,1,1,1,layout);
            var clip = ZoneCameraMath.peerArea(frame,false);
            for (int x = 0; x < 16; x += 3) for (int y = 60; y < 90; y += 2) for (int z = 0; z < 16; z += 3) {
                if (!layout.ownsBlock(x,y,z)) continue;
                var cell = ZoneBounds.blockBox(x,y,z,x,y,z);
                var other = new CameraFramePacket(1,frame.position,angle,0,0,70,.05f,320,1920,1080,.5f,1,1,1,cell);
                var reference = ZoneCameraMath.peerArea(other,false);
                if (reference != null) check(clip != null && clip.left <= reference.left && clip.top <= reference.top
                    && clip.right >= reference.right && clip.bottom >= reference.bottom, "lost visible sample");
            }
        }
    }

    private static void measure(String name, ZoneBounds b) {
        measure(name,b,-12);
    }

    private static void measure(String name,ZoneBounds b,double depth) {
        float scale = (float)(1 / Math.tan(Math.toRadians(35)));
        float f = 320, n = .05f;
        var transform = new ZoneViewTransform(new float[]{scale*9/16,0,0,0, 0,scale,0,0, 0,0,-(f+n)/(f-n),-1, 0,0,-2*f*n/(f-n),0},
            new float[]{-1,0,0,0, 0,1,0,0, 0,0,-1,0, 0,0,0,1}, new float[]{-1,0,0, 0,1,0, 0,0,-1});
        long[] project = new long[100], edit = new long[100], clipBytes = new long[100], editBytes = new long[100];
        var bean = java.lang.management.ManagementFactory.getThreadMXBean();
        var memory = bean instanceof com.sun.management.ThreadMXBean tx && tx.isThreadAllocatedMemoryEnabled() ? tx : null;
        long thread = Thread.currentThread().getId();
        long[] cells = b.cells().size() > 65536 ? new long[]{ZoneCells.pack(0,64,0)} : b.cells().positions();
        for (int i = -80; i < project.length; i++) {
            long before = memory == null ? 0 : memory.getThreadAllocatedBytes(thread);
            long t = System.nanoTime();
            var frame = new CameraFramePacket(i+81,new Vec3(8+i*.01,72,depth),0,0,0,70,n,f,1920,1080,.5f,1,1,1,b,transform);
            var rect = ZoneCameraMath.peerArea(frame,false);
            long elapsed = System.nanoTime() - t;
            check(rect != null, "clipped all geometry");
            observed = rect.right;
            long afterClip = memory == null ? 0 : memory.getThreadAllocatedBytes(thread);
            if (i >= 0) { project[i] = elapsed; clipBytes[i] = afterClip-before; }
            if (cells.length == 0) continue;
            t = System.nanoTime();
            var after = b.withCells(b.cells().with(cells[Math.floorMod(cells.length/2+i,cells.length)],false));
            observed = after.spatial().sections().size();
            if (i >= 0) {
                edit[i] = System.nanoTime() - t;
                if (memory != null) editBytes[i] = memory.getThreadAllocatedBytes(thread)-afterClip;
            }
        }
        Arrays.sort(project);
        Arrays.sort(edit);
        Arrays.sort(clipBytes);
        Arrays.sort(editBytes);
        System.out.printf(Locale.ROOT, "%s clipMedianUs=%.2f clipP95Us=%.2f clipP99Us=%.2f clipP95Bytes=%d "
            + "editMedianUs=%.2f editP95Us=%.2f editP99Us=%.2f editP95Bytes=%d%n",name,
            project[49]/1e3,project[94]/1e3,project[98]/1e3,memory == null ? -1 : clipBytes[94],
            edit[49]/1e3,edit[94]/1e3,edit[98]/1e3,memory == null ? -1 : editBytes[94]);
    }

    private static void check(boolean yes, String message) {
        if (!yes) throw new AssertionError(message);
    }
}
