package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.runtime.DropLedger;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.terrain.TerrainView;
import com.nobodiiiii.nexus.zone.ZoneCameraMath.Vec3;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/** The owner's native storage, the exchange volume and the player's authority are distinct. */
public final class WholeColumnTest {
    private static final UUID SESSION = UUID.randomUUID(), PLAYER = UUID.randomUUID();
    private static final String GUEST = ZoneProtocol.scope(SESSION);
    private static final ChunkKey KEY = new ChunkKey(-1, 0);

    public static void main(String[] args) {
        int pairs = 0;
        for (var host : GameVersion.ACTIVE) for (var guest : GameVersion.targets(host)) {
            checkPair(host, guest);
            pairs++;
        }
        check(pairs == 6, "all three active versions in both directions");
        compact();
        heightView();
        System.out.println("PASS whole-column storage, handoff, grid, projection, exclusive claims, ray and drop sweeps across " + pairs + " pairs");
    }

    private static void checkPair(String host, String guest) {
        var local = GameVersion.height(host);
        var target = GameVersion.height(guest);
        var common = GameVersion.sharedHeight(host, guest);
        var draft = ZoneBounds.fullColumn(KEY, local.minY(), local.maxY());
        var column = draft.identified(SESSION, true).forNativePair(host, guest);
        check(column.minY == target.minY() && column.maxY == target.maxY(), "owner's native build limits");
        check(column.fitsHeight(local.minY(), local.maxY(), false), "short host can mount a taller column");
        var neighbor = ZoneBounds.nativeColumn(new ChunkKey(0, 0), guest, UUID.randomUUID());
        var region = ZoneBounds.blockBox(16, 64, 0, 20, 68, 3).identified(UUID.randomUUID(), false);
        var manifest = new BlockBoxManifest(SESSION, column, "host", "peer", guest, BlockBoxManifest.State.ACTIVE, 1, 1);
        var incompatible = manifest.json();
        check(incompatible.get("schema").getAsInt() == 5, "stable native roots require the new owner table");
        incompatible.addProperty("schema", 1);
        rejected(() -> BlockBoxManifest.read(incompatible));
        var geometry = incompatible.getAsJsonObject("geometry");
        geometry.add("chunk", geometry.remove("wholeColumn"));
        rejected(() -> BlockBoxManifest.read(incompatible));
        incompatible.addProperty("state", "ARCHIVED");
        rejected(() -> BlockBoxManifest.read(incompatible));
        var pair = manifest.edit(neighbor, true).transition(BlockBoxManifest.State.ACTIVE);
        var mixed = pair.edit(region, true).transition(BlockBoxManifest.State.ACTIVE)
            .single(ZoneCells.pack(22, 51, 3), true);
        var loaded = BlockBoxManifest.read(mixed.json());
        var bounds = loaded.bounds();
        check(loaded.json().equals(mixed.json()) && bounds.renderParts().size() == 3, "stable persisted column identities");
        check(bounds.ownsBlock(22, 51, 3) && !bounds.terrain().contains(22, 51, 3), "single cell coexists without a player transfer");
        check(!bounds.wholeAt(17, 1) && !bounds.contains(17, 69, 1), "ordinary part is still bounded");
        check(ZoneCrossingSweep.crossings(bounds, 17, 60, 1, 17, 75, 1).size() == 2, "ordinary top and bottom");
        for (int y : new int[]{-100000,-4096,-65,-64,-1,0,255,256,319,320,4096,100000}) {
            check(bounds.ownsBlock(-1,y,1) && bounds.contains(-16,y,1) && !bounds.contains(-16.01,y,1), "unbounded signed coordinates");
            check(bounds.partAt(-2,y,1).partId().equals(SESSION), "vertical selection");
            check(bounds.classifyColumn(-1,0) == ZoneBounds.RegionRelation.INSIDE
                && bounds.classifySection(-1,y>>4,0) == ZoneBounds.RegionRelation.INSIDE, "full section ownership");
            check(!bounds.isBoundaryBlock(-2,y,7) && !bounds.isBoundaryBlock(-1,y,7), "no Y cap or shared wall");
            check(bounds.isBoundaryBlock(-16,y,7), "outside face");
            check(!ZoneInteractionRules.clearOfBox(bounds,-8,y,4,-7,y+1,5), "no safe landing above column");
            check(ZoneCrossingSweep.crossings(bounds, -1, y, 1, 1, y, 1).isEmpty(), "adjacent columns keep one writer");
            var start = new Point(-18, y, 1);
            var end = new Point(-14, y+.25, 1);
            var entry = sweep(bounds, "main", start, end);
            check(entry.landing.y == end.y && sweep(bounds,GUEST,end,start).landing.y == y, "horizontal handoff preserves altitude");
            var drop = new DropLedger.Drop(UUID.randomUUID(), new ZoneUse.Point(-18, y, 1),
                new ZoneUse.Point(-14, y, 1), new ZoneUse.Point(0, 0, 0), "{}", 0, 6000, 0, 5, "", "");
            check(DropLedger.crossing(bounds, false, drop.from(), drop.at()) != null, "lateral drop crossing above the world");
            var across = sweep(bounds, "main", start, new Point(24,y,1));
            check(across.remainder != null && across.landing.y == y && bounds.contains(across.landing.x,y,1), "multi-cut has no height clamp");
            check(ZoneTunerSelection.pick(bounds, new Vec3(-18,y,1),new Vec3(1,0,0),3).partId().equals(SESSION), "ray above or below terrain");
        }
        check(sweep(bounds,GUEST,new Point(-6,-500,3),new Point(-6,1200,3)) == null, "vertical ascent");
        check(sweep(bounds,GUEST,new Point(-6,1200,3),new Point(-6,-500,3)) == null, "vertical fall");
        check(!ZoneInteractionRules.reachesPeer(bounds, true, -8,target.maxY()-.5,1, 0,1,0, 5,5), "no interaction through a false ceiling");
        check(DropLedger.crossing(bounds, true, new ZoneUse.Point(-6,-100,3), new ZoneUse.Point(-6,1000,3)) == null,
            "drop ownership unchanged on the Y axis");
        var mask = column.spatial(common.minY(),common.maxY());
        int layers = common.maxY() - common.minY();
        check(mask.sections().stream().mapToInt(s -> s.count(true)).sum() == layers * 256
            && mask.sections().stream().mapToInt(s -> s.count(false)).sum() == layers * 64, "projection has only four side walls");
        var positions = BoxMigration.positions(bounds.terrain(),common.minY(),common.maxY(),ZoneCells::pack);
        check(positions.size() == layers * 512 + 100 && ZoneCells.y(positions.get(0)) == common.minY()
            && ZoneCells.y(positions.get(layers * 256 - 1)) == common.maxY()-1
            && ZoneCells.x(positions.get(layers * 256)) == 0, "clipped transfer does not shift later parts");
        var hole = manifest.single(ZoneCells.pack(-2,60,2), true).bounds();
        check(!hole.ownsBlock(-2,60,2) && hole.terrain().contains(-2,60,2) && hole.ownsBlock(-2,61,2),
            "foreign block retains the manual column lease");
        check(hole.classifyColumn(-1,0) == ZoneBounds.RegionRelation.MIXED
            && hole.classifySection(-1,3,0) == ZoneBounds.RegionRelation.MIXED
            && hole.classifySection(-1,4,0) == ZoneBounds.RegionRelation.INSIDE, "mixed page isolated");
        check(sweep(hole,GUEST,new Point(-2,59,2),new Point(-2,61,2)) == null, "no player crossing at hole");
        var tree = ZonePartTree.pages(hole);
        for (int y : new int[]{-10000,-1,0,59,60,61,255,256,319,320,10000})
            check(ZoneFragmentationTest.shaderHit(tree.data(),tree.size(),-2,y,2) == (y != 60), "paged column rendering");
        if (target.maxY() <= 300) rejected(() -> manifest.single(ZoneCells.pack(-2,300,2), true));
        rejected(() -> ZoneBounds.union(List.of(column, ZoneBounds.blockBox(-1, 300, 0, -1, 319, 1))));
        rejected(() -> ZoneBounds.union(List.of(ZoneBounds.blockBox(-1, -63, 0, -1, -62, 0), column)));
        var release = loaded.edit(column,false).transition(BlockBoxManifest.State.ARCHIVED);
        check(!release.bounds().contains(-1,1000,2) && release.bounds().contains(1,1000,2)
            && release.bounds().ownsBlock(22,51,3), "release one part only");
        var finite = ZoneBounds.blockBox(-16,common.minY(),0,-1,common.maxY()-1,15).identified(UUID.randomUUID(),false);
        check(!finite.contains(-4,common.maxY(),3) && sweep(finite,GUEST,new Point(-4,60,3),new Point(-4,common.maxY(),3)) != null,
            "a manually drawn equal-size box retains its roof");
        var panel = ZonePanelState.Action.column(KEY,"peer",guest,SESSION);
        check(panel.bounds().writeGeometry().equals(column.writeGeometry()),"grid and tuner select the same native column");
    }

