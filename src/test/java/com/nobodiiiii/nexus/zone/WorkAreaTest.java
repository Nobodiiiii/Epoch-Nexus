package com.nobodiiiii.nexus.zone;

import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.box.BoxMigration;
import com.nobodiiiii.nexus.box.BlockOperation;
import com.nobodiiiii.nexus.box.PendingBlockEvents;
import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.zone.ZoneMotionSignal.Point;

import java.util.List;
import java.util.Random;
import java.util.UUID;

public final class WorkAreaTest {
    public static void main(String[] args) throws Exception {
        var zone = UUID.randomUUID();
        var player = UUID.randomUUID();
        var factory = ZoneBounds.blockBox(-16,50,-16,15,75,15).asWorkArea().identified(UUID.randomUUID(),false);
        var regular = ZoneBounds.blockBox(16,50,-16,24,75,15).identified(UUID.randomUUID(),false);
        var machine = ZoneCells.pack(-5,61,0);
        var resident = ZoneCells.pack(1,62,2);
        var old = new BlockBoxManifest(zone,ZoneBounds.emptyBox(0,60,0),"home","guest","1.20.1",
            BlockBoxManifest.State.ACTIVE,1,1).single(machine,true);
        var edit = old.edit(factory,true);
        check(edit.claimed(machine) && edit.aligned().contains(machine));
        var preserved = new BoxMigration.Exclusions(edit);
        check(preserved.skips(machine) && BlockOperation.reservesOnlyAir(edit));
        preserved.preserve(resident,"host floor");
        var active = edit.activate(preserved.finish());
        var restored = BlockBoxManifest.read(active.json()).bounds();
        check(restored.terrain().isWorkArea() && restored.playerSpace().empty());
        check(restored.ownsBlock(-5,61,0) && restored.ownsBlock(-4,61,0) && !restored.ownsBlock(1,62,2));
        var start = new Point(-22,61,.5);
        var end = new Point(20,61,.5);
        check(ZoneMotionSignal.sweep(UUID.randomUUID(),player,ZoneProtocol.MAIN,1,1,restored,start,end) == null);
        var mixed = active.edit(regular,true).activate(ZoneCells.EMPTY).bounds();
        var sweep = ZoneMotionSignal.sweep(UUID.randomUUID(),player,ZoneProtocol.MAIN,1,1,mixed,start,end);
        check(sweep != null && sweep.landing.x >= 16 && sweep.remainder == null);
        check(ZoneCrossingSweep.crossings(mixed.playerSpace(),-22,61,.5,20,61,.5).size() == 1);
        check(mixed.contains(15,61,0) && mixed.contains(16,61,0) && !mixed.isBoundaryBlock(15,61,0));
        check(mixed.nearDrops(true,0,61,0) && !mixed.nearDrops(false,-8,61,0));
        check(mixed.nearDrops(false,0,61,0) && !mixed.nearDrops(true,-22,61,.5));
        check(old.bounds().nearDrops(true,-6,61,0) && !old.bounds().nearDrops(true,-30,61,0));
        var back = active.edit(factory,false).returned(ZoneCells.EMPTY,ZoneCells.EMPTY);
        check(back.bounds().cells().contains(machine) && !back.claimed(resident) && !back.bounds().ownsBlock(-4,61,0));
        var random = new Random(164);
        for (int i=0; i<1200; i++) {
            int x = random.nextInt(58)-26, y = 45+random.nextInt(42), z = random.nextInt(52)-26;
            boolean guest = random.nextBoolean(), nearby = false;
            for (int dx=-3; dx<=3; dx++) for (int dy=-3; dy<=3; dy++) for (int dz=-3; dz<=3; dz++)
                nearby |= mixed.ownsBlock(x+dx,y+dy,z+dz) == guest;
            check(mixed.nearDrops(guest,x+.25,y+.75,z+.1) == nearby);
        }
        reject(() -> ZoneBounds.union(List.of(factory,ZoneBounds.blockBox(-1,60,0,1,61,0))));
        reject(() -> ZoneBounds.blockBox(0,-2,0,1,2,1).asWorkArea().forNativePair("1.20.1","1.7.10"));
        int pairs=0;
        for (String host : GameVersion.CODECS) for (String guest : GameVersion.CODECS) if (!host.equals(guest)) {
            materials(host, guest);
            pairs++;
        }
        check(pairs==30);
        check(BlockOperation.independent(true,true,true,true,false));
        for (int i=0;i<5;i++) check(!BlockOperation.independent(i!=0,i!=1,i!=2,i!=3,i==4));
        System.out.println("PASS air and strict material work areas, " + pairs + " directions, rollback, pins and landing sites");
    }
    private static final class Events {
        final Object[] queue = {List.of(ZoneCells.pack(0,0,0)),new java.util.ArrayList<Long>()};
    }

