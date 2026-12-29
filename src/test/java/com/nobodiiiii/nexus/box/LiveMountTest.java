package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.bridge.GameVersion;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.runtime.*;
import com.nobodiiiii.nexus.runtime.DropLedger.Drop;
import com.nobodiiiii.nexus.zone.*;
import com.nobodiiiii.nexus.zone.ZoneUse.Point;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.LockSupport;

import static com.nobodiiiii.nexus.runtime.AtomicFiles.objectOf;

public final class LiveMountTest {
    private static final UUID ZONE=UUID.randomUUID(), PLAYER=UUID.randomUUID();
    private static final byte[] TERRAIN=new byte[3*256*1024+37];
    private static final long POS=ZoneCells.pack(7,62,1);
    private static final class Side implements BoxMigration.Side,DropLedger.Native,SingleCellLedger.World {
        final boolean guest;
        final Path root;
        final NativeSaveBarrier barrier;
        final BlockBoxPlayerStore player;
        final DropLedger drops;
        final Map<UUID,Drop> entities=new HashMap<>();
        BlockBoxManifest current;
        boolean fail;
        int installed,saves;
        Side(Path root,boolean guest) throws Exception {
            this.root=root;
            this.guest=guest;
            current=BlockBoxManifest.load(root,ZONE);
            barrier=new NativeSaveBarrier(this,guest ? 1 : 0,3);
            player=new BlockBoxPlayerStore(root,current,PLAYER);
            drops=new DropLedger(current.directory(root),ZONE,1,guest,guest ? "1.20.1" : "1.18.2",guest ? "1.18.2" : "1.20.1",this);
            drops.bindBox(root,this::manifest);
        }
        public BlockBoxManifest manifest() { return current; }
        public Path mainWorld() { return root; }
        public boolean special() { return guest; }
        public boolean live() { return true; }
        public boolean available(long at) { return true; }
        public boolean loaded(long at) { return true; }
        public boolean air(long at) { return true; }
        public void load(long at) { throw new AssertionError("Unexpected ticket"); }
        public boolean proxy(long at) { throw new AssertionError(); }
        public boolean holdsResources(long at) { throw new AssertionError(); }
        public boolean peerRetains(long at) { throw new AssertionError(); }
        public void project(long at,int flags) { throw new AssertionError(); }
        public Runnable snapshot(long at) { throw new AssertionError(); }
        public void requireThread() {
            check(!Thread.currentThread().getName().contains("box reader"),"Native operation on IO reader");
        }
        public boolean transfersIdle() { return drops.idle(); }
        public void refresh(BlockBoxManifest m) { current=m; }
        public GameVersion.Height mainHeight() { return GameVersion.height("1.18.2"); }
        public byte[] captureRegion() { return TERRAIN.clone(); }
        public BoxMigration.Exclusions verifyRegion(byte[] data) {
            check(Arrays.equals(data,TERRAIN),"Fragmented terrain changed");
            return new BoxMigration.Exclusions(current);
        }
        public void installRegion(byte[] data,BoxMigration.Installation permit) throws IOException {
            permit.begin(verifyRegion(data),"fixture");
            installed++;
        }
        public void seedRegion(byte[] bytes,BoxMigration.Exclusions omitted) { verifyRegion(bytes); }
        public void retireRegion(BoxMigration.Exclusions omitted,BlockBoxManifest after) {}
        public void saveRegion() throws IOException {
            check(barrier.writing(),"Unscheduled world save");
            barrier.request(false);
            if (fail) throw new IOException("Native save unavailable");
            saves++;
        }
        public void remove(Drop d) { entities.remove(d.id()); }
        public void install(Drop d) { check(entities.putIfAbsent(d.id(),d)==null,"Drop installed twice"); }
        public void save(List<Drop> batch,boolean arriving) { throw new AssertionError("Per-drop flush"); }
    }
    private static void check(boolean pass,String message) { if (!pass) throw new AssertionError(message); }
    private static void await(BooleanSupplier predicate) {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while (!predicate.getAsBoolean()) {
            check(System.nanoTime()<end,"Publication timed out");
            LockSupport.parkNanos(200_000);
        }
    }
    private static void finish(Side a,Side b) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while (a.barrier.pending() || b.barrier.pending()) {
            a.barrier.step(true);
            b.barrier.step(true);
            check(System.nanoTime()<end,"Save stalled "+a.barrier.issue()+" "+b.barrier.issue());
            LockSupport.parkNanos(200_000);
        }
    }
    private static void simultaneous(Side a,Side b) throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var gate=new CyclicBarrier(2);
            var left=pool.submit(() -> { gate.await(); a.barrier.request(true); return true; });
            var right=pool.submit(() -> { gate.await(); b.barrier.request(true); return true; });
            check(left.get(3,TimeUnit.SECONDS) && right.get(3,TimeUnit.SECONDS),"Stop request lost");
            finish(a,b);
        } finally { pool.shutdownNow(); }
        check(a.barrier.saving() && b.barrier.saving(),"Closing cut lost the fence");
    }
    private static void run(Side a,Side b,LiveMount host,LiveMount peer) throws Exception {
        var manifest=a.current.manifestPath(a.root);
        String file=Files.readString(manifest);
        BoxMigration.seal(a);
        await(() -> !BoxMigration.waitingForSource(b));
        BoxMigration.receive(b);
        try { BoxMigration.cancelCreating(a); throw new AssertionError("Cancelled installed terrain"); }
        catch (IOException expected) {}
        BoxMigration.finish(a);
        await(() -> peer.records.version(MountRecords.Slot.LAYOUT)==host.records.version(MountRecords.Slot.LAYOUT));
        BoxMigration.refresh(b);
        check(b.installed==1 && b.current.state()==BlockBoxManifest.State.ACTIVE,"Install not committed");
        long inverse=ZoneCells.pack(1,63,1);
        a.current.single(inverse,true).replace(a.root,a.current);
        BoxMigration.refresh(a);
        await(() -> peer.records.version(MountRecords.Slot.LAYOUT)==host.records.version(MountRecords.Slot.LAYOUT));
        BoxMigration.refresh(b);
        try { b.current.single(inverse,false).replace(b.root,b.current); throw new AssertionError("Removed a host claim"); }
        catch (IOException expected) {}
        a.current.single(inverse,false).replace(a.root,a.current);
        BoxMigration.refresh(a);
        await(() -> peer.records.version(MountRecords.Slot.LAYOUT)==host.records.version(MountRecords.Slot.LAYOUT));
        BoxMigration.refresh(b);
        var placed=b.current.single(POS,true);
        try { placed.replace(b.root,b.current); throw new AssertionError("Placement without a loan"); }
        catch (IOException expected) {}
        a.player.call("zonePlayerStart",objectOf("playerUuid",PLAYER,"owner","main","epoch",1,
            "state",objectOf("playerUuid",PLAYER,"balance",100),"safePosition",objectOf("x",1)),UUID.randomUUID());
        await(() -> peer.records.has(MountRecords.Slot.PLAYER));
        check(b.player.read().getAsJsonObject("state").get("balance").getAsInt()==100,"Player publication missing");
        UUID id=UUID.randomUUID();
        var authority=Files.createDirectories(a.root.resolve("nexus/authority/world"));
        var recipient=Files.createDirectories(b.root.resolve("nexus/authority/world"));
        try (var offer=new ZoneInventoryLoan(authority,id,PLAYER,1);
             var target=new ZoneInventoryLoan(recipient,id,PLAYER,1)) {
            offer.offer(new ZoneInventoryLoan.Inventory("a".repeat(290000),0));
            await(() -> peer.records.has(MountRecords.Slot.LOAN));
            check(target.claim().inventory().items().length()==290000 && offer.cancel()==null,"Claim/cancel race");
            var cells=new SingleCellLedger(a,a);
            long revision=a.current.layoutRevision();
            check(cells.begin(id,revision) && cells.reserve(id,POS,revision),"Authorized empty cell refused");
            try {
                placed.single(ZoneCells.pack(8,62,1),true).replace(b.root,b.current);
                throw new AssertionError("Extra unapproved cell admitted");
            } catch (IOException expected) {}
            check(!host.snapshot().claimed(POS),"Partly committed a rejected group");
            placed.replace(b.root,b.current);
            b.refresh(placed);
            check(peer.snapshot()==placed && placed.reload(b.root)==placed,"Rebuilt equivalent layout");
            try { a.current.single(POS,true).replace(a.root,a.current); throw new AssertionError("Lost CAS"); }
            catch (IOException expected) {}
            cells.release(id);
            check(a.current.claimed(POS),"Guest placement lost");
            a.barrier.request(false);
            await(b.barrier::pending);
            a.barrier.step(true);
            b.barrier.step(true);
            check(a.saves+b.saves==0,"Saved a borrowed inventory");
            target.returned(new ZoneInventoryLoan.Inventory("returned",0),true);
            check(offer.read().inventory().items().equals("returned"),"Missing unique return");
            offer.settled();
        }
        check(Files.readString(manifest).equals(file) && Files.notExists(a.current.directory(a.root).resolve("player-state.json"))
            && Files.notExists(authority.resolve("inventory-loans")),"Pre-save persistence");
        try (var files=Files.list(a.current.directory(a.root))) {
            check(files.allMatch(p -> p.equals(manifest)),"Unexpected migration or player file");
        }
        try { a.current.single(POS,false).replace(a.root,a.current); throw new AssertionError("Save cut admitted a relayout"); }
        catch (IOException expected) {}
        b.fail=true;
        try { finish(a,b); throw new AssertionError("Failed native write acknowledged"); }
        catch (IOException expected) { check(expected.getMessage().contains("unavailable"),"Wrong failure "+expected); }
        check(a.barrier.pending() && a.barrier.issue().contains("guest") && Files.readString(manifest).equals(file),"Missing peer reported success");
        b.fail=false;
        finish(a,b);
        check(a.saves==1 && b.saves==1 && !a.barrier.saving() && !b.barrier.saving(),"Repeated write or gate stuck");
        check(OwnershipJournal.read(manifest,ZONE,null).claimed(POS),"Layout missing from save");
        check(Files.notExists(a.root.resolve("nexus/save-pending.json")) && Files.notExists(a.root.resolve("nexus/save-complete.json")),
            "File-based save coordination");
        var drop=new Drop(UUID.randomUUID(),new Point(-.1,64,.5),new Point(.1,64,.5),new Point(.2,.05,0),
            "{id:\"minecraft:stone\",Count:5b}",37,8200,15,5,"","@player");
        a.entities.put(drop.id(),drop);
        a.drops.send(List.of(drop),a.current.layoutRevision());
        check(a.entities.isEmpty() && !a.drops.idle(),"Drop retained on sender");
        await(() -> peer.records.version(MountRecords.Slot.HOST_DROPS)==host.records.version(MountRecords.Slot.HOST_DROPS));
        check(b.drops.receive(b.current.bounds(),b.current.layoutRevision()) && b.entities.size()==1 && a.drops.idle(),"Drop did not arrive");
        check(!b.drops.receive(b.current.bounds(),b.current.layoutRevision()),"Double drop receipt");
        a.player.checkpoint("main",1,objectOf("playerUuid",PLAYER,"balance",60),null);
        simultaneous(a,b);
        check(a.saves==2 && b.saves==2,"Simultaneous exits did not share the cut");
    }
    public static void main(String[] args) throws Exception {
        new Random(183).nextBytes(TERRAIN);
        var root=Files.createTempDirectory("live-mount");
        var guestRoot=Files.createDirectory(root.resolve("guest"));
        String previous=System.getProperty("nexus.hubPort");
        try (var socket=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))) {
            System.setProperty("nexus.hubPort",Integer.toString(socket.getLocalPort()));
        }
        var initial=new BlockBoxManifest(ZONE,ZoneBounds.blockBox(0,62,0,4,68,4),"main","guest","1.20.1",
            BlockBoxManifest.State.CREATING,1,1);
        try {
            initial.save(root);
            try (var hub=new LoopbackHub("1.18.2",UUID.randomUUID().toString(),(lease,op,data,id) -> {
                     throw new AssertionError("General RPC invoked during save");
                 }); var host=LiveMount.host(root,initial)) {
                var guest=new LoopbackHub.Instance("guest","1.20.1","Other",LoopbackHub.Status.MENU);
                var accepted=new LinkedBlockingQueue<ZoneBoxLink>();
                hub.mount((lease,link) -> { host.attach(link.control()); accepted.add(link); });
                byte[] proof=LoopbackHub.secret();
                LoopbackHub.discover(guest,proof);
                hub.approve(guest.id(),objectOf("boxNative","fixture","scope",ZoneProtocol.scope(ZONE),"boxWire",ZoneBoxLink.VERSION));
                var grant=LoopbackHub.discover(guest,proof);
                try (var right=LoopbackHub.openMount(grant); var left=accepted.take();
                     var peer=LiveMount.peer(guestRoot,ZONE,right.control())) {
                    run(new Side(root,false),new Side(guestRoot,true),host,peer);
                }
                await(() -> !host.online());
                LiveMount resumed;
                Side main,guestSide;
                try (var right=LoopbackHub.openMount(grant); var left=accepted.take()) {
                    var peer=resumed=LiveMount.peer(guestRoot,ZONE,right.control());
                    check(!host.saving() && !peer.saving() && peer.snapshot().claimed(POS),"Reconnected with old fence or layout");
                    main=new Side(root,false);
                    guestSide=new Side(guestRoot,true);
                    guestSide.barrier.request(false);
                    main.barrier.step(true);
                    guestSide.barrier.step(true);
                    main.barrier.step(true);
                    check(main.saves==1 && guestSide.saves==0,"Expected one native receipt before disconnect");
                }
                try (resumed) {
                    await(() -> !host.online() && !resumed.online());
                    check(host.saving() && resumed.saving() && main.barrier.issue().contains("guest"),"Disconnect opened a pending gate");
                    try (var right=LoopbackHub.openMount(grant); var left=accepted.take()) {
                        check(resumed==LiveMount.peer(guestRoot,ZONE,right.control()),"Replaced session on socket renewal");
                        finish(main,guestSide);
                        check(main.saves==1 && guestSide.saves==1,"Replayed a completed native save after reconnect");
                    }
                }
            }
            var reopened=BlockBoxManifest.load(root,ZONE);
            check(reopened.claimed(POS) && new BlockBoxPlayerStore(root,reopened,PLAYER).read()
                .getAsJsonObject("state").get("balance").getAsInt()==60,"Reopened owner or player changed");
        } finally {
            if (previous==null) System.clearProperty("nexus.hubPort"); else System.setProperty("nexus.hubPort",previous);
            TestFiles.deleteTree(root);
        }
        System.out.println("PASS live migration, layout CAS, inventory, drops, failed save, simultaneous close, rejoin and reopen");
    }
}