    private static void compact() {
        var columns = new ArrayList<ZoneBounds>();
        for (int x = -4; x < 4; x++) for (int z = -4; z < 4; z++)
            columns.add(ZoneBounds.nativeColumn(new ChunkKey(x,z), "1.20.1", UUID.randomUUID()));
        Collections.shuffle(columns, new Random(2415));
        var full = ZoneBounds.union(columns);
        check(full.renderParts().size() == 1 && full.parts().size() == 64
            && full.renderParts().get(0).columns().size() == 64, "one draw rectangle, 64 independent IDs");
        check(full.distanceToBoundary(0,4096,0) == 64, "internal seams are not prewarm boundaries");
        var ring = ZoneBounds.union(columns.stream().filter(p -> p.minChunkX != 0 || p.minChunkZ != 0).toList());
        check(!ring.owns(0, 0) && !ring.contains(0, 64, 0) && !ring.ownsBlock(0, -9999, 0)
            && ring.classifySection(0, 99, 0) == ZoneBounds.RegionRelation.OUTSIDE
            && ring.renderParts().stream().noneMatch(p -> p.owns(0, 0)),
            "the column lookup and render rectangles preserve a gap inside the footprint");
        check(ring.owns(-.01, 0) && ring.contains(0, 100000, -.01) && ring.ownsBlock(-1, -9999, 0)
            && ring.classifySection(0, -99, -1) == ZoneBounds.RegionRelation.INSIDE, "negative neighboring columns");
        var outline = ZoneBoxOutline.of(full.renderParts().get(0)).around(100000).inflate(.002);
        var edges = new ArrayList<ZoneBoxOutline>();
        outline.edgePrisms(.1, edges::add);
        check(!outline.hasFace(ZoneCrossingSweep.Face.UP) && !outline.hasFace(ZoneCrossingSweep.Face.DOWN)
            && edges.size() == 4 && edges.stream().allMatch(edge -> edge.minY() < 100000 && edge.maxY() > 100000),
            "column borders follow altitude without drawing a top or bottom");
        var frame = new ZoneCameraMath.CameraFramePacket(1,new Vec3(0,1500,0),0,0,0,60,.05f,16,640,480,1,1,1,1,full);
        check(ZoneCameraMath.entirelySpecial(frame) && ZoneCameraMath.peerArea(frame,true)==null, "fully enclosed high frustum");
        columns.removeIf(b -> b.minX == 0 && b.minZ == 0);
        var gap = ZoneBounds.union(columns);
        for (var part : gap.renderParts()) check(!part.ownsBlock(1,64,1), "do not merge across an unowned hole");
        var overrides = ZoneCells.EMPTY;
        // Consecutive vertical cells compact into runs. Exercise the large sparse path.
        for (int i=0; i<70; i++) overrides = overrides.with(ZoneCells.pack(1,i*2,1),true);
        var shape = gap.withCells(overrides);
        check(shape.renderParts().size() > ZonePartTree.DIRECT_LIMIT, "sparse tree fixture is large enough");
        var tree = new ZonePartTree(shape.renderParts());
        check(tree.data()[7] == 1, "sparse GPU tree preserves unbounded parents");
    }

    private static void heightView() {
        var column = ZoneBounds.nativeColumn(KEY, "1.7.10", SESSION);
        var view = new TerrainView(new TerrainView.Source() {
            public boolean loaded(ZoneSpatialIndex.Section at) { throw new AssertionError(); }
            public TerrainCell sample(int x,int y,int z) { throw new AssertionError(); }
        },false,column,1,GameVersion.height("1.7.10"));
        check(view.status(-8,280,1) == TerrainView.Status.OUT_OF_HEIGHT
            && view.read(-8, 280, 1) == TerrainCell.UNKNOWN && view.read(-8,-2,1) == TerrainCell.UNKNOWN
            && view.ready(-8,270,1,-7,271,2) && view.pages()==0, "no impossible high or low terrain request");
        check(view.read(-8,255,1) == TerrainCell.UNKNOWN, "a real remote layer still waits for data");
    }

    private static ZoneMotionSignal sweep(ZoneBounds bounds,String scope,Point a,Point b) {
        return ZoneMotionSignal.sweep(UUID.randomUUID(),PLAYER,scope,1,1,bounds,a,b);
    }
    private static void rejected(Runnable task) {
        try { task.run(); throw new AssertionError("overlapping claim"); } catch (IllegalArgumentException expected) {}
    }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