    private static void materials(String host, String guest) throws Exception {
        long motor=ZoneCells.pack(9,69,180), bearing=ZoneCells.pack(9,69,181), material=ZoneCells.pack(9,69,182);
        var initial=new BlockBoxManifest(UUID.randomUUID(),ZoneBounds.emptyBox(9,69,180),
            "home","worker",guest,BlockBoxManifest.State.ACTIVE,1,1).single(motor,true).single(bearing,true);
        var area=ZoneBounds.blockBox(9,69,180,9,69,183).asWorkArea(ZoneBounds.WorkMode.MATERIALS)
            .forNativePair(host,guest).identified(UUID.randomUUID(),false);
        var parsed=ZoneBounds.readGeometry(area.writeGeometry());
        check(parsed.takesMaterials() && parsed.isWorkArea() && parsed.playerSpace().empty());
        var edit=BlockBoxManifest.read(initial.edit(parsed,true).json());
        check(!BlockOperation.reservesOnlyAir(edit) && edit.transferBounds().takesMaterials());
        check(edit.aligned().contains(bearing) && edit.aligned().contains(motor) && !edit.claimed(material));
        check(!edit.permitsWrite(true,true,false,9,69,182));
        var events=new Events();
        var field=Events.class.getDeclaredField("queue");
        field.setAccessible(true);
        PendingBlockEvents.check(events,field,Long.class,Long::longValue,edit);
        events.queue[1]=List.of(bearing,material);
        try {
            PendingBlockEvents.check(events,field,Long.class,Long::longValue,edit);
            throw new AssertionError("Ignored queued block event");
        } catch (BoxMigration.Declined ok) { check(ok.getMessage().contains("9, 69, 182")); }
        check(events.queue[1].equals(List.of(bearing,material)));
        var rejected=new BoxMigration.Exclusions(edit);
        try { rejected.preserve(material,"private state"); throw new AssertionError("Partial handoff"); }
        catch (BoxMigration.Declined ok) { check(ok.getMessage().contains("9, 69, 182")); }
        var hole=ZoneCells.EMPTY.with(material,true);
        try { rejected.read(hole.encode()); throw new AssertionError("Forged retained mask"); }
        catch (BoxMigration.Declined ok) { check(rejected.finish().isEmpty()); }
        reject(() -> edit.activate(hole));
        var cancelled=edit.transition(BlockBoxManifest.State.ARCHIVED);
        check(cancelled.bounds().cells().equals(initial.bounds().cells()) && cancelled.bounds().terrain().empty());
        var active=BlockBoxManifest.read(edit.activate(ZoneCells.EMPTY).json());
        check(active.bounds().terrain().takesMaterials() && active.bounds().playerSpace().empty());
        check(active.permitsWrite(true,true,false,9,69,182) && !active.permitsWrite(true,true,true,9,69,182));
        check(!active.permitsWrite(false,false,false,9,69,182));
        // Removing a work-area block cannot release the authority for the empty landing site.
        check(!active.claimed(material) && active.bounds().ownsBlock(9,69,182));
        java.util.function.Predicate<Integer> owns = z -> active.bounds().ownsBlock(9,69,z);
        check(BlockOperation.permitsMove(owns,List.of(182),z -> z+1,List.of()));
        check(!BlockOperation.permitsMove(owns,List.of(182,183),z -> z+1,List.of()));
        check(!BlockOperation.permitsMove(owns,List.of(182),z -> z+1,List.of(184)));
        var release=active.edit(BlockBoxManifest.member(active.bounds(),parsed),false);
        var returned=release.returned(ZoneCells.EMPTY,ZoneCells.EMPTY);
        check(returned.bounds().cells().equals(initial.bounds().cells()) && !returned.bounds().ownsBlock(9,69,182));
        var kept=release.returned(hole,ZoneCells.EMPTY);
        check(kept.claimed(material) && kept.bounds().ownsBlock(9,69,182));
        var invalid=area.writeGeometry();
        invalid.addProperty("workArea","automatic");
        reject(() -> ZoneBounds.readGeometry(invalid));
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable run) {
        try { run.run(); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { /* invalid work area */ }
    }
}
