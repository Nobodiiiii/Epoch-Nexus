package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.util.UUID;

public final class MigrationVolumeTest {
    public static void main(String[] args) {
        int directions = 0;
        for (String host : GameVersion.ACTIVE) for (String target : GameVersion.targets(host)) {
            var source = GameVersion.height(host);
            var dest = GameVersion.height(target);
            var part = ZoneBounds.nativeColumn(new ChunkKey(-2,1),target,UUID.randomUUID());
            var m = new BlockBoxManifest(UUID.randomUUID(),part,"main","peer",target,BlockBoxManifest.State.CREATING,1,1);
            var planned = MigrationVolume.plan(m,source,dest);
            var active = m.activate(ZoneCells.EMPTY);
            var returning = active.transition(BlockBoxManifest.State.UNLOCKING);
            var back = MigrationVolume.plan(returning,dest,source);
            int n = (planned.common().maxY()-planned.common().minY())*256;
            check(planned.positions(ZoneCells::pack).size() == n && back.positions(ZoneCells::pack).size() == n);
            check(planned.clearCount()+n == (source.maxY()-source.minY())*256);
            check(back.clearCount()+n == (dest.maxY()-dest.minY())*256);
            if (planned.clearCount() != 0) {
                check(planned.clearCount() == 32768 && planned.clear().size() == 2);
                var raw = ZoneBounds.blockBox(-18,-3,15,-17,259,17);
                var clipped = raw.forNativePair(host,target).identified(UUID.randomUUID(),false);
                var request = new BlockBoxManifest(UUID.randomUUID(),clipped,"main","peer",target,BlockBoxManifest.State.CREATING,1,1);
                var exact = MigrationVolume.plan(BlockBoxManifest.read(request.json()),source,dest);
                check(request.frozen(-18,-3,16) && request.frozen(-17,259,16));
                check(!request.frozen(-19,-2,16) && !request.frozen(-18,260,16));
                check(!request.activate(ZoneCells.EMPTY).frozen(-18,-3,16));
                check(exact.clearCount() == 42 && exact.positions(ZoneCells::pack).size() == 6*256);
                check(exact.clear().get(0).minY == -3 && exact.clear().get(1).maxY == 260);
                check(!exact.clear().get(0).ownsBlock(-19,-1,15) && !exact.clear().get(1).ownsBlock(-18,260,15));
                check(MigrationVolume.plan(request.activate(ZoneCells.EMPTY).transition(BlockBoxManifest.State.UNLOCKING),
                    dest,source).clearCount() == 0);
            }
            if (back.clearCount() != 0) {
                var at = ZoneCells.pack(-30,-9,18);
                var pending = active.single(at,true).transition(BlockBoxManifest.State.UNLOCKING);
                var cleared = back.discarded(pending);
                check(cleared.contains(at) && !pending.returned(ZoneCells.EMPTY,cleared).claimed(at));
            }
            var hole = active.single(ZoneCells.pack(-30,42,18),true);
            check(!active.ticksWholeColumn(false,-2,1) && active.ticksWholeColumn(true,-2,1));
            check(hole.ticksWholeColumn(false,-2,1) && hole.ticksWholeColumn(true,-2,1));
            check(!returning.ticksWholeColumn(true,-2,1) && !returning.ticksWholeColumn(false,-2,1));
            var adjacent = hole.edit(ZoneBounds.nativeColumn(new ChunkKey(-1,1),target,UUID.randomUUID()),true);
            check(adjacent.ticksWholeColumn(true,-2,1) && adjacent.ticksWholeColumn(false,-2,1));
            check(!adjacent.ticksWholeColumn(true,-1,1) && !adjacent.ticksWholeColumn(false,-1,1));
            directions++;
        }
        System.out.println("PASS exact shared sections, clipped selections, both height directions for " + directions + " pairs");
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
