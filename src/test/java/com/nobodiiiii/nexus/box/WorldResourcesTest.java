package com.nobodiiiii.nexus.box;

import com.nobodiiiii.nexus.box.BoundaryTransferLedger.*;
import com.nobodiiiii.nexus.bridge.TestFiles;
import com.nobodiiiii.nexus.terrain.TerrainCell;
import com.nobodiiiii.nexus.zone.ZoneBounds;
import com.nobodiiiii.nexus.zone.ZoneCells;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Two server threads are emulated by explicit task queues. Messages go through the production
 * codec, ledger worker, bounded stock queries and chunk-backed virtual leases. */
public final class WorldResourcesTest {
    private static final long INSIDE = ZoneCells.pack(8,68,8), DISTANT = ZoneCells.pack(-6000,68,-10);
    private static final int PORTS = 1 | (2 << 3) | (4 << 18);
    private static final BlockBoxManifest BOX = new BlockBoxManifest(UUID.randomUUID(),
        ZoneBounds.blockBox(0,60,0,15,80,15),"host","guest","1.7.10",BlockBoxManifest.State.ACTIVE,4,9);
    private static final List<Resource> SAMPLES = List.of(new Resource(Kind.ITEM,"minecraft:stone",7,""),
        new Resource(Kind.FLUID,"minecraft:water",180,""),Resource.energy(220));
    private static void check(boolean yes, String label) { if (!yes) throw new AssertionError(label); }
    private static int face(Kind kind) { return switch (kind) { case ITEM -> -1; case FLUID -> 0; case ENERGY -> 5; }; }
    private static Endpoint endpoint(String name,long pos) {
        return new Endpoint(name,ZoneCells.x(pos),ZoneCells.y(pos),ZoneCells.z(pos));
    }

    private static final class View implements BlockBoxAutomation.Proxy {
        final VirtualPorts.Lease lease;
        BoundaryBufferState out, in;
        boolean removed;
        View(VirtualPorts.Lease lease, PortStorage.Balance saved) {
            this.lease = lease;
            var ep = endpoint(lease.instance(),lease.position());
            out = saved == null ? new BoundaryBufferState(ep,4,64,1000,1000) : saved.outgoing();
            in = saved == null ? new BoundaryBufferState(ep,4,64,1000,1000) : saved.incoming();
        }
        void changed() {
            lease.changed(out,in,new int[]{1,2,7,1,2,7},new long[]{101,102,103});
        }
        @Override public int route(Kind kind,boolean credit) { return face(kind); }
        @Override public boolean returnDue(Kind kind,long now) { return false; }
        @Override public boolean leased(Kind kind) { return in.holds(kind); }
        @Override public Resource outgoing(Kind kind,boolean returning) {
            return lease.writable() ? TransferActions.outgoing(out,kind) : null;
        }
    }

