package com.nobodiiiii.nexus.runtime;

import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.box.BlockBoxManifest;
import com.nobodiiiii.nexus.bridge.ChunkKey;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.runtime.ZoneInventoryLoan.Inventory;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public final class DropLedgerTest {
    private static final ZoneBounds AREA = ZoneBounds.blockBox(0, 62, 0, 4, 68, 4);
    private static final Point FROM = new Point(-.1,64,.5), TO = new Point(.1,64,.5);
    private static final UUID ZONE = UUID.randomUUID();

    private static Drop drop() {
        return new Drop(UUID.randomUUID(), FROM, TO, new Point(.2,.05,0),
            "{id:\"test:stack\",Count:5b,tag:{Custom:[I;1,2,3]}}", 37, 8200, 15, 5, "", "@player");
    }
    private static final class Side implements DropLedger.Native, DropPickup.Native {
        final Map<UUID,Drop> live = new HashMap<>();
        final Map<UUID,Integer> count = new HashMap<>();
        boolean fail;
        int spawned;
        public void remove(Drop d) { live.remove(d.id()); }
        public void install(Drop d) {
            if (live.putIfAbsent(d.id(), d) == null) spawned++;
        }
        public void save(List<Drop> drops, boolean arriving) throws IOException {
            if (fail) throw new IOException("simulated save interruption");
        }
        public void apply(Drop d, int left) { count.put(d.id(), left); }
    }

    private static void check(boolean test) { if (!test) throw new AssertionError(); }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory("drop-recovery");
        try {
            geometry();
            validateItem();
            ownershipRace(root);
            for (String source : List.of("1.7.10", "1.12.2", "1.18.2", "1.20.1"))
                for (String target : List.of("1.7.10", "1.12.2", "1.18.2", "1.20.1"))
                    if (!source.equals(target)) replay(root, source, target);
            pickup(root);
        } finally { TestFiles.deleteTree(root); }
    }

    private static void validateItem() throws Exception {
        var original=drop();
        var item=original.stack();
        var sealed=new Drop(original.id(),FROM,TO,original.velocity(),item.sealed().toString(),37,8200,15,5,"","@player");
        check(item.equals(sealed.stack()) && sealed.count()==5);
        for (String malformed : List.of("{id:'minecraft:air',Count:3b}","{id:'test:stack',Count:1b,Slot:2b}",
                "{id:'epoch_nexus:unavailable_item',Count:1b,tag:{NexusItemFormat:1}}","{id:'test:stack',Count:1}")) {
            var invalid=new Drop(original.id(),FROM,TO,original.velocity(),malformed,37,8200,15,5,"","@player");
            try { invalid.verify("1.18.2","1.20.1"); throw new AssertionError("Invalid item admitted before debit"); }
            catch (IOException expected) {}
        }
    }

    private static void ownershipRace(Path root) throws Exception {
        // A host cell in a guest column changes owner while a drop crosses its top face.
        int x = -141, y = 65, z = 197;
        var column = ZoneBounds.nativeColumn(new ChunkKey(-9,12),"1.21.1",UUID.randomUUID());
        var cells = ZoneCells.EMPTY;
        for (int i=0; i<27; i++) cells = cells.with(ZoneCells.pack(x,y+i%3,z+i/3),true);
        var old = new BlockBoxManifest(UUID.randomUUID(),column.withCells(cells,cells),
            "main","guest","1.21.1",BlockBoxManifest.State.ACTIVE,2,1,null,25);
        var after = old.released(cells);
        check(after.layoutRevision()==52);
        var path = old.directory(root);
        old.save(root);
        var host = new Side();
        var guest = new Side();
        var sender = new DropLedger(path,old.zoneId(),1,true,"1.21.1","1.12.2",guest);
        var receiver = new DropLedger(path,old.zoneId(),1,false,"1.12.2","1.21.1",host);
        sender.bindBox(root,() -> old);
        receiver.bindBox(root,() -> old);
        var seed = new Drop(UUID.randomUUID(),new Point(x+.5,y+3.01,z+.5),new Point(x+.5,y+.9,z+.5),
            new Point(.04,-.12,-.02),"{Count:1b,id:\"minecraft:wheat_seeds\"}",8,6000,2,5,"","");
        guest.live.put(seed.id(),seed);
        guest.fail = true;
        try { sender.send(List.of(seed),25); throw new AssertionError(); }
        catch (IOException expected) { check(!sender.idle()); }
        try { after.replace(root,old); throw new AssertionError("retired a DEBIT target"); }
        catch (IOException expected) { check(expected.getMessage().contains("掉落物")); }
        guest.fail = false;
        sender.recover();
        try { after.replace(root,old); throw new AssertionError("retired a READY target"); }
        catch (IOException expected) { check(expected.getMessage().contains("掉落物")); }
        check(receiver.receive(old.bounds(),25) && host.live.containsKey(seed.id()));
        after.replace(root,old);
        guest.live.put(seed.id(),seed);
        try { sender.send(List.of(seed),25); throw new AssertionError("stale sender debited"); }
        catch (IOException expected) { check(sender.idle() && guest.live.containsKey(seed.id())); }

        // Replay a pre-fix READY batch, including one item that still belongs to the host.
        host.live.clear();
        var other = drop();
        var prior = new DropLedger(path,old.zoneId(),1,true,"1.21.1","1.12.2",guest);
        prior.send(List.of(seed,other),25);
        check(!receiver.receive(after.bounds(),52) && !prior.idle());
        var current = new DropLedger(path,old.zoneId(),1,false,"1.12.2","1.21.1",host);
        current.bindBox(root,() -> after);
        host.fail = true;
        try { current.receive(after.bounds(),52); throw new AssertionError(); }
        catch (IOException expected) { check(!prior.idle() && !host.live.containsKey(seed.id())); }
        host.fail = false;
        check(current.receive(after.bounds(),52) && host.live.size()==1 && host.live.containsKey(other.id()));
        check(!current.receive(after.bounds(),52) && !current.idle());
        var owner = new DropLedger(path,old.zoneId(),1,true,"1.21.1","1.12.2",guest);
        owner.bindBox(root,() -> after);
        var arrivals = new HashSet<UUID>();
        owner.pendingIds(new HashSet<>(),arrivals);
        check(arrivals.equals(Set.of(seed.id())));
        guest.fail = true;
        try { owner.receive(after.bounds(),52); throw new AssertionError(); }
        catch (IOException expected) { check(!owner.idle()); }
        guest.fail = false;
        check(owner.receive(after.bounds(),52) && owner.idle() && current.idle());
        check(guest.spawned==1 && guest.live.get(seed.id()).equals(seed) && !owner.receive(after.bounds(),52));
        System.out.println("PASS crossing drop, 27-cell retirement, stale sender, mixed return and retry");
    }

    private static void geometry() {
        check(DropLedger.crossing(AREA,false,FROM,TO).equals(TO));
        check(DropLedger.crossing(AREA,true,TO,FROM).equals(FROM));
        check(DropLedger.crossing(AREA,false,TO,TO).equals(TO));
        check(DropLedger.crossing(AREA,true,TO,TO) == null);
        var columns = new ZoneBounds(0,1,0,1,-64,320);
        check(DropLedger.crossing(columns,false,FROM,TO).equals(TO));
        var single = ZoneBounds.emptyBox(0,64,0).withCells(ZoneCells.EMPTY.with(ZoneCells.pack(0,64,0),true));
        var through = DropLedger.crossing(single,false,new Point(.5,66,.5),new Point(.5,63,.5));
        check(through.y() >= 64 && through.y() < 65);
        check(DropLedger.crossing(single,false,new Point(.5,65,.5),new Point(.5,64.75,.5)).y() == 64.75);
        var retained = ZoneCells.EMPTY.with(ZoneCells.pack(0,64,0),true);
        check(DropLedger.crossing(AREA.withCells(retained,retained),false,FROM,TO) == null);
        check(DropLedger.crossing(single,false,FROM,new Point(-.05,64,.6)) == null);
    }

    private static void replay(Path root, String source, String target) throws Exception {
        var a = new Side();
        var b = new Side();
        var from = new DropLedger(root,ZONE,4,false,source,target,a);
        var to = new DropLedger(root,ZONE,4,true,target,source,b);
        var d = drop();
        var batch = List.of(d, drop());
        try { from.send(List.of(d,d), 2); throw new AssertionError(); }
        catch (IOException expected) { check(from.idle()); }
        for (var item : batch) a.live.put(item.id(),item);
        a.fail = true;
        try { from.send(batch,2); throw new AssertionError(); }
        catch (IOException expected) { check(!from.idle() && !to.receive(AREA,2)); }
        Set<UUID> debit = new HashSet<>(), arrival = new HashSet<>();
        from.pendingIds(debit,arrival);
        check(debit.size() == 2 && arrival.isEmpty());
        a.live.put(d.id(),d);
        a.fail = false;
        new DropLedger(root,ZONE,4,false,source,target,a).recover();
        debit.clear();
        to.pendingIds(debit,arrival);
        check(debit.isEmpty() && arrival.contains(d.id()) && to.incomingAt(0,64,0) && !to.incomingAt(-1,64,0));
        check(a.live.isEmpty() && !to.receive(AREA,1));
        check(!to.receive(ZoneBounds.emptyBox(0,64,0),2));
        try { new DropLedger(root,ZONE,5,true,target,source,b).receive(AREA,2); throw new AssertionError(); }
        catch (IOException expected) { check(b.live.isEmpty()); }
        b.fail = true;
        try { to.receive(AREA,2); throw new AssertionError(); }
        catch (IOException expected) { check(!from.canSend() && b.live.size() == 2); }
        b.fail = false;
        check(new DropLedger(root,ZONE,4,true,target,source,b).receive(AREA,3));
        check(!to.receive(AREA,3) && b.spawned == 2 && b.live.get(d.id()).equals(d) && from.idle());
        var back = new Drop(d.id(), TO, FROM, d.velocity(), d.item(), d.age()+1, d.lifespan(), 0, 5, "", d.thrower());
        to.send(List.of(back),3);
        check(from.receive(AREA,3) && a.live.get(d.id()).equals(back) && !b.live.containsKey(d.id()));
        from.bindColumnLease(5);
        from.send(List.of(d),0);
        to.bindColumnLease(4);
        var column = new ZoneBounds(0,1,0,1,-64,320);
        try { to.receive(column,0); throw new AssertionError(); }
        catch (IOException expected) { check(!from.idle()); }
        to.bindColumnLease(7);
        check(to.receive(column,0) && from.idle() && b.live.get(d.id()).equals(d));
    }

    private static void pickup(Path root) throws Exception {
        var nativeSide = new Side();
        var job = new DropPickup(root,true,nativeSide);
        var before = new Inventory("[]",0);
        var after = new Inventory("[{id:'minecraft:stone',Count:2b,Slot:0b}]",0);
        var loan = new ZoneInventoryLoan(root, UUID.randomUUID(), UUID.randomUUID(), 8);
        loan.offer(before);
        check(job.begin(loan).inventory().equals(before));
        job.recover(root);
        check(loan.read().phase() == ZoneInventoryLoan.Phase.RETURNED && loan.read().inventory().equals(before));
        var next = new ZoneInventoryLoan(root, UUID.randomUUID(), UUID.randomUUID(), 8);
        next.offer(before);
        job.begin(next);
        var partial = drop();
        var full = drop();
        nativeSide.fail = true;
        try { job.commit(next,after,List.of(partial,full),List.of(3,0)); throw new AssertionError(); }
        catch (IOException expected) { check(job.pending() && next.read().phase() == ZoneInventoryLoan.Phase.CLAIMED); }
        nativeSide.fail = false;
        new DropPickup(root,true,nativeSide).recover(root);
        check(nativeSide.count.get(partial.id()) == 3 && nativeSide.count.get(full.id()) == 0);
        check(next.read().inventory().equals(after) && next.read().acted() && !job.pending());
        job.recover(root);
        check(job.begin(next) == null);
        var refused = new ZoneInventoryLoan(root, UUID.randomUUID(), UUID.randomUUID(), 8);
        refused.offer(before);
        job.begin(refused);
        job.commit(refused,after,List.of(partial),List.of(5));
        check(!refused.read().acted() && refused.read().inventory().equals(before));
    }
}