    private static final class Side implements WorldResources.Host, AutoCloseable {
        final boolean special;
        final Thread server = Thread.currentThread();
        final ResourceScope scope;
        final WorldResources resources;
        final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        final Queue<byte[]> wire = new ConcurrentLinkedQueue<>();
        final Map<UUID,Receipt> receipts = new HashMap<>();
        final long[] balance = {21,540,660};
        final VirtualPorts<View> ports = new VirtualPorts<>(this) {
            @Override protected PortStorage storage(long pos) { return page; }
            @Override protected void dirty(long pos) { dirty++; }
            @Override protected int discover(long pos) { return bits; }
            @Override protected long generation(long pos) { return device; }
            @Override protected boolean machineTick() { return device!=0; }
            @Override protected WorldResources resources() { return resources; }
            @Override protected View create(Lease lease, PortStorage.Balance saved) { return new View(lease,saved); }
            @Override protected void invalidate(View view) { view.removed = true; }
        };
        PortStorage page = new PortStorage();
        long now, device;
        boolean active = true, reject, loseCredit;
        long nativeRoom = Long.MAX_VALUE;
        int bits = PORTS, queries, dirty, moves;
        Side(ResourceScope scope,boolean special,Path store) {
            this.special = special;
            this.scope = scope;
            resources = store == null ? new WorldResources(this,() -> active)
                : new WorldResources(this,() -> active,() -> active,this::port,Runnable::run,store,true);
        }
        @Override public ResourceScope manifest() { return scope; }
        @Override public String instance() { return special ? "guest" : "host"; }
        @Override public boolean special() { return special; }
        @Override public boolean owns(long p) {
            return scope.bounds().ownsBlock(ZoneCells.x(p),ZoneCells.y(p),ZoneCells.z(p)) == special;
        }
        @Override public long gameTime() { return now; }
        @Override public View proxyAt(long p) { return ports.lookup(p); }
        @Override public BoxWire.Stock inspect(BoxWire.Stock query) {
            check(Thread.currentThread()==server && owns(query.position()),"off-thread or reflected native inspection");
            queries++;
            return new BoxWire.Stock(query.id(),query.position(),query.kind(),query.face(),true,true,
                List.of(SAMPLES.get(query.kind().ordinal())));
        }
        void connect(Side peer) {
            resources.connect(message -> {
                if (loseCredit && message instanceof BoxWire.Response response && response.result().receipt()!=null
                    && response.result().receipt().state()==ReceiptState.CREDITED) {
                    loseCredit = false;
                    return true;
                }
                return peer.wire.offer(BoxWire.encode(scope,message));
            });
        }
        private <T> CompletableFuture<T> queue(Supplier<T> work) {
            return CompletableFuture.supplyAsync(work,tasks::add);
        }
        BlockBoxCapabilityBridge.Port port(Endpoint ep) {
            check(ep.instanceId().equals(instance()),"operation was sent to the wrong native instance");
            return new BlockBoxCapabilityBridge.Port() {
                public CompletableFuture<Observation> observe(Transfer tx) {
                    return queue(() -> {
                        var held = receipts.get(tx.txId());
                        return held == null ? Observation.absent() : Observation.confirmed(held);
                    });
                }
                public CompletableFuture<Receipt> execute(Transfer tx,Next next,Receipt proof) {
                    return queue(() -> {
                        check(Thread.currentThread()==server && tx.face()==face(tx.resource().kind()),"lost native side");
                        var prior = receipts.get(tx.txId());
                        if (prior != null && (prior.state()!=ReceiptState.DEBITED || next==Next.DEBIT_SOURCE)) return prior;
                        long at = ZoneCells.pack(ep.x(),ep.y(),ep.z());
                        Receipt result;
                        if (owns(at)) {
                            result = TransferActions.nativeOperation(tx,next,proof,prior,(put, amount) -> {
                                int i = tx.resource().kind().ordinal();
                                moves++;
                                amount = Math.min(amount, put ? nativeRoom : balance[i]);
                                if (put) nativeRoom -= amount;
                                balance[i] += (put ? 1 : -1)*amount;
                                return amount;
                            });
                        } else {
                            var view = proxyAt(at);
                            boolean inbox = tx.target().equals(ep);
                            var updated = TransferActions.buffer(inbox ? view.in : view.out,tx,next,proof,
                                !reject && view.lease.writable(),64);
                            if (inbox) view.in = updated.state().reservationsOnly();
                            else view.out = updated.state().reservationsOnly();
                            view.changed();
                            result = updated.receipt();
                        }
                        if (result != null) receipts.put(tx.txId(),result);
                        return result;
                    });
                }
            };
        }
        void tick() throws Exception {
            now++;
            for (Runnable task; (task=tasks.poll())!=null;) task.run();
            for (byte[] bytes; (bytes=wire.poll())!=null;) resources.receive(BoxWire.decode(scope,bytes));
            resources.settle();
            resources.tick();
            ports.tick();
        }
        @Override public void close() { ports.close(); resources.close(); }
    }

    private static void advance(Side a,Side b,BooleanSupplier until,String what) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!until.getAsBoolean() && System.nanoTime()<end) {
            a.tick();
            b.tick();
            Thread.sleep(1);
        }
        check(until.getAsBoolean(),"Timeout waiting for " + what);
        for (int i=0;i<3;i++) { a.tick(); b.tick(); }
    }

    private static void verifyCache(Side a,Side b) throws Exception {
        check(!BOX.bounds().isBoundaryBlock(8,68,8) && !BOX.bounds().isBoundaryBlock(-6000,68,-10),
            "Test must cover both interiors");
        check(a.proxyAt(DISTANT)==null && b.proxyAt(INSIDE)==null,"shadowed native position");
        var view = a.proxyAt(INSIDE);
        check(view.lease.exposes(-1,1) && !view.lease.exposes(0,1) && view.lease.exposes(0,2)
            && view.lease.exposes(5,4) && !view.lease.exposes(6,4) && TerrainCell.mask(PORTS)==7,"sided discovery");
        check(!CompletableFuture.supplyAsync(view.lease::active).get(),"lease escaped the integrated thread");
        for (int i=0;i<1000;i++) view.lease.stock(Kind.ITEM,-1);
        check(b.queries==0 && view.lease.stock(Kind.ITEM,0)==null,"synchronous or unsupported stock lookup");
        advance(a,b,()->view.lease.stock(Kind.ITEM,-1)!=null,"coalesced reads");
        check(b.queries==1 && b.moves==0 && a.page.snapshot()==null && a.dirty==0,"inspection moved an item");
        a.bits=0;
        check(!view.lease.active() && a.proxyAt(INSIDE)==null && view.removed,"provider removal");
        a.bits=PORTS;
        a.page=null;
        var sample = a.proxyAt(INSIDE);
        check(sample.lease.active() && !sample.lease.writable(),"unloaded receiver accepted custody");
        sample.lease.pull(-1,SAMPLES.get(0));
        a.tick(); b.tick();
        check(a.resources.idle(),"unloaded receiver scheduled a debit");
        a.page=new PortStorage();
        check(!sample.lease.active(),"unloaded token survived a new chunk");
        var first = b.proxyAt(DISTANT);
        for (int i=0;i<530;i++) b.proxyAt(ZoneCells.pack(70+i,68,-9));
        check(b.ports.size()==512 && first.removed && !first.lease.active(),"bounded lease eviction");
        b.ports.clear();
        var entries = new ArrayList<View>();
        for (int i=0;i<512;i++) {
            var handle = b.proxyAt(ZoneCells.pack(70+i,68,-9));
            handle.lease.stock(Kind.FLUID,0);
            entries.add(handle);
        }
        for (int i=0;i<19;i++) { b.tick(); a.tick(); }
        check(entries.stream().allMatch(v -> v.lease.stock(Kind.FLUID,0)!=null),
            "512 hot samples not delivered within cache lifetime");
        check(a.queries==512 && a.moves==0 && b.moves==0,"read amplification");
        b.ports.clear();
    }

    private static void exchange(Side a,Side b,Side from,Side to,long at,boolean dropReply) throws Exception {
        for (var value : SAMPLES) {
            var kind = value.kind();
            var handle = to.proxyAt(at).lease;
            advance(a,b,()->handle.stock(kind,face(kind))!=null,"stock");
            check(handle.stock(kind,face(kind)).samples().equals(List.of(value)),"wrong sample");
            int before = from.moves;
            to.loseCredit = dropReply && kind==Kind.ITEM;
            handle.pull(face(kind),value);
            if (to.loseCredit) {
                advance(a,b,()->!to.loseCredit,"committed credit");
                a.resources.connect(null);
                b.resources.connect(null);
                check(!handle.active(),"disconnected lease still active");
                to.ports.clear();
                a.connect(b);
                b.connect(a);
            }
            advance(a,b,()->from.moves>before && a.resources.idle() && to.proxyAt(at).in.holds(kind),"durable credit");
            check(from.moves==before+1 && from.balance[kind.ordinal()]==value.amount()*2,"duplicate native debit");
        }
        var saved = to.page.snapshot();
        check(saved!=null && to.page.positions().equals(List.of(at)),"missing custody");
        var last = to.proxyAt(at);
        int cx=ZoneCells.x(at)>>4, cz=ZoneCells.z(at)>>4;
        to.ports.unload(cx,cz);
        check(last.removed && !last.lease.active(),"handle survived unload");
        try {
            PortStorage.read(saved,cx+1,cz);
            throw new AssertionError("Accepted a chunk from a different column");
        } catch (IllegalArgumentException expected) {}
        to.page=PortStorage.read(saved,cx,cz);
        var restored = to.proxyAt(at);
        check(to.page.get(at).expiry()[2]==103 && to.page.get(at).routes()[1]==2,"lost side or expiry");
        for (var value : SAMPLES) {
            var take=restored.in.extract(value);
            check(take.amount()==value.amount(),"lost stock on reload");
            restored.in=take.state();
            restored.out=restored.out.insert(value).state();
        }
        to.page.update(new PortStorage.Balance(BOX.zoneId(),PORTS,restored.out,restored.in,
            new int[]{1,2,7,1,2,7},new long[]{101,102,103}));
        to.ports.unload(cx,cz);
        to.page=PortStorage.read(to.page.snapshot(),cx,cz);
        check(to.ports.hasCustody() && to.ports.size()==0,"loaded balance eagerly created a tile");
        int prior=from.moves;
        advance(a,b,()->from.moves==prior+3 && a.resources.idle() && to.page.snapshot()==null,"outgoing settlement");
        check(Arrays.equals(from.balance,new long[]{21,540,660}),"not conserved over round trip");
        to.reject=true;
        to.proxyAt(at).lease.pull(-1,SAMPLES.get(0));
        int finalMoves=from.moves+2;
        advance(a,b,()->from.moves==finalMoves && a.resources.idle(),"rejected credit and rollback");
        to.reject=false;
        check(from.balance[0]==21 && to.page.snapshot()==null,"failed credit changed total");
    }

    private static void replacement(Side a) {
        a.device=7;
        var old=a.proxyAt(INSIDE);
        var item=SAMPLES.get(0).withAmount(12);
        old.in=old.in.insert(item).state();
        old.lease.changed(old.out,old.in,new int[]{0,0,0,1,0,0},new long[]{Long.MIN_VALUE,0,0});
        a.device=8;
        check(!old.lease.active(),"Changed provider accepted its predecessor's handle");
        var held=a.proxyAt(INSIDE);
        check(old.removed && held!=old && held.lease.active() && !held.lease.writable(),"No independent custody handle");
        check(held.lease.exposes(-1,1) && !held.lease.exposes(0,2),"Exposed a different face or resource");
        var put=PortCall.Query.move(Kind.ITEM,-1,0,12,item,true,false);
        check(held.lease.invoke(put)==PortCall.Result.ZERO && held.in.items().get(0).amount()==12,"Redirected a remainder");
        var take=held.in.extract(item);
        check(take.amount()==12,"Missing custody");
        held.in=take.state();
        held.changed();
        check(!held.lease.active(),"Empty custody reused its handle for the new device");
        var fresh=a.proxyAt(INSIDE);
        check(held.removed && !held.lease.active() && fresh.lease.writable() && !fresh.in.hasCustody(),"Stale custody poisoned replacement");
        a.ports.retire(INSIDE);
        a.device=0;
    }

    private static void partialDelivery(Side a, Side b) throws Exception {
        var view = a.proxyAt(INSIDE);
        var item = SAMPLES.get(0).withAmount(64);
        long before = b.balance[0];
        b.nativeRoom = 20;
        b.loseCredit = true;
        view.out = view.out.insert(item).state();
        view.changed();
        advance(a, b, () -> !b.loseCredit && view.out.items().get(0).amount() == 44, "partial reply lost");
        check(b.balance[0] == before + 20, "replay duplicated delivery");
        b.nativeRoom = Long.MAX_VALUE;
        advance(a, b, () -> a.resources.idle() && !view.out.hasCustody(), "retry remainder");
        check(b.balance[0] == before + 64, "remainder was lost or delivered twice");
    }

    private static void columns() throws Exception {
        var scope = new ResourceScope.Columns(BOX.zoneId(),new ZoneBounds(0,1,0,1,-64,320),"host","guest",9,4);
        try (var a = new Side(scope,false,null); var b = new Side(scope,true,null)) {
            a.connect(b);
            b.connect(a);
            var handle=a.proxyAt(INSIDE).lease;
            advance(a,b,()->handle.stock(Kind.ENERGY,5)!=null,"column preview");
            check(!handle.writable() && !handle.stock(Kind.ENERGY,5).writable(),"column offered a debit");
            handle.pull(5,SAMPLES.get(2));
            a.tick(); b.tick();
            check(b.moves==0 && a.page.snapshot()==null,"column projection kept a balance");
            try {
                BoxWire.decode(scope,BoxWire.encode(BOX,BoxWire.Traffic.EMPTY));
                throw new AssertionError("Accepted a transfer on a read-only stream");
            } catch (IOException expected) {}
        }
    }

    public static void main(String[] args) throws Exception {
        Path world = Files.createTempDirectory(Path.of("build").toAbsolutePath(),"world-ports-");
        try (var a=new Side(BOX,false,BOX.ledgerPath(world)); var b=new Side(BOX,true,BOX.ledgerPath(world))) {
            a.connect(b);
            b.connect(a);
            verifyCache(a,b);
            System.out.println("PASS sided capability discovery, 512 aggregated queries, eviction and no-load reads");
            exchange(a,b,b,a,INSIDE,false);
            exchange(a,b,a,b,DISTANT,true);
            partialDelivery(a,b);
            replacement(a);
            System.out.println("PASS interior and distant transfers, reply loss, replay, unload, rollback and conservation");
            columns();
            System.out.println("PASS column preview and write rejection");
        } finally { TestFiles.deleteTree(world); }
    }
}
